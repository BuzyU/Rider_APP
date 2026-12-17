package com.ridervoice.mesh.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.OfflineMeshGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

fun calculateAudioTrackBufferSize(minBuf: Int): Int =
    maxOf(minBuf, MeshConfig.BYTES_PER_FRAME * 2)

interface AudioTrackSink {
    val state: Int
    val underrunCount: Int get() = 0
    fun play()
    fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int
    fun stop()
    fun release()
}

class AndroidAudioTrackSink(private val track: AudioTrack) : AudioTrackSink {
    override val state: Int get() = track.state
    override val underrunCount: Int
        get() = if (android.os.Build.VERSION.SDK_INT >= 24) {
            runCatching { track.underrunCount }.getOrDefault(0)
        } else {
            0
        }
    override fun play() = track.play()
    override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int =
        track.write(audioData, offsetInBytes, sizeInBytes)
    override fun stop() = track.stop()
    override fun release() = track.release()
}

/**
 * Offline 16 kHz mono 16-bit PCM playback driven by [MultiSourceJitterBufferManager] at 20 ms ticks.
 *
 * Playout thread runs at [android.os.Process.THREAD_PRIORITY_URGENT_AUDIO].
 * Enforces 20 ms monotonic tick pacing so buffered frames are never burst-drained when speech begins,
 * and handles AudioTrack initialization failures and true mid-stream underruns gracefully.
 */
class OfflineAudioPlayback(
    private val jitterManager: MultiSourceJitterBufferManager,
    private val gateAllowed: () -> Boolean = { OfflineMeshGate.isOfflineAllowed() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onUnderrun: (Long) -> Unit = {},
    private val audioTrackFactory: (() -> AudioTrackSink?)? = null,
    private val nanoClock: () -> Long = { System.nanoTime() }
) {
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _activeSpeakers = MutableStateFlow<Set<String>>(emptySet())
    val activeSpeakers: StateFlow<Set<String>> = _activeSpeakers.asStateFlow()

    @Volatile
    private var deafened: Boolean = false
    @Volatile
    private var duckingActive: Boolean = false
    @Volatile
    private var sessionGeneration: Long = 0L
    private var playbackScope: CoroutineScope? = null
    private var dedicatedDispatcher: ExecutorCoroutineDispatcher? = null
    private var playJob: Job? = null
    private var audioTrackSink: AudioTrackSink? = null
    @Volatile var concealedMidTalkspurt: Long = 0L
        private set
    @Volatile var trackUnderrunCount: Long = 0L
        private set
    @Volatile var trackRecreateCount: Long = 0L
        private set
    val underrunCount: Long get() = concealedMidTalkspurt

    private fun createAudioTrackSink(): AudioTrackSink? {
        if (audioTrackFactory != null) {
            val created = audioTrackFactory.invoke() ?: return null
            if (created.state != AudioTrack.STATE_INITIALIZED) {
                try { created.release() } catch (_: Exception) {}
                return null
            }
            return created
        }
        val minBuf = try {
            AudioTrack.getMinBufferSize(
                MeshConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        } catch (_: Exception) {
            -1
        }
        if (minBuf <= 0) return null

        val modesToTry = if (android.os.Build.VERSION.SDK_INT >= 26) {
            intArrayOf(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, AudioTrack.PERFORMANCE_MODE_NONE)
        } else {
            intArrayOf(0)
        }
        for (perfMode in modesToTry) {
            val track = try {
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(MeshConfig.SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf * 2, MeshConfig.BYTES_PER_FRAME * 6))
                    .setTransferMode(AudioTrack.MODE_STREAM)

                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    builder.setPerformanceMode(perfMode)
                }
                builder.build()
            } catch (e: Exception) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioPlayback", "AudioTrack creation failed (perfMode=$perfMode): ${e.javaClass.simpleName}")
                null
            }
            if (track != null) {
                if (track.state == AudioTrack.STATE_INITIALIZED) {
                    return AndroidAudioTrackSink(track)
                }
                try { track.release() } catch (_: Exception) {}
            }
        }
        return null
    }

    fun setDeafened(deafened: Boolean) {
        this.deafened = deafened
    }

    fun setDucking(ducking: Boolean) {
        this.duckingActive = ducking
    }

    @Synchronized
    fun start(): Boolean {
        if (!gateAllowed()) return false
        if (playJob?.isActive == true) return true

        val sink: AudioTrackSink = createAudioTrackSink() ?: return false

        audioTrackSink = sink
        val myGen = ++sessionGeneration
        _isPlaying.value = true
        var ownedDedicatedExec: ExecutorCoroutineDispatcher? = null
        val activeDispatcher: CoroutineDispatcher = if (
            com.ridervoice.mesh.FeatureFlags.OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED &&
            dispatcher === Dispatchers.IO
        ) {
            dedicatedDispatcher?.let { prev ->
                if (playJob?.isActive != true) runCatching { prev.close() }
            }
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "rv-mesh-playback").apply { isDaemon = true }
            }.asCoroutineDispatcher().also {
                dedicatedDispatcher = it
                ownedDedicatedExec = it
            }
        } else {
            dispatcher
        }
        val scope = CoroutineScope(SupervisorJob() + activeDispatcher)
        playbackScope = scope
        val frameNs = MeshConfig.FRAME_MS.toLong() * 1_000_000L
        val maxDriftNs = frameNs * 4L
        val blockingClockThresholdNs = (frameNs * 3L) / 5L // >= 12 ms write proves DAC blocking, not brief scheduling jitter
        val useHardwareBlockingClock = audioTrackFactory == null &&
            com.ridervoice.mesh.FeatureFlags.OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED

        val launched = scope.launch {
            val previousPriority = runCatching { android.os.Process.getThreadPriority(0) }.getOrNull()
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            val silenceBuf = ByteArray(MeshConfig.BYTES_PER_FRAME)
            val rxProcessor = VoiceAudioProcessor(
                enableHighPass = false,
                targetRms = 6_400.0,
                minSpeechRms = 220.0,
                minGain = 1.0,
                maxGain = 2.4
            )
            var nextTickNs = nanoClock()
            var lastTrackUnderrunCheckNs = 0L
            var consecutiveSilentTicks = 0
            var activeSink = sink
            var consecutiveNegativeWrites = 0
            var consecutiveRecreateFailures = 0
            fun tryRecreateSink(): Boolean {
                try { activeSink.stop() } catch (_: Exception) {}
                try { activeSink.release() } catch (_: Exception) {}
                val fresh = createAudioTrackSink() ?: run {
                    consecutiveRecreateFailures++
                    return false
                }
                return try {
                    fresh.write(silenceBuf, 0, silenceBuf.size)
                    fresh.play()
                    activeSink = fresh
                    audioTrackSink = fresh
                    consecutiveNegativeWrites = 0
                    consecutiveRecreateFailures = 0
                    trackRecreateCount++
                    com.ridervoice.mesh.MeshLog.w("OfflineAudioPlayback", "Recreated AudioTrack after dead/error state (recreateCount=$trackRecreateCount)")
                    true
                } catch (_: Exception) {
                    try { fresh.release() } catch (_: Exception) {}
                    consecutiveRecreateFailures++
                    false
                }
            }
            try {
                activeSink.write(silenceBuf, 0, silenceBuf.size)
                activeSink.play()
                while (isActive && gateAllowed()) {
                    val isDeaf = deafened
                    val (mixed, speakers) = if (isDeaf) {
                        jitterManager.pollMixedFrame() // advance jitter buffer while deafened
                        Pair(null, emptySet())
                    } else {
                        jitterManager.pollMixedFrame()
                    }
                    _activeSpeakers.value = speakers

                    val hadMidTalkspurt = jitterManager.hadMidTalkspurtConcealment()
                    val toWrite = if (mixed != null && !isDeaf) {
                        consecutiveSilentTicks = 0
                        val processed = rxProcessor.processFrame(mixed, inPlace = false)
                        if (duckingActive) {
                            // Apply -12 dB (0.25x) ducking AFTER rxProcessor so AGC never counteracts it
                            val ducked = processed.copyOf()
                            var i = 0
                            while (i + 1 < ducked.size) {
                                val lo = ducked[i].toInt() and 0xFF
                                val hi = ducked[i + 1].toInt()
                                val sample = ((hi shl 8) or lo).toShort().toInt()
                                val scaled = sample shr 2
                                ducked[i] = (scaled and 0xFF).toByte()
                                ducked[i + 1] = ((scaled ushr 8) and 0xFF).toByte()
                                i += 2
                            }
                            ducked
                        } else {
                            processed
                        }
                    } else {
                        consecutiveSilentTicks++
                        // 2-frame grace before resetting RX fade-in so a single 20 ms buffering gap doesn't chop speech
                        if (consecutiveSilentTicks >= 2) {
                            rxProcessor.onSilence()
                        }
                        silenceBuf
                    }
                    val writeStartNs = nanoClock()
                    val written = try {
                        activeSink.write(toWrite, 0, toWrite.size)
                    } catch (e: IllegalStateException) {
                        com.ridervoice.mesh.MeshLog.w("OfflineAudioPlayback", "AudioTrack write threw IllegalStateException; attempting recreate")
                        AudioTrack.ERROR_DEAD_OBJECT
                    }
                    if (written < 0) {
                        concealedMidTalkspurt++
                        com.ridervoice.utils.RvLog.recordPlayoutCounters(0L, 1L, 0L)
                        onUnderrun(concealedMidTalkspurt)
                        consecutiveNegativeWrites++
                        if (written == AudioTrack.ERROR_DEAD_OBJECT || consecutiveNegativeWrites >= 3) {
                            if (!tryRecreateSink() && consecutiveRecreateFailures >= 3) {
                                com.ridervoice.mesh.MeshLog.w("OfflineAudioPlayback", "AudioTrack recreation failed 3 times; exiting play loop")
                                break
                            }
                        }
                    } else {
                        consecutiveNegativeWrites = 0
                        if (!isDeaf && mixed != null && speakers.isEmpty() && hadMidTalkspurt) {
                            // A primed talker stream had to synthesize a concealed PLC frame mid-talkspurt
                            concealedMidTalkspurt++
                            com.ridervoice.utils.RvLog.recordPlayoutCounters(0L, 1L, 0L)
                            onUnderrun(concealedMidTalkspurt)
                        }
                    }

                    val nowNs = nanoClock()
                    if (nowNs - lastTrackUnderrunCheckNs >= 1_000_000_000L) {
                        lastTrackUnderrunCheckNs = nowNs
                        val newTrackUnderruns = activeSink.underrunCount.toLong()
                        val delta = (newTrackUnderruns - trackUnderrunCount).coerceAtLeast(0L)
                        trackUnderrunCount = newTrackUnderruns
                        if (delta > 0L) {
                            com.ridervoice.utils.RvLog.recordPlayoutCounters(0L, 0L, delta)
                        }
                    }
                    if (useHardwareBlockingClock && (nowNs - writeStartNs) >= blockingClockThresholdNs) {
                        // Hardware AudioTrack.write() blocked on DAC clock; resync tick baseline without double-sleeping
                        nextTickNs = nowNs
                    } else {
                        nextTickNs += frameNs
                        val remainingNs = nextTickNs - nowNs
                        if (remainingNs >= 1_000_000L) {
                            val delayMs = remainingNs / 1_000_000L
                            delay(delayMs)
                        } else {
                            if (nowNs - nextTickNs > maxDriftNs) {
                                // Resync monotonic clock after OS thread scheduling hiccup or blocking write
                                nextTickNs = nowNs
                            }
                            yield()
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: java.io.IOException) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioPlayback", "AudioTrack write I/O error: ${e.javaClass.simpleName}")
            } catch (e: IllegalStateException) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioPlayback", "AudioTrack released or stopped: ${e.javaClass.simpleName}")
            } finally {
                previousPriority?.let { p -> runCatching { android.os.Process.setThreadPriority(p) } }
                releaseInternal(activeSink, myGen)
            }
        }
        ownedDedicatedExec?.let { exec ->
            launched.invokeOnCompletion {
                runCatching { exec.close() }
            }
        }
        playJob = launched
        return true
    }

    @Synchronized
    fun stop() {
        sessionGeneration++
        _isPlaying.value = false
        _activeSpeakers.value = emptySet()
        val job = playJob
        playJob = null
        job?.cancel()
        playbackScope?.cancel()
        playbackScope = null
        audioTrackSink?.let { releaseInternal(it, expectedGen = null) }
        audioTrackSink = null
        jitterManager.clear()
        if (job == null || job.isCompleted) {
            dedicatedDispatcher?.let { exec -> runCatching { exec.close() } }
        }
        dedicatedDispatcher = null
    }

    private fun releaseInternal(sink: AudioTrackSink, expectedGen: Long? = null) {
        if (expectedGen == null || sessionGeneration == expectedGen) {
            _isPlaying.value = false
        }
        try { sink.stop() } catch (_: Exception) {}
        try { sink.release() } catch (_: Exception) {}
    }
}
