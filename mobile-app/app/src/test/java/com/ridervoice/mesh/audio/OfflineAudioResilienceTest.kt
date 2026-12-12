package com.ridervoice.mesh.audio

import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.media.AudioTrack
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
import com.ridervoice.mesh.link.ble.BlePriorityOutboundQueue
import com.ridervoice.mesh.protocol.AudioFormatId
import com.ridervoice.mesh.protocol.MeshPacketType
import com.ridervoice.mesh.protocol.ReplayWindow
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.SessionManager
import com.ridervoice.services.MeshForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Iteration 1 resilience tests covering:
 * - L5: 24-bit sequence wraparound in MultiSourceJitterBufferManager
 * - L4: Mid-stream per-source format switch preserving other speakers + nullFormatBlackoutMs counter
 * - L3: Zero duplicates on healthy primary Aware link + failover when primary send returns false
 * - H1: 50 start/stop cycles with dedicated audio threads leaking 0 threads
 * - H2/L6: BLE priority queue never starves HELLO/CONTROL under voice saturation
 * - H6: MeshForegroundService dynamic FGS type across all permission combinations on API 34 & 29
 */
class OfflineAudioResilienceTest {

    @After
    fun restoreFlags() {
        FeatureFlags.OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED = false
        FeatureFlags.OFFLINE_BLE_PRIORITY_QUEUE_ENABLED = false
        FeatureFlags.OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED = false
        FeatureFlags.OFFLINE_JITTER_24BIT_WRAP_ENABLED = true
        FeatureFlags.OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED = true
    }

    @Test
    fun l5_multiSourceJitterBuffer_24BitSequenceWraparoundDropsZeroFrames() {
        var now = 10_000L
        val jb = MultiSourceJitterBufferManager(clock = { now })
        val pcm = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x2A }

        val seqs = listOf(0xFFFFFD, 0xFFFFFE, 0xFFFFFF, 0x000000, 0x000001, 0x000002)
        val delivered = ArrayList<ByteArray>()
        for (s in seqs) {
            jb.onVoicePacket("peer-wrap", s, pcm, epoch = 1, audioFormat = AudioFormatId.PCM16_16K_MONO)
            val (mixed, speakers) = jb.pollMixedFrame()
            if (mixed != null && "peer-wrap" in speakers) delivered.add(mixed)
            now += 20L
        }
        repeat(3) {
            val (mixed, speakers) = jb.pollMixedFrame()
            if (mixed != null && "peer-wrap" in speakers) delivered.add(mixed)
            now += 20L
        }

        val st = jb.stats()
        assertEquals("Zero frames must be late-dropped across 0xFFFFFF -> 0x000000 wrap", 0L, st.lateDropped)
        assertEquals("Zero overflow drops across wrap", 0L, st.overflowDropped)
        assertEquals("All 6 wrapped frames must be delivered", 6, delivered.size)
    }

    @Test
    fun l4_midStreamFormatSwitch_preservesOtherSpeakersWithoutAudioLoss() {
        var now = 20_000L
        val jb = MultiSourceJitterBufferManager(clock = { now })
        val opusEnc = OpusVoiceEncoder()
        val pcmA = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x15 }
        val pcmB = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x33 }
        val opusFrame = opusEnc.encode(pcmA)

        // Both Speaker A and Speaker B start streaming PCM
        for (seq in 1..4) {
            jb.onVoicePacket("speaker-A", seq, pcmA, epoch = 1, audioFormat = AudioFormatId.PCM16_16K_MONO)
            jb.onVoicePacket("speaker-B", seq, pcmB, epoch = 1, audioFormat = AudioFormatId.PCM16_16K_MONO)
            jb.pollMixedFrame()
            now += 20L
        }

        // Speaker A switches mid-stream to Opus while Speaker B continues steady PCM
        jb.onVoicePacket("speaker-A", 10, opusFrame, epoch = 1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
        jb.onVoicePacket("speaker-B", 5, pcmB, epoch = 1, audioFormat = AudioFormatId.PCM16_16K_MONO)
        val (mixed1, speakers1) = jb.pollMixedFrame()
        assertNotNull("Speaker B audio must not be interrupted when Speaker A switches format", mixed1)
        assertTrue("Speaker B must remain an active contributor without re-priming", "speaker-B" in speakers1)

        // Feed remaining prime frames for Speaker A in Opus
        now += 20L
        jb.onVoicePacket("speaker-A", 11, opusFrame, epoch = 1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
        jb.onVoicePacket("speaker-B", 6, pcmB, epoch = 1, audioFormat = AudioFormatId.PCM16_16K_MONO)
        jb.pollMixedFrame()
        now += 20L
        jb.onVoicePacket("speaker-A", 12, opusFrame, epoch = 1, audioFormat = AudioFormatId.OPUS_16K_MONO_20MS)
        jb.onVoicePacket("speaker-B", 7, pcmB, epoch = 1, audioFormat = AudioFormatId.PCM16_16K_MONO)
        val (mixed3, speakers3) = jb.pollMixedFrame()
        assertNotNull(mixed3)
        assertTrue("Speaker A must resume cleanly in Opus", "speaker-A" in speakers3)
        assertTrue("Speaker B must stay continuous throughout", "speaker-B" in speakers3)
    }

    @Test
    fun l4_nullFormatBlackoutMs_tracksElapsedWaitForUnknownLegacyPeer() {
        var now = 100_000L
        val session = OfflineSession.create(now)
        val idA = UUID.nameUUIDFromBytes("l4-A".toByteArray()).toString()
        val idB = UUID.nameUUIDFromBytes("l4-B".toByteArray()).toString()
        val graph = MeshGraphRepository(idA, "A", { now })
        val sm = SessionManager(session, idA, { now })
        val link = object : MeshLink {
            override val linkId = "noop"
            override val state: StateFlow<MeshLinkState> = MutableStateFlow(MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints(): Set<MeshEndpoint> = emptySet()
            override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean = true
        }
        val engine = ForwardingEngine(
            selfId = idA,
            selfName = "A",
            sessionManager = sm,
            graphRepository = graph,
            routingTable = RoutingTable(),
            replayWindow = ReplayWindow(),
            ttlPolicy = TtlPolicy(clock = { now }),
            link = link,
            clock = { now },
            monotonicClock = { now }
        )
        graph.onHello(idB, "B", 0, MeshEndpoint("10.0.0.2", 45454), listOf(idA), supportedFormats = null)
        assertEquals(
            "Unknown peer before capability HELLO must default to Opus with zero outgoing TX blackout",
            AudioFormatId.OPUS_16K_MONO_20MS,
            engine.currentNegotiatedFormat()
        )
        assertEquals(0L, engine.counters().nullFormatBlackoutMs)
        // Explicit PCM-only peer still cleanly downgrades to PCM
        graph.onHello(idB, "B", 0, MeshEndpoint("10.0.0.2", 45454), listOf(idA), supportedFormats = AudioFormatId.BITMASK_PCM)
        assertEquals(AudioFormatId.PCM16_16K_MONO, engine.currentNegotiatedFormat())
    }

    @Test
    fun l3_voiceOrigination_zeroDuplicatesOnHealthyAware_andFailoverWhenPrimaryReturnsFalse() {
        FeatureFlags.OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED = true
        var now = 100_000L
        val session = OfflineSession.create(now)
        val idA = UUID.nameUUIDFromBytes("l3-A".toByteArray()).toString()
        val idB = UUID.nameUUIDFromBytes("l3-B".toByteArray()).toString()
        val awareEp = MeshEndpoint("fe80::1%aware_data0", 45454)
        val bleEp = MeshEndpoint("ble-aabbccdd", 128)

        var primaryFails = false
        val sentTo = ArrayList<MeshEndpoint>()
        val link = object : MeshLink {
            override val linkId = "l3"
            override val state: StateFlow<MeshLinkState> = MutableStateFlow(MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints(): Set<MeshEndpoint> = setOf(awareEp, bleEp)
            override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
                sentTo.add(endpoint)
                return !(endpoint == awareEp && primaryFails)
            }
        }
        val graph = MeshGraphRepository(idA, "A", { now })
        val sm = SessionManager(session, idA, { now })
        val engine = ForwardingEngine(
            selfId = idA,
            selfName = "A",
            sessionManager = sm,
            graphRepository = graph,
            routingTable = RoutingTable(),
            replayWindow = ReplayWindow(),
            ttlPolicy = TtlPolicy(clock = { now }),
            link = link,
            clock = { now },
            monotonicClock = { now }
        )

        // Neighbor B reachable over both BLE and higher-priority Wi-Fi Aware IPv6
        graph.onHello(idB, "B", 0, bleEp, listOf(idA), supportedFormats = AudioFormatId.BITMASK_ALL)
        graph.onHello(idB, "B", 0, awareEp, listOf(idA), supportedFormats = AudioFormatId.BITMASK_ALL)

        val pcm = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x42 }

        // 1. Healthy Aware link: must send ONLY once (zero duplicates on BLE!)
        sentTo.clear()
        engine.originateVoice(pcm)
        assertEquals("Healthy primary must send exactly 1 packet (zero duplicates)", listOf(awareEp), sentTo)

        // 2. Primary Aware returns false: must immediately fail over to BLE secondary endpoint
        sentTo.clear()
        primaryFails = true
        engine.originateVoice(pcm)
        assertEquals("Failed primary must fail over to secondary BLE endpoint", listOf(awareEp, bleEp), sentTo)
    }

    @Test
    fun h1_dedicatedAudioThreads_fiftyStartStopCyclesLeakZeroThreads() {
        FeatureFlags.OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED = true
        val jb = MultiSourceJitterBufferManager(clock = { System.nanoTime() / 1_000_000L })

        val fakeRecord = object : AudioRecordSource {
            override val state: Int = AudioRecord.STATE_INITIALIZED
            override val audioSessionId: Int = 1
            override fun startRecording() {}
            override fun read(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
                java.util.Arrays.fill(audioData, offsetInBytes, offsetInBytes + sizeInBytes, 0)
                return sizeInBytes
            }
            override fun stop() {}
            override fun release() {}
        }
        val fakeTrack = object : AudioTrackSink {
            override val state: Int = AudioTrack.STATE_INITIALIZED
            override fun play() {}
            override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int = sizeInBytes
            override fun stop() {}
            override fun release() {}
        }

        val capture = OfflineAudioCapture(
            gateAllowed = { true },
            canClaimAudio = { true },
            hasMicPermission = { true },
            dispatcher = Dispatchers.IO,
            audioRecordFactory = { fakeRecord },
            onPcmFrame = {}
        )
        val playback = OfflineAudioPlayback(
            jitterManager = jb,
            gateAllowed = { true },
            dispatcher = Dispatchers.IO,
            audioTrackFactory = { fakeTrack }
        )

        repeat(50) {
            capture.setMicEnabled(true)
            assertEquals(CaptureStart.Started, capture.start())
            assertTrue(playback.start())
            capture.stop()
            playback.stop()
        }

        // Wait briefly for daemon executor threads to exit after shutdown()
        val deadline = System.nanoTime() + 2_000_000_000L
        var leaked = 0
        while (System.nanoTime() < deadline) {
            leaked = Thread.getAllStackTraces().keys.count { t ->
                t.isAlive && (t.name == "rv-mesh-capture" || t.name == "rv-mesh-playback")
            }
            if (leaked == 0) break
            Thread.yield()
        }
        assertEquals("50 start/stop cycles must leak 0 dedicated audio threads", 0, leaked)
    }

    @Test
    fun h2_blePriorityQueue_neverStarvesHelloOrControlUnderVoicePressure() = runBlocking {
        val queue = BlePriorityOutboundQueue(priorityEnabled = { true }, voiceCapacity = 8, controlCapacity = 16)
        val voiceHeader = ((4 shl 5) or (MeshPacketType.VOICE.codeV4 shl 3) or AudioFormatId.OPUS_16K_MONO_20MS).toByte()
        val helloHeader = ((4 shl 5) or (MeshPacketType.HELLO.codeV4 shl 3)).toByte()
        val ctrlHeader = ((4 shl 5) or (MeshPacketType.CONTROL.codeV4 shl 3)).toByte()

        // Flood 40 voice packets (exceeding voiceCapacity = 8 -> 32 oldest voice frames dropped)
        for (i in 1..40) {
            queue.offer(byteArrayOf(voiceHeader, i.toByte()))
        }
        // Enqueue 1 HELLO and 1 CONTROL packet under full voice congestion
        queue.offer(byteArrayOf(helloHeader, 0x7A))
        queue.offer(byteArrayOf(ctrlHeader, 0x7B))

        assertEquals("Voice overflow must be counted accurately", 32L, queue.droppedVoiceCount.get())
        assertEquals("Zero control/HELLO frames may be dropped", 0L, queue.droppedControlCount.get())

        // First two dequeued items MUST be HELLO then CONTROL (ahead of all queued voice!)
        val first = queue.take()!!
        val second = queue.take()!!
        assertEquals("HELLO must dequeue before voice", helloHeader, first[0])
        assertEquals("CONTROL must dequeue before voice", ctrlHeader, second[0])

        // Remaining 8 items are the newest 8 voice frames (33..40)
        val remainingVoice = (1..8).map { queue.take()!![1].toInt() and 0xFF }
        assertEquals((33..40).toList(), remainingVoice)
        queue.close()
    }

    @Test
    fun h6_meshForegroundService_dynamicTypeAcrossAllPermissionCombinations() {
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val conn = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE

        // API 34 with flag ON: all 4 permission combinations
        assertEquals(mic or conn, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = true, hasBtConnectPerm = true, enableConnectedDevice = true))
        assertEquals(mic, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = true, hasBtConnectPerm = false, enableConnectedDevice = true))
        assertEquals(conn, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = false, hasBtConnectPerm = true, enableConnectedDevice = true))
        assertEquals(-1, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = false, hasBtConnectPerm = false, enableConnectedDevice = true))

        // API 29 with flag ON
        assertEquals(mic or conn, MeshForegroundService.computeForegroundServiceType(29, hasMicPerm = true, hasBtConnectPerm = true, enableConnectedDevice = true))
        assertEquals(-1, MeshForegroundService.computeForegroundServiceType(29, hasMicPerm = false, hasBtConnectPerm = false, enableConnectedDevice = true))

        // API 34 with flag OFF (default conservative contract): requires mic only
        assertEquals(mic, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = true, hasBtConnectPerm = true, enableConnectedDevice = false))
        assertEquals(mic, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = true, hasBtConnectPerm = false, enableConnectedDevice = false))
        assertEquals(-1, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = false, hasBtConnectPerm = true, enableConnectedDevice = false))
        assertEquals(-1, MeshForegroundService.computeForegroundServiceType(34, hasMicPerm = false, hasBtConnectPerm = false, enableConnectedDevice = false))
    }
}
