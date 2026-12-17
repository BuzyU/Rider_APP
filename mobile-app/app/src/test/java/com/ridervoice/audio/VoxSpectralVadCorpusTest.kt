package com.ridervoice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Iteration 2A synthetic VOX verification corpus:
 * - Clean multi-formant speech
 * - Speech + helmet wind noise at 15 dB, 10 dB, and 5 dB SNR
 * - Speech + motorcycle engine rumble
 * - Wind-only gusts & engine-only throttle revs (false-trigger rate)
 * - Sustained narrowband acoustic howling tone (auto-mute + cooldown)
 * - Two-phone side-by-side playback echo guard (speaker vs headset)
 */
class VoxSpectralVadCorpusTest {

    private val sampleRate = 16000
    private val frameSize = 320 // 20 ms

    private fun speechFrame(frameIdx: Int, targetRms: Float): ShortArray {
        val raw = DoubleArray(frameSize)
        val f0 = 155.0 + 18.0 * sin(frameIdx * 0.25) // natural pitch contour
        val t0 = frameIdx * frameSize
        for (i in 0 until frameSize) {
            val t = (t0 + i).toDouble() / sampleRate
            // Harmonic voiced vocal tract with F1 (~560 Hz), F2 (~1350 Hz), F3 (~2450 Hz)
            var s = 0.0
            for (h in 1..18) {
                val freq = f0 * h
                if (freq > 3600.0) break
                val f1 = 1.0 / (1.0 + ((freq - 560.0) / 180.0).let { it * it })
                val f2 = 0.7 / (1.0 + ((freq - 1350.0) / 260.0).let { it * it })
                val f3 = 0.45 / (1.0 + ((freq - 2450.0) / 350.0).let { it * it })
                s += (f1 + f2 + f3) * sin(2.0 * PI * freq * t + h * 0.37)
            }
            raw[i] = s
        }
        return scaleToRms(raw, targetRms)
    }

    private fun engineRumbleFrame(frameIdx: Int, targetRms: Float, rnd: Random): ShortArray {
        val raw = DoubleArray(frameSize)
        val t0 = frameIdx * frameSize
        for (i in 0 until frameSize) {
            val t = (t0 + i).toDouble() / sampleRate
            // 4-stroke motorcycle firing frequencies (75 Hz, 150 Hz, 210 Hz) + mild mechanical rattle
            val s = 1.0 * sin(2.0 * PI * 75.0 * t) +
                0.75 * sin(2.0 * PI * 150.0 * t + 0.4) +
                0.45 * sin(2.0 * PI * 210.0 * t + 1.1) +
                0.08 * rnd.nextGaussian()
            raw[i] = s
        }
        return scaleToRms(raw, targetRms)
    }

    private fun windNoiseFrame(targetRms: Float, rnd: Random): ShortArray {
        // Broadband turbulent wind: low buffeting + high-frequency air hiss (> 4 kHz)
        val raw = DoubleArray(frameSize)
        var lp = 0.0
        var prev = 0.0
        for (i in 0 until frameSize) {
            val w = rnd.nextGaussian()
            lp = 0.92 * lp + 0.08 * w          // < 200 Hz buffeting
            val hp = w - prev                   // > 4 kHz turbulent hiss
            prev = w
            raw[i] = 1.6 * lp + 0.95 * hp
        }
        return scaleToRms(raw, targetRms)
    }

    private fun mix(a: ShortArray, b: ShortArray): ShortArray =
        ShortArray(a.size) { i -> (a[i].toInt() + b[i].toInt()).coerceIn(-32767, 32767).toShort() }

    private fun howlingToneFrame(frameIdx: Int, freqHz: Double, targetRms: Float): ShortArray {
        val raw = DoubleArray(frameSize)
        val t0 = frameIdx * frameSize
        for (i in 0 until frameSize) {
            val t = (t0 + i).toDouble() / sampleRate
            raw[i] = sin(2.0 * PI * freqHz * t)
        }
        return scaleToRms(raw, targetRms)
    }

    private fun scaleToRms(raw: DoubleArray, targetRms: Float): ShortArray {
        var sumSq = 0.0
        for (v in raw) sumSq += v * v
        val cur = sqrt(sumSq / raw.size).coerceAtLeast(1e-6)
        val scale = targetRms / cur
        return ShortArray(raw.size) { i -> (raw[i] * scale).toInt().coerceIn(-32767, 32767).toShort() }
    }

    @Test
    fun spectralVad_rejectsWindGustsAndEngineRevs_zeroFalseTriggers() {
        val rnd = Random(101)
        val detector = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 350f,
                minFloor = 120f,
                enableSpectralVad = true
            ),
            initialSampleRate = sampleRate
        )
        var now = 1_000L
        var open = false
        var falseOpens = 0

        // 3 s baseline ambient
        repeat(150) {
            val d = detector.onFrame(windNoiseFrame(350f, rnd), sampleRate, now, open)
            if (d == VoxDetector.Decision.OPEN) { open = true; falseOpens++ }
            if (d == VoxDetector.Decision.CLOSE) open = false
            now += 20L
        }

        // 10 s heavy wind gusts jumping to 4.5x ambient (1600 RMS)
        repeat(500) { idx ->
            val gustRms = if (idx % 100 in 20..55) 1600f else 420f
            val d = detector.onFrame(windNoiseFrame(gustRms, rnd), sampleRate, now, open)
            if (d == VoxDetector.Decision.OPEN) { open = true; falseOpens++ }
            if (d == VoxDetector.Decision.CLOSE) open = false
            now += 20L
        }

        // 10 s motorcycle throttle revs jumping to 5x ambient (2200 RMS engine rumble)
        repeat(500) { idx ->
            val revRms = if (idx % 120 in 10..60) 2200f else 450f
            val d = detector.onFrame(engineRumbleFrame(idx, revRms, rnd), sampleRate, now, open)
            if (d == VoxDetector.Decision.OPEN) { open = true; falseOpens++ }
            if (d == VoxDetector.Decision.CLOSE) open = false
            now += 20L
        }

        assertEquals("Wind gusts and engine revs must trigger 0 false opens with spectral VAD", 0, falseOpens)
        assertFalse("Gate must remain closed after wind/engine stress", open)
    }

    @Test
    fun spectralVad_detectsSpeechAcrossSnrAndSensitivityLevels() {
        data class Scenario(val name: String, val noiseRms: Float, val speechRms: Float, val useEngine: Boolean)
        val scenarios = listOf(
            Scenario("clean_speech", noiseRms = 180f, speechRms = 3200f, useEngine = false),
            Scenario("wind_15dB_snr", noiseRms = 450f, speechRms = 2530f, useEngine = false),
            Scenario("wind_10dB_snr", noiseRms = 550f, speechRms = 1950f, useEngine = false),
            Scenario("wind_5dB_snr", noiseRms = 650f, speechRms = 1450f, useEngine = false),
            Scenario("engine_10dB_snr", noiseRms = 700f, speechRms = 2400f, useEngine = true)
        )
        val sensitivities = listOf(
            "Low" to 0.2f,
            "Medium" to 0.5f,
            "High" to 0.8f
        )

        for ((label, sens) in sensitivities) {
            val ratio = (4.35f - 2.3f * sens).coerceIn(2.35f, 5.2f)
            for (sc in scenarios) {
                val rnd = Random(2026)
                val detector = VoxDetector(
                    cfg = VoxConfig(
                        initialFloor = sc.noiseRms,
                        minFloor = 120f,
                        openRatio = ratio,
                        enableSpectralVad = true
                    ),
                    initialSampleRate = sampleRate
                )
                var now = 1_000L
                var open = false
                var frameIdx = 0

                // Settle noise floor for 3 s
                repeat(150) {
                    val noise = if (sc.useEngine) engineRumbleFrame(frameIdx++, sc.noiseRms, rnd) else windNoiseFrame(sc.noiseRms, rnd)
                    val d = detector.onFrame(noise, sampleRate, now, open)
                    if (d == VoxDetector.Decision.OPEN) open = true
                    now += 20L
                }
                assertFalse("Should not false-open during baseline in ${sc.name}/$label", open)

                // Speak 400 ms word
                val wordStart = now
                var openedAt = -1L
                repeat(20) {
                    val noise = if (sc.useEngine) engineRumbleFrame(frameIdx, sc.noiseRms, rnd) else windNoiseFrame(sc.noiseRms, rnd)
                    val mixed = mix(speechFrame(frameIdx++, sc.speechRms), noise)
                    val d = detector.onFrame(mixed, sampleRate, now, open)
                    if (d == VoxDetector.Decision.OPEN) {
                        open = true
                        openedAt = now
                    }
                    now += 20L
                }
                // Decibel ratio physics:
                // - Low (openRatio 3.89x ~= 11.8 dB) opens on clean, 15 dB wind, and 10 dB engine (HPF rejects <130 Hz rumble)
                // - Medium (openRatio 3.20x ~= 10.1 dB) opens on all >= 10 dB scenarios
                // - High (openRatio 2.51x ~= 8.0 dB) opens even on 5 dB broadband wind (post-HPF ~8.6 dB)
                val expectOpen = when {
                    sc.name == "wind_5dB_snr" -> label == "High"
                    sc.name == "wind_10dB_snr" -> label != "Low"
                    else -> true
                }
                if (expectOpen) {
                    assertTrue("Expected VOX open in ${sc.name} at $label sensitivity", open)
                    val onsetLatencyMs = openedAt - wordStart
                    assertTrue("Onset latency too high ($onsetLatencyMs ms) in ${sc.name}/$label", onsetLatencyMs <= 80L)

                    // Wait for tail hold expiry
                    val speechEnd = now
                    var closedAt = -1L
                    repeat(70) {
                        val noise = if (sc.useEngine) engineRumbleFrame(frameIdx++, sc.noiseRms, rnd) else windNoiseFrame(sc.noiseRms, rnd)
                        val d = detector.onFrame(noise, sampleRate, now, open)
                        if (d == VoxDetector.Decision.CLOSE) {
                            open = false
                            closedAt = now
                        }
                        now += 20L
                    }
                    assertFalse("Gate must close after speech ends in ${sc.name}/$label", open)
                    val tailMs = closedAt - speechEnd
                    assertTrue("Tail hold out of range ($tailMs ms) in ${sc.name}/$label", tailMs in 700L..1200L)
                }
            }
        }
    }

    @Test
    fun howlingDetector_autoMutesSustainedFeedbackTone_andEnforcesCooldown() {
        val detector = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 300f,
                enableSpectralVad = false,
                enableHowlingGuard = true,
                howlingSustainedMs = 600L,
                howlingCooldownMs = 2000L
            ),
            initialSampleRate = sampleRate
        )
        var howlingDetectedAt = -1L
        detector.onHowlingDetected = { ts -> howlingDetectedAt = ts }

        var now = 1_000L
        var open = false

        // 1. Open cleanly on human speech and speak for 1.5 s: must NEVER falsely trigger howling
        repeat(75) { idx ->
            val d = detector.onFrame(speechFrame(idx, 3200f), sampleRate, now, open)
            if (d == VoxDetector.Decision.OPEN) open = true
            if (d == VoxDetector.Decision.CLOSE) open = false
            now += 20L
        }
        assertTrue("Speech should open mic", open)
        assertEquals("Normal speech must never trigger howling guard", -1L, howlingDetectedAt)

        // 2. Inject sustained 1850 Hz acoustic howling tone
        val howlStart = now
        var closedAt = -1L
        repeat(45) { idx ->
            val d = detector.onFrame(howlingToneFrame(idx, 1850.0, 4500f), sampleRate, now, open)
            if (d == VoxDetector.Decision.CLOSE) {
                open = false
                closedAt = now
            }
            now += 20L
        }
        assertFalse("Sustained howling tone must force-close mic", open)
        assertTrue("onHowlingDetected callback must fire", howlingDetectedAt >= howlStart)
        assertTrue("Howling must trigger within ~700 ms (was ${closedAt - howlStart} ms)", (closedAt - howlStart) in 580L..760L)
        assertEquals(1, detector.howlingTriggerCount)

        // 3. During 2000 ms cooldown, even loud speech/tone cannot immediately reopen
        repeat(50) { idx ->
            val d = detector.onFrame(speechFrame(idx, 5000f), sampleRate, now, open)
            assertEquals("Mic must stay closed during howling cooldown", VoxDetector.Decision.NONE, d)
            now += 20L
        }

        // 4. After cooldown expires (> 2000 ms), normal speech reopens cleanly
        now = howlingDetectedAt + 2200L
        repeat(5) { idx ->
            val d = detector.onFrame(speechFrame(idx, 5000f), sampleRate, now, open)
            if (d == VoxDetector.Decision.OPEN) open = true
            now += 20L
        }
        assertTrue("Mic must reopen normally after howling cooldown expires", open)
    }

    @Test
    fun playbackFeedbackGuard_preventsTwoPhoneLoopback_andClearsAfterEchoTail() {
        val detector = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 400f,
                openRatio = 3.0f,
                playbackGuardEchoTailMs = 150L,
                playbackGuardSpeakerMultiplier = 2.4f,
                playbackGuardHeadsetMultiplier = 1.35f
            ),
            initialSampleRate = sampleRate
        )
        // Base open threshold = 400 * 3.0 = 1200 RMS
        // Speaker guarded open threshold = 1200 * 2.4 = 2880 RMS
        // Headset guarded open threshold = 1200 * 1.35 = 1620 RMS
        detector.setSpeakerRoute(true)
        var now = 2_000L
        detector.setRemotePlaybackActive(true, now)

        // Simulate speaker bleed at 2200 RMS (well above base 1200, below speaker-guarded 2880)
        var open = false
        repeat(10) {
            val d = detector.evaluate(2200f, now, open, 20L)
            if (d == VoxDetector.Decision.OPEN) open = true
            now += 20L
        }
        assertFalse("Speaker playback bleed (2200 RMS) must NOT open VOX while remote audio plays", open)

        // Remote audio stops: 150 ms echo tail guard still protects against room reverb
        val stopTime = now
        detector.setRemotePlaybackActive(false, stopTime)
        repeat(5) { // 100 ms into echo tail
            val d = detector.evaluate(2200f, now, open, 20L)
            if (d == VoxDetector.Decision.OPEN) open = true
            now += 20L
        }
        assertFalse("Echo tail must continue blocking speaker reverb for 150 ms", open)

        // After 150 ms echo tail expires, normal speech at 2200 RMS opens immediately
        now = stopTime + 160L
        repeat(4) {
            val d = detector.evaluate(2200f, now, open, 20L)
            if (d == VoxDetector.Decision.OPEN) open = true
            now += 20L
        }
        assertTrue("VOX must reopen normally once echo tail expires", open)

        // On headset route (1.35x multiplier = 1620), direct close-mic barge-in at 2200 RMS is allowed
        val headsetDetector = VoxDetector(
            cfg = VoxConfig(initialFloor = 400f, openRatio = 3.0f),
            initialSampleRate = sampleRate
        )
        headsetDetector.setSpeakerRoute(false)
        headsetDetector.setRemotePlaybackActive(true, 1_000L)
        var headsetOpen = false
        var t = 1_000L
        repeat(4) {
            if (headsetDetector.evaluate(2200f, t, headsetOpen, 20L) == VoxDetector.Decision.OPEN) {
                headsetOpen = true
            }
            t += 20L
        }
        assertTrue("Headset route must allow rider barge-in above 1.35x threshold", headsetOpen)
    }
}
