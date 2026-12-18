package com.ridervoice.audio

import com.ridervoice.mesh.FeatureFlags
import com.ridervoice.mesh.audio.MicControllerImpl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Iteration 2A tests for:
 * 1. VoxEngine ADM 0-fps watchdog (adm -> own fallback without requiring ADM callbacks)
 * 2. VoxEngine hardware PTT & hybrid VOX state tracking (previously silent no-ops)
 * 3. Offline MicController 200 ms PTT release hangover tail without breaking pttHeld state
 * 4. Offline MicController howling auto-close and alert emission
 */
class VoxFeedbackAndWatchdogTest {

    private fun pcmBytes(samples: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putShort(s)
        return bb.array()
    }

    @Test
    fun admWatchdog_transitionsToOwnAtZeroFps_andTracksSettingsFlags() {
        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val engine = VoxEngine(audioDeviceRouter = router)
        assertEquals("adm", engine.evaluator.activePath)

        // Verify hardware PTT & hybrid VOX flags persist state (no longer no-ops)
        engine.setHardwarePttEnabled(false)
        assertFalse(engine.isHardwarePttEnabled)
        engine.setHardwarePttEnabled(true)
        assertTrue(engine.isHardwarePttEnabled)

        engine.setHybridVoxMode(false)
        assertFalse(engine.isHybridVoxMode)
        engine.setHybridVoxMode(true)
        assertTrue(engine.isHybridVoxMode)

        // Simulate 0 ADM frames arriving and watchdog firing 1.5s later
        val newPath = engine.tickAdmWatchdogForTest(now = 5_000L)
        assertEquals("Watchdog must fall back from adm to own when ADM emits 0 fps", "own", newPath)
        assertEquals(1, engine.pathSwitchCount)
    }

    @Test
    fun offlineMicController_pttReleasePreserves200msHangoverTail_withoutHoldingPttFlag() = runTest {
        val prevEnabled = FeatureFlags.OFFLINE_PTT_HANGOVER_ENABLED
        val prevHangover = FeatureFlags.OFFLINE_PTT_HANGOVER_MS
        FeatureFlags.OFFLINE_PTT_HANGOVER_ENABLED = true
        FeatureFlags.OFFLINE_PTT_HANGOVER_MS = 200L
        try {
            var fakeNow = 10_000L
            val controller = MicControllerImpl(
                audioEnabled = { true },
                applyCapture = {},
                scope = backgroundScope,
                initialVoxEnabled = false,
                clock = { fakeNow }
            )
            val silence = ByteArray(640)

            // Hold PTT -> transmits
            controller.setPttPressed(true)
            assertTrue(controller.pttHeld.value)
            assertTrue(controller.shouldTransmitPcmFrame(silence, fakeNow))

            // Release PTT at t = 10_000 ms: pttHeld flips false immediately,
            // but frames transmit for 200 ms hangover tail so last syllable isn't clipped.
            controller.setPttPressed(false)
            assertFalse("pttHeld state must flip false immediately on release", controller.pttHeld.value)

            assertTrue("Frame at +0 ms must transmit during hangover", controller.shouldTransmitPcmFrame(silence, 10_000L))
            assertTrue("Frame at +100 ms must transmit during hangover", controller.shouldTransmitPcmFrame(silence, 10_100L))
            assertTrue("Frame at +180 ms must transmit during hangover", controller.shouldTransmitPcmFrame(silence, 10_180L))
            assertFalse("Frame at +200 ms must stop transmitting after hangover", controller.shouldTransmitPcmFrame(silence, 10_200L))

            // User mute immediately cancels active PTT hangover
            fakeNow = 20_000L
            controller.setPttPressed(true)
            controller.setPttPressed(false)
            controller.setUserMuted(true)
            assertFalse("User mute must cancel PTT hangover immediately", controller.shouldTransmitPcmFrame(silence, 20_020L))
        } finally {
            FeatureFlags.OFFLINE_PTT_HANGOVER_ENABLED = prevEnabled
            FeatureFlags.OFFLINE_PTT_HANGOVER_MS = prevHangover
        }
    }

    @Test
    fun offlineMicController_howlingAutoClosesVoxAndEmitsAlert() = runTest {
        val detector = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 250f,
                enableSpectralVad = false,
                enableHowlingGuard = true,
                howlingSustainedMs = 600L
            )
        )
        val controller = MicControllerImpl(
            audioEnabled = { true },
            applyCapture = {},
            voxDetector = detector,
            scope = backgroundScope,
            initialVoxEnabled = true
        )

        var now = 1_000L
        // Open VOX with broadband speech-level burst
        val loud = ShortArray(320) { i ->
            (4000.0 * sin(2.0 * PI * 320.0 * i / 16000.0) +
                2500.0 * sin(2.0 * PI * 910.0 * i / 16000.0)).toInt().toShort()
        }
        repeat(5) {
            controller.shouldTransmitPcmFrame(pcmBytes(loud), now)
            now += 20L
        }
        assertTrue("VOX should be armed before howling starts", controller.voxArmed.value)

        // Inject 700 ms of pure 2100 Hz howling feedback tone
        val tone = ShortArray(320) { i ->
            (5000.0 * sin(2.0 * PI * 2100.0 * i / 16000.0)).toInt().toShort()
        }
        val toneBytes = pcmBytes(tone)
        repeat(35) {
            controller.shouldTransmitPcmFrame(toneBytes, now)
            now += 20L
        }

        assertFalse("Howling must auto-close offline VOX gate", controller.voxArmed.value)
        assertTrue("Howling alert timestamp must be emitted", controller.howlingAlert.value > 0L)
    }

    @Test
    fun localSpeakerAnnouncementCannotOpenVoxAndSpeechWorksAfterTheTail() {
        val detector = VoxDetector(VoxConfig(attackMs = 60, playbackGuardEchoTailMs = 150L))
        detector.setSpeakerRoute(true)
        detector.setLocalCueActive(true, 1000L)
        repeat(10) { assertEquals(VoxDetector.Decision.NONE, detector.evaluate(6000f, 1000L + it * 20L, false, 20)) }
        detector.setLocalCueActive(false, 1200L)
        assertEquals(VoxDetector.Decision.NONE, detector.evaluate(6000f, 1300L, false, 60))
        assertEquals(VoxDetector.Decision.OPEN, detector.evaluate(6000f, 1400L, false, 60))
    }

    @Test
    fun howlingGuard_shipsOffByDefault_andLocalCueDoesNotClearRemoteSpeakerGuard() {
        assertFalse(
            "VOX_HOWLING_AUTO_MUTE_ENABLED must default false until field-validated on helmets/horns (F-13)",
            FeatureFlags.VOX_HOWLING_AUTO_MUTE_ENABLED
        )
        assertEquals(3, VoxEngine.ADM_ZERO_FPS_GRACE_SECONDS)

        val detector = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 400f,
                openRatio = 3.0f,
                playbackGuardSpeakerMultiplier = 2.4f,
                playbackGuardEchoTailMs = 150L
            )
        )
        detector.setSpeakerRoute(true)
        detector.setRemotePlaybackActive(true, 1_000L)
        detector.setLocalCueActive(true, 1_100L)
        // Announcement finishes while remote rider is STILL speaking -> echo guard MUST remain active (F-06)
        detector.setLocalCueActive(false, 1_400L)
        assertEquals(
            "Ending local announcement must not clear active remote playback echo guard",
            400f * 3.0f * 2.4f,
            detector.effectiveOpenThreshold(2_000L),
            0.01f
        )

        // 48 kHz boxcar-decimated spectral analysis must recognize multi-formant voiced speech
        // even in the presence of a 16 kHz alias tone (which 3-point boxcar nulls)
        val classifier = SpectralVoiceClassifier()
        val pcm48k = ShortArray(960) { i ->
            val t = i / 48000.0
            (2200.0 * sin(2.0 * PI * 150.0 * t) +
                4500.0 * sin(2.0 * PI * 380.0 * t) +
                4200.0 * sin(2.0 * PI * 620.0 * t) +
                3600.0 * sin(2.0 * PI * 950.0 * t) +
                2800.0 * sin(2.0 * PI * 1350.0 * t) +
                6000.0 * sin(2.0 * PI * 16000.0 * t)).toInt().toShort()
        }
        val feat = classifier.analyze(pcm48k, pcm48k.size, 48000)
        assertTrue("48 kHz boxcar-decimated speech with 16 kHz alias must classify as speech-like", feat.isSpeechLike)

        // R2-M5: Default VoxDetector() must NOT fire howling auto-mute when feature flag defaults false
        val defaultDetector = VoxDetector()
        var defaultHowlingFired = false
        defaultDetector.onHowlingDetected = { defaultHowlingFired = true }
        val howlFrame = ShortArray(320) { i -> (12000.0 * sin(2.0 * PI * 1500.0 * i / 16000.0)).toInt().toShort() }
        for (idx in 0 until 50) {
            defaultDetector.evaluateWithFrame(howlFrame, howlFrame.size, 16000, 8500f, 10_000L + idx * 20L, isOpen = true, frameDurationMs = 20L)
        }
        assertFalse("Default VoxDetector must keep howling auto-mute OFF when feature flag is false", defaultHowlingFired)

        // R2-M5: Exercise the actual 3-second ADM zero-fps grace counter before adm -> own fallback
        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val graceEngine = VoxEngine(audioDeviceRouter = router)
        val baseMs = System.currentTimeMillis() + 5_000L
        assertEquals(null, graceEngine.tickAdmWatchdogStepForTest(baseMs))
        assertEquals("adm", graceEngine.evaluator.activePath)
        assertEquals(null, graceEngine.tickAdmWatchdogStepForTest(baseMs + 1_000L))
        assertEquals("adm", graceEngine.evaluator.activePath)
        assertEquals("own", graceEngine.tickAdmWatchdogStepForTest(baseMs + 2_000L))

        // R2-M3: Non-hybrid PTT override temporarily pauses VOX and restores it cleanly on release
        graceEngine.setVoxEnabled(true)
        graceEngine.setHybridVoxMode(false)
        graceEngine.setPttOverride(true)
        assertFalse("Non-hybrid PTT temporarily pauses VOX while held", graceEngine.isVoxEnabledForTest)
        graceEngine.setPttOverride(false)
        val restoreDeadline = System.currentTimeMillis() + 1_000L
        while (System.currentTimeMillis() < restoreDeadline && !graceEngine.isVoxEnabledForTest) {
            Thread.sleep(20)
        }
        assertTrue("Non-hybrid PTT release must restore VOX instead of permanently killing it", graceEngine.isVoxEnabledForTest)
    }
}
