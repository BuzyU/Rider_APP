package com.ridervoice.mesh.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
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

fun calculateAudioRecordBufferSize(minBuf: Int): Int =
    maxOf(minBuf, MeshConfig.BYTES_PER_FRAME * 4)

interface AudioRecordSource {
    val state: Int
    val audioSessionId: Int
    fun startRecording()
    fun read(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int
    fun stop()
    fun release()
}

class AndroidAudioRecordSource(private val rec: AudioRecord) : AudioRecordSource {
    override val state: Int get() = rec.state
    override val audioSessionId: Int get() = rec.audioSessionId
    override fun startRecording() = rec.startRecording()
    override fun read(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int =
        rec.read(audioData, offsetInBytes, sizeInBytes)
    override fun stop() = rec.stop()
    override fun release() = rec.release()
}

sealed interface CaptureStart {
    object Started : CaptureStart
    object NoPermission : CaptureStart
    object GateClosed : CaptureStart
    object NotOwner : CaptureStart
    object HardwareFailed : CaptureStart
}

/**
 * Offline 16 kHz mono 16-bit PCM capture loop (20 ms frames = 320 samples = 640 bytes).
 *
 * Strictly gated: never creates an [AudioRecord] unless gateAllowed, canClaimAudio,
 * and hasMicPermission all return true.
 * Manages AEC, NS, and AGC effects lifecycle, releasing them on stop.
 */
class OfflineAudioCapture(
    private val gateAllowed: () -> Boolean = { OfflineMeshGate.isOfflineAllowed() },
    private val canClaimAudio: () -> Boolean = { true },
    private val hasMicPermission: () -> Boolean = { true },
    private val onHardwareBusy: () -> Unit = {},
    private val onCaptureError: (String) -> Unit = {},
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val audioRecordFactory: (() -> AudioRecordSource?)? = null,
    private val onPcmFrame: (ByteArray) -> Unit
) {
    // Fired only after a failed read releases the recorder. Explicit stops invalidate this generation.
    internal var onReadFailure: ((Long) -> Unit)? = null
    internal fun canRetryRead(generation: Long) =
        generation == sessionGeneration && micEnabled && !_isCapturing.value

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    val overrunCount = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var micEnabled: Boolean = false
    @Volatile
    private var sessionGeneration: Long = 0L
    private var captureScope: CoroutineScope? = null
    private var dedicatedDispatcher: ExecutorCoroutineDispatcher? = null
    private var recordJob: Job? = null
    private companion object {
        const val MAX_EMPTY_READS = 50
    }

    private var audioRecordSource: AudioRecordSource? = null
    var frameGate: ((ByteArray) -> Boolean)? = null
    var onFrameWithTimestamp: ((ByteArray, Long) -> Unit)? = null
    var onGatedFrame: ((ByteArray, Long) -> Unit)? = null

    // Audio effects handles
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    @Volatile private var noiseSuppressionEnabled: Boolean = true
    @Volatile private var hardwareAecEnabled: Boolean = true

    fun setNoiseSuppressionEnabled(enabled: Boolean) {
        noiseSuppressionEnabled = enabled
        runCatching { ns?.enabled = enabled }
    }

    fun setHardwareAecEnabled(enabled: Boolean) {
        hardwareAecEnabled = enabled
        runCatching { aec?.enabled = enabled }
    }

    fun setMicEnabled(enabled: Boolean) {
        val wasEnabled = micEnabled
        micEnabled = enabled
        if (!enabled) {
            if (wasEnabled && _isCapturing.value) {
                val nanos = runCatching { android.os.SystemClock.elapsedRealtimeNanos() }.getOrNull()?.takeIf { it != 0L } ?: System.nanoTime()
                onGatedFrame?.invoke(ByteArray(MeshConfig.BYTES_PER_FRAME), nanos)
            }
            stop()
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun start(): CaptureStart {
        if (!gateAllowed() || !micEnabled) return CaptureStart.GateClosed
        if (!canClaimAudio()) return CaptureStart.NotOwner
        if (!hasMicPermission()) return CaptureStart.NoPermission

        if (recordJob?.isActive == true) return CaptureStart.Started

        val recSource: AudioRecordSource = if (audioRecordFactory != null) {
            audioRecordFactory.invoke() ?: return CaptureStart.HardwareFailed
        } else {
            val minBuf = AudioRecord.getMinBufferSize(
                MeshConfig.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return CaptureStart.HardwareFailed

            val bufSize = maxOf(calculateAudioRecordBufferSize(minBuf), minBuf * 2)
            val rec = createAudioRecordWithFallback(bufSize)
                ?: return CaptureStart.HardwareFailed

            if (MeshConfig.USE_PLATFORM_EFFECTS_ON_VOICE_COMM_SOURCE) {
                runCatching {
                    if (hardwareAecEnabled && AcousticEchoCanceler.isAvailable()) {
                        aec = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                    }
                    if (NoiseSuppressor.isAvailable()) {
                        ns = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = noiseSuppressionEnabled }
                    }
                    // Keep platform AutomaticGainControl disabled so quiet background chatter
                    // is not boosted up into VOX speech thresholds during silence.
                }
            }
            AndroidAudioRecordSource(rec)
        }

        if (recSource.state != AudioRecord.STATE_INITIALIZED) {
            releaseEffects()
            runCatching { recSource.release() }
            onCaptureError("recSource state not initialized")
            return CaptureStart.HardwareFailed
        }

        // Start recording synchronously inside @Synchronized start() before launching the reader loop,
        // so a rapid stop() can never invoke recSource.stop()/release() before startRecording() runs.
        try {
            recSource.startRecording()
        } catch (e: IllegalStateException) {
            com.ridervoice.mesh.MeshLog.w("OfflineAudioCapture", "startRecording IllegalStateException: ${e.message}")
            onCaptureError("IllegalStateException: ${e.message}")
            onHardwareBusy()
            releaseEffects()
            runCatching { recSource.release() }
            return CaptureStart.HardwareFailed
        } catch (e: SecurityException) {
            com.ridervoice.mesh.MeshLog.w("OfflineAudioCapture", "startRecording SecurityException: ${e.message}")
            onCaptureError("SecurityException: ${e.message}")
            onHardwareBusy()
            releaseEffects()
            runCatching { recSource.release() }
            return CaptureStart.HardwareFailed
        }

        audioRecordSource = recSource
        val myGen = ++sessionGeneration
        _isCapturing.value = true
        var ownedDedicatedExec: ExecutorCoroutineDispatcher? = null
        val activeDispatcher: CoroutineDispatcher = if (
            com.ridervoice.mesh.FeatureFlags.OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED &&
            dispatcher === Dispatchers.IO
        ) {
            dedicatedDispatcher?.let { prev ->
                if (recordJob?.isActive != true) runCatching { prev.close() }
            }
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "rv-mesh-capture").apply { isDaemon = true }
            }.asCoroutineDispatcher().also {
                dedicatedDispatcher = it
                ownedDedicatedExec = it
            }
        } else {
            dispatcher
        }
        val scope = CoroutineScope(SupervisorJob() + activeDispatcher)
        captureScope = scope
        val launched = scope.launch {
            val previousPriority = runCatching { android.os.Process.getThreadPriority(0) }.getOrNull()
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val frameBuf = ByteArray(MeshConfig.BYTES_PER_FRAME)
            var emptyReadCount = 0
            var readFailed = false
            try {
                while (isActive && micEnabled && gateAllowed() && canClaimAudio()) {
                    var offset = 0
                    var failed = false
                    while (offset < frameBuf.size && isActive) {
                        val read = recSource.read(frameBuf, offset, frameBuf.size - offset)
                        if (read < 0) {
                            failed = true
                            onCaptureError("AudioRecord.read error $read")
                            break
                        }
                        if (read == 0) {
                            if (++emptyReadCount >= MAX_EMPTY_READS) {
                                overrunCount.incrementAndGet()
                                onCaptureError("AudioRecord.read returned 0 x$MAX_EMPTY_READS")
                                failed = true
                                break
                            }
                            delay(10L)                      // keep `offset`: the partial frame is NOT discarded
                            continue
                        }
                        emptyReadCount = 0
                        offset += read
                    }
                    if (failed) {
                        readFailed = true
                        onHardwareBusy()
                        break
                    }
                    if (offset == frameBuf.size && micEnabled) {
                        val allowed = frameGate?.invoke(frameBuf) ?: true
                        if (allowed) {
                            val nanos = runCatching { android.os.SystemClock.elapsedRealtimeNanos() }.getOrNull()?.takeIf { it != 0L } ?: System.nanoTime()
                            val frameCopy = frameBuf.copyOf()
                            val cb = onFrameWithTimestamp
                            if (cb != null) {
                                cb(frameCopy, nanos)
                            } else {
                                onPcmFrame(frameCopy)
                            }
                        } else {
                            val gatedCb = onGatedFrame
                            if (gatedCb != null) {
                                val nanos = runCatching { android.os.SystemClock.elapsedRealtimeNanos() }.getOrNull()?.takeIf { it != 0L } ?: System.nanoTime()
                                gatedCb.invoke(frameBuf.copyOf(), nanos)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: java.io.IOException) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioCapture", "IOException: ${e.javaClass.simpleName}")
                onCaptureError("IOException: ${e.message}")
                readFailed = true
                onHardwareBusy()
            } catch (e: IllegalStateException) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioCapture", "IllegalStateException: ${e.javaClass.simpleName}")
                onCaptureError("IllegalStateException: ${e.message}")
                readFailed = true
                onHardwareBusy()
            } catch (e: SecurityException) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioCapture", "SecurityException: ${e.javaClass.simpleName}")
                onCaptureError("SecurityException: ${e.message}")
                readFailed = true
                onHardwareBusy()
            } finally {
                previousPriority?.let { p -> runCatching { android.os.Process.setThreadPriority(p) } }
                releaseInternal(recSource, myGen)
                if (readFailed && isActive && canRetryRead(myGen)) onReadFailure?.invoke(myGen)
            }
        }
        ownedDedicatedExec?.let { exec ->
            launched.invokeOnCompletion {
                runCatching { exec.close() }
            }
        }
        recordJob = launched
        return CaptureStart.Started
    }

    @Synchronized
    fun stop() {
        sessionGeneration++
        _isCapturing.value = false
        val job = recordJob
        recordJob = null
        job?.cancel()
        captureScope?.cancel()
        captureScope = null
        audioRecordSource?.let { releaseInternal(it, expectedGen = null) }
        audioRecordSource = null
        releaseEffects()
        // If job is still winding down, invokeOnCompletion will close the executor after finally runs;
        // if no active job owns it, close immediately.
        if (job == null || job.isCompleted) {
            dedicatedDispatcher?.let { exec -> runCatching { exec.close() } }
        }
        dedicatedDispatcher = null
    }

    private fun releaseEffects() {
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { agc?.release() }
        aec = null
        ns = null
        agc = null
    }

    private fun releaseInternal(rec: AudioRecordSource, expectedGen: Long? = null) {
        synchronized(this) {
            if (expectedGen == null || sessionGeneration == expectedGen) {
                _isCapturing.value = false
                releaseEffects()
            }
        }
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecordWithFallback(bufSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val rec = try {
                if (android.os.Build.VERSION.SDK_INT >= 23) {
                    AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(MeshConfig.SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(bufSize)
                        .build()
                } else {
                    AudioRecord(
                        source,
                        MeshConfig.SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                }
            } catch (e: Exception) {
                com.ridervoice.mesh.MeshLog.w("OfflineAudioCapture", "AudioRecord source=$source failed: ${e.javaClass.simpleName}")
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                return rec
            }
            runCatching { rec?.release() }
        }
        onCaptureError("AudioRecord uninitialized")
        return null
    }
}
