package com.ridervoice.mesh.audio

import com.ridervoice.audio.VoxConfig
import com.ridervoice.audio.VoxDetector
import com.ridervoice.mesh.FeatureFlags
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.audio.codec.OpusVoiceEncoder
import com.ridervoice.mesh.forwarding.ForwardingEngine
import com.ridervoice.mesh.forwarding.TtlPolicy
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.MeshLink
import com.ridervoice.mesh.link.MeshLinkState
import com.ridervoice.mesh.protocol.AudioFormatId
import com.ridervoice.mesh.protocol.ReplayWindow
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.SessionManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Iteration 1 JVM simulation harness measuring offline voice word integrity
 * (onset, body, tail energy retention), mid-talkspurt un-prime events, mid-word
 * overflow drops, VBR silence byte sizes, loss/jitter/burst/reordering resilience,
 * and 6-node linear chain multi-hop voice delivery.
 */
class OfflineVoiceQualitySimulationTest {

    private val sampleRate = MeshConfig.SAMPLE_RATE
    private val spf = MeshConfig.SAMPLES_PER_FRAME

    private fun buildSpeechSignal(totalFrames: Int = 50, scale: Double = 1.0, seed: Long = 42L): ShortArray {
        val rng = Random(seed)
        val pcm = ShortArray(totalFrames * spf)
        for (f in 0 until totalFrames) {
            val env: Double
            var voiced = true
            var f0 = 155.0
            when {
                f < 4 -> { env = (900.0 + 450.0 * f) * scale; f0 = 148.0 } // 0..80ms "U" onset
                f < 6 -> { env = 520.0 * scale; f0 = 138.0 }              // 80..120ms "m"
                f < 13 -> { env = 5200.0 * scale; f0 = 170.0 }            // 120..260ms "e"
                f < 18 -> { env = (2200.0 - 380.0 * (f - 13)) * scale; f0 = 150.0 } // 260..360ms "r"
                f < 24 -> { env = 110.0 * scale; voiced = false }         // 120ms pause
                f < 27 -> { env = 1600.0 * scale; f0 = 165.0 }            // word 2 onset
                f < 35 -> { env = 4800.0 * scale; f0 = 175.0 }            // word 2 body
                f < 37 -> { env = 350.0 * scale; voiced = false }         // consonant dip
                f < 40 -> { env = 2000.0 * scale; f0 = 150.0 }            // word 2 tail
                else -> { env = 90.0 * scale; voiced = false }
            }
            for (i in 0 until spf) {
                val idx = f * spf + i
                val t = idx / sampleRate.toDouble()
                val s = if (voiced) {
                    (0.55 * sin(2 * PI * f0 * t) +
                        0.30 * sin(2 * PI * 3 * f0 * t) +
                        0.15 * sin(2 * PI * 7 * f0 * t)) * env +
                        rng.nextGaussian() * 60.0 * scale
                } else {
                    rng.nextGaussian() * env
                }
                pcm[idx] = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
        return pcm
    }

    private fun shortsToBytes(src: ShortArray, sampleOffset: Int, count: Int): ByteArray {
        val b = ByteArray(count * 2)
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) bb.putShort(src[sampleOffset + i])
        return b
    }

    private fun bytesToShorts(b: ByteArray): ShortArray {
        val out = ShortArray(b.size / 2)
        ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun findBestSampleLag(orig: ShortArray, played: ShortArray, minLag: Int, maxLag: Int): Int {
        var bestLag = minLag
        var bestCorr = Double.NEGATIVE_INFINITY
        val compareLen = minOf(orig.size, played.size - maxLag).coerceAtLeast(spf * 8)
        for (lag in minLag..maxLag) {
            if (lag + compareLen > played.size) break
            var dot = 0.0
            for (i in 0 until compareLen step 2) {
                dot += orig[i].toDouble() * played[i + lag].toDouble()
            }
            if (dot > bestCorr) {
                bestCorr = dot
                bestLag = lag
            }
        }
        return bestLag
    }

    private fun segmentRms(samples: ShortArray, startSample: Int, endSample: Int): Double {
        val s = startSample.coerceIn(0, samples.size)
        val e = endSample.coerceIn(s, samples.size)
        if (e <= s) return 0.0
        var sum = 0.0
        for (i in s until e) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / (e - s))
    }

    private data class SimResult(
        val onsetRetentionPct: Double,
        val bodyRetentionPct: Double,
        val tailRetentionPct: Double,
        val word2RetentionPct: Double,
        val stats: JitterBufferStats,
        val midTalkspurtUnprimes: Long
    )

    private fun runLossyLinkSim(
        lossRate: Double,
        burstLen: Int = 1,
        jitterMaxMs: Int = 15,
        reorderProb: Double = 0.0,
        seed: Long = 1001L
    ): SimResult {
        val signal = buildSpeechSignal(50, 1.0, 42L)
        val nFrames = 50
        val encoder = OpusVoiceEncoder() // Default Option A: 20kbps, c=4, DTX=OFF, FEC=ON
        val refDecoder = com.ridervoice.mesh.audio.codec.OpusVoiceDecoder()
        val refDecoded = ShortArray(nFrames * spf)
        var rxClock = 1_000L
        val jb = MultiSourceJitterBufferManager(clock = { rxClock })
        val rng = Random(seed)

        data class Arrival(val atMs: Long, val seq: Int, val payload: ByteArray)
        val arrivals = ArrayList<Arrival>()
        var burstRem = 0

        for (f in 0 until nFrames) {
            val pcm = shortsToBytes(signal, f * spf, spf)
            val encoded = encoder.encode(pcm)
            val refShorts = bytesToShorts(refDecoder.decode(encoded))
            System.arraycopy(refShorts, 0, refDecoded, f * spf, spf)
            val seq = f + 1
            val drop = when {
                burstRem > 0 -> { burstRem--; true }
                lossRate > 0.0 && rng.nextDouble() < lossRate -> {
                    if (burstLen > 1) burstRem = burstLen - 1
                    true
                }
                else -> false
            }
            if (!drop) {
                val sendMs = 1_000L + f * 20L
                val jit = if (jitterMaxMs > 0) rng.nextInt(jitterMaxMs + 1) else 0
                val reorderExtra = if (reorderProb > 0.0 && rng.nextDouble() < reorderProb) 25L else 0L
                arrivals.add(Arrival(sendMs + jit + reorderExtra, seq, encoded))
            }
        }
        arrivals.sortBy { it.atMs }

        var arrIdx = 0
        val playedChunks = ArrayList<ShortArray>()
        var unprimesDuringTalk = 0L
        var prevUnprimes = 0L
        for (tick in 0 until nFrames + 12) {
            rxClock = 1_000L + tick * 20L
            while (arrIdx < arrivals.size && arrivals[arrIdx].atMs <= rxClock) {
                val a = arrivals[arrIdx++]
                jb.onVoicePacket("peer-sim", a.seq, a.payload, epoch = 1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
            }
            val (mixed, _) = jb.pollMixedFrame()
            val curUnprimes = jb.stats().unprimeEvents
            if (tick in 4 until nFrames && curUnprimes > prevUnprimes) {
                unprimesDuringTalk += (curUnprimes - prevUnprimes)
            }
            prevUnprimes = curUnprimes
            playedChunks.add(if (mixed != null) bytesToShorts(mixed) else ShortArray(spf))
        }

        val played = ShortArray(playedChunks.size * spf)
        for (i in playedChunks.indices) {
            System.arraycopy(playedChunks[i], 0, played, i * spf, spf)
        }
        // Align played output against the direct lossless Opus-decoded reference so we measure
        // true transport/jitter/FEC/PLC speech retention (not Opus's fixed frequency-response gain).
        val lag = findBestSampleLag(refDecoded, played, minLag = 0, maxLag = spf * 7)

        val onsetOrig = segmentRms(refDecoded, 0, 4 * spf)
        val onsetPlay = segmentRms(played, lag, lag + 4 * spf)
        val bodyOrig = segmentRms(refDecoded, 4 * spf, 14 * spf)
        val bodyPlay = segmentRms(played, lag + 4 * spf, lag + 14 * spf)
        val tailOrig = segmentRms(refDecoded, 14 * spf, 18 * spf)
        val tailPlay = segmentRms(played, lag + 14 * spf, lag + 18 * spf)
        val w2Orig = segmentRms(refDecoded, 24 * spf, 40 * spf)
        val w2Play = segmentRms(played, lag + 24 * spf, lag + 40 * spf)

        return SimResult(
            onsetRetentionPct = 100.0 * onsetPlay / max(1.0, onsetOrig),
            bodyRetentionPct = 100.0 * bodyPlay / max(1.0, bodyOrig),
            tailRetentionPct = 100.0 * tailPlay / max(1.0, tailOrig),
            word2RetentionPct = 100.0 * w2Play / max(1.0, w2Orig),
            stats = jb.stats(),
            midTalkspurtUnprimes = unprimesDuringTalk
        )
    }

    @Test
    fun lossAndJitterMatrix_meetsWordIntegrityAndRetentionTargets() {
        val r0 = runLossyLinkSim(lossRate = 0.0, jitterMaxMs = 15)
        val r5 = runLossyLinkSim(lossRate = 0.05, jitterMaxMs = 15, reorderProb = 0.10)
        val r10 = runLossyLinkSim(lossRate = 0.10, jitterMaxMs = 15, reorderProb = 0.10)
        val r20 = runLossyLinkSim(lossRate = 0.20, jitterMaxMs = 15)
        val rBurst = runLossyLinkSim(lossRate = 0.10, burstLen = 2, jitterMaxMs = 25)

        println("SIM 0%  loss: onset=${"%.1f".format(r0.onsetRetentionPct)}% body=${"%.1f".format(r0.bodyRetentionPct)}% tail=${"%.1f".format(r0.tailRetentionPct)}% w2=${"%.1f".format(r0.word2RetentionPct)}% unprime=${r0.midTalkspurtUnprimes} ovf=${r0.stats.overflowDropped}")
        println("SIM 5%  loss: onset=${"%.1f".format(r5.onsetRetentionPct)}% body=${"%.1f".format(r5.bodyRetentionPct)}% tail=${"%.1f".format(r5.tailRetentionPct)}% w2=${"%.1f".format(r5.word2RetentionPct)}% fec=${r5.stats.fecRecoveredFrames} plc=${r5.stats.plcConcealedFrames} reord=${r5.stats.reorderedFrames}")
        println("SIM 10% loss: onset=${"%.1f".format(r10.onsetRetentionPct)}% body=${"%.1f".format(r10.bodyRetentionPct)}% tail=${"%.1f".format(r10.tailRetentionPct)}% w2=${"%.1f".format(r10.word2RetentionPct)}% fec=${r10.stats.fecRecoveredFrames} plc=${r10.stats.plcConcealedFrames}")
        println("SIM 20% loss: onset=${"%.1f".format(r20.onsetRetentionPct)}% body=${"%.1f".format(r20.bodyRetentionPct)}% tail=${"%.1f".format(r20.tailRetentionPct)}% w2=${"%.1f".format(r20.word2RetentionPct)}% fec=${r20.stats.fecRecoveredFrames} plc=${r20.stats.plcConcealedFrames}")
        println("SIM 10% burst2: onset=${"%.1f".format(rBurst.onsetRetentionPct)}% body=${"%.1f".format(rBurst.bodyRetentionPct)}% tail=${"%.1f".format(rBurst.tailRetentionPct)}% w2=${"%.1f".format(rBurst.word2RetentionPct)}%")

        assertTrue("0% loss onset retention must be >= 95% (was ${r0.onsetRetentionPct}%)", r0.onsetRetentionPct >= 95.0)
        assertTrue("5% loss onset retention must be >= 95% (was ${r5.onsetRetentionPct}%)", r5.onsetRetentionPct >= 95.0)
        assertEquals("0% loss must have 0 mid-talkspurt un-primes", 0L, r0.midTalkspurtUnprimes)
        assertEquals("0% loss must have 0 overflow drops", 0L, r0.stats.overflowDropped)
        assertTrue("5% loss with reordering must count reordered frames", r5.stats.reorderedFrames > 0L)
        assertTrue("10% loss body retention must beat baseline 74.5% (was ${r10.bodyRetentionPct}%)", r10.bodyRetentionPct >= 74.5)
        assertTrue("10% loss tail retention must stay strong (was ${r10.tailRetentionPct}%)", r10.tailRetentionPct >= 75.0)
        assertTrue("20% loss body retention must beat baseline 75.4% (was ${r20.bodyRetentionPct}%)", r20.bodyRetentionPct >= 75.4)
        assertTrue("20% loss tail retention must beat baseline 71.1% (was ${r20.tailRetentionPct}%)", r20.tailRetentionPct >= 71.1)
        assertTrue("10% burst-2 body retention must remain >= 80% (was ${rBurst.bodyRetentionPct}%)", rBurst.bodyRetentionPct >= 80.0)
        assertTrue("10% burst-2 tail retention must remain >= 75% (was ${rBurst.tailRetentionPct}%)", rBurst.tailRetentionPct >= 75.0)
    }

    @Test
    fun explicitOnsetPacketLoss_recoversViaInbandFecWithoutMidTalkspurtUnprime() {
        val signal = buildSpeechSignal(30, 1.0, 42L)
        val encoder = OpusVoiceEncoder()
        val refDecoder = com.ridervoice.mesh.audio.codec.OpusVoiceDecoder()
        val refDecoded = ShortArray(30 * spf)
        var rxClock = 1_000L
        val jb = MultiSourceJitterBufferManager(clock = { rxClock })
        val playedChunks = ArrayList<ShortArray>()

        // Explicitly drop onset frame #2 (inside 0..3 onset window) so recovery does not depend on RNG seed luck
        for (f in 0 until 30) {
            val pcm = shortsToBytes(signal, f * spf, spf)
            val enc = encoder.encode(pcm)
            System.arraycopy(bytesToShorts(refDecoder.decode(enc)), 0, refDecoded, f * spf, spf)
            rxClock = 1_000L + f * 20L
            if (f != 2) {
                jb.onVoicePacket("peer-onset-loss", f + 1, enc, epoch = 1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
            }
            val (mixed, _) = jb.pollMixedFrame()
            playedChunks.add(if (mixed != null) bytesToShorts(mixed) else ShortArray(spf))
        }
        repeat(6) {
            rxClock += 20L
            val (mixed, _) = jb.pollMixedFrame()
            playedChunks.add(if (mixed != null) bytesToShorts(mixed) else ShortArray(spf))
        }

        val played = ShortArray(playedChunks.size * spf)
        for (i in playedChunks.indices) System.arraycopy(playedChunks[i], 0, played, i * spf, spf)
        val lag = findBestSampleLag(refDecoded, played, minLag = 0, maxLag = spf * 7)
        val onsetRetention = 100.0 * segmentRms(played, lag, lag + 4 * spf) / max(1.0, segmentRms(refDecoded, 0, 4 * spf))
        val st = jb.stats()

        assertTrue("Explicit onset packet drop must recover via Opus in-band FEC (fec=${st.fecRecoveredFrames})", st.fecRecoveredFrames >= 1L)
        assertTrue("Explicit onset packet drop must retain >= 75% onset energy (was $onsetRetention%)", onsetRetention >= 75.0)
        assertEquals("Single onset packet loss must cause 0 overflow drops", 0L, st.overflowDropped)
        assertEquals("Single onset packet loss must cause 0 mid-talkspurt un-primes", 0L, st.unprimeEvents)
    }

    @Test
    fun voxAndPttModes_zeroLoss_zeroMidTalkspurtUnprimesAndZeroOverflowDrops() {
        for (voxMode in listOf(false, true)) {
            val totalFrames = 170
            val rng = Random(77L)
            val signal = ShortArray(totalFrames * spf)
            for (f in 0 until totalFrames) {
                val local = when {
                    f in 20 until 38 -> f - 20
                    f in 63 until 81 -> f - 63
                    f in 136 until 154 -> f - 136
                    else -> -1
                }
                for (i in 0 until spf) {
                    val idx = f * spf + i
                    val t = idx / sampleRate.toDouble()
                    val n = rng.nextGaussian() * 180.0
                    val sp = if (local >= 0) {
                        val amp = if (local < 4) 1100.0 + 400.0 * local else if (local < 13) 4200.0 else 1200.0
                        (0.6 * sin(2 * PI * 165.0 * t) + 0.4 * sin(2 * PI * 495.0 * t)) * amp
                    } else 0.0
                    signal[idx] = (sp + n).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
            }

            val det = VoxDetector(
                cfg = VoxConfig(initialFloor = 260f, minFloor = 140f, openRatio = 3.1f, closeRatio = 1.8f, attackMs = 60, holdMs = 950),
                initialSampleRate = sampleRate
            )
            val scope = TestScope(StandardTestDispatcher())
            val mic = MicControllerImpl(audioEnabled = { true }, applyCapture = {}, voxDetector = det, scope = scope, initialVoxEnabled = voxMode)
            if (!voxMode) mic.setPttPressed(true)

            val txProc = VoiceAudioProcessor(enableHighPass = true, targetRms = 5200.0, minSpeechRms = 180.0, minGain = 1.0, maxGain = 3.2)
            val encoder = OpusVoiceEncoder() // Option A, DTX=OFF
            var rxClock = 1_000L
            val jb = MultiSourceJitterBufferManager(clock = { rxClock })

            var seq = 0
            var inTalkspurt = false
            val queued = ArrayList<Pair<ByteArray, Boolean>>()
            mic.onPreRollFrames = { preRoll ->
                for (p in preRoll) {
                    queued.add(txProc.processFrame(p, inPlace = false) to false)
                }
            }

            var midWordUnprimes = 0L
            var prevUnprimes = jb.stats().unprimeEvents

            for (f in 0 until totalFrames) {
                rxClock = 1_000L + f * 20L
                val pcm = shortsToBytes(signal, f * spf, spf)
                queued.clear()
                val allow = mic.shouldTransmitPcmFrame(pcm, nowMs = rxClock)
                if (allow) {
                    txProc.processFrame(pcm, inPlace = true)
                    queued.add(pcm to false)
                } else {
                    txProc.onSilence()
                    queued.add(pcm to true)
                }

                for ((frameBytes, isGated) in queued) {
                    seq = (seq + 1) and 0xFFFFFF
                    val payload = if (isGated) {
                        if (inTalkspurt) {
                            inTalkspurt = false
                            ByteArray(1)
                        } else null
                    } else {
                        val enc = encoder.encode(frameBytes)
                        if (enc.size <= 2) {
                            if (inTalkspurt) {
                                inTalkspurt = false
                                ByteArray(1)
                            } else null
                        } else {
                            inTalkspurt = true
                            enc
                        }
                    }
                    if (payload != null) {
                        jb.onVoicePacket("rider-1", seq, payload, epoch = 1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
                    }
                }
                jb.pollMixedFrame()
                val curUnprimes = jb.stats().unprimeEvents
                if (inTalkspurt && curUnprimes > prevUnprimes) {
                    midWordUnprimes += (curUnprimes - prevUnprimes)
                }
                prevUnprimes = curUnprimes
            }

            val st = jb.stats()
            println("E2E vox=$voxMode: received=${st.receivedFrames} ovf=${st.overflowDropped} late=${st.lateDropped} midUnprime=$midWordUnprimes totalUnprimes=${st.unprimeEvents}")
            assertEquals("vox=$voxMode must have 0 mid-word overflow drops at 0% loss", 0L, st.overflowDropped)
            assertEquals("vox=$voxMode must have 0 mid-talkspurt un-prime events at 0% loss", 0L, midWordUnprimes)
            assertEquals("vox=$voxMode must have 0 late drops at 0% loss", 0L, st.lateDropped)
        }
    }

    @Test
    fun dtxOffSilenceFrames_measuredPayloadSizeUnderVbr() {
        val encoder = OpusVoiceEncoder()
        assertFalseDefaultDtx(encoder)
        val zeroSilence = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val quietAmbient = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val rng = Random(123L)
        val bb = ByteBuffer.wrap(quietAmbient).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until spf) bb.putShort((rng.nextGaussian() * 35.0).toInt().toShort())

        // Warm up with 10 speech frames first
        val speech = buildSpeechSignal(10, 1.0, 42L)
        for (f in 0 until 10) encoder.encode(shortsToBytes(speech, f * spf, spf))

        val zeroSizes = (0 until 50).map { encoder.encode(zeroSilence).size }
        val ambientSizes = (0 until 50).map { encoder.encode(quietAmbient).size }
        println("DTX=OFF VBR silence bytes: zero(min=${zeroSizes.min()}, avg=${"%.1f".format(zeroSizes.average())}, max=${zeroSizes.max()}), ambient(min=${ambientSizes.min()}, avg=${"%.1f".format(ambientSizes.average())}, max=${ambientSizes.max()})")

        assertTrue("DTX=OFF must never emit 1-byte DTX marker on zero silence", zeroSizes.all { it > 2 })
        assertTrue("DTX=OFF zero silence payload must stay within MAX_OPUS_PAYLOAD_BYTES", zeroSizes.max() <= MeshConfig.MAX_OPUS_PAYLOAD_BYTES)
        assertTrue("DTX=OFF ambient silence payload must stay compact under VBR (<= 65 B avg)", ambientSizes.average() <= 65.0)
    }

    private fun assertFalseDefaultDtx(encoder: OpusVoiceEncoder) {
        val zero = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val sizes = (0 until 60).map { encoder.encode(zero).size }
        assertTrue("Default OpusVoiceEncoder must have DTX disabled (min size was ${sizes.min()})", sizes.min() > 2)
    }

    @Test
    fun sixNodeLinearChain_multiHopVoiceDeliveryAndWordIntegrity() {
        var now = 100_000L
        val session = OfflineSession.create(now)
        val ids = (1..6).map { UUID.nameUUIDFromBytes("chain-iter1-$it".toByteArray()).toString() }
        val endpoints = (1..6).map { MeshEndpoint("10.0.0.$it", MeshConfig.MESH_PORT) }
        val endpointToIdx = endpoints.withIndex().associate { (i, ep) -> ep to i }

        val engines = ArrayList<ForwardingEngine>()
        val jitters = ArrayList<MultiSourceJitterBufferManager>()
        val links = ArrayList<MeshLink>()
        val inboxes = List(6) { ArrayList<MeshFrame>() }

        for (i in 0 until 6) {
            val idx = i
            val jb = MultiSourceJitterBufferManager(clock = { now })
            jitters.add(jb)
            val link = object : MeshLink {
                override val linkId = "chain-$idx"
                override val state: StateFlow<MeshLinkState> = MutableStateFlow(MeshLinkState.RUNNING)
                override val incomingFrames = MutableSharedFlow<MeshFrame>()
                override suspend fun start() {}
                override suspend fun stop() {}
                override fun endpoints(): Set<MeshEndpoint> = emptySet()
                override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
                    val dst = endpointToIdx[endpoint] ?: return false
                    if (abs(dst - idx) == 1) {
                        inboxes[dst].add(MeshFrame(endpoints[idx], payload.copyOf()))
                        return true
                    }
                    return false
                }
            }
            links.add(link)
            val graph = MeshGraphRepository(ids[idx], "Rider-$idx", { now })
            val sm = SessionManager(session, ids[idx], { now })
            val rt = RoutingTable()
            val fe = ForwardingEngine(
                selfId = ids[idx],
                selfName = "Rider-$idx",
                sessionManager = sm,
                graphRepository = graph,
                routingTable = rt,
                replayWindow = ReplayWindow(),
                ttlPolicy = TtlPolicy(clock = { now }),
                link = link,
                clock = { now },
                monotonicClock = { now },
                onLocalVoicePacket = { pkt ->
                    jb.onVoicePacket(pkt.sourceId, pkt.sequence, pkt.payload, pkt.epoch, pkt.audioFormat)
                }
            )
            engines.add(fe)
        }

        fun drainAll() {
            var progressed = true
            while (progressed) {
                progressed = false
                for (i in 0 until 6) {
                    if (inboxes[i].isNotEmpty()) {
                        val batch = inboxes[i].toList()
                        inboxes[i].clear()
                        for (frame in batch) {
                            engines[i].onIncomingFrame(frame)
                            progressed = true
                        }
                    }
                }
            }
        }

        // Exchange HELLOs across linear chain 0-1-2-3-4-5
        repeat(3) {
            for (i in 0 until 6) {
                val adj = buildList {
                    if (i > 0) add(endpoints[i - 1])
                    if (i < 5) add(endpoints[i + 1])
                }
                engines[i].originateHello(adj)
            }
            drainAll()
            now += 1_500L
        }

        // Rider 0 speaks 30 frames (600 ms); verify Rider 5 (5 hops away!) receives all 30 frames cleanly
        val speech = buildSpeechSignal(30, 1.0, 55L)
        var rider5AudioFrames = 0
        for (f in 0 until 30) {
            val pcm = shortsToBytes(speech, f * spf, spf)
            engines[0].originateVoice(pcm)
            drainAll()
            val (mixed, speakers) = jitters[5].pollMixedFrame()
            if (mixed != null && ids[0] in speakers) rider5AudioFrames++
            now += 20L
        }
        // Drain final 3 buffered frames at Rider 5
        for (t in 0 until 3) {
            val (mixed, speakers) = jitters[5].pollMixedFrame()
            if (mixed != null && ids[0] in speakers) rider5AudioFrames++
            now += 20L
        }

        val st5 = jitters[5].stats()
        assertEquals("Rider 5 (5 hops away) must receive all 30 frames", 30L, st5.receivedFrames)
        assertEquals("Rider 5 must play out all 30 voice frames with zero drops", 30, rider5AudioFrames)
        assertEquals("Rider 5 must have 0 overflow drops", 0L, st5.overflowDropped)
        assertEquals("Rider 5 must have 0 late drops", 0L, st5.lateDropped)
        assertEquals("Rider 0 must have 0 nullFormatBlackoutMs on modern v4 chain", 0L, engines[0].counters().nullFormatBlackoutMs)
    }
}
