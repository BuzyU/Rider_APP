package com.ridervoice.audio

data class VoxConfig(
    val analysisMs: Int = 20,
    val attackMs: Int = 60,
    val holdMs: Int = 900,
    val openRatio: Float = 3.0f,
    val closeRatio: Float = 1.8f,
    val minFloor: Float = 120f,
    val maxFloor: Float = 4000f,
    val initialFloor: Float = 800f,
    val floorWindowMs: Int = 5000,
    val floorPercentile: Float = 0.2f,
    val floorUpTauMs: Int = 2500,
    val floorDownTauMs: Int = 500,
    val maxOpenWithoutSpeechMs: Int = 8000,
    val hpCutoffHz: Float = 130f,
    val lpCutoffHz: Float = 0f,
    val minOpenThreshold: Float = 0f,
    val enableSpectralVad: Boolean = false,
    val enableHowlingGuard: Boolean = false,
    val playbackGuardEchoTailMs: Long = 150L,
    val playbackGuardSpeakerMultiplier: Float = 1.75f,
    val playbackGuardHeadsetMultiplier: Float = 1.35f,
    val howlingSustainedMs: Long = 600L,
    val howlingCooldownMs: Long = 2000L,
    val maxCombinedThresholdMultiplier: Float = 2.5f
)

class NoiseFloorTracker(private val cfg: VoxConfig) {
    private val cap = cfg.floorWindowMs / cfg.analysisMs
    private val ring = FloatArray(cap)
    private var n = 0
    private var i = 0
    private var target = cfg.initialFloor
    var floor = cfg.initialFloor
        private set
    private var accumMs = 0
    private var accumWeightedSum = 0.0
    private var elapsedSinceSortMs = 0

    fun update(rms: Float, frameDurationMs: Int = cfg.analysisMs): Float {
        // Skip only true digital-mute zero buffers (< 1 RMS); allow HW-NS quiet frames (1..10 RMS)
        // so noise floor converges cleanly down to minFloor instead of freezing at initialFloor.
        if (!rms.isFinite() || rms < 1f) return floor
        val dt = frameDurationMs.coerceAtLeast(1)
        accumWeightedSum += rms.toDouble() * dt
        accumMs += dt
        if (accumMs >= cfg.analysisMs) {
            val binnedRms = (accumWeightedSum / accumMs).toFloat()
            ring[i] = binnedRms
            i = (i + 1) % cap
            if (n < cap) n++
            elapsedSinceSortMs += accumMs
            if (elapsedSinceSortMs >= 200) { // every 200 ms regardless of 10ms or 20ms input frames
                elapsedSinceSortMs = 0
                val c = ring.copyOf(n)
                c.sort()
                target = c[(n * cfg.floorPercentile).toInt().coerceIn(0, n - 1)].coerceIn(cfg.minFloor, cfg.maxFloor)
            }
            val tau = if (target > floor) cfg.floorUpTauMs else cfg.floorDownTauMs
            floor += (target - floor) * (1f - kotlin.math.exp(-accumMs / tau.toFloat()))
            accumMs = 0
            accumWeightedSum = 0.0
        }
        return floor
    }

    fun setFloor(value: Float) {
        floor = value.coerceIn(cfg.minFloor, cfg.maxFloor)
        target = floor
        accumMs = 0
        accumWeightedSum = 0.0
    }
}

class BiquadHighPass(private val cutoffHz: Float = 130f, private val q: Float = 0.707f) {
    private var sampleRate = 0
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    fun updateSampleRate(rate: Int) {
        if (rate < 1000 || rate == sampleRate) return
        sampleRate = rate
        reset()
        val w0 = 2.0 * Math.PI * cutoffHz / sampleRate
        val alpha = Math.sin(w0) / (2.0 * q)
        val c = Math.cos(w0)
        val a0 = 1.0 + alpha
        b0 = (((1.0 + c) / 2.0) / a0).toFloat()
        b1 = ((-(1.0 + c)) / a0).toFloat()
        b2 = (((1.0 + c) / 2.0) / a0).toFloat()
        a1 = ((-2.0 * c) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
        com.ridervoice.utils.RvLog.vox("path=filter rate=$sampleRate fc=$cutoffHz")
    }

    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
    }

    fun process(frame: ShortArray, count: Int): Float {
        if (count <= 0) return 0f
        var sum = 0.0
        for (i in 0 until count) {
            val x = frame[i].toFloat()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x
            y2 = y1; y1 = y
            sum += y.toDouble() * y.toDouble()
        }
        return Math.sqrt(sum / count).toFloat()
    }

    fun processSample(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x
        y2 = y1; y1 = y
        return y
    }
}

class BiquadLowPass(private val cutoffHz: Float = 3400f, private val q: Float = 0.707f) {
    private var sampleRate = 0
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    fun updateSampleRate(rate: Int) {
        if (rate < 1000 || rate == sampleRate) return
        sampleRate = rate
        reset()
        val clampedCutoff = cutoffHz.toDouble().coerceIn(200.0, sampleRate * 0.45)
        val w0 = 2.0 * Math.PI * clampedCutoff / sampleRate
        val alpha = Math.sin(w0) / (2.0 * q)
        val c = Math.cos(w0)
        val a0 = 1.0 + alpha
        b0 = (((1.0 - c) / 2.0) / a0).toFloat()
        b1 = ((1.0 - c) / a0).toFloat()
        b2 = (((1.0 - c) / 2.0) / a0).toFloat()
        a1 = ((-2.0 * c) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    fun reset() {
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
    }

    fun processSample(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x
        y2 = y1; y1 = y
        return y
    }
}

/**
 * Pure-Kotlin, zero-dependency spectral and pitch voice activity classifier.
 * Separates human vocal energy (300-3400 Hz + 85-350 Hz pitch periodicity) from
 * motorcycle engine rumble (< 250 Hz) and broadband helmet wind noise (> 4 kHz / aperiodic).
 */
data class SpectralFeatures(
    val speechBandRatio: Float,
    val lowBandRatio: Float,
    val highBandRatio: Float,
    val pitchPeriodicity: Float,
    val zcr: Float,
    val isSpeechLike: Boolean
)

/**
 * Not thread-safe on its own (reuses a scratch buffer to stay allocation-free on the audio thread);
 * callers must serialize access (e.g., via [VoxDetector]'s `@Synchronized` methods).
 */
class SpectralVoiceClassifier {
    companion object {
        private const val FFT_SIZE = 256
        private val BIT_REV = IntArray(FFT_SIZE) { i ->
            var x = i
            var r = 0
            for (b in 0 until 8) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            r
        }
        private val COS_TABLE = DoubleArray(FFT_SIZE / 2) { k ->
            kotlin.math.cos(-2.0 * Math.PI * k / FFT_SIZE)
        }
        private val SIN_TABLE = DoubleArray(FFT_SIZE / 2) { k ->
            kotlin.math.sin(-2.0 * Math.PI * k / FFT_SIZE)
        }
        private val HANN_256 = DoubleArray(FFT_SIZE) { i ->
            0.5 * (1.0 - kotlin.math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1)))
        }
    }

    // Rolling 30 ms ring buffer at ~16 kHz (480 samples) so 10 ms online ADM frames accumulate
    // enough history to detect full human male+female pitch range (85..350 Hz) without waiting on first call.
    private val ringCap = 480
    private val ringBuf = DoubleArray(ringCap)
    private var ringWrite = 0
    private var ringFilled = 0
    private var lastEffRate = 0.0
    private var lastPushMs = -1L
    private var scratch = DoubleArray(0)
    private val fftRe = DoubleArray(FFT_SIZE)
    private val fftIm = DoubleArray(FFT_SIZE)

    private fun ensureScratch(n: Int): DoubleArray {
        if (scratch.size < n) scratch = DoubleArray(n)
        return scratch
    }

    fun reset() {
        ringWrite = 0
        ringFilled = 0
        lastPushMs = -1L
    }

    /** Continuously feeds short (< 240 decimated sample) frames into the rolling window so speech onset never splices stale noise. */
    fun pushShortFrame(frame: ShortArray, count: Int, sampleRate: Int, nowMs: Long = -1L) {
        if (count < 32 || sampleRate <= 0) return
        val step = (sampleRate / 16000).coerceAtLeast(1)
        val effRate = sampleRate.toDouble() / step
        val frameN = count / step
        if (frameN < 32 || frameN >= 240) return
        if (effRate != lastEffRate || (nowMs >= 0L && lastPushMs >= 0L && (nowMs - lastPushMs) > 60L)) {
            lastEffRate = effRate
            ringWrite = 0
            ringFilled = 0
        }
        if (nowMs >= 0L) lastPushMs = nowMs
        var idx = 0
        val invStep = 1.0 / step
        for (k in 0 until frameN) {
            val s = if (step == 1) {
                frame[k].toDouble()
            } else {
                var acc = 0.0
                for (j in 0 until step) acc += frame[idx + j].toDouble()
                idx += step
                acc * invStep
            }
            ringBuf[ringWrite] = s
            ringWrite = (ringWrite + 1) % ringCap
            if (ringFilled < ringCap) ringFilled++
        }
    }

    fun analyze(frame: ShortArray, count: Int, sampleRate: Int, nowMs: Long = -1L, alreadyPushed: Boolean = false): SpectralFeatures {
        if (count < 32 || sampleRate <= 0) {
            return SpectralFeatures(0f, 0f, 0f, 0f, 0f, false)
        }
        val step = (sampleRate / 16000).coerceAtLeast(1)
        val effRate = sampleRate.toDouble() / step
        val frameN = count / step
        if (frameN < 32) return SpectralFeatures(0f, 0f, 0f, 0f, 0f, false)

        // Boxcar anti-aliasing average before decimation when step > 1 (e.g. 48 kHz -> 16 kHz).
        // When a short frame (< 240 decimated samples, e.g. 10 ms ADM) arrives, append into the
        // 30 ms rolling window so autocorrelation covers 85..350 Hz; longer frames (>= 240) analyze directly.
        val useRolling = frameN < 240
        val n: Int
        val x: DoubleArray
        var mean = 0.0
        if (useRolling) {
            if (!alreadyPushed) {
                pushShortFrame(frame, count, sampleRate, nowMs)
            }
            n = ringFilled
            if (n < 32) return SpectralFeatures(0f, 0f, 0f, 0f, 0f, false)
            x = ensureScratch(n)
            val start = (ringWrite - n + ringCap) % ringCap
            for (k in 0 until n) {
                val s = ringBuf[(start + k) % ringCap]
                x[k] = s
                mean += s
            }
        } else {
            n = frameN
            x = ensureScratch(n)
            var idx = 0
            if (step == 1) {
                for (k in 0 until n) {
                    val s = frame[k].toDouble()
                    x[k] = s
                    mean += s
                }
            } else {
                val invStep = 1.0 / step
                for (k in 0 until n) {
                    var acc = 0.0
                    for (j in 0 until step) acc += frame[idx + j].toDouble()
                    val s = acc * invStep
                    x[k] = s
                    mean += s
                    idx += step
                }
            }
        }
        mean /= n

        var zc = 0
        var prev = 0.0
        for (k in 0 until n) {
            val v = x[k] - mean
            x[k] = v
            if (k > 0 && ((v >= 0.0 && prev < 0.0) || (v < 0.0 && prev >= 0.0))) {
                zc++
            }
            prev = v
        }
        val zcr = zc.toFloat() / (n - 1).coerceAtLeast(1)

        // Full-coverage 256-point Hann-windowed radix-2 FFT (zero blind spots across speech formants 280..3400 Hz)
        val fftOffset = (n - FFT_SIZE).coerceAtLeast(0)
        val fftCount = n.coerceAtMost(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            val rev = BIT_REV[i]
            val sample = if (i < fftCount) {
                val win = if (fftCount == FFT_SIZE) {
                    HANN_256[i]
                } else {
                    0.5 * (1.0 - kotlin.math.cos(2.0 * Math.PI * i / (fftCount - 1).coerceAtLeast(1)))
                }
                x[fftOffset + i] * win
            } else {
                0.0
            }
            fftRe[rev] = sample
            fftIm[rev] = 0.0
        }
        var size = 2
        while (size <= FFT_SIZE) {
            val half = size ushr 1
            val tableStep = FFT_SIZE / size
            var startIdx = 0
            while (startIdx < FFT_SIZE) {
                var k = 0
                for (j in 0 until half) {
                    val wr = COS_TABLE[k]
                    val wi = SIN_TABLE[k]
                    val idx1 = startIdx + j
                    val idx2 = idx1 + half
                    val tr = wr * fftRe[idx2] - wi * fftIm[idx2]
                    val ti = wr * fftIm[idx2] + wi * fftRe[idx2]
                    fftRe[idx2] = fftRe[idx1] - tr
                    fftIm[idx2] = fftIm[idx1] - ti
                    fftRe[idx1] += tr
                    fftIm[idx1] += ti
                    k += tableStep
                }
                startIdx += size
            }
            size = size shl 1
        }

        val binHz = effRate / FFT_SIZE
        var lowPower = 0.0
        var lowBins = 0
        var speechPower = 0.0
        var speechBins = 0
        var speechPeak = 0.0
        var highPower = 0.0
        var highBins = 0
        for (k in 1 until FFT_SIZE / 2) {
            val freq = k * binHz
            val magSq = fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]
            when {
                freq in 50.0..255.0 -> {
                    lowPower += magSq
                    lowBins++
                }
                freq in 255.0..3500.0 -> {
                    speechPower += magSq
                    speechBins++
                    if (magSq > speechPeak) speechPeak = magSq
                }
                freq in 3800.0..7800.0 -> {
                    highPower += magSq
                    highBins++
                }
            }
        }
        val total = (lowPower + speechPower + highPower).coerceAtLeast(1e-6)

        val speechRatio = (speechPower / total).toFloat()
        val lowRatio = (lowPower / total).toFloat()
        val highRatio = (highPower / total).toFloat()
        val lowMean = if (lowBins > 0) lowPower / lowBins else 0.0
        val speechMean = if (speechBins > 0) speechPower / speechBins else 0.0
        val highMean = if (highBins > 0) highPower / highBins else 0.0
        // Spectral peak-to-mean ratio in speech band: flat broadband wind/white/1-f noise has low crest (< 5.0),
        // while vocal formants and fricatives concentrate energy into distinct peaks.
        val speechSpectralCrest = if (speechMean > 1e-6) (speechPeak / speechMean).toFloat() else 0f

        // Decimated normalized autocorrelation over human pitch range (85..350 Hz)
        val pitchStep = 2
        val pitchRate = effRate / pitchStep
        val pn = n / pitchStep
        val minLag = (pitchRate / 350.0).toInt().coerceAtLeast(4)
        val maxLag = (pitchRate / 85.0).toInt().coerceAtMost(pn / 2)
        var maxPitchCorr = 0.0
        if (maxLag > minLag) {
            for (lag in minLag..maxLag step 2) {
                var num = 0.0
                var e1 = 0.0
                var e2 = 0.0
                var i = 0
                val limit = pn - lag
                while (i < limit) {
                    val a = x[i * pitchStep]
                    val b = x[(i + lag) * pitchStep]
                    num += a * b
                    e1 += a * a
                    e2 += b * b
                    i++
                }
                val denom = kotlin.math.sqrt(e1 * e2)
                if (denom > 1e-6) {
                    val corr = num / denom
                    if (corr > maxPitchCorr) maxPitchCorr = corr
                }
            }
        }
        val pitchPeriodicity = maxPitchCorr.toFloat().coerceIn(0f, 1f)

        // Decision rule:
        // 1. Reject dominant low-frequency engine rumble unless strong speech formants are also present
        // 2. Reject aperiodic broadband wind/1-f hiss (including 8 kHz BT SCO where highBins is small!)
        // 3. Accept voiced speech (pitch + speech band) or unvoiced speech fricatives/plosives (peaked speech band)
        val isEngineRumble = lowRatio > 0.68f && speechRatio < 0.32f
        val isFlatAperiodicNoise = pitchPeriodicity < 0.24f &&
            (speechSpectralCrest < 5.5f || highMean > speechMean * 0.45 || lowMean > speechMean * 2.0)
        val isBroadbandWind = pitchPeriodicity < 0.24f && (
            isFlatAperiodicNoise ||
                ((highRatio > 0.30f || zcr > 0.36f) && speechRatio < 0.55f)
            )
        val voicedSpeech = speechRatio >= 0.32f && pitchPeriodicity >= 0.28f && lowRatio <= 0.68f
        val unvoicedSpeech = speechRatio >= 0.54f &&
            lowRatio < 0.35f &&
            highRatio < 0.32f &&
            zcr in 0.04f..0.34f &&
            speechSpectralCrest >= 5.5f

        val speechLike = !isEngineRumble && !isBroadbandWind && (voicedSpeech || unvoicedSpeech)
        return SpectralFeatures(
            speechBandRatio = speechRatio,
            lowBandRatio = lowRatio,
            highBandRatio = highRatio,
            pitchPeriodicity = pitchPeriodicity,
            zcr = zcr,
            isSpeechLike = speechLike
        )
    }
}

/**
 * Pure-Kotlin narrowband acoustic feedback (howling) detector.
 * Detects sustained (> sustainedMs) high-Q sinusoidal feedback tones (500-4000 Hz)
 * by combining high feedback-band autocorrelation (> 0.86) with sinusoidal crest factor (1.15..1.80).
 * Not thread-safe on its own (reuses a scratch buffer); callers must serialize access.
 */
class HowlingDetector(private val sustainedMs: Long = 600L) {
    private var tonalAccumMs = 0L
    // Pre-allocated scratch buffer (zero per-frame heap allocation on audio thread)
    private var scratch = DoubleArray(0)

    private fun ensureScratch(n: Int): DoubleArray {
        if (scratch.size < n) scratch = DoubleArray(n)
        return scratch
    }

    fun reset() {
        tonalAccumMs = 0L
    }

    fun inspect(frame: ShortArray, count: Int, sampleRate: Int, frameDurationMs: Long): Boolean {
        if (count < 32 || sampleRate <= 0) {
            tonalAccumMs = 0L
            return false
        }
        val step = (sampleRate / 16000).coerceAtLeast(1)
        val effRate = sampleRate.toDouble() / step
        val n = count / step
        if (n < 32) return false

        val x = ensureScratch(n)
        var mean = 0.0
        var idx = 0
        if (step == 1) {
            for (k in 0 until n) {
                val s = frame[k].toDouble()
                x[k] = s
                mean += s
            }
        } else {
            val invStep = 1.0 / step
            for (k in 0 until n) {
                var acc = 0.0
                for (j in 0 until step) {
                    acc += frame[idx + j].toDouble()
                }
                val s = acc * invStep
                x[k] = s
                mean += s
                idx += step
            }
        }
        mean /= n

        var sumSq = 0.0
        var maxAbs = 0.0
        for (k in 0 until n) {
            val v = x[k] - mean
            x[k] = v
            sumSq += v * v
            val a = kotlin.math.abs(v)
            if (a > maxAbs) maxAbs = a
        }
        val rms = kotlin.math.sqrt(sumSq / n)
        if (rms < 300.0) {
            tonalAccumMs = (tonalAccumMs - frameDurationMs * 2).coerceAtLeast(0L)
            return false
        }
        val crestFactor = maxAbs / rms

        // Feedback howling frequencies: 500..4000 Hz -> lags effRate/4000 .. effRate/500
        val minLag = (effRate / 4000.0).toInt().coerceAtLeast(3)
        val maxLag = (effRate / 500.0).toInt().coerceAtMost(n / 2)
        var maxCorr = 0.0
        for (lag in minLag..maxLag) {
            var num = 0.0
            var e1 = 0.0
            var e2 = 0.0
            val limit = n - lag
            for (i in 0 until limit) {
                val a = x[i]
                val b = x[i + lag]
                num += a * b
                e1 += a * a
                e2 += b * b
            }
            val denom = kotlin.math.sqrt(e1 * e2)
            if (denom > 1e-6) {
                val corr = num / denom
                if (corr > maxCorr) maxCorr = corr
            }
        }

        val isTonalFeedback = maxCorr >= 0.86 && crestFactor in 1.15..1.85
        if (isTonalFeedback) {
            tonalAccumMs += frameDurationMs
            if (tonalAccumMs >= sustainedMs) {
                tonalAccumMs = 0L
                return true
            }
        } else {
            tonalAccumMs = (tonalAccumMs - frameDurationMs * 2).coerceAtLeast(0L)
        }
        return false
    }
}

class VoxDetector(
    val cfg: VoxConfig = VoxConfig(),
    initialSampleRate: Int = 16000
) {
    enum class Decision { NONE, OPEN, CLOSE }

    companion object {
        const val FRAME = 320
        const val CLOSE_RATIO = 1.8f
        const val ATTACK_FRAMES = 5
        const val HOLD_MS = 900L
        const val FLOOR_MIN = 120f
        const val FLOOR_MAX = 4000f
        const val DEFAULT_OPEN_RATIO = 3.0f
    }

    private val filter = BiquadHighPass(cfg.hpCutoffHz, 0.707f)
    private val lpFilter = if (cfg.lpCutoffHz > 0f) BiquadLowPass(cfg.lpCutoffHz) else null
    private val floorTracker = NoiseFloorTracker(cfg)
    private val spectralClassifier = SpectralVoiceClassifier()
    private val howlingDetector = HowlingDetector(cfg.howlingSustainedMs)

    @Volatile var openRatio = cfg.openRatio
    @Volatile var minOpenThreshold = cfg.minOpenThreshold
    @Volatile var speedExtra = 1.0f
    @Volatile var remotePlaybackActive: Boolean = false
        private set
    @Volatile var localCueActive: Boolean = false
        private set
    @Volatile var isSpeakerRoute: Boolean = false
        private set
    @Volatile private var remotePlaybackStoppedAtMs: Long = 0L
    @Volatile private var localCueStoppedAtMs: Long = 0L
    @Volatile private var howlingCooldownUntilMs: Long = 0L
    var onHowlingDetected: ((Long) -> Unit)? = null
    @Volatile var lastSpectralFeatures: SpectralFeatures? = null
        private set
    @Volatile var howlingTriggerCount: Int = 0
        private set

    val floor: Float get() = floorTracker.floor

    private var attackAccumMs = 0L
    private var lastSpeechTime = 0L
    private var openStartTime = 0L
    private var talkspurtOpenedAt = 0L
    private var highestRmsDuringOpen = 0f
    private var silenceRunStartMs = -1L
    private var currentTalkspurtLongestSilenceMs = 0L
    var lastTalkspurtLongestSilenceMs = 0L
        private set

    // Rolling 1-second envelope spread to distinguish modulated continuous speech from steady noise step-up
    private var envWindowStartMs = 0L
    private var envMinRms = Float.MAX_VALUE
    private var envMaxRms = 0f
    private var isUnmodulatedHighNoise = false
    private var consecutiveFlatWindows = 0

    init {
        filter.updateSampleRate(initialSampleRate)
        lpFilter?.updateSampleRate(initialSampleRate)
    }

    val openThreshold: Float get() = maxOf(minOpenThreshold, floor * openRatio) * speedExtra
    val closeThreshold: Float get() = floor * cfg.closeRatio * speedExtra

    private fun isInPlaybackGuard(now: Long): Boolean {
        if (!com.ridervoice.mesh.FeatureFlags.VOX_PLAYBACK_FEEDBACK_GUARD_ENABLED) return false
        val inRemoteGuard = remotePlaybackActive ||
            (remotePlaybackStoppedAtMs > 0L && now >= remotePlaybackStoppedAtMs &&
                (now - remotePlaybackStoppedAtMs) < cfg.playbackGuardEchoTailMs)
        val inLocalCueGuard = localCueActive ||
            (localCueStoppedAtMs > 0L && now >= localCueStoppedAtMs &&
                (now - localCueStoppedAtMs) < cfg.playbackGuardEchoTailMs)
        return inRemoteGuard || inLocalCueGuard
    }

    fun effectiveOpenThreshold(now: Long): Float {
        val baseBeforeSpeed = maxOf(minOpenThreshold, floor * openRatio)
        val combinedMult = if (isInPlaybackGuard(now)) {
            val guardMult = if (isSpeakerRoute) cfg.playbackGuardSpeakerMultiplier else cfg.playbackGuardHeadsetMultiplier
            (speedExtra * guardMult).coerceAtMost(cfg.maxCombinedThresholdMultiplier)
        } else {
            speedExtra
        }
        return baseBeforeSpeed * combinedMult
    }

    @Synchronized
    fun setRemotePlaybackActive(active: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (remotePlaybackActive && !active) {
            remotePlaybackStoppedAtMs = nowMs
        } else if (active) {
            remotePlaybackStoppedAtMs = 0L
        }
        remotePlaybackActive = active
    }

    @Synchronized
    fun setLocalCueActive(active: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (localCueActive && !active) {
            localCueStoppedAtMs = nowMs
        } else if (active) {
            localCueStoppedAtMs = 0L
        }
        localCueActive = active
    }

    fun setSpeakerRoute(speaker: Boolean) {
        isSpeakerRoute = speaker
    }

    fun setSpeedKmh(kmh: Float) {
        speedExtra = when {
            kmh <= 40f -> 1.0f
            kmh >= 120f -> 1.4f
            else -> 1.0f + 0.4f * ((kmh - 40f) / 80f)
        }
    }

    @Synchronized
    fun rms(frame: ShortArray, count: Int, sampleRate: Int = 16000): Float {
        if (count <= 0) return 0f
        filter.updateSampleRate(sampleRate)
        val lp = lpFilter
        if (lp == null) {
            return filter.process(frame, count)
        }
        lp.updateSampleRate(sampleRate)
        var sum = 0.0
        for (i in 0 until count) {
            val hpOut = filter.processSample(frame[i].toFloat())
            val bpOut = lp.processSample(hpOut)
            sum += bpOut.toDouble() * bpOut.toDouble()
        }
        return Math.sqrt(sum / count).toFloat()
    }

    @Synchronized
    fun updateFloor(rms: Float, frameDurationMs: Int = cfg.analysisMs) {
        floorTracker.update(rms, frameDurationMs)
    }

    @Synchronized
    fun setFloor(value: Float) {
        floorTracker.setFloor(value)
    }

    private var wasBelowClose = false

    @Synchronized
    fun evaluate(
        rms: Float,
        now: Long,
        isOpen: Boolean,
        frameDurationMs: Long = cfg.analysisMs.toLong(),
        speechLike: Boolean = true
    ): Decision {
        val effOpenThr = effectiveOpenThreshold(now)
        if (!isOpen) {
            // A local spoken announcement has the same spectral characteristics as speech.
            // Keep a closed speakerphone gate closed through its echo tail. PTT bypasses VOX.
            val localEcho = isSpeakerRoute && (localCueActive ||
                (localCueStoppedAtMs > 0 && now - localCueStoppedAtMs in 0 until cfg.playbackGuardEchoTailMs))
            if (localEcho || now < howlingCooldownUntilMs) {
                attackAccumMs = 0L
                return Decision.NONE
            }
            if (rms < closeThreshold) {
                isUnmodulatedHighNoise = false
                consecutiveFlatWindows = 0
            }
            if (rms >= effOpenThr && speechLike) {
                attackAccumMs += frameDurationMs
                if (attackAccumMs >= cfg.attackMs) {
                    lastSpeechTime = now
                    openStartTime = now
                    talkspurtOpenedAt = now
                    wasBelowClose = false
                    highestRmsDuringOpen = rms
                    silenceRunStartMs = -1L
                    currentTalkspurtLongestSilenceMs = 0L
                    envWindowStartMs = now
                    envMinRms = rms
                    envMaxRms = rms
                    isUnmodulatedHighNoise = false
                    consecutiveFlatWindows = 0
                    attackAccumMs = 0L
                    howlingDetector.reset()
                    com.ridervoice.utils.RvLog.vox("open floor=$floor thr=$effOpenThr speed=$speedExtra")
                    com.ridervoice.utils.RvLog.recordGateOpen(floor, effOpenThr, speedExtra)
                    return Decision.OPEN
                }
            } else {
                // Decay attack gradually on brief single-frame dips (consonants/plosives)
                // instead of wiping buildup to 0, while rejecting isolated clicks.
                attackAccumMs = (attackAccumMs - frameDurationMs).coerceAtLeast(0L)
            }
        } else {
            if (rms > highestRmsDuringOpen) {
                highestRmsDuringOpen = rms
            }

            // Envelope variation over 1-second windows separates modulated human speech from steady noise step-up
            if (rms < envMinRms) envMinRms = rms
            if (rms > envMaxRms) envMaxRms = rms
            if (now - envWindowStartMs >= 1000L) {
                val dynamicModulation = envMinRms <= 0f || (envMaxRms / envMinRms) >= 1.25f
                if (dynamicModulation && envMaxRms >= openThreshold) {
                    openStartTime = now
                    isUnmodulatedHighNoise = false
                    consecutiveFlatWindows = 0
                } else if (envMinRms >= closeThreshold) {
                    consecutiveFlatWindows++
                    if (consecutiveFlatWindows >= 2) {
                        isUnmodulatedHighNoise = true
                    }
                }
                envWindowStartMs = now
                envMinRms = rms
                envMaxRms = rms
            }

            if (rms >= closeThreshold) {
                if (silenceRunStartMs >= 0L) {
                    val gap = (now - silenceRunStartMs).coerceAtLeast(0L)
                    if (gap > currentTalkspurtLongestSilenceMs) {
                        currentTalkspurtLongestSilenceMs = gap
                    }
                    silenceRunStartMs = -1L
                }
                if (wasBelowClose) {
                    openStartTime = now
                    wasBelowClose = false
                }
                lastSpeechTime = now
            } else {
                wasBelowClose = true
                if (silenceRunStartMs < 0L) silenceRunStartMs = now
                val holdElapsed = (now - lastSpeechTime).coerceAtLeast(0L)
                if (holdElapsed > currentTalkspurtLongestSilenceMs) {
                    currentTalkspurtLongestSilenceMs = holdElapsed
                }
                if (holdElapsed >= cfg.holdMs) {
                    lastTalkspurtLongestSilenceMs = currentTalkspurtLongestSilenceMs
                    howlingDetector.reset()
                    com.ridervoice.utils.RvLog.vox("close floor=$floor thr=$closeThreshold hold=$holdElapsed longestSilence=$currentTalkspurtLongestSilenceMs")
                    com.ridervoice.utils.RvLog.recordGateClose(
                        reason = "hold_expiry",
                        floor = floor,
                        threshold = closeThreshold,
                        durationMs = (now - talkspurtOpenedAt).coerceAtLeast(0L),
                        longestSilenceMs = currentTalkspurtLongestSilenceMs
                    )
                    return Decision.CLOSE
                }
            }

            // Max open guard: if OPEN continuously without modulation or inter-word dips for maxOpenWithoutSpeechMs, force close
            if (now - openStartTime >= cfg.maxOpenWithoutSpeechMs) {
                lastTalkspurtLongestSilenceMs = currentTalkspurtLongestSilenceMs
                howlingDetector.reset()
                com.ridervoice.utils.RvLog.vox("close max_open_guard=true floor=$floor longestSilence=$currentTalkspurtLongestSilenceMs")
                com.ridervoice.utils.RvLog.recordGateClose(
                    reason = "max_open_guard",
                    floor = floor,
                    threshold = closeThreshold,
                    durationMs = (now - talkspurtOpenedAt).coerceAtLeast(0L),
                    longestSilenceMs = currentTalkspurtLongestSilenceMs
                )
                return Decision.CLOSE
            }
        }
        return Decision.NONE
    }

    /**
     * Full frame evaluation combining RMS envelope, optional spectral/pitch VAD (flag-gated),
     * and narrowband acoustic howling auto-mute guard.
     */
    @Synchronized
    fun evaluateWithFrame(
        pcm: ShortArray,
        count: Int,
        sampleRate: Int,
        rms: Float,
        nowMs: Long,
        isOpen: Boolean,
        frameDurationMs: Long = ((count * 1000L) / sampleRate.coerceAtLeast(1)).coerceAtLeast(1L)
    ): Decision {
        val useHowlingGuard = cfg.enableHowlingGuard || com.ridervoice.mesh.FeatureFlags.VOX_HOWLING_AUTO_MUTE_ENABLED
        if (isOpen && useHowlingGuard && rms >= closeThreshold) {
            if (howlingDetector.inspect(pcm, count, sampleRate, frameDurationMs)) {
                howlingTriggerCount++
                howlingCooldownUntilMs = nowMs + cfg.howlingCooldownMs
                attackAccumMs = 0L
                lastTalkspurtLongestSilenceMs = currentTalkspurtLongestSilenceMs
                com.ridervoice.utils.RvLog.vox("close howling_guard=true floor=$floor rms=$rms cooldownMs=${cfg.howlingCooldownMs}")
                com.ridervoice.utils.RvLog.recordGateClose(
                    reason = "howling_guard",
                    floor = floor,
                    threshold = closeThreshold,
                    durationMs = (nowMs - talkspurtOpenedAt).coerceAtLeast(0L),
                    longestSilenceMs = currentTalkspurtLongestSilenceMs
                )
                onHowlingDetected?.invoke(nowMs)
                return Decision.CLOSE
            }
        } else if (!isOpen) {
            howlingDetector.reset()
        }

        val useSpectral = cfg.enableSpectralVad || com.ridervoice.mesh.FeatureFlags.VOX_SPECTRAL_VAD_ENABLED
        val effOpenThr = effectiveOpenThreshold(nowMs)
        var effectiveRms = rms
        if (useSpectral && !isOpen) {
            // Keep rolling 30 ms window contiguous for short (< 240 decimated sample) ADM frames
            spectralClassifier.pushShortFrame(pcm, count, sampleRate, nowMs)
        }
        val speechLike = if (useSpectral && !isOpen && rms >= effOpenThr * 0.80f) {
            val feat = spectralClassifier.analyze(pcm, count, sampleRate, nowMs, alreadyPushed = true)
            lastSpectralFeatures = feat
            if (!feat.isSpeechLike) {
                // Non-speech high energy (wind gust / engine rev) at or above openThreshold can
                // safely adapt the noise floor (frames below openThreshold were already sampled by
                // maybeUpdateFloor), unless local/remote loudspeaker playback is active (echo bleed).
                if (rms >= openThreshold && !isUnmodulatedHighNoise && !isInPlaybackGuard(nowMs)) {
                    floorTracker.update(rms, frameDurationMs.toInt())
                }
                false
            } else {
                // Strong voiced pitch confirmation allows reliable opening down to 80% of base RMS threshold in wind
                if (rms < effOpenThr && feat.pitchPeriodicity >= 0.32f && feat.speechBandRatio >= 0.36f) {
                    effectiveRms = effOpenThr
                }
                true
            }
        } else {
            true
        }
        return evaluate(effectiveRms, nowMs, isOpen, frameDurationMs, speechLike = speechLike)
    }

    /**
     * Updates the adaptive noise floor when ambient noise is safe to sample:
     * while closed below openThreshold, or once sustained flat unmodulated noise
     * (e.g., wind or engine hum) has persisted across >= 2 evaluation windows.
     */
    @Synchronized
    fun maybeUpdateFloor(
        rms: Float,
        frameDurationMs: Int = cfg.analysisMs,
        isOpen: Boolean = false,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        // Freeze noise-floor adaptation while remote speaker or local TTS cue is active (or in echo tail)
        // so loudspeaker bleed never inflates the local noise floor and locks out the rider's voice.
        if (isInPlaybackGuard(nowMs)) return false
        val shouldTrack = (!isOpen && (rms < openThreshold || isUnmodulatedHighNoise)) ||
            (isOpen && isUnmodulatedHighNoise)
        if (!shouldTrack) return false
        floorTracker.update(rms, frameDurationMs)
        return true
    }

    @Synchronized
    fun onFrame(pcm: ShortArray, sampleRate: Int, nowMs: Long, isOpen: Boolean): Decision {
        val r = rms(pcm, pcm.size, sampleRate)
        val frameMs = ((pcm.size * 1000L) / sampleRate.coerceAtLeast(1)).coerceAtLeast(1L)
        maybeUpdateFloor(r, frameMs.toInt(), isOpen, nowMs)
        return evaluateWithFrame(pcm, pcm.size, sampleRate, r, nowMs, isOpen, frameMs)
    }

    @Synchronized
    fun onPttRelease(now: Long) {
        lastSpeechTime = now
        openStartTime = now
        attackAccumMs = 0L
        howlingDetector.reset()
        if (now == 0L) {
            remotePlaybackActive = false
            remotePlaybackStoppedAtMs = 0L
            localCueActive = false
            localCueStoppedAtMs = 0L
            howlingCooldownUntilMs = 0L
        }
    }

    @Synchronized
    fun resetAttack() {
        attackAccumMs = 0L
    }

    fun getCurrentLongestSilenceMs(): Long = currentTalkspurtLongestSilenceMs
}
