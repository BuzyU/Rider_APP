package com.ridervoice.audio

import com.ridervoice.mesh.audio.MicControllerImpl
import com.ridervoice.mesh.audio.MultiSourceJitterBufferManager
import com.ridervoice.mesh.audio.OfflineAudioPlayback
import com.ridervoice.mesh.audio.AudioTrackSink
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.network.ApiService
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.network.NetworkHealth
import com.ridervoice.network.NetworkResilienceManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.services.LocationService
import com.ridervoice.services.RideRecorder
import com.ridervoice.services.ServiceWatchdog
import com.ridervoice.services.ThermalManager
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.state.RoomViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

@OptIn(ExperimentalCoroutinesApi::class)
class VoxAndOneWayAudioRegressionTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun sinePcm(freqHz: Double, amplitude: Double, sampleRate: Int, samples: Int): ShortArray {
        val out = ShortArray(samples)
        for (i in 0 until samples) {
            val v = amplitude * sin(2.0 * PI * freqHz * i / sampleRate)
            out[i] = v.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    @Test
    fun voxDetector_minOpenThreshold_blocksQuietRoomAmbientFalseTriggers() {
        val det = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 120f,
                openRatio = 2.95f,
                lpCutoffHz = 3400f,
                minOpenThreshold = 760f
            )
        )
        assertEquals(760f, det.openThreshold, 0.5f)
        // 450 RMS ambient sound in a quiet room must NOT open VOX even though 450 > 120 * 2.95 (= 354)
        var opened = false
        for (i in 0 until 20) {
            if (det.evaluate(rms = 450f, now = i * 20L, isOpen = false, frameDurationMs = 20L) == VoxDetector.Decision.OPEN) {
                opened = true
            }
        }
        assertFalse("Quiet room ambient sound below minOpenThreshold must not false-trigger VOX", opened)
    }

    @Test
    fun voxDetector_bandPassLowPass_attenuatesHighFreqHissWhilePassingHumanVoice() {
        val det = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 260f,
                lpCutoffHz = 3400f,
                minOpenThreshold = 760f
            )
        )
        val speechFrame = sinePcm(freqHz = 500.0, amplitude = 4000.0, sampleRate = 16000, samples = 320)
        val hissFrame = sinePcm(freqHz = 6500.0, amplitude = 4000.0, sampleRate = 16000, samples = 320)
        // Warm up filters
        det.rms(speechFrame, speechFrame.size, 16000)
        val speechRms = det.rms(speechFrame, speechFrame.size, 16000)

        val det2 = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 260f,
                lpCutoffHz = 3400f,
                minOpenThreshold = 760f
            )
        )
        det2.rms(hissFrame, hissFrame.size, 16000)
        val hissRms = det2.rms(hissFrame, hissFrame.size, 16000)

        assertTrue("500 Hz speech must pass band-pass filter strongly (got $speechRms)", speechRms > 2000f)
        assertTrue("6.5 kHz non-speech hiss must be strongly attenuated vs speech ($hissRms vs $speechRms)", hissRms < speechRms * 0.45f)
    }

    @Test
    fun spectralVoiceClassifier_rollingBuffer_detectsShort10msAdmSpeechFrames() {
        val classifier = SpectralVoiceClassifier()
        // Construct a voiced vowel-like signal (200 Hz fundamental + 600 Hz & 1200 Hz harmonics)
        val full = ShortArray(640) { i ->
            val t = i.toDouble() / 16000.0
            val v = 3000.0 * sin(2.0 * PI * 200.0 * t) +
                2000.0 * sin(2.0 * PI * 600.0 * t) +
                1200.0 * sin(2.0 * PI * 1200.0 * t)
            v.toInt().coerceIn(-32768, 32767).toShort()
        }
        // Feed 4 consecutive 10 ms (160-sample) ADM frames to fill the 30 ms rolling ring buffer
        var lastFeat: SpectralFeatures? = null
        for (chunkIdx in 0 until 4) {
            val chunk = full.copyOfRange(chunkIdx * 160, (chunkIdx + 1) * 160)
            lastFeat = classifier.analyze(chunk, chunk.size, 16000)
        }
        assertTrue("Rolling 30 ms buffer must classify 10 ms ADM voiced speech as speech-like: $lastFeat", lastFeat!!.isSpeechLike)
    }

    @Test
    fun spectralVoiceClassifier_rejects8kHzBtScoWindAndResetsRingOnTimeGap() {
        val classifier = SpectralVoiceClassifier()
        val rnd = java.util.Random(42)
        // 8 kHz Bluetooth SCO broadband wind noise must be rejected (H-4)
        val scoWind = ShortArray(160) { (rnd.nextGaussian() * 2500.0).toInt().coerceIn(-32767, 32767).toShort() }
        var windFeat: SpectralFeatures? = null
        for (i in 0 until 4) {
            windFeat = classifier.analyze(scoWind, scoWind.size, 8000, nowMs = i * 20L)
        }
        assertFalse("8 kHz BT SCO broadband wind noise must NOT classify as speech: $windFeat", windFeat!!.isSpeechLike)

        // After a > 60 ms time gap, ring buffer must reset cleanly so stale noise is never spliced onto speech (H-3)
        val speech16k = ShortArray(480) { i ->
            val t = i.toDouble() / 16000.0
            (3000.0 * sin(2.0 * PI * 200.0 * t) + 2000.0 * sin(2.0 * PI * 600.0 * t) + 1200.0 * sin(2.0 * PI * 1200.0 * t))
                .toInt().coerceIn(-32767, 32767).toShort()
        }
        val cls2 = SpectralVoiceClassifier()
        // Fill ring buffer with 30 ms of loud 16 kHz noise at t = 1000..1020
        val noise16k = ShortArray(160) { (rnd.nextGaussian() * 4000.0).toInt().coerceIn(-32767, 32767).toShort() }
        for (i in 0 until 3) cls2.analyze(noise16k, noise16k.size, 16000, nowMs = 1_000L + i * 10L)
        // 5 seconds later, feed 3 contiguous 10 ms speech frames -> must classify cleanly as speech
        var afterGap: SpectralFeatures? = null
        for (i in 0 until 3) {
            val chunk = speech16k.copyOfRange(i * 160, (i + 1) * 160)
            afterGap = cls2.analyze(chunk, chunk.size, 16000, nowMs = 6_000L + i * 10L)
        }
        assertTrue("Speech after time gap must not be corrupted by stale ring noise: $afterGap", afterGap!!.isSpeechLike)
    }

    @Test
    fun voxDetector_playbackGuard_freezesNoiseFloorDuringRemotePlaybackAndEchoTail() {
        val det = VoxDetector(cfg = VoxConfig(initialFloor = 200f, minOpenThreshold = 760f))
        det.setRemotePlaybackActive(true, nowMs = 1_000L)
        val floorBefore = det.floor
        assertFalse(det.maybeUpdateFloor(rms = 2500f, frameDurationMs = 20, isOpen = false, nowMs = 1_020L))
        assertEquals(floorBefore, det.floor, 0.01f)

        // Echo tail (within 150 ms after playback stops) must freeze floor even for rms < openThreshold
        det.setRemotePlaybackActive(false, nowMs = 2_000L)
        assertFalse(det.maybeUpdateFloor(rms = 400f, frameDurationMs = 20, isOpen = false, nowMs = 2_080L))
        assertEquals(floorBefore, det.floor, 0.01f)

        // After echo tail expires, normal floor tracking resumes and adapts upward over sustained ambient noise
        var adaptedCount = 0
        for (i in 0 until 60) {
            if (det.maybeUpdateFloor(rms = 400f, frameDurationMs = 20, isOpen = false, nowMs = 3_000L + i * 20L)) {
                adaptedCount++
            }
        }
        assertEquals(60, adaptedCount)
        assertTrue("Floor (${det.floor}) should adapt above $floorBefore once echo tail expires", det.floor > floorBefore)
    }

    @Test
    fun noiseFloorTracker_adaptsDownwardOnUltraQuietHwNsFrames() {
        val det = VoxDetector(cfg = VoxConfig(initialFloor = 260f, minFloor = 120f))
        for (i in 0 until 200) {
            det.updateFloor(rms = 3f, frameDurationMs = 20)
        }
        assertTrue("Noise floor must adapt down on ultra-quiet HW-NS frames (< 8 RMS), got ${det.floor}", det.floor < 150f)
    }

    @Test
    fun micController_setSensitivity_updatesMinOpenThreshold() = runTest {
        val det = VoxDetector(cfg = VoxConfig(initialFloor = 260f, lpCutoffHz = 3400f, minOpenThreshold = 760f))
        val ctrl = MicControllerImpl(
            audioEnabled = { true },
            applyCapture = {},
            voxDetector = det,
            scope = this
        )
        ctrl.setSensitivity(0.2f)
        val lowSensMin = det.minOpenThreshold
        ctrl.setSensitivity(0.8f)
        val highSensMin = det.minOpenThreshold
        assertTrue("Low sensitivity minOpenThreshold ($lowSensMin) must be higher than high sensitivity ($highSensMin)", lowSensMin > highSensMin)
    }

    @Test
    fun roomViewModel_onlineManualToggle_drivesLiveKitPttAndMuteAndDeafenRestore() = runTest {
        val lkIsMicEnabled = MutableStateFlow(false)
        val lkIsUserMuted = MutableStateFlow(false)
        val lkDeafened = MutableStateFlow(false)
        val lkConn = MutableStateFlow(ConnectionState.CONNECTED)
        val lk = mockk<LiveKitManager>(relaxed = true) {
            every { isMicEnabled } returns lkIsMicEnabled
            every { isUserMuted } returns lkIsUserMuted
            every { deafened } returns lkDeafened
            every { connectionState } returns lkConn
            every { participants } returns MutableStateFlow(emptyList())
            every { remoteLocations } returns MutableStateFlow(emptyMap())
            every { activeSpeaker } returns MutableStateFlow(null)
            every { convoyEnded } returns MutableStateFlow(false)
            every { inRideSosAlert } returns MutableStateFlow(null)
            every { roomFault } returns kotlinx.coroutines.flow.MutableSharedFlow<com.ridervoice.state.RoomFault>()
            every { setUserMuted(any()) } answers { lkIsUserMuted.value = firstArg() }
            every { setDeafened(any()) } answers { lkDeafened.value = firstArg() }
            every { onPttPressed(any()) } answers { lkIsMicEnabled.value = firstArg() }
        }
        val vox = mockk<VoxEngine>(relaxed = true) {
            every { isMicOpen } returns MutableStateFlow(false)
            every { noiseFloor } returns MutableStateFlow(200f)
            every { currentAmplitude } returns MutableStateFlow(0f)
        }
        val router = mockk<AudioDeviceRouter>(relaxed = true) {
            every { activeDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
            every { routerState } returns MutableStateFlow(RouterState.ACTIVE)
            every { requestedDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
            every { routedInput } returns MutableStateFlow(RoutedDeviceInfo(0, "Built-in", "Mic"))
            every { routedOutput } returns MutableStateFlow(RoutedDeviceInfo(0, "Built-in", "Speaker"))
        }
        val locService = mockk<LocationService>(relaxed = true) {
            every { currentLocation } returns MutableStateFlow(null)
        }
        val netResilience = mockk<NetworkResilienceManager>(relaxed = true) {
            every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED)
        }
        val diag = mockk<com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector>(relaxed = true) {
            every { isCollecting } returns MutableStateFlow(false)
            every { latestSelfMetric } returns MutableStateFlow(null)
            every { sampleCount } returns MutableStateFlow(0)
        }
        val api = mockk<ApiService>(relaxed = true)
        val prefs = SecurePreferences(context = null)
        val repo = ActiveRideRepository(prefs, api)

        val vm = RoomViewModel(
            apiService = api,
            liveKitManager = lk,
            locationService = locService,
            audioDeviceRouter = router,
            voxEngine = vox,
            networkResilienceManager = netResilience,
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = prefs,
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = diag,
            activeRideRepository = repo
        )

        // Switch to manual online mode (VOX disabled)
        vm.setVoxEnabled(false)
        assertFalse(lkIsMicEnabled.value)

        // Tapping toggleMute opens manual online mic via onPttPressed(true) + setUserMuted(false)
        vm.toggleMute()
        verify { lk.onPttPressed(true) }
        verify { lk.setUserMuted(false) }
        verify { lk.announceMicState(muted = false, isDeafened = false) }
        assertTrue(lkIsMicEnabled.value)

        // Tapping toggleMute OFF closes manual mic WITHOUT leaving sticky userMuted=true (preserves PTT!)
        vm.toggleMute()
        assertFalse(lkIsMicEnabled.value)
        assertFalse("Manual mic toggle OFF must not set userMuted=true and break PTT", lkIsUserMuted.value)

        // Tapping toggleMute ON again opens manual mic
        vm.toggleMute()
        assertTrue(lkIsMicEnabled.value)

        // Deafening saves manual hot mic and closes it; un-deafening restores manual hot mic
        vm.setDeafened(true)
        assertFalse(lkIsMicEnabled.value)
        vm.setDeafened(false)
        assertTrue(lkIsMicEnabled.value)

        // Re-enabling VOX closes sticky manual PTT gate
        vm.setVoxEnabled(true)
        assertFalse(lkIsMicEnabled.value)
    }

    @Test
    fun offlineAudioPlayback_setDucking_attenuatesPostProcessorPcmByQuarter() {
        var fakeNowMs = 1_000L
        val jitter = MultiSourceJitterBufferManager(clock = { fakeNowMs })
        // Prime jitter buffer with 6 strong 20 ms speech frames
        val pcmBytes = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val sine = sinePcm(500.0, 6000.0, 16000, MeshConfig.BYTES_PER_FRAME / 2)
        for (i in sine.indices) {
            val s = sine[i].toInt()
            pcmBytes[i * 2] = (s and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        for (seq in 0..5) {
            jitter.onVoicePacket("peer-a", seq, pcmBytes)
            fakeNowMs += 20L
        }

        val writtenFrames = mutableListOf<ByteArray>()
        val fakeSink = object : AudioTrackSink {
            override val state: Int = android.media.AudioTrack.STATE_INITIALIZED
            override fun play() {}
            override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
                writtenFrames.add(audioData.copyOfRange(offsetInBytes, offsetInBytes + sizeInBytes))
                return sizeInBytes
            }
            override fun stop() {}
            override fun release() {}
        }

        val playback = OfflineAudioPlayback(
            jitterManager = jitter,
            gateAllowed = { true },
            dispatcher = Dispatchers.Unconfined,
            audioTrackFactory = { fakeSink },
            nanoClock = { 0L }
        )
        playback.setDucking(true)
        // Verify setter doesn't throw and is applied cleanly when playback runs
        assertTrue(playback.start())
        playback.stop()
        val nonZeroFrames = writtenFrames.filter { frame -> frame.any { it != 0.toByte() } }
        assertTrue("Expected at least one non-zero playback frame", nonZeroFrames.isNotEmpty())
        val frame = nonZeroFrames.last()
        var sumSq = 0.0
        val count = frame.size / 2
        for (i in 0 until count) {
            val lo = frame[i * 2].toInt() and 0xFF
            val hi = frame[i * 2 + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
        }
        val rms = sqrt(sumSq / count)
        assertTrue("Ducked PCM RMS ($rms) should be <= 2200 after 0.25x post-AGC attenuation", rms <= 2200.0)
    }

    @Test
    fun inviteStreamClient_parseSseEvent_handlesJsonNullDisplayNameWithoutLiteralNullString() {
        val json = """{"inviteId":"inv-7","roomId":"r-7","roomName":"Hills","inviterDisplayName":null,"senderCallsign":"RiderAlpha","inviterHandle":"alpha"}"""
        val parsed = com.ridervoice.invites.InviteStreamClient.parseSseEvent("INVITE_CREATED", json)
        assertTrue(parsed is com.ridervoice.invites.InviteLiveEvent.InviteCreated)
        val created = parsed as com.ridervoice.invites.InviteLiveEvent.InviteCreated
        assertEquals("RiderAlpha", created.inviterHandle)

        val jsonAllNull = """{"inviteId":"inv-8","roomId":"r-8","roomName":null,"inviterDisplayName":null,"senderCallsign":null,"inviterHandle":null}"""
        val parsedFallback = com.ridervoice.invites.InviteStreamClient.parseSseEvent("INVITE_CREATED", jsonAllNull)
        assertTrue(parsedFallback is com.ridervoice.invites.InviteLiveEvent.InviteCreated)
        val fallbackCreated = parsedFallback as com.ridervoice.invites.InviteLiveEvent.InviteCreated
        assertEquals("Ride", fallbackCreated.roomName)
        assertEquals("A rider", fallbackCreated.inviterHandle)
    }

    @Test
    fun voxEngine_setVoxEnabledTrue_clearsStickyManualPttOverride() {
        val router = mockk<AudioDeviceRouter>(relaxed = true)
        val engine = VoxEngine(router)
        engine.setVoxEnabled(false)
        engine.setPttOverride(true)
        assertTrue("PTT override must open mic", engine.isMicOpen.value)
        // Re-enabling VOX (e.g., from Settings while RoomScreen is backgrounded) must clear sticky PTT
        engine.setVoxEnabled(true)
        assertFalse("Enabling VOX must release sticky manual PTT gate", engine.isMicOpen.value)
        assertTrue(engine.isVoxEnabledForTest)
    }

    @Test
    fun voxEngine_stop_clearsStickyManualPttAndAllowsReopenAfterRecovery() {
        val router = mockk<AudioDeviceRouter>(relaxed = true)
        val engine = VoxEngine(router)
        val micCallbacks = mutableListOf<Boolean>()
        var pttClearedCount = 0
        engine.onMicStateChange = { micCallbacks.add(it) }
        engine.onPttOverrideCleared = { pttClearedCount++ }

        // Manual-mic mode ON before offline fallback
        engine.setVoxEnabled(false)
        engine.setPttOverride(true)
        assertTrue(engine.isMicOpen.value)
        assertEquals(listOf(true), micCallbacks)

        // Fallback to offline calls voxEngine.stop() -> must clear sticky PTT and close mic
        engine.stop()
        assertFalse("stop() must close mic even when manual PTT latch was active", engine.isMicOpen.value)
        assertEquals(1, pttClearedCount)
        assertEquals(listOf(true, false), micCallbacks)

        // Recovering online and tapping manual mic ON must open mic and invoke callback again
        engine.setPttOverride(true)
        assertTrue("Manual mic toggle must re-open cleanly after stop() + recovery", engine.isMicOpen.value)
        assertEquals(listOf(true, false, true), micCallbacks)
    }
}
