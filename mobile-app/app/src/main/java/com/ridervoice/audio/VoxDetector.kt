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
    val enableSpectralVad: Boolean = false,
    val enableHowlingGuard: Boolean = false,
    val playbackGuardEchoTailMs: Long = 150L,
    val playbackGuardSpeakerMultiplier: Float = 2.4f,
    val playbackGuardHeadsetMultiplier: Float = 1.35f,
    val howlingSustainedMs: Long = 600L,
    val howlingCooldownMs: Long = 2000L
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
        // Skip digital-mute zero frames so muted mic / BT SCO setup never collapses floor to minFloor.
        if (rms < 8f) return floor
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
        if (rate <= 0 || rate == sampleRate) return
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
        private val LOW_FREQS = doubleArrayOf(80.0, 140.0, 210.0)
        private val SPEECH_FREQS = doubleArrayOf(380.0, 620.0, 950.0, 1350.0, 1850.0, 2400.0, 3050.0)
        private val HIGH_FREQS = doubleArrayOf(4500.0, 5600.0, 6800.0)
    }

    // Pre-allocated scratch buffer (no per-frame heap allocation on audio thread)
    private var scratch = DoubleArray(0)

    private fun ensureScratch(n: Int): DoubleArray {
        if (scratch.size < n) scratch = DoubleArray(n)
        return scratch
    }

    fun analyze(frame: ShortArray, count: Int, sampleRate: Int): SpectralFeatures {
        if (count < 32 || sampleRate <= 0) {
            return SpectralFeatures(0f, 0f, 0f, 0f, 0f, false)
        }
        val step = (sampleRate / 16000).coerceAtLeast(1)
        val effRate = sampleRate.toDouble() / step
        val n = count / step
        if (n < 32) return SpectralFeatures(0f, 0f, 0f, 0f, 0f, false)

        // Boxcar anti-aliasing average before decimation when step > 1 (e.g. 48 kHz -> 16 kHz)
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

        val lowPower = bandPower(x, n, effRate, LOW_FREQS)
        val speechPower = bandPower(x, n, effRate, SPEECH_FREQS)
        val highPower = bandPower(x, n, effRate, HIGH_FREQS)
        val total = (lowPower + speechPower + highPower).coerceAtLeast(1e-6)

        val speechRatio = (speechPower / total).toFloat()
        val lowRatio = (lowPower / total).toFloat()
        val highRatio = (highPower / total).toFloat()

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
        // 2. Reject aperiodic broadband wind hiss (high ZCR / high-band without vocal formants or pitch)
        // 3. Accept voiced speech (pitch + speech band) or unvoiced speech fricatives/plosives (strong speech band, moderate ZCR)
        val isEngineRumble = lowRatio > 0.58f && speechRatio < 0.34f
        val isBroadbandWind = pitchPeriodicity < 0.24f && (highRatio > 0.30f || zcr > 0.36f) && speechRatio < 0.55f
        val voicedSpeech = speechRatio >= 0.34f && pitchPeriodicity >= 0.28f && lowRatio <= 0.62f
        val unvoicedSpeech = speechRatio >= 0.54f && lowRatio < 0.35f && highRatio < 0.32f && zcr in 0.04f..0.34f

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

    private fun bandPower(x: DoubleArray, n: Int, sampleRate: Double, freqs: DoubleArray): Double {
        var sum = 0.0
        var count = 0
        for (f in freqs) {
            if (f >= sampleRate * 0.45) continue
            val w = 2.0 * Math.PI * f / sampleRate
            val coeff = 2.0 * kotlin.math.cos(w)
            var s1 = 0.0
            var s2 = 0.0
            for (i in 0 until n) {
                val s0 = x[i] + coeff * s1 - s2
                s2 = s1
                s1 = s0
            }
            val magSq = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0.0)
            sum += magSq / (n.toDouble() * n.toDouble())
            count++
        }
        return if (count > 0) sum / count else 0.0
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
    private val floorTracker = NoiseFloorTracker(cfg)
    private val spectralClassifier = SpectralVoiceClassifier()
    private val howlingDetector = HowlingDetector(cfg.howlingSustainedMs)

    @Volatile var openRatio = cfg.openRatio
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
    }

    val openThreshold: Float get() = floor * openRatio * speedExtra
    val closeThreshold: Float get() = floor * cfg.closeRatio * speedExtra

    fun effectiveOpenThreshold(now: Long): Float {
        val base = openThreshold
        if (!com.ridervoice.mesh.FeatureFlags.VOX_PLAYBACK_FEEDBACK_GUARD_ENABLED) return base
        val inRemoteGuard = remotePlaybackActive ||
            (remotePlaybackStoppedAtMs > 0L && now >= remotePlaybackStoppedAtMs &&
                (now - remotePlaybackStoppedAtMs) < cfg.playbackGuardEchoTailMs)
        val inLocalCueGuard = localCueActive ||
            (localCueStoppedAtMs > 0L && now >= localCueStoppedAtMs &&
                (now - localCueStoppedAtMs) < cfg.playbackGuardEchoTailMs)
        if (!inRemoteGuard && !inLocalCueGuard) return base
        val mult = if (isSpeakerRoute) cfg.playbackGuardSpeakerMultiplier else cfg.playbackGuardHeadsetMultiplier
        return base * mult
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
        filter.updateSampleRate(sampleRate)
        return filter.process(frame, count)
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
            if (now < howlingCooldownUntilMs) {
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
        val speechLike = if (useSpectral && !isOpen && rms >= effOpenThr * 0.80f) {
            val feat = spectralClassifier.analyze(pcm, count, sampleRate)
            lastSpectralFeatures = feat
            if (!feat.isSpeechLike) {
                // Non-speech high energy (wind gust / engine rev) can safely adapt the noise floor
                floorTracker.update(rms, frameDurationMs.toInt())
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
    fun maybeUpdateFloor(rms: Float, frameDurationMs: Int = cfg.analysisMs, isOpen: Boolean = false): Boolean {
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
        maybeUpdateFloor(r, frameMs.toInt(), isOpen)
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
