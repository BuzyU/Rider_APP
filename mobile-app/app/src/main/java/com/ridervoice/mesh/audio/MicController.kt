package com.ridervoice.mesh.audio

import com.ridervoice.audio.VoxDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class MicInputs(
    val audioEnabled: Boolean,
    val micToggleOn: Boolean,
    val pttHeld: Boolean,
    val voxEnabled: Boolean,
    val voxArmed: Boolean,
    val userMuted: Boolean = false
)

object MicRules {
    fun captureWanted(i: MicInputs): Boolean =
        i.audioEnabled && (i.pttHeld || (!i.userMuted && (i.micToggleOn || i.voxEnabled)))

    fun transmit(i: MicInputs): Boolean =
        i.audioEnabled && (i.pttHeld || (!i.userMuted && (i.micToggleOn || (i.voxEnabled && i.voxArmed))))
}

interface MicController {
    val micToggleOn: StateFlow<Boolean>
    val pttHeld: StateFlow<Boolean>
    val voxEnabled: StateFlow<Boolean>
    val voxArmed: StateFlow<Boolean>
    val userMuted: StateFlow<Boolean>
        get() = DEFAULT_FALSE
    val noiseFloor: StateFlow<Float>
        get() = DEFAULT_FLOOR
    val howlingAlert: StateFlow<Long>
        get() = DEFAULT_ZERO_LONG
    var onPreRollFrames: ((List<ByteArray>) -> Unit)?
        get() = null
        set(_) {}
    fun popPreRollFrames(): List<ByteArray> = emptyList()
    fun setMicToggled(on: Boolean)
    fun toggleMic()                       // helmet key
    fun setPttPressed(pressed: Boolean)
    fun setVoxEnabled(enabled: Boolean)   // default false
    fun setVoxArmed(armed: Boolean)
    fun setUserMuted(muted: Boolean) {}
    fun setSensitivity(sensitivity: Float) {}
    fun setOpenRatio(ratio: Float) {}
    fun setHybridVoxMode(enabled: Boolean) {}
    fun setSpeedKmh(kmh: Float) {}
    fun setRemotePlaybackActive(active: Boolean, nowMs: Long = System.currentTimeMillis()) {}
    fun setLocalCueActive(active: Boolean, nowMs: Long = System.currentTimeMillis()) {}
    fun setSpeakerRoute(speaker: Boolean) {}
    fun shouldTransmitPcmFrame(pcm: ByteArray, nowMs: Long = System.currentTimeMillis()): Boolean
    fun reset(resetVoxPreference: Boolean = false) // called from transport.stop()
    fun close() {}

    companion object {
        private val DEFAULT_FALSE = MutableStateFlow(false)
        private val DEFAULT_FLOOR = MutableStateFlow(200f)
        private val DEFAULT_ZERO_LONG = MutableStateFlow(0L)
    }
}

class MicControllerImpl(
    private val audioEnabled: () -> Boolean,
    private val applyCapture: suspend (Boolean) -> Unit,    // transport-internal start/stop of AudioRecord
    private val voxDetector: VoxDetector = VoxDetector(),
    private val scope: CoroutineScope,
    initialVoxEnabled: Boolean = false,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : MicController {
    private val _toggle = MutableStateFlow(false)
    override val micToggleOn: StateFlow<Boolean> = _toggle.asStateFlow()

    private val _ptt = MutableStateFlow(false)
    override val pttHeld: StateFlow<Boolean> = _ptt.asStateFlow()

    private val _vox = MutableStateFlow(initialVoxEnabled)
    override val voxEnabled: StateFlow<Boolean> = _vox.asStateFlow()

    private val _armed = MutableStateFlow(false)
    override val voxArmed: StateFlow<Boolean> = _armed.asStateFlow()

    private val _userMuted = MutableStateFlow(false)
    override val userMuted: StateFlow<Boolean> = _userMuted.asStateFlow()

    private val _noiseFloor = MutableStateFlow(voxDetector.floor)
    override val noiseFloor: StateFlow<Float> = _noiseFloor.asStateFlow()

    private val _howlingAlert = MutableStateFlow(0L)
    override val howlingAlert: StateFlow<Long> = _howlingAlert.asStateFlow()

    @Volatile private var pttHangoverUntilMs: Long = 0L
    @Volatile private var lastFrameNowMs: Long = 0L
    @Volatile var isHybridVoxMode: Boolean = true
        private set
    @Volatile private var voxSuspendedByPtt: Boolean = false

    init {
        voxDetector.onHowlingDetected = { ts ->
            _howlingAlert.value = ts
            _armed.value = false
        }
    }

    @Volatile private var routeOpenRatio: Float = voxDetector.cfg.openRatio
    @Volatile private var userOpenRatioOffset: Float = 0f

    private fun applyCombinedOpenRatio() {
        voxDetector.openRatio = (routeOpenRatio + userOpenRatioOffset).coerceIn(2.35f, 5.2f)
    }

    override var onPreRollFrames: ((List<ByteArray>) -> Unit)? = null
    private val preRollBuffer = ArrayDeque<ByteArray>(4)
    private val preRollOutputQueue = mutableListOf<ByteArray>()

    override fun popPreRollFrames(): List<ByteArray> {
        val result = preRollOutputQueue.toList()
        preRollOutputQueue.clear()
        return result
    }

    // CONFLATED: only the latest desired capture state matters, and order is preserved.
    private val desired = Channel<Boolean>(Channel.CONFLATED)
    @Volatile private var consumerStarted = false
    private val startLock = Any()

    private fun ensureConsumerStarted() {
        if (!consumerStarted) {
            synchronized(startLock) {
                if (!consumerStarted) {
                    consumerStarted = true
                    scope.launch {
                        for (want in desired) {
                            applyCapture(want)
                        }
                    }
                }
            }
        }
    }

    private fun inputs() = MicInputs(
        audioEnabled = audioEnabled(),
        micToggleOn = _toggle.value,
        pttHeld = _ptt.value,
        voxEnabled = _vox.value,
        voxArmed = _armed.value,
        userMuted = _userMuted.value
    )

    private fun publish() {
        ensureConsumerStarted()
        desired.trySend(MicRules.captureWanted(inputs()))
    }

    override fun setMicToggled(on: Boolean) {
        _toggle.value = on
        if (on) _userMuted.value = false
        publish()
    }

    override fun toggleMic() {
        val next = !_toggle.value
        _toggle.value = next
        if (next) _userMuted.value = false
        publish()
    }

    override fun setPttPressed(pressed: Boolean) {
        val wasPressed = _ptt.value
        _ptt.value = pressed
        if (pressed) {
            pttHangoverUntilMs = 0L
            if (!wasPressed && !isHybridVoxMode && _vox.value) {
                voxSuspendedByPtt = true
                _vox.value = false
                _armed.value = false
            }
        } else if (wasPressed) {
            if (voxSuspendedByPtt) {
                voxSuspendedByPtt = false
                _vox.value = true
            }
            val now = if (lastFrameNowMs > 0L) lastFrameNowMs else clock()
            val hangoverMs = if (com.ridervoice.mesh.FeatureFlags.OFFLINE_PTT_HANGOVER_ENABLED) {
                com.ridervoice.mesh.FeatureFlags.OFFLINE_PTT_HANGOVER_MS.coerceAtLeast(0L)
            } else {
                0L
            }
            pttHangoverUntilMs = if (hangoverMs > 0L) now + hangoverMs else 0L
            voxDetector.onPttRelease(now)
        }
        publish()
    }

    override fun setHybridVoxMode(enabled: Boolean) {
        isHybridVoxMode = enabled
        if (enabled && voxSuspendedByPtt) {
            voxSuspendedByPtt = false
            _vox.value = true
            publish()
        }
    }

    override fun setVoxEnabled(enabled: Boolean) {
        voxSuspendedByPtt = false
        _vox.value = enabled
        if (!enabled) _armed.value = false
        publish()
    }

    override fun setVoxArmed(armed: Boolean) {
        _armed.value = armed
        publish()
    }

    override fun setUserMuted(muted: Boolean) {
        _userMuted.value = muted
        if (muted) {
            _toggle.value = false
            _armed.value = false
            pttHangoverUntilMs = 0L
            preRollBuffer.clear()
        }
        publish()
    }

    override fun setSensitivity(sensitivity: Float) {
        val s = sensitivity.coerceIn(0f, 1f)
        val ratioFromSensitivity = 3.85f - 1.8f * s
        userOpenRatioOffset = ratioFromSensitivity - voxDetector.cfg.openRatio
        voxDetector.minOpenThreshold = (1350f - 1050f * s).coerceIn(450f, 1350f)
        applyCombinedOpenRatio()
    }

    override fun setOpenRatio(ratio: Float) {
        routeOpenRatio = ratio.coerceIn(2.35f, 5.2f)
        applyCombinedOpenRatio()
    }

    override fun setSpeedKmh(kmh: Float) {
        voxDetector.setSpeedKmh(kmh)
    }

    override fun setRemotePlaybackActive(active: Boolean, nowMs: Long) {
        voxDetector.setRemotePlaybackActive(active, nowMs)
    }

    override fun setLocalCueActive(active: Boolean, nowMs: Long) {
        voxDetector.setLocalCueActive(active, nowMs)
    }

    override fun setSpeakerRoute(speaker: Boolean) {
        voxDetector.setSpeakerRoute(speaker)
    }

    @Synchronized
    override fun shouldTransmitPcmFrame(pcm: ByteArray, nowMs: Long): Boolean {
        lastFrameNowMs = nowMs
        if (_ptt.value) {
            preRollBuffer.clear()
            return true
        }
        if (pttHangoverUntilMs > 0L) {
            if (nowMs < pttHangoverUntilMs && audioEnabled()) {
                preRollBuffer.clear()
                return true
            }
            pttHangoverUntilMs = 0L
        }
        if (_userMuted.value) {
            _armed.value = false
            preRollBuffer.clear()
            return false
        }
        if (_toggle.value) {
            preRollBuffer.clear()
            return true
        }
        if (!_vox.value) {
            preRollBuffer.clear()
            return false
        }
        val shorts = ShortArray(pcm.size / 2)
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        val wasArmed = _armed.value
        when (voxDetector.onFrame(shorts, 16_000, nowMs, wasArmed)) {
            VoxDetector.Decision.OPEN -> {
                _armed.value = true
                if (!wasArmed) {
                    val preRoll = preRollBuffer.toList()
                    preRollBuffer.clear()
                    if (preRoll.isNotEmpty()) {
                        // Bound preRollOutputQueue to the latest talkspurt (prevents unbounded PCM memory leak)
                        preRollOutputQueue.clear()
                        preRollOutputQueue.addAll(preRoll)
                        onPreRollFrames?.invoke(preRoll)
                    }
                }
            }
            VoxDetector.Decision.CLOSE -> {
                _armed.value = false
            }
            VoxDetector.Decision.NONE -> Unit
        }
        _noiseFloor.value = voxDetector.floor
        if (!_armed.value) {
            // Retain up to 4 pre-roll frames while gate is closed
            if (preRollBuffer.size >= 4) {
                preRollBuffer.removeFirst()
            }
            preRollBuffer.addLast(pcm.copyOf())
        }
        return MicRules.transmit(inputs())
    }

    override fun reset(resetVoxPreference: Boolean) {
        _toggle.value = false
        _ptt.value = false
        _userMuted.value = false
        pttHangoverUntilMs = 0L
        lastFrameNowMs = 0L
        if (resetVoxPreference) {
            _vox.value = false
        }
        _armed.value = false
        voxDetector.setFloor(voxDetector.cfg.initialFloor)
        voxDetector.onPttRelease(0L)
        _noiseFloor.value = voxDetector.floor
        preRollBuffer.clear()
        preRollOutputQueue.clear()
        publish()
    }

    override fun close() {
        desired.close()
    }
}
