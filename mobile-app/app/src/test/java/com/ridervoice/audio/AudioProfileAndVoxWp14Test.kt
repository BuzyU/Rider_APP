package com.ridervoice.audio

import com.ridervoice.engine.OfflineAudioRouteChoice
import com.ridervoice.engine.OfflinePeerState
import com.ridervoice.engine.OfflineRoomEnginePort
import com.ridervoice.models.RiderLocation
import com.ridervoice.network.ApiService
import com.ridervoice.network.LiveKitManager
import com.ridervoice.network.NetworkResilienceManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.services.LocationService
import com.ridervoice.services.RideRecorder
import com.ridervoice.services.ServiceWatchdog
import com.ridervoice.services.ThermalManager
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.state.RoomViewModel
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

@OptIn(ExperimentalCoroutinesApi::class)
class AudioProfileAndVoxWp14Test {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun audioProfile_btScoDisablesHwAec_andPhoneWiredDisableDtxUnderVox() {
        val btProfile = AudioProfile.forRoute(RouteType.BT_SCO, NoiseFilterLevel.MEDIUM, voxActive = true)
        assertFalse("BT_SCO must disable Android HW AEC to avoid double-AEC with helmet headsets", btProfile.echoCancellation)
        assertFalse("BT_SCO must disable DTX", btProfile.dtx)

        val phoneVox = AudioProfile.forRoute(RouteType.PHONE, NoiseFilterLevel.MEDIUM, voxActive = true)
        assertTrue("PHONE keeps HW AEC enabled", phoneVox.echoCancellation)
        assertFalse("PHONE must disable Opus DTX while VOX owns silence gating", phoneVox.dtx)

        val wiredVox = AudioProfile.forRoute(RouteType.WIRED, NoiseFilterLevel.MEDIUM, voxActive = true)
        assertTrue("WIRED keeps HW AEC enabled", wiredVox.echoCancellation)
        assertFalse("WIRED must disable Opus DTX while VOX owns silence gating", wiredVox.dtx)

        val phonePttOnly = AudioProfile.forRoute(RouteType.PHONE, NoiseFilterLevel.HIGH, voxActive = false)
        assertTrue("PHONE may enable Opus DTX when VOX is disabled", phonePttOnly.dtx)
        assertTrue("HIGH noise filter raises VOX openRatio above MEDIUM", phonePttOnly.voxOpenRatio > phoneVox.voxOpenRatio)
    }

    @Test
    fun voxEngine_staysOpenPast5SecondsInOwnMode_withoutAdmCallbacks_andBuffersPreRoll() {
        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val engine = VoxEngine(audioDeviceRouter = router)
        engine.setCaptureMode(VoxCaptureMode.OWN)
        // Transition evaluator activePath into "own"
        val path = engine.tickAdmWatchdogForTest(now = 5_000L)
        assertEquals("own", path)

        // Open mic in "own" mode with zero ADM callbacks
        engine.openMicForTest(openedAtMs = 10_000L)
        assertTrue(engine.isMicOpen.value)

        // Advance past 3.5 s and past 5 s without any ADM frames
        engine.tickAdmWatchdogStepForTest(now = 14_000L)
        assertTrue("VoxEngine in 'own' mode must NOT close at 4s without ADM frames", engine.isMicOpen.value)
        engine.tickAdmWatchdogStepForTest(now = 16_000L)
        assertTrue("VoxEngine in 'own' mode must stay open past 5s without ADM frames", engine.isMicOpen.value)

        // Verify ADM mode STILL closes on genuine ADM stall >= 3.5s
        engine.stop()
        engine.setCaptureMode(VoxCaptureMode.ADM)
        engine.tickAdmWatchdogForTest(now = 20_000L)
        assertEquals("adm", engine.evaluator.activePath)
        engine.openMicForTest(openedAtMs = 25_000L)
        assertTrue(engine.isMicOpen.value)
        engine.tickAdmWatchdogStepForTest(now = 29_000L)
        assertFalse("VoxEngine in 'adm' mode must close on >=3.5s genuine ADM stall", engine.isMicOpen.value)

        // Verify 80ms (4-frame) pre-roll ring buffer captures frames leading into VOX OPEN
        val preRollReceived = mutableListOf<List<ByteArray>>()
        engine.onPreRollFrames = { frames -> preRollReceived.add(frames) }
        val loud = ShortArray(320) { i ->
            (6000.0 * sin(2.0 * PI * 440.0 * i / 16000.0)).toInt().toShort()
        }
        val bb = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
        for (s in loud) bb.putShort(s)
        val loudBytes = bb.array()
        repeat(6) {
            engine.onTxFrame(loudBytes, 16000)
        }
        assertTrue("VOX should open on loud speech frames", engine.isMicOpen.value)
        assertTrue("Pre-roll buffer should flush frames on VOX OPEN", preRollReceived.isNotEmpty())
        assertTrue("Pre-roll frame count must be bounded <= 4 (80ms)", preRollReceived.first().size in 1..VoxEngine.PRE_ROLL_FRAMES)
    }

    @Test
    fun voxDetector_capsCombinedSpeedAndPlaybackMultiplier() {
        val detector = VoxDetector(
            cfg = VoxConfig(
                initialFloor = 400f,
                openRatio = 3.0f,
                playbackGuardSpeakerMultiplier = 2.4f,
                maxCombinedThresholdMultiplier = 2.5f
            )
        )
        detector.setSpeakerRoute(true)
        detector.setSpeedKmh(120f) // speedExtra = 1.4f
        detector.setRemotePlaybackActive(true, 1_000L)

        // Uncapped would be 400 * 3.0 * 1.4 * 2.4 = 4032f; capped must be <= 400 * 3.0 * 2.5 = 3000f
        val effective = detector.effectiveOpenThreshold(1_200L)
        assertEquals(400f * 3.0f * 2.5f, effective, 0.01f)
    }

    @Test
    fun roomViewModel_propagatesAllFiveVoiceSettingsToOfflinePort() {
        val prefs = SecurePreferences(context = null)
        prefs.saveString("settings_vox_sensitivity", "High")
        prefs.saveBoolean("settings_open_mic", false)
        prefs.saveBoolean("settings_hybrid_vox", false)
        prefs.saveBoolean("settings_hardware_ptt", false)
        prefs.saveBoolean("settings_noise_cancellation", false)

        var lastSens: Float? = null
        var lastVox: Boolean? = null
        var lastHybrid: Boolean? = null
        var lastHwPtt: Boolean? = null
        var lastNc: Boolean? = null

        val fakePort = object : OfflineRoomEnginePort {
            override val isOfflineEngineActive: StateFlow<Boolean> = MutableStateFlow(false)
            override val offlinePeers: StateFlow<List<OfflinePeerState>> = MutableStateFlow(emptyList())
            override val activeSpeakerIds: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val remoteLocations: StateFlow<Map<String, RiderLocation>> = MutableStateFlow(emptyMap())
            override val micToggleOn: StateFlow<Boolean> = MutableStateFlow(false)
            override val pttHeld: StateFlow<Boolean> = MutableStateFlow(false)
            override val voxEnabled: StateFlow<Boolean> = MutableStateFlow(true)
            override val voxArmed: StateFlow<Boolean> = MutableStateFlow(false)
            override val deafened: StateFlow<Boolean> = MutableStateFlow(false)
            override val audioRoute: StateFlow<OfflineAudioRouteChoice> = MutableStateFlow(OfflineAudioRouteChoice.SPEAKER)
            override val currentAmplitude: StateFlow<Float> = MutableStateFlow(0f)
            override fun resolveOnlineMemberId(meshDeviceId: String): String? = null
            override fun updateLocalDisplayName(displayName: String) {}
            override fun updateLocalLocation(location: android.location.Location) {}
            override fun broadcastPositionNow(localOnlineId: String) {}
            override fun setMicToggled(enabled: Boolean) {}
            override fun setPttPressed(pressed: Boolean) {}
            override fun setVoxEnabled(enabled: Boolean) { lastVox = enabled }
            override fun setVoxSensitivity(sensitivity: Float) { lastSens = sensitivity }
            override fun setHybridVoxMode(enabled: Boolean) { lastHybrid = enabled }
            override fun setHardwarePttEnabled(enabled: Boolean) { lastHwPtt = enabled }
            override fun setNoiseCancellationEnabled(enabled: Boolean) { lastNc = enabled }
            override suspend fun setDeafened(deafened: Boolean) {}
            override suspend fun setAudioRoute(route: OfflineAudioRouteChoice) {}
        }

        val liveKitManager = mockk<LiveKitManager>(relaxed = true) {
            io.mockk.every { isMicEnabled } returns MutableStateFlow(false)
            io.mockk.every { isUserMuted } returns MutableStateFlow(false)
            io.mockk.every { deafened } returns MutableStateFlow(false)
            io.mockk.every { connectionState } returns MutableStateFlow(com.ridervoice.network.ConnectionState.DISCONNECTED)
            io.mockk.every { participants } returns MutableStateFlow(emptyList())
            io.mockk.every { remoteLocations } returns MutableStateFlow(emptyMap())
            io.mockk.every { activeSpeaker } returns MutableStateFlow(null)
            io.mockk.every { convoyEnded } returns MutableStateFlow(false)
            io.mockk.every { inRideSosAlert } returns MutableStateFlow(null)
            io.mockk.every { roomFault } returns kotlinx.coroutines.flow.MutableSharedFlow()
        }
        val locationService = mockk<LocationService>(relaxed = true) {
            io.mockk.every { currentLocation } returns MutableStateFlow(null)
        }
        val netResilience = mockk<NetworkResilienceManager>(relaxed = true) {
            io.mockk.every { networkHealth } returns MutableStateFlow(com.ridervoice.network.NetworkHealth.CONNECTED)
        }
        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val voxEngine = VoxEngine(audioDeviceRouter = router)
        val activeRideRepo = ActiveRideRepository(prefs, mockk(relaxed = true))

        RoomViewModel(
            apiService = mockk<ApiService>(relaxed = true),
            liveKitManager = liveKitManager,
            locationService = locationService,
            audioDeviceRouter = router,
            voxEngine = voxEngine,
            networkResilienceManager = netResilience,
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = prefs,
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = mockk(relaxed = true),
            activeRideRepository = activeRideRepo,
            offlineEnginePort = fakePort
        )

        assertEquals(0.8f, lastSens ?: -1f, 0.001f)
        assertEquals(false, lastVox)
        assertEquals(false, lastHybrid)
        assertEquals(false, lastHwPtt)
        assertEquals(false, lastNc)
    }
}
