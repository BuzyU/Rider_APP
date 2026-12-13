package com.ridervoice.mesh.audio

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.audio.codec.OpusVoiceDecoder
import com.ridervoice.mesh.audio.codec.PcmVoiceDecoder
import com.ridervoice.mesh.audio.codec.VoiceDecoder
import com.ridervoice.mesh.protocol.AudioFormatId
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap

sealed class PlayoutFrame {
    /** Buffering initial playout delay or buffer currently idle. */
    data object Buffering : PlayoutFrame()
    /** Authentic ordered audio frame from the source. */
    data class Audio(val sequence: Int, val pcmBytes: ByteArray) : PlayoutFrame()
    /** Concealed frame (attenuated previous frame or comfort silence) for a missing sequence. */
    data class Concealed(
        val missingSequence: Int,
        val pcmBytes: ByteArray,
        val isMidTalkspurt: Boolean = false
    ) : PlayoutFrame()
}

/**
 * Per-source jitter buffer and sequence reordering for 20 ms audio frames.
 */
class SourceJitterBuffer(
    val sourceId: String,
    private val targetDelayFrames: Int = 3, // Fixed 3-frame target (3 * 20ms = 60ms)
    private val maxQueueFrames: Int = 8,    // 160ms max queue bound
    private val frameBytes: Int = MeshConfig.BYTES_PER_FRAME,
    val epoch: Int = 0,
    val seqBits: Int = 32,
    private val clock: () -> Long
) {
    companion object {
        internal val EMPTY_PLC_BYTES = ByteArray(0)

        fun seqDiff(a: Int, b: Int, bits: Int = 32): Int {
            if (bits == 32) return a - b
            val mask = (1 shl bits) - 1
            val half = 1 shl (bits - 1)
            val d = (a - b) and mask
            return if (d >= half) d - (1 shl bits) else d
        }

        fun nextSeq(seq: Int, bits: Int = 32): Int =
            if (bits == 32) seq + 1 else (seq + 1) and ((1 shl bits) - 1)

        fun prevSeq(seq: Int, bits: Int = 32): Int =
            if (bits == 32) seq - 1 else (seq - 1) and ((1 shl bits) - 1)
    }

    // Circular sequence comparison for wrap-around handling
    private val queue = TreeMap<Int, ByteArray> { a, b ->
        val diff = seqDiff(a, b, seqBits)
        when {
            diff < 0 -> -1
            diff > 0 -> 1
            else -> 0
        }
    }
    private var primed = false
    private var nextExpectedSeq: Int = 0
    private var consecutiveMissing: Int = 0
    private var lastPlayedPcm: ByteArray? = null
    private val enqueueTimes = HashMap<Int, Long>()
    private var overTicks: Int = 0
    private var lastTrimMs: Long = 0L

    private var currentTargetFrames: Int = targetDelayFrames
    private var jitterEmaMs: Double = 0.0
    private var prevEnqueueTimeMs: Long = 0L
    private var stableArrivalsStartMs: Long = 0L
    private var lastTargetAdjustmentTimeMs: Long = 0L
    private var framesEnqueuedSincePrime: Int = 0
    private var preRollBurstProtected: Boolean = false
    private var hasHighestEnqueuedSeq: Boolean = false
    private var highestEnqueuedSeq: Int = 0

    private var lastWasSilence: Boolean = false
    private var shortenedPrimeTarget: Int = 0

    val depthFrames: Int
        @Synchronized get() = queue.size

    @Synchronized
    fun isPrimed(): Boolean = primed

    val targetFrames: Int
        @Synchronized get() = currentTargetFrames

    var receivedCount = 0L
        private set
    var reorderedCount = 0L
        private set
    var unprimeCount = 0L
        private set
    var lateDroppedCount = 0L
        private set
    var overflowDroppedCount = 0L
        private set
    var concealedCount = 0L
        private set
    var deliveredCount = 0L
        private set

    var lastPlayoutDelayMs = 0L
        private set

    var lastEnqueueTimeMs = 0L
        private set

    @Synchronized
    fun enqueue(sequence: Int, pcmBytes: ByteArray) {
        val nowMs = clock()
        lastEnqueueTimeMs = nowMs
        receivedCount++

        val preRollResilience = com.ridervoice.mesh.FeatureFlags.OFFLINE_JITTER_PREROLL_RESILIENCE_ENABLED
        val isPreRollTailArrival = preRollResilience && primed && framesEnqueuedSincePrime < 2 &&
            prevEnqueueTimeMs > 0L && (nowMs - prevEnqueueTimeMs) in 0L..4L
        if (isPreRollTailArrival) {
            preRollBurstProtected = true
        }

        if (primed && !lastWasSilence && prevEnqueueTimeMs > 0L && !isPreRollTailArrival) {
            val interArrival = nowMs - prevEnqueueTimeMs
            if (interArrival >= 0L) {
                val deviation = Math.abs(interArrival.toDouble() - 20.0)
                jitterEmaMs = if (jitterEmaMs == 0.0) deviation else ((15.0 * jitterEmaMs + deviation) / 16.0)
                val calculated = (Math.ceil((2.0 * jitterEmaMs) / 20.0).toInt() + 1).coerceIn(2, 6)
                if (currentTargetFrames > calculated) {
                    if (stableArrivalsStartMs == 0L) {
                        stableArrivalsStartMs = nowMs
                    } else if (nowMs - stableArrivalsStartMs >= 2000L) {
                        // Only protect a fresh pre-roll talkspurt from shrinking below targetDelayFrames
                        // (which would make maybeCatchUp drop a speech frame mid-word); real jitter expansion always shrinks back.
                        val holdForPreRoll = preRollBurstProtected &&
                            currentTargetFrames <= targetDelayFrames &&
                            queue.size > calculated + 1
                        if (!holdForPreRoll) {
                            currentTargetFrames--
                            stableArrivalsStartMs = nowMs
                        }
                    }
                } else if (calculated > currentTargetFrames) {
                    currentTargetFrames = calculated
                    stableArrivalsStartMs = nowMs
                    preRollBurstProtected = false
                } else {
                    if (stableArrivalsStartMs == 0L) {
                        stableArrivalsStartMs = nowMs
                    }
                }
            }
        }
        prevEnqueueTimeMs = nowMs

        val isSilenceMarker = pcmBytes.size <= 2
        if (!isSilenceMarker && lastWasSilence) {
            lastWasSilence = false
            if (queue.isEmpty()) {
                if (primed) unprimeCount++
                primed = false
                shortenedPrimeTarget = 2
            }
        }

        val diff = seqDiff(sequence, nextExpectedSeq, seqBits)
        if (primed && diff < 0) {
            lateDroppedCount++
            val calculated = (Math.ceil((2.0 * jitterEmaMs) / 20.0).toInt() + 1).coerceIn(2, 6)
            currentTargetFrames = maxOf(currentTargetFrames + 1, calculated).coerceIn(2, 6)
            stableArrivalsStartMs = nowMs
            return
        }
        if (queue.containsKey(sequence)) {
            return
        }
        if (hasHighestEnqueuedSeq) {
            val highDiff = seqDiff(sequence, highestEnqueuedSeq, seqBits)
            if (highDiff < 0) {
                reorderedCount++
            } else {
                highestEnqueuedSeq = sequence
            }
        } else {
            hasHighestEnqueuedSeq = true
            highestEnqueuedSeq = sequence
        }
        enqueueTimes[sequence] = lastEnqueueTimeMs
        queue[sequence] = normalizeFrameSize(pcmBytes)
        if (primed) {
            framesEnqueuedSincePrime++
        }

        // Enforce bounded queue size: drop oldest frames if queue overflows
        while (queue.size > maxQueueFrames) {
            val droppedKey = queue.firstKey()
            queue.remove(droppedKey)
            enqueueTimes.remove(droppedKey)
            overflowDroppedCount++
            if (primed && seqDiff(nextExpectedSeq, droppedKey, seqBits) <= 0) {
                if (queue.isNotEmpty()) {
                    nextExpectedSeq = queue.firstKey()
                } else {
                    nextExpectedSeq = nextSeq(droppedKey, seqBits)
                }
            }
        }

        val primeThreshold = if (shortenedPrimeTarget > 0) shortenedPrimeTarget else currentTargetFrames
        if (!primed && queue.size >= primeThreshold) {
            primed = true
            nextExpectedSeq = queue.firstKey()
            shortenedPrimeTarget = 0
            framesEnqueuedSincePrime = 0
            preRollBurstProtected = false
        }
    }

    @Synchronized
    fun pollFrame(synthesizePlc: Boolean = true): PlayoutFrame {
        if (!primed) {
            return PlayoutFrame.Buffering
        }

        val preRollResilience = com.ridervoice.mesh.FeatureFlags.OFFLINE_JITTER_PREROLL_RESILIENCE_ENABLED
        val head = if (queue.isEmpty()) null else queue.firstKey()
        if (head != null && head != nextExpectedSeq) {
            val gap = seqDiff(head, nextExpectedSeq, seqBits)
            if (gap >= maxOf(3, currentTargetFrames)) {
                if (preRollResilience) {
                    trimToLimit(currentTargetFrames + 1)
                } else {
                    trimToTarget()
                }
                val newHead = if (queue.isEmpty()) head else queue.firstKey()
                nextExpectedSeq = newHead
                consecutiveMissing++
                concealedCount++
                val calculated = (Math.ceil((2.0 * jitterEmaMs) / 20.0).toInt() + 1).coerceIn(2, 6)
                currentTargetFrames = maxOf(currentTargetFrames + 1, calculated).coerceIn(2, 6)
                stableArrivalsStartMs = clock()
                val concealed = if (synthesizePlc) synthesizePlcFrame(consecutiveMissing) else EMPTY_PLC_BYTES
                return PlayoutFrame.Concealed(prevSeq(newHead, seqBits), concealed, isMidTalkspurt = true)
            }
        }

        val seq = nextExpectedSeq
        val exact = queue.remove(seq)
        if (exact != null) {
            val enq = enqueueTimes.remove(seq)
            if (enq != null) {
                val d = (clock() - enq).coerceAtLeast(0L)
                lastPlayoutDelayMs = if (lastPlayoutDelayMs == 0L) d else (0.9 * lastPlayoutDelayMs + 0.1 * d).toLong()
            }
            nextExpectedSeq = nextSeq(seq, seqBits)
            consecutiveMissing = 0
            deliveredCount++
            if (exact.size <= 2) {
                lastWasSilence = true
                return PlayoutFrame.Audio(seq, exact)
            } else {
                lastWasSilence = false
                if (exact.size >= frameBytes) {
                    lastPlayedPcm = exact
                }
                maybeCatchUp()
                return PlayoutFrame.Audio(seq, exact)
            }
        }

        if (lastWasSilence) {
            nextExpectedSeq = nextSeq(seq, seqBits)
            consecutiveMissing++
            if (queue.isEmpty() && consecutiveMissing >= currentTargetFrames) {
                if (primed) unprimeCount++
                primed = false
                consecutiveMissing = 0
                prevEnqueueTimeMs = 0L
            }
            return PlayoutFrame.Buffering
        }

        if (queue.isEmpty() && consecutiveMissing >= currentTargetFrames) {
            // Stream went idle; re-prime on next burst
            if (primed) unprimeCount++
            primed = false
            consecutiveMissing = 0
            overTicks = 0
            prevEnqueueTimeMs = 0L
            return PlayoutFrame.Buffering
        }

        // Missing packet inside active talkspurt:
        val isMidTalkspurt = queue.isNotEmpty()
        nextExpectedSeq = nextSeq(seq, seqBits)
        consecutiveMissing++
        concealedCount++
        if (isMidTalkspurt) {
            val calculated = (Math.ceil((2.0 * jitterEmaMs) / 20.0).toInt() + 1).coerceIn(2, 6)
            currentTargetFrames = maxOf(currentTargetFrames + 1, calculated).coerceIn(2, 6)
            stableArrivalsStartMs = clock()
        }
        val concealed = if (synthesizePlc) synthesizePlcFrame(consecutiveMissing) else EMPTY_PLC_BYTES
        return PlayoutFrame.Concealed(seq, concealed, isMidTalkspurt = isMidTalkspurt)
    }

    private fun maybeCatchUp() {
        // standing-delay catch-up: if queue.size > target + 1 for >= 25 consecutive ticks (500 ms): drop ONE oldest frame, at most 1 per 1000 ms
        if (queue.size > currentTargetFrames + 1) {
            overTicks++
            val nowMs = clock()
            if (overTicks >= 25 && nowMs - lastTrimMs >= 1000L) {
                if (queue.isNotEmpty()) {
                    val oldest = queue.firstKey()
                    queue.remove(oldest)
                    enqueueTimes.remove(oldest)
                    overflowDroppedCount++
                    if (primed && seqDiff(nextExpectedSeq, oldest, seqBits) <= 0) {
                        nextExpectedSeq = if (queue.isNotEmpty()) queue.firstKey() else nextSeq(oldest, seqBits)
                    }
                }
                lastTrimMs = nowMs
                overTicks = 0
            }
        } else if (queue.size <= currentTargetFrames) {
            overTicks = 0
        }
    }

    private fun trimToTarget() = trimToLimit(currentTargetFrames)

    private fun trimToLimit(limit: Int) {
        while (queue.size > limit) {
            val oldest = queue.firstKey()
            queue.remove(oldest)
            enqueueTimes.remove(oldest)
            overflowDroppedCount++
            if (primed && seqDiff(nextExpectedSeq, oldest, seqBits) <= 0) {
                nextExpectedSeq = if (queue.isNotEmpty()) queue.firstKey() else nextSeq(oldest, seqBits)
            }
        }
    }

    @Synchronized
    fun peekPayload(sequence: Int): ByteArray? = queue[sequence]

    @Synchronized
    fun isExpired(nowMs: Long, timeoutMs: Long): Boolean =
        lastEnqueueTimeMs > 0L && (nowMs - lastEnqueueTimeMs) > timeoutMs

    fun synthesizePlcFrame(missingStreak: Int): ByteArray {
        val prev = lastPlayedPcm
        if (prev == null || prev.size < frameBytes || missingStreak > 2) {
            return ByteArray(frameBytes)
        }
        val factor = if (missingStreak == 1) 0.6f else 0.25f
        val out = ByteArray(frameBytes)
        val samples = frameBytes / 2
        for (i in 0 until samples) {
            val low = prev[i * 2].toInt() and 0xFF
            val high = prev[i * 2 + 1].toInt()
            val sample = ((high shl 8) or low).toShort()
            val attenuated = (sample * factor).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            out[i * 2] = (attenuated.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((attenuated.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun normalizeFrameSize(pcm: ByteArray): ByteArray {
        return pcm.copyOf()
    }
}

data class JitterBufferStats(
    val lateDropped: Long,
    val overflowDropped: Long,
    val concealedFrames: Long,
    val activeSources: Int,
    val maxDepthFrames: Int = 0,
    val targetFrames: Int = 3,
    val receivedFrames: Long = 0L,
    val reorderedFrames: Long = 0L,
    val fecRecoveredFrames: Long = 0L,
    val plcConcealedFrames: Long = 0L,
    val unprimeEvents: Long = 0L
)

/**
 * Manages one [SourceJitterBuffer] per remote participant.
 */
class MultiSourceJitterBufferManager(
    private val targetDelayFrames: Int = 3,
    private val maxQueueFrames: Int = 8,
    private val sourceTimeoutMs: Long = MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS,
    private val clock: () -> Long
) {
    private val buffers = LinkedHashMap<String, SourceJitterBuffer>()
    private val decoders = HashMap<String, VoiceDecoder>()
    private val sourceFormats = HashMap<String, Int>()

    private var cumulativeReceived = 0L
    private var cumulativeReordered = 0L
    private var cumulativeUnprimes = 0L
    private var cumulativeLateDropped = 0L
    private var cumulativeOverflowDropped = 0L
    private var cumulativeConcealed = 0L
    private var cumulativeFecRecovered = 0L
    private var cumulativePlcConcealed = 0L
    @Volatile private var lastHadMidTalkspurtConcealment = false

    fun hadMidTalkspurtConcealment(): Boolean = lastHadMidTalkspurtConcealment

    @Synchronized
    fun averagePlayoutDelayMs(): Double {
        if (buffers.isEmpty()) return 0.0
        val delays = buffers.values.map { it.lastPlayoutDelayMs }.filter { it > 0L }
        return if (delays.isEmpty()) 0.0 else delays.average()
    }

    @Synchronized
    fun stats(): JitterBufferStats {
        var received = cumulativeReceived
        var reordered = cumulativeReordered
        var unprimes = cumulativeUnprimes
        var late = cumulativeLateDropped
        var overflow = cumulativeOverflowDropped
        var concealed = cumulativeConcealed
        var maxDepth = 0
        var targetF = targetDelayFrames
        for (buf in buffers.values) {
            received += buf.receivedCount
            reordered += buf.reorderedCount
            unprimes += buf.unprimeCount
            late += buf.lateDroppedCount
            overflow += buf.overflowDroppedCount
            concealed += buf.concealedCount
            if (buf.depthFrames > maxDepth) {
                maxDepth = buf.depthFrames
            }
            targetF = buf.targetFrames
        }
        return JitterBufferStats(
            lateDropped = late,
            overflowDropped = overflow,
            concealedFrames = concealed,
            activeSources = buffers.size,
            maxDepthFrames = maxDepth,
            targetFrames = targetF,
            receivedFrames = received,
            reorderedFrames = reordered,
            fecRecoveredFrames = cumulativeFecRecovered,
            plcConcealedFrames = cumulativePlcConcealed,
            unprimeEvents = unprimes
        )
    }

    @Synchronized
    fun onVoicePacket(
        sourceId: String,
        sequence: Int,
        pcmBytes: ByteArray,
        epoch: Int = 0,
        audioFormat: Int = AudioFormatId.PCM16_16K_MONO
    ) {
        val existing = buffers[sourceId]
        val currentFormat = sourceFormats[sourceId]
        val buf = if (existing == null || existing.epoch != epoch || currentFormat != audioFormat) {
            if (existing != null) {
                cumulativeReceived += existing.receivedCount
                cumulativeReordered += existing.reorderedCount
                cumulativeUnprimes += existing.unprimeCount
                cumulativeLateDropped += existing.lateDroppedCount
                cumulativeOverflowDropped += existing.overflowDroppedCount
                cumulativeConcealed += existing.concealedCount
            }
            decoders.remove(sourceId)?.release()
            val newDecoder = if (audioFormat == AudioFormatId.OPUS_16K_MONO_20MS) {
                OpusVoiceDecoder()
            } else {
                PcmVoiceDecoder()
            }
            decoders[sourceId] = newDecoder
            sourceFormats[sourceId] = audioFormat

            val seqBits = if (com.ridervoice.mesh.FeatureFlags.OFFLINE_JITTER_24BIT_WRAP_ENABLED) 24 else 32
            val fresh = SourceJitterBuffer(
                sourceId = sourceId,
                targetDelayFrames = targetDelayFrames,
                maxQueueFrames = maxQueueFrames,
                epoch = epoch,
                seqBits = seqBits,
                clock = clock
            )
            buffers[sourceId] = fresh
            fresh
        } else {
            existing
        }
        buf.enqueue(sequence, pcmBytes)
    }

    @Synchronized
    fun resetSource(sourceId: String) {
        val buf = buffers.remove(sourceId)
        if (buf != null) {
            cumulativeReceived += buf.receivedCount
            cumulativeReordered += buf.reorderedCount
            cumulativeUnprimes += buf.unprimeCount
            cumulativeLateDropped += buf.lateDroppedCount
            cumulativeOverflowDropped += buf.overflowDroppedCount
            cumulativeConcealed += buf.concealedCount
        }
        decoders.remove(sourceId)?.release()
        sourceFormats.remove(sourceId)
    }

    @Synchronized
    fun resetAll() = clear()

    @Synchronized
    fun clear() {
        for (buf in buffers.values) {
            cumulativeReceived += buf.receivedCount
            cumulativeReordered += buf.reorderedCount
            cumulativeUnprimes += buf.unprimeCount
            cumulativeLateDropped += buf.lateDroppedCount
            cumulativeOverflowDropped += buf.overflowDroppedCount
            cumulativeConcealed += buf.concealedCount
        }
        buffers.clear()
        decoders.values.forEach { it.release() }
        decoders.clear()
        sourceFormats.clear()
    }

    @Synchronized
    fun activeSourceIds(): Set<String> {
        evictExpiredSources()
        return buffers.keys.toSet()
    }

    @Synchronized
    fun pollMixedFrame(): Pair<ByteArray?, Set<String>> {
        evictExpiredSources()
        if (buffers.isEmpty()) {
            return Pair(null, emptySet())
        }

        val activeContributingSpeakers = mutableSetOf<String>()
        val sourceIsReal = ArrayList<Boolean>()
        val framesWithWeight = ArrayList<Pair<ByteArray, Float>>()
        var anyMidTalkspurt = false
        var hasRealAudio = false

        for ((sourceId, buffer) in buffers) {
            when (val frame = buffer.pollFrame(synthesizePlc = false)) {
                is PlayoutFrame.Audio -> {
                    if (frame.pcmBytes.size <= 2) {
                        // Silence marker, does not contribute to audio or active speakers
                    } else {
                        val decoder = decoders.getOrPut(sourceId) {
                            if (sourceFormats[sourceId] == AudioFormatId.OPUS_16K_MONO_20MS) OpusVoiceDecoder() else PcmVoiceDecoder()
                        }
                        val decoded = decoder.decode(frame.pcmBytes)
                        framesWithWeight.add(Pair(decoded, 1.0f))
                        sourceIsReal.add(true)
                        activeContributingSpeakers.add(sourceId)
                        hasRealAudio = true
                    }
                }
                is PlayoutFrame.Concealed -> {
                    if (frame.isMidTalkspurt) {
                        anyMidTalkspurt = true
                    }
                    val decoder = decoders.getOrPut(sourceId) {
                        if (sourceFormats[sourceId] == AudioFormatId.OPUS_16K_MONO_20MS) OpusVoiceDecoder() else PcmVoiceDecoder()
                    }
                    val nextSeq = SourceJitterBuffer.nextSeq(frame.missingSequence, buffer.seqBits)
                    val nextPayload = buffer.peekPayload(nextSeq)
                    val decoded = if (nextPayload != null && nextPayload.size > 2 && decoder is OpusVoiceDecoder) {
                        cumulativeFecRecovered++
                        decoder.decodeFec(nextPayload)
                    } else {
                        cumulativePlcConcealed++
                        decoder.decode(null)
                    }
                    val weight = if (hasRealAudio) 0.25f else 1.0f
                    framesWithWeight.add(Pair(decoded, weight))
                    sourceIsReal.add(false)
                }
                is PlayoutFrame.Buffering -> {
                    // Still buffering initial delay or idle
                }
            }
        }
        lastHadMidTalkspurtConcealment = anyMidTalkspurt

        if (hasRealAudio) {
            for (i in framesWithWeight.indices) {
                if (!sourceIsReal[i] && framesWithWeight[i].second == 1.0f) {
                    framesWithWeight[i] = Pair(framesWithWeight[i].first, 0.25f)
                }
            }
        }

        return when {
            framesWithWeight.isEmpty() -> Pair(null, emptySet())
            framesWithWeight.size == 1 -> Pair(framesWithWeight[0].first, activeContributingSpeakers)
            else -> Pair(mixPcm16FramesWeighted(framesWithWeight), activeContributingSpeakers)
        }
    }

    private fun evictExpiredSources() {
        val now = clock()
        val it = buffers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.lastEnqueueTimeMs > sourceTimeoutMs) {
                cumulativeReceived += entry.value.receivedCount
                cumulativeReordered += entry.value.reorderedCount
                cumulativeUnprimes += entry.value.unprimeCount
                cumulativeLateDropped += entry.value.lateDroppedCount
                cumulativeOverflowDropped += entry.value.overflowDroppedCount
                cumulativeConcealed += entry.value.concealedCount
                decoders.remove(entry.key)?.release()
                sourceFormats.remove(entry.key)
                it.remove()
            }
        }
    }

    fun softLimitSample(sum: Int, count: Int): Short {
        if (count <= 1) {
            return sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val maxVal = 32767.0
        val x = sum / maxVal
        val y = if (x > 0.7) {
            0.7 + 0.3 * Math.tanh((x - 0.7) / 0.3)
        } else if (x < -0.7) {
            -0.7 + 0.3 * Math.tanh((x + 0.7) / 0.3)
        } else {
            x
        }
        return (y * maxVal).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    fun mixPcm16Frames(frames: List<ByteArray>): ByteArray =
        mixPcm16FramesWeighted(frames.map { Pair(it, 1.0f) })

    fun mixPcm16FramesWeighted(frames: List<Pair<ByteArray, Float>>): ByteArray {
        val frameBytes = MeshConfig.BYTES_PER_FRAME
        val numSamples = frameBytes / 2
        val mixedOut = ByteArray(frameBytes)
        val outBuf = ByteBuffer.wrap(mixedOut).order(ByteOrder.LITTLE_ENDIAN)

        val inBuffers = frames.map { ByteBuffer.wrap(it.first).order(ByteOrder.LITTLE_ENDIAN) }

        for (i in 0 until numSamples) {
            var sum = 0.0
            for (j in frames.indices) {
                sum += inBuffers[j].short * frames[j].second
            }
            val limited = softLimitSample(sum.toInt(), frames.size)
            outBuf.putShort(limited)
        }
        return mixedOut
    }
}
