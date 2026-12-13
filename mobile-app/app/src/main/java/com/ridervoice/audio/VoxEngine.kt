package com.ridervoice.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ridervoice.utils.RvLog
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

enum class VoxCaptureMode { AUTO, ADM, OWN }

class VoxCaptureEvaluator(
    var mode: VoxCaptureMode = VoxCaptureMode.AUTO,
    initialPath: String = "adm"
) {
    private var consecutiveValidSeconds = 0
    @Volatile var activePath: String = initialPath
        private set
    var pathSwitchCount: Int = 0
        private set
    @Volatile var lastAdmFrameTime: Long = 0L
        private set

    fun onAdmFrameReceived(now: Long = System.currentTimeMillis()) {
        lastAdmFrameTime = now
    }

    fun isAdmAlive(now: Long = System.currentTimeMillis(), timeoutMs: Long = 1000L): Boolean {
        return lastAdmFrameTime > 0L && (now - lastAdmFrameTime) <= timeoutMs
    }

    fun onSecondTick(
        admFramesInLastSec: Int,
        isMicOpen: Boolean = false,
        now: Long = System.currentTimeMillis()
    ): String {
        val previousPath = activePath
        activePath = when (mode) {
            VoxCaptureMode.ADM -> "adm"
            VoxCaptureMode.OWN -> "own"
            VoxCaptureMode.AUTO -> {
                val admAlive = isAdmAlive(now, timeoutMs = 1000L) || admFramesInLastSec >= 40
                if (activePath == "adm") {
                    // Critical safety: NEVER downgrade capture path mid-speech while the mic is open
                    if (isMicOpen) {
                        "adm"
                    } else if (admAlive) {
                        "adm"
                    } else {
                        consecutiveValidSeconds = 0
                        "own"
                    }
                } else {
                    // In "own" mode: require 3 consecutive seconds of steady frames to return to "adm" (hysteresis)
                    if (admAlive && admFramesInLastSec >= 40) {
                        consecutiveValidSeconds++
                        if (consecutiveValidSeconds >= 3) {
                            "adm"
                        } else {
                            "own"
                        }
                    } else {
                        consecutiveValidSeconds = 0
                        "own"
                    }
                }
            }
        }
        if (activePath != previousPath) {
            pathSwitchCount++
        }
        return activePath
    }

    fun reset(startInAdm: Boolean = true) {
        consecutiveValidSeconds = 0
        lastAdmFrameTime = 0L
        activePath = when (mode) {
            VoxCaptureMode.ADM -> "adm"
            VoxCaptureMode.OWN -> "own"
            VoxCaptureMode.AUTO -> if (startInAdm) "adm" else "own"
        }
    }
}

@Singleton
open class VoxEngine @Inject constructor(
    @ApplicationContext private val context: Context?,
    private val audioDeviceRouter: AudioDeviceRouter
) {
    constructor(audioDeviceRouter: AudioDeviceRouter) : this(
        context = null,
        audioDeviceRouter = audioDeviceRouter
    )

    private val TAG = "VoxEngine"

    private val detector = VoxDetector(
        cfg = VoxConfig(
            initialFloor = 260f,
            lpCutoffHz = 3400f,
            minOpenThreshold = 760f
        )
    )
    val evaluator = VoxCaptureEvaluator(VoxCaptureMode.AUTO)

    private val SAMPLE_RATE = 16000
    private val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
    private val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
    private val FRAME = VoxDetector.FRAME
    private val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
    private val bufferSize = maxOf(minBuf * 4, FRAME * 2 * 10)

    private val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _isMicOpen = MutableStateFlow(false)
    val isMicOpen: StateFlow<Boolean> = _isMicOpen.asStateFlow()

    private val _noiseFloor = MutableStateFlow(0f)
    val noiseFloor: StateFlow<Float> = _noiseFloor.asStateFlow()

    private val _currentAmplitude = MutableStateFlow(0f)
    val currentAmplitude: StateFlow<Float> = _currentAmplitude.asStateFlow()

    private val _howlingAlert = MutableStateFlow(0L)
    val howlingAlert: StateFlow<Long> = _howlingAlert.asStateFlow()

    @Volatile private var pttOverride = false
    @Volatile private var voxEnabled = true
    internal val isVoxEnabledForTest: Boolean get() = voxEnabled
    @Volatile private var isRunning = false
    @Volatile var isHardwarePttEnabled: Boolean = true
        private set
    @Volatile var isHybridVoxMode: Boolean = true
        private set

    @Volatile private var pollJob: Job? = null
    private var admWatchdogJob: Job? = null
    private var delayedOwnFallbackJob: Job? = null
    private var pttReleaseJob: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val evalLock = Any()
    private val recordLock = Any()
    private val txFrameLock = Any()
    private var txScratchFrame = ShortArray(FRAME)

    var onMicStateChange: ((Boolean) -> Unit)? = null
    var onPttOverrideCleared: (() -> Unit)? = null
    var onHowlingFeedbackAlert: ((Long) -> Unit)? = null
    var onHardwarePttEnabledChanged: ((Boolean) -> Unit)? = null
    var onPreRollFrames: ((List<ByteArray>) -> Unit)? = null

    private val preRollLock = Any()
    private val preRollBuffer = ArrayDeque<ByteArray>(PRE_ROLL_FRAMES)
    private val preRollOutputQueue = mutableListOf<ByteArray>()

    fun popPreRollFrames(): List<ByteArray> = synchronized(preRollLock) {
        val out = preRollOutputQueue.toList()
        preRollOutputQueue.clear()
        out
    }

    private fun recordPreRollFrame(pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty()) return
        synchronized(preRollLock) {
            val slot = if (preRollBuffer.size >= PRE_ROLL_FRAMES) {
                val recycled = preRollBuffer.removeFirst()
                if (recycled.size == pcmBytes.size) recycled else ByteArray(pcmBytes.size)
            } else {
                ByteArray(pcmBytes.size)
            }
            System.arraycopy(pcmBytes, 0, slot, 0, pcmBytes.size)
            preRollBuffer.addLast(slot)
        }
    }

    private fun recordPreRollShorts(frame: ShortArray, count: Int) {
        if (count <= 0) return
        val byteLen = count * 2
        synchronized(preRollLock) {
            val bytes = if (preRollBuffer.size >= PRE_ROLL_FRAMES) {
                val recycled = preRollBuffer.removeFirst()
                if (recycled.size == byteLen) recycled else ByteArray(byteLen)
            } else {
                ByteArray(byteLen)
            }
            for (i in 0 until count) {
                val s = frame[i].toInt()
                bytes[i * 2] = (s and 0xFF).toByte()
                bytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
            }
            preRollBuffer.addLast(bytes)
        }
    }

    private fun flushPreRollFrames(): List<ByteArray> = synchronized(preRollLock) {
        if (preRollBuffer.isEmpty()) return emptyList()
        val snapshot = preRollBuffer.toList()
        preRollBuffer.clear()
        preRollOutputQueue.clear()
        preRollOutputQueue.addAll(snapshot)
        snapshot
    }

    private fun clearPreRoll() = synchronized(preRollLock) {
        preRollBuffer.clear()
        preRollOutputQueue.clear()
    }

    @Volatile private var lastTxFrameTime = 0L
    @Volatile private var lastRestartTime = 0L
    private var admFramesThisSec = 0
    private var consecutiveZeroAdmWatchdogTicks = 0
    private var lastEvalTime = System.currentTimeMillis()
    private val pttLock = Any()
    private var pttGeneration = 0L
    private var voxSuspendedByPtt = false
    private var pttReleasePending = false

    init {
        detector.onHowlingDetected = { ts ->
            _howlingAlert.value = ts
            onHowlingFeedbackAlert?.invoke(ts)
            Log.w(TAG, "Acoustic howling detected; VOX auto-muted at $ts")
        }
    }

    fun setRemotePlaybackActive(active: Boolean, nowMs: Long = System.currentTimeMillis()) {
        detector.setRemotePlaybackActive(active, nowMs)
    }

    fun setLocalCueActive(active: Boolean, nowMs: Long = System.currentTimeMillis()) {
        detector.setLocalCueActive(active, nowMs)
    }

    fun setSpeakerRoute(speaker: Boolean) {
        detector.setSpeakerRoute(speaker)
    }

    fun setCaptureMode(mode: VoxCaptureMode) {
        evaluator.mode = mode
        if (mode == VoxCaptureMode.ADM) {
            stopOwnAudioRecord()
        } else if (mode == VoxCaptureMode.OWN && isRunning && audioRecord == null) {
            startOwnAudioRecord()
        }
    }

    @Synchronized
    open fun start() {
        if (isRunning) return
        isRunning = true
        synchronized(evalLock) {
            lastEvalTime = System.currentTimeMillis()
            consecutiveZeroAdmWatchdogTicks = 0
        }
        Log.d(TAG, "VOX engine starting")

        if (evaluator.activePath == "own") {
            startOwnAudioRecord()
        }

        // Watchdog ensures adm -> own fallback triggers even when ADM delivers 0 frames/sec,
        // requiring 3 consecutive 0-fps seconds so initial WebRTC ICE/DTLS settle never opens a competing AudioRecord.
        admWatchdogJob?.cancel()
        admWatchdogJob = scope.launch {
            while (isActive && isRunning) {
                delay(1000L)
                stepAdmWatchdog(System.currentTimeMillis())
            }
        }
    }

    private fun stepAdmWatchdog(now: Long): String? {
        // Safety liveness guard: ONLY apply the 3.5 s ADM stall forced-close when the device is
        // running on the ADM capture path ("adm"). When the device runs on the "own" AudioRecord
        // path, ADM is known to emit 0 frames on this handset so cutting TX at 3.5 s would sever
        // normal continuous speech mid-sentence.
        val openSince = micOpenedAtMs
        val lastActivity = maxOf(openSince, evaluator.lastAdmFrameTime)
        if (_isMicOpen.value && !pttOverride && audioRecord == null &&
            evaluator.activePath == "adm" &&
            openSince > 0L && (now - lastActivity) >= 3_500L
        ) {
            Log.w(TAG, "ADM stalled for >=3.5s while mic open with own AudioRecord paused; closing mic")
            closeMic()
        }
        val shouldTick = synchronized(evalLock) {
            if (now - lastEvalTime >= 1000L) {
                if (admFramesThisSec == 0) {
                    consecutiveZeroAdmWatchdogTicks++
                    consecutiveZeroAdmWatchdogTicks >= ADM_ZERO_FPS_GRACE_SECONDS
                } else {
                    consecutiveZeroAdmWatchdogTicks = 0
                    true
                }
            } else {
                false
            }
        }
        return if (shouldTick) evaluateCapturePathTick(now, SAMPLE_RATE) else null
    }

    @Synchronized
    open fun stop() {
        isRunning = false
        synchronized(evalLock) {
            consecutiveZeroAdmWatchdogTicks = 0
        }
        admWatchdogJob?.cancel()
        admWatchdogJob = null
        delayedOwnFallbackJob?.cancel()
        delayedOwnFallbackJob = null
        stopOwnAudioRecord()
        var clearedPtt = false
        synchronized(pttLock) {
            pttGeneration++
            pttReleasePending = false
            pttReleaseJob?.cancel()
            pttReleaseJob = null
            if (pttOverride) {
                pttOverride = false
                clearedPtt = true
            }
            if (voxSuspendedByPtt) {
                voxEnabled = true
                voxSuspendedByPtt = false
            }
        }
        if (clearedPtt) {
            onPttOverrideCleared?.invoke()
        }
        closeMic()
        clearPreRoll()
        Log.d(TAG, "VOX engine stopped")
    }

    internal fun tickAdmWatchdogForTest(now: Long): String = evaluateCapturePathTick(now, SAMPLE_RATE)

    internal fun tickAdmWatchdogStepForTest(now: Long): String? = stepAdmWatchdog(now)

    internal fun openMicForTest(openedAtMs: Long = System.currentTimeMillis()) {
        micOpenedAtMs = openedAtMs
        _isMicOpen.value = true
        lastTxFrameTime = openedAtMs
    }

    private fun evaluateCapturePathTick(now: Long, sampleRate: Int): String {
        val previousPath: String
        val newPath: String
        val frames: Int
        synchronized(evalLock) {
            previousPath = evaluator.activePath
            frames = admFramesThisSec
            newPath = evaluator.onSecondTick(frames, _isMicOpen.value, now)
            admFramesThisSec = 0
            if (frames > 0) consecutiveZeroAdmWatchdogTicks = 0
            lastEvalTime = now
        }
        RvLog.vox("path=$newPath frames_per_s=$frames mic_open=${_isMicOpen.value} switches=${evaluator.pathSwitchCount} rate=$sampleRate")

        if (previousPath != newPath) {
            Log.i(TAG, "Capture path transitioned from $previousPath to $newPath (total switches: ${evaluator.pathSwitchCount})")
            if (newPath == "adm") {
                delayedOwnFallbackJob?.cancel()
                delayedOwnFallbackJob = null
                stopOwnAudioRecord()
            } else if (isRunning) {
                delayedOwnFallbackJob?.cancel()
                delayedOwnFallbackJob = scope.launch {
                    delay(500)
                    synchronized(recordLock) {
                        if (evaluator.activePath == "own" && isRunning && !evaluator.isAdmAlive() && audioRecord == null && pollJob?.isActive != true) {
                            startOwnAudioRecordLocked()
                        }
                    }
                }
            }
        } else if (newPath == "own" && isRunning && !_isMicOpen.value && !evaluator.isAdmAlive(now)) {
            // Recovery guard (C-1): if own AudioRecord was released during an utterance and ADM
            // stopped delivering frames after closeMic(), restart own AudioRecord cleanly.
            synchronized(recordLock) {
                if (audioRecord == null && pollJob?.isActive != true) {
                    startOwnAudioRecordLocked()
                }
            }
        }
        return newPath
    }

    private fun startOwnAudioRecord() {
        synchronized(recordLock) {
            startOwnAudioRecordLocked()
        }
    }

    private fun startOwnAudioRecordLocked() {
        if (!isRunning || audioRecord != null || pollJob?.isActive == true) return
        if (evaluator.isAdmAlive()) {
            Log.d(TAG, "startOwnAudioRecord skipped: ADM is still alive")
            return
        }
        try {
            val audioSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
            var rec = AudioRecord(audioSource, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize)
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                rec = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize)
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT, bufferSize)
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                rec.addOnRoutingChangedListener(
                    AudioRecord.OnRoutingChangedListener { r ->
                        val dev = (r as? AudioRecord)?.routedDevice
                        audioDeviceRouter.onInputRoutingChanged(dev)
                    },
                    Handler(Looper.getMainLooper())
                )
            }
            preferCommunicationInput(rec)
            rec.startRecording()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                audioDeviceRouter.onInputRoutingChanged(rec.routedDevice)
            }
            audioRecord = rec

            pollJob = scope.launch {
                val frame = ShortArray(FRAME)
                var openRequestedByVox = false
                try {
                    while (isActive) {
                        val now = System.currentTimeMillis()
                        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            delay(50)
                            continue
                        }
                        val read = rec.read(frame, 0, FRAME)
                        if (read <= 0) { delay(20); continue }

                        // Only own-path drives the shared detector when activePath == "own"
                        if (evaluator.activePath != "own") continue

                        val rms = detector.rms(frame, read, SAMPLE_RATE)
                        _currentAmplitude.value = rms
                        val frameMs = ((read * 1000L) / SAMPLE_RATE).coerceAtLeast(1L)

                        if (!pttOverride && rms >= 1f && detector.maybeUpdateFloor(rms, frameMs.toInt(), _isMicOpen.value, now)) {
                            _noiseFloor.value = detector.floor
                        }

                        if (voxEnabled && !pttOverride) {
                            if (!_isMicOpen.value) {
                                recordPreRollShorts(frame, read)
                                when (detector.evaluateWithFrame(frame, read, SAMPLE_RATE, rms, now, false, frameMs)) {
                                    VoxDetector.Decision.OPEN -> {
                                        // Release own AudioRecord synchronously BEFORE opening WebRTC TX gate
                                        // so Android AudioPolicy never silences LiveKit's AudioRecord.
                                        openRequestedByVox = true
                                        break
                                    }
                                    else -> {}
                                }
                            } else {
                                when (detector.evaluateWithFrame(frame, read, SAMPLE_RATE, rms, now, true, frameMs)) {
                                    VoxDetector.Decision.CLOSE -> closeMic()
                                    else -> {}
                                }
                            }
                        }
                    }
                } finally {
                    // Detach audioRecord under recordLock BEFORE stop/release so a concurrent
                    // stopOwnAudioRecord() cannot double-stop or double-release the same instance.
                    synchronized(recordLock) {
                        if (audioRecord === rec) {
                            audioRecord = null
                        }
                    }
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    synchronized(recordLock) {
                        if (pollJob === coroutineContext[Job]) {
                            pollJob = null
                        }
                    }
                    // Re-check liveness AFTER stop/release finishes so stop()/setVoxEnabled(false)
                    // arriving during rec.release() is never raced by a late openMic().
                    val shouldOpenAfterRelease = openRequestedByVox &&
                        isActive &&
                        isRunning &&
                        voxEnabled &&
                        !pttOverride &&
                        !_isMicOpen.value &&
                        evaluator.activePath == "own"
                    if (shouldOpenAfterRelease) {
                        openMic(isFromVox = true)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "startOwnAudioRecord failed: ${e.message}", e)
            audioRecord?.release()
            audioRecord = null
        }
    }

    private fun stopOwnAudioRecord() {
        synchronized(recordLock) {
            val job = pollJob
            val rec = audioRecord
            audioRecord = null
            job?.cancel()
            try {
                rec?.stop()
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping AudioRecord", e)
            }
            // Keep pollJob non-null while cancelling so startOwnAudioRecordLocked() cannot spawn a
            // second concurrent AudioRecord before pollJob's finally block releases rec.
            if (job == null || job.isCompleted) {
                pollJob = null
                runCatching { rec?.release() }
            }
        }
    }

    companion object {
        const val ADM_ZERO_FPS_GRACE_SECONDS = 3
        const val PRE_ROLL_FRAMES = 4 // 4 x 20 ms = 80 ms pre-roll ring buffer
    }

    val pathSwitchCount: Int get() = evaluator.pathSwitchCount

    fun onTxFrame(pcmBytes: ByteArray, sampleRate: Int = 16000) {
        val now = System.currentTimeMillis()
        lastTxFrameTime = now
        val shouldTick: Boolean
        synchronized(evalLock) {
            evaluator.onAdmFrameReceived(now)
            admFramesThisSec++
            shouldTick = now - lastEvalTime >= 1000L
        }
        if (shouldTick) {
            evaluateCapturePathTick(now, sampleRate)
        }

        val numSamples = pcmBytes.size / 2
        if (numSamples <= 0) return

        // Only drive the shared detector from ADM when ADM owns capture OR own AudioRecord is released
        // (prevents 48 kHz ADM and 16 kHz own AudioRecord from thrashing filter state during 3 s recovery).
        if (evaluator.activePath != "adm" && audioRecord != null) return

        var decisionToRun: VoxDetector.Decision? = null
        synchronized(txFrameLock) {
            if (txScratchFrame.size < numSamples) {
                txScratchFrame = ShortArray(numSamples)
            }
            val frame = txScratchFrame
            var i = 0
            var j = 0
            while (i < pcmBytes.size - 1 && j < numSamples) {
                val b0 = pcmBytes[i].toInt() and 0xFF
                val b1 = pcmBytes[i + 1].toInt()
                frame[j] = ((b1 shl 8) or b0).toShort()
                i += 2
                j++
            }

            val rms = detector.rms(frame, j, sampleRate)
            _currentAmplitude.value = rms

            if (!pttOverride && voxEnabled) {
                val frameMs = ((numSamples * 1000L) / sampleRate.coerceAtLeast(1)).coerceAtLeast(1L)
                if (rms >= 1f && detector.maybeUpdateFloor(rms, frameMs.toInt(), _isMicOpen.value, now)) {
                    _noiseFloor.value = detector.floor
                }
                if (!_isMicOpen.value) {
                    // Allow ADM frames to open VOX whenever ADM owns capture OR own AudioRecord is released
                    // (prevents post-utterance deafness while activePath == "own" and audioRecord == null).
                    if (evaluator.activePath == "adm" || audioRecord == null) {
                        recordPreRollFrame(pcmBytes)
                        decisionToRun = detector.evaluateWithFrame(frame, j, sampleRate, rms, now, isOpen = false, frameDurationMs = frameMs)
                    }
                } else {
                    decisionToRun = detector.evaluateWithFrame(frame, j, sampleRate, rms, now, isOpen = true, frameDurationMs = frameMs)
                }
            }
        }
        when (decisionToRun) {
            VoxDetector.Decision.OPEN -> openMic(isFromVox = true)
            VoxDetector.Decision.CLOSE -> closeMic()
            else -> {}
        }
    }

    fun setPttOverride(open: Boolean) {
        val gen: Long
        synchronized(pttLock) {
            if (!open && !pttOverride && !pttReleasePending) {
                // No active PTT press to release; avoid launching a stray 200 ms closeMic() that would cut off VOX speech.
                return
            }
            gen = ++pttGeneration
            pttReleaseJob?.cancel()
            pttReleaseJob = null
            if (open) {
                pttReleasePending = false
                if (!pttOverride && !isHybridVoxMode && voxEnabled) {
                    // Temporarily pause VOX while non-hybrid PTT holds the mic; restored on release
                    voxSuspendedByPtt = true
                    voxEnabled = false
                }
                pttOverride = true
            } else {
                pttReleasePending = true
            }
        }
        if (open) {
            openMic(isFromVox = false)
        } else {
            val now = System.currentTimeMillis()
            detector.onPttRelease(now)
            val job = scope.launch {
                delay(200L) // 200 ms hangover tail to prevent clipping the last syllable on PTT release
                val shouldClose = synchronized(pttLock) {
                    if (pttGeneration != gen) return@synchronized false
                    pttReleasePending = false
                    pttOverride = false
                    if (voxSuspendedByPtt) {
                        voxEnabled = true
                        voxSuspendedByPtt = false
                    }
                    true
                }
                if (shouldClose) {
                    onPttOverrideCleared?.invoke()
                    closeMic()
                }
            }
            synchronized(pttLock) {
                if (pttGeneration == gen) {
                    pttReleaseJob = job
                } else {
                    job.cancel()
                }
            }
        }
    }

    fun setHardwarePttEnabled(enabled: Boolean) {
        val prev = isHardwarePttEnabled
        isHardwarePttEnabled = enabled
        if (prev && !enabled && pttOverride) {
            setPttOverride(false)
        }
        if (prev != enabled) {
            onHardwarePttEnabledChanged?.invoke(enabled)
        }
        RvLog.vox("hardware_ptt_enabled=$enabled")
    }

    fun setHybridVoxMode(enabled: Boolean) {
        isHybridVoxMode = enabled
        RvLog.vox("hybrid_vox_mode=$enabled")
    }

    fun setVoxEnabled(enabled: Boolean) {
        var clearedPtt = false
        synchronized(pttLock) {
            voxSuspendedByPtt = false
            voxEnabled = enabled
            if (enabled && (pttOverride || pttReleasePending || pttReleaseJob != null)) {
                pttGeneration++
                pttReleasePending = false
                pttReleaseJob?.cancel()
                pttReleaseJob = null
                if (pttOverride) {
                    pttOverride = false
                    clearedPtt = true
                }
            }
        }
        if (clearedPtt) {
            onPttOverrideCleared?.invoke()
            closeMic()
        } else if (!enabled && !pttOverride) {
            closeMic()
        }
    }

    @Volatile private var userOpenRatioOffset: Float = 0f
    @Volatile private var routeOpenRatio: Float = VoxDetector.DEFAULT_OPEN_RATIO

    private fun applyCombinedOpenRatio() {
        detector.openRatio = (routeOpenRatio + userOpenRatioOffset).coerceIn(2.35f, 5.2f)
    }

    fun setSensitivity(sensitivity: Float) {
        val s = sensitivity.coerceIn(0f, 1f)
        val ratioFromSensitivity = 3.85f - 1.8f * s
        userOpenRatioOffset = ratioFromSensitivity - VoxDetector.DEFAULT_OPEN_RATIO
        detector.minOpenThreshold = (1350f - 1050f * s).coerceIn(450f, 1350f)
        applyCombinedOpenRatio()
    }

    fun setOpenRatio(ratio: Float) {
        routeOpenRatio = ratio.coerceIn(2.35f, 5.2f)
        applyCombinedOpenRatio()
    }

    fun updateSpeed(speedMps: Float) {
        detector.setSpeedKmh(speedMps * 3.6f)
    }

    @Volatile private var micOpenedAtMs: Long = 0L

    private fun openMic(isFromVox: Boolean = false) {
        if (_isMicOpen.value) return
        // Release competing own AudioRecord BEFORE opening WebRTC TX gate so Android AudioPolicy
        // never silences LiveKit's VOICE_COMMUNICATION AudioRecord to all zeros.
        if (audioRecord != null) {
            stopOwnAudioRecord()
        }
        val preRoll = if (isFromVox) flushPreRollFrames() else {
            clearPreRoll()
            emptyList()
        }
        val now = System.currentTimeMillis()
        micOpenedAtMs = now
        _isMicOpen.value = true
        lastTxFrameTime = now
        if (preRoll.isNotEmpty()) {
            onPreRollFrames?.invoke(preRoll)
        }
        onMicStateChange?.invoke(true)
    }

    private fun closeMic() {
        if (!_isMicOpen.value) return
        _isMicOpen.value = false
        micOpenedAtMs = 0L
        detector.resetAttack()
        onMicStateChange?.invoke(false)
        if (isRunning && evaluator.activePath == "own" && audioRecord == null && !evaluator.isAdmAlive()) {
            startOwnAudioRecord()
        }
    }

    fun resetForNewSession() {
        stop()
        pttOverride = false
        lastRoutedInputDeviceId = null
        detector.setFloor(detector.cfg.initialFloor)
        detector.onPttRelease(0L)
        evaluator.reset()
        _isMicOpen.value = false
        _noiseFloor.value = detector.floor
        _currentAmplitude.value = 0f
    }

    fun restartVox() {
        val now = System.currentTimeMillis()
        if (now - lastRestartTime < 10000L) {
            updatePreferredDevice()
            return
        }
        lastRestartTime = now
        updatePreferredDevice()
        if (evaluator.activePath == "own" && (audioRecord == null || audioRecord?.state != AudioRecord.STATE_INITIALIZED)) {
            startOwnAudioRecord()
        }
    }

    open fun updatePreferredDevice() {
        val record = audioRecord ?: return
        preferCommunicationInput(record)
    }

    private var lastRoutedInputDeviceId: Int? = null

    private fun preferCommunicationInput(record: AudioRecord) {
        val am = audioManager ?: return
        try {
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val wantedType: Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (am.communicationDevice?.type) {
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioDeviceInfo.TYPE_BLE_HEADSET
                    AudioDeviceInfo.TYPE_WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
                    AudioDeviceInfo.TYPE_USB_HEADSET -> AudioDeviceInfo.TYPE_USB_HEADSET
                    else -> null
                }
            } else {
                @Suppress("DEPRECATION")
                when {
                    am.isBluetoothScoOn -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    am.isWiredHeadsetOn -> AudioDeviceInfo.TYPE_WIRED_HEADSET
                    else -> null
                }
            }
            val target = wantedType?.let { t -> inputs.firstOrNull { it.type == t } }
            val targetId = target?.id
            if (targetId != null && targetId == lastRoutedInputDeviceId) {
                return // Route has not changed; avoid tearing down and recreating capture
            }
            lastRoutedInputDeviceId = targetId
            if (target != null) {
                record.setPreferredDevice(target)
            } else {
                record.setPreferredDevice(null)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                audioDeviceRouter.onInputRoutingChanged(record.routedDevice)
            }
        } catch (e: Exception) {
            Log.w(TAG, "setPreferredDevice failed: ${e.message}")
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun calibrateNoiseFloor(record: AudioRecord, frame: ShortArray) {
        // No-op: NoiseFloorTracker adapts continuously without blocking record reads
    }
}
