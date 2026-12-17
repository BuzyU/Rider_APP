package com.ridervoice.mesh

import android.content.Context
import android.location.Location
import com.ridervoice.audio.AudioDevice
import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.HardwarePTTManager
import com.ridervoice.audio.RoutedDeviceInfo
import com.ridervoice.audio.RouterState
import com.ridervoice.audio.VoxEngine
import com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector
import com.ridervoice.mesh.audio.MicController
import com.ridervoice.mesh.switching.MeshAutoSwitchManager
import com.ridervoice.mesh.switching.MeshOfflineRoomEngineAdapter
import com.ridervoice.mesh.topology.MeshControlExtension
import com.ridervoice.mesh.topology.MeshPositionBridge
import com.ridervoice.mesh.topology.PositionFix
import com.ridervoice.mesh.transport.AudioRoute
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.PeerTransportKind
import com.ridervoice.mesh.transport.UnifiedVoicePeer
import com.ridervoice.models.Participant
import com.ridervoice.models.RiderLocation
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
import com.ridervoice.ui.screens.map.ConvoyMapViewModel
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedDualEngineAndGpsRelayTest {

    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        OfflineMeshGate.install(object : MeshRuntimeSettings {
            override val offlineMeshEnabled = true
            override val automaticFallbackEnabled = true
            override val warmStandbyEnabled = true
            override val settingsFlow = MutableStateFlow(MeshSettingsSnapshot(true, true, true))
        })
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
    }

    @Test
    fun richPositionV2_encodesAndDecodesSpeedAndHeading_preservingLegacyV1Compat() {
        val fix = PositionFix(
            memberId = "uid-2",
            timestampSec = 1_795_884_123,
            latE6 = 19_076_000,
            lonE6 = 72_877_700,
            accuracyDecimeters = 42,
            speedCms = 1525, // 15.25 m/s
            headingDeciDeg = 2745 // 274.5 deg
        )
        val v2Wire = MeshControlExtension.encodeRichPosition(fix)
        assertEquals(MeshControlExtension.POSITION_V2_SIZE_BYTES, v2Wire.size)
        assertEquals(MeshControlExtension.DISCRIMINATOR_POSITION_V2, v2Wire[0])
        assertTrue(MeshControlExtension.isTopologyControlPayload(v2Wire))

        val decodedV2 = MeshControlExtension.decodePosition(v2Wire, "uid-2")
        assertNotNull(decodedV2)
        assertEquals(fix.latE6, decodedV2!!.latE6)
        assertEquals(fix.lonE6, decodedV2.lonE6)
        assertEquals(42, decodedV2.accuracyDecimeters)
        assertEquals(1525, decodedV2.speedCms)
        assertEquals(2745, decodedV2.headingDeciDeg)
        assertEquals(15.25f, decodedV2.speedMps, 0.01f)
        assertEquals(274.5f, decodedV2.headingDeg, 0.05f)

        val v1Wire = MeshControlExtension.encodePosition(fix)
        assertEquals(MeshControlExtension.POSITION_SIZE_BYTES, v1Wire.size)
        val decodedV1 = MeshControlExtension.decodePosition(v1Wire, "uid-2")
        assertNotNull(decodedV1)
        assertEquals(fix.latE6, decodedV1!!.latE6)
        assertEquals(fix.lonE6, decodedV1.lonE6)
        assertEquals(0, decodedV1.speedCms)
    }

    @Test
    fun staleDuplicatesAndJumpsDoNotReplaceOrExtendPeerPositions() {
        var now = 500_000L
        val bridge = MeshPositionBridge(clock = { now })
        val fix = PositionFix("peer", 500, 19_080_000, 72_880_000, 30)
        bridge.recordRemotePosition(fix)
        now += 2_000
        bridge.recordRemotePosition(fix.copy(timestampSec = 499))
        bridge.recordRemotePosition(fix.copy(timestampSec = 501, latE6 = 20_080_000))
        bridge.recordRemotePosition(fix.copy(timestampSec = 502, accuracyDecimeters = 600))
        bridge.recordRemotePosition(fix.copy(timestampSec = 900))
        assertEquals(fix, bridge.snapshotPositions(null)["peer"])
        now += 27_000
        bridge.recordRemotePosition(fix)
        now += 2_000
        assertTrue(bridge.snapshotPositions(null).isEmpty())
        val fresh = fix.copy(timestampSec = 531, latE6 = 19_100_000)
        bridge.recordRemotePosition(fresh)
        assertEquals(fresh, bridge.snapshotPositions(null)["peer"])
    }

    @Test
    fun meshPositionBridge_feedsPushedLocalGpsAndPublishesRemoteLocationsFlow() {
        var now = 500_000L
        val bridge = MeshPositionBridge(clock = { now })

        val loc = mockk<Location>(relaxed = true) {
            every { latitude } returns 19.0760
            every { longitude } returns 72.8777
            every { hasAccuracy() } returns true
            every { accuracy } returns 6.0f
            every { hasSpeed() } returns true
            every { speed } returns 12.5f
            every { hasBearing() } returns true
            every { bearing } returns 90.0f
            every { time } returns now
        }
        bridge.updateLocalLocation(loc)
        val wire = bridge.maybeBuildRichPositionBroadcast("uid-self")
        assertNotNull(wire)

        val decoded = MeshControlExtension.decodePosition(wire!!, "uid-peer-2")!!
        bridge.recordRemotePosition(decoded)
        val remote = bridge.remoteLocations.value["uid-peer-2"]
        assertNotNull(remote)
        assertEquals(19.0760, remote!!.lat, 1e-4)
        assertEquals(72.8777, remote.lng, 1e-4)
        assertEquals(12.5f, remote.speed!!, 0.05f)
        assertEquals(90.0f, remote.heading!!, 0.2f)
    }

    @Test
    fun roomViewModel_switchesEnginesWithoutChangingScreenContract_andPreservesNamesAndGps() = runTest(testDispatcher) {
        val lkConn = MutableStateFlow(ConnectionState.CONNECTED)
        val lkParticipants = MutableStateFlow(
            listOf(
                Participant("uid-1", displayName = "Rider One"),
                Participant("uid-2", displayName = "Guest Two")
            )
        )
        val lkLocs = MutableStateFlow(
            mapOf("uid-2" to RiderLocation("uid-2", 19.0700, 72.8700, speed = 5f, heading = 45f, timestamp = 100_000L))
        )
        val lkMicEnabled = MutableStateFlow(false)
        val lkUserMuted = MutableStateFlow(true)
        val lkDeafened = MutableStateFlow(false)
        val lkActiveSpk = MutableStateFlow<String?>(null)

        val lk = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns lkConn
            every { participants } returns lkParticipants
            every { remoteLocations } returns lkLocs
            every { isMicEnabled } returns lkMicEnabled
            every { isUserMuted } returns lkUserMuted
            every { deafened } returns lkDeafened
            every { activeSpeaker } returns lkActiveSpk
            every { convoyEnded } returns MutableStateFlow(false)
            every { inRideSosAlert } returns MutableStateFlow(null)
            every { roomFault } returns kotlinx.coroutines.flow.MutableSharedFlow()
        }

        val offlineActive = MutableStateFlow(false)
        val autoSwitch = mockk<MeshAutoSwitchManager>(relaxed = true) {
            every { isOfflineEngineActive } returns offlineActive
            every { resolveOnlineIdForMeshDevice("mesh-dev-2") } returns "uid-2"
        }

        val micToggleFlow = MutableStateFlow(false)
        val pttFlow = MutableStateFlow(false)
        val voxEnabledFlow = MutableStateFlow(true)
        val voxArmedFlow = MutableStateFlow(false)
        val micController = mockk<MicController>(relaxed = true) {
            every { micToggleOn } returns micToggleFlow
            every { pttHeld } returns pttFlow
            every { voxEnabled } returns voxEnabledFlow
            every { voxArmed } returns voxArmedFlow
        }
        val meshPeers = MutableStateFlow(
            listOf(
                UnifiedVoicePeer(
                    id = "mesh-dev-2",
                    name = "Rider",
                    isOnline = true,
                    transport = PeerTransportKind.OFFLINE_MESH,
                    hopCount = 1,
                    nextHopId = "mesh-dev-2",
                    isDirect = true,
                    isRelayed = false,
                    routeAgeMs = 100L,
                    isSpeaking = false
                )
            )
        )
        val meshSpeakers = MutableStateFlow<Set<String>>(emptySet())
        val meshDeafened = MutableStateFlow(false)
        val meshRoute = MutableStateFlow(AudioRoute.SPEAKER)
        val meshAmp = MutableStateFlow(0f)

        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { this@mockk.micController } returns micController
            every { participants } returns meshPeers
            every { activeSpeakers } returns meshSpeakers
            every { deafened } returns meshDeafened
            every { audioRoute } returns meshRoute
            every { currentAmplitude } returns meshAmp
        }

        val bridge = MeshPositionBridge(clock = { 200_000L })

        val router = mockk<AudioDeviceRouter>(relaxed = true) {
            every { activeDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
            every { routerState } returns MutableStateFlow(RouterState.ACTIVE)
            every { requestedDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
            every { routedInput } returns MutableStateFlow(RoutedDeviceInfo())
            every { routedOutput } returns MutableStateFlow(RoutedDeviceInfo())
        }
        val vox = mockk<VoxEngine>(relaxed = true) {
            every { isMicOpen } returns MutableStateFlow(false)
            every { noiseFloor } returns MutableStateFlow(300f)
            every { currentAmplitude } returns MutableStateFlow(10f)
        }
        val locFlow = MutableStateFlow<Location?>(null)
        val locSvc = mockk<LocationService>(relaxed = true) {
            every { currentLocation } returns locFlow
        }
        val netRes = mockk<NetworkResilienceManager>(relaxed = true) {
            every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED)
        }
        val diag = mockk<NetworkDiagnosticsCollector>(relaxed = true) {
            every { isCollecting } returns MutableStateFlow(false)
            every { latestSelfMetric } returns MutableStateFlow(null)
            every { sampleCount } returns MutableStateFlow(0)
        }
        val api = mockk<ApiService>(relaxed = true)
        val adapter = MeshOfflineRoomEngineAdapter(autoSwitch, meshTransport, bridge, testDispatcher)
        val vm = RoomViewModel(
            apiService = api,
            liveKitManager = lk,
            locationService = locSvc,
            audioDeviceRouter = router,
            voxEngine = vox,
            networkResilienceManager = netRes,
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = SecurePreferences(null),
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = diag,
            activeRideRepository = ActiveRideRepository(prefs = null, api = api),
            offlineEnginePort = adapter
        )
        vm.currentUserIdProvider = { "uid-1" }

        // Keep WhileSubscribed audioStatusLine active
        val statusCollectJob = backgroundScope.launch { vm.audioStatusLine.collect {} }

        // Online state initially
        assertEquals(ConnectionState.CONNECTED, vm.connectionState.value)
        assertEquals("Listening · Phone speaker", vm.audioStatusLine.value)
        assertEquals(2, vm.participants.value.size)

        // Switch to Offline engine
        lkConn.value = ConnectionState.RECONNECTING
        offlineActive.value = true
        assertEquals(ConnectionState.DISCONNECTED, vm.connectionState.value) // Pill shows OFFLINE
        assertEquals("Listening · Phone speaker", vm.audioStatusLine.value)

        // Offline participants keep cached real display names instead of "Rider"
        val offlineList = vm.participants.value
        assertEquals(2, offlineList.size)
        assertEquals("Guest Two", offlineList.first { it.identity == "uid-2" }.displayName)

        // Newer mesh GPS update overrides stale LiveKit location even while offline
        bridge.recordRemotePosition(
            PositionFix("uid-2", timestampSec = 200, latE6 = 19_085_000, lonE6 = 72_890_000, accuracyDecimeters = 30, speedCms = 800, headingDeciDeg = 1200)
        )
        val updatedLoc = vm.remoteLocations.value["uid-2"]!!
        assertEquals(19.085, updatedLoc.lat, 1e-4)
        assertEquals(8.0f, updatedLoc.speed!!, 0.05f)

        // Mic toggle & PTT route to mesh micController while offline:
        // With VOX enabled and unmuted, mic button shows active ("MIC ON") and toggleMute() mutes VOX cleanly;
        // when VOX is disabled (PTT/hot-mic mode), toggleMute() toggles micToggleOn and idle shows muted until hot-mic.
        assertTrue(vm.isMicEnabled.value)
        vm.toggleMute()
        verify(atLeast = 1) { micController.setUserMuted(true) }
        voxEnabledFlow.value = false
        assertFalse(vm.isMicEnabled.value)
        vm.toggleMute()
        verify(atLeast = 1) { micController.setMicToggled(true) }
        vm.onPttPressed(true)
        verify { micController.setPttPressed(true) }
        vm.setAudioRoute("BLUETOOTH")
        coVerify { meshTransport.setAudioRoute(AudioRoute.BLUETOOTH) }

        // VU meter amplitude reads offline mesh amplitude when offline
        meshAmp.value = 1234f
        assertEquals(1234f, vm.currentAmplitude.value, 0.1f)
        assertFalse(vm.isMicEnabled.value)

        statusCollectJob.cancel()
    }

    @Test
    fun convoyMapViewModel_mergesMeshRelayedGpsForOfflineMap() = runTest(testDispatcher) {
        val lk = mockk<LiveKitManager>(relaxed = true) {
            every { participants } returns MutableStateFlow(listOf(Participant("uid-1", displayName = "Rider One")))
            every { remoteLocations } returns MutableStateFlow(emptyMap())
            every { activeSpeaker } returns MutableStateFlow(null)
            every { connectionState } returns MutableStateFlow(ConnectionState.RECONNECTING)
            every { convoyRoute } returns MutableStateFlow(null)
        }
        val locSvc = mockk<LocationService>(relaxed = true) {
            every { currentLocation } returns MutableStateFlow(null)
        }
        val rideRepo = mockk<ActiveRideRepository>(relaxed = true) {
            every { state } returns MutableStateFlow(null)
        }
        val offlineActive = MutableStateFlow(true)
        val autoSwitch = mockk<MeshAutoSwitchManager>(relaxed = true) {
            every { isOfflineEngineActive } returns offlineActive
            every { resolveOnlineIdForMeshDevice("mesh-2") } returns "uid-2"
        }
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { participants } returns MutableStateFlow(
                listOf(
                    UnifiedVoicePeer(
                        id = "mesh-2",
                        name = "Guest Rider",
                        isOnline = true,
                        transport = PeerTransportKind.OFFLINE_MESH,
                        hopCount = 1,
                        nextHopId = "mesh-2",
                        isDirect = true,
                        isRelayed = false,
                        routeAgeMs = 100L,
                        isSpeaking = false
                    )
                )
            )
            every { activeSpeakers } returns MutableStateFlow(emptySet())
        }
        val bridge = MeshPositionBridge(clock = { 500_000L })
        bridge.recordRemotePosition(PositionFix("uid-2", timestampSec = 500, latE6 = 19_080_000, lonE6 = 72_880_000, accuracyDecimeters = 20))
        val adapter = MeshOfflineRoomEngineAdapter(autoSwitch, meshTransport, bridge, testDispatcher)

        val mapVm = ConvoyMapViewModel(
            appContext = mockk<Context>(relaxed = true),
            liveKitManager = lk,
            locationService = locSvc,
            activeRideRepository = rideRepo,
            offlineEnginePort = adapter
        ).apply {
            currentUserIdProvider = { "uid-1" }
            nowMsProvider = { 500_500L }
            locationPermissionChecker = { true }
        }

        val collectJob = backgroundScope.launch { mapVm.uiState.collect {} }
        val state = mapVm.uiState.value
        val peerPin = state.riders.firstOrNull { it.riderId == "uid-2" }
        assertNotNull("Expected offline mesh peer on Convoy Map", peerPin)
        assertTrue(peerPin!!.hasLocation)
        assertEquals(19.08, peerPin.lat!!, 1e-4)
        collectJob.cancel()
    }
}
