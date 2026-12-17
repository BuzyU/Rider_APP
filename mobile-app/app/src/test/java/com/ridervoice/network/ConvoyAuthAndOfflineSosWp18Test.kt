package com.ridervoice.network

import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.FakeAudioManagerGateway
import com.ridervoice.audio.HardwarePTTManager
import com.ridervoice.audio.VoxEngine
import com.ridervoice.mesh.topology.MeshControlExtension
import com.ridervoice.security.SecurePreferences
import com.ridervoice.services.LocationService
import com.ridervoice.services.RideRecorder
import com.ridervoice.services.ServiceWatchdog
import com.ridervoice.services.ThermalManager
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.state.AppEvents
import com.ridervoice.state.RoomViewModel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class ConvoyAuthAndOfflineSosWp18Test {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createManagerAndRepo(): Pair<LiveKitManager, ActiveRideRepository> {
        val prefs = SecurePreferences(context = null)
        val api = mockk<ApiService>(relaxed = true)
        val repo = ActiveRideRepository(prefs, api)
        repo.enterLobby(
            roomId = "room-wp18",
            name = "WP18 Convoy",
            isHost = false,
            lkRoomName = "rv_room-wp18",
            hostUserId = "host-uid"
        )
        repo.goLive()
        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val voxEngine = VoxEngine(audioDeviceRouter = router)
        val mgr = LiveKitManager(
            context = mockk(relaxed = true),
            audioDeviceRouter = router,
            voxEngine = voxEngine,
            apiService = api,
            activeRideRepository = repo,
            appEvents = AppEvents()
        )
        return mgr to repo
    }

    @Test
    fun dataChannel_rejectsNonHostConvoyEndedHostTransferredAndRoute_acceptsHostAndServer() {
        val (mgr, repo) = createManagerAndRepo()

        // Non-host trying to end convoy -> REJECTED
        val endPayload = """{"type":"CONVOY_ENDED"}""".toByteArray(Charsets.UTF_8)
        mgr.handleDataReceivedPayload(endPayload, senderIdentity = "rogue-rider")
        assertFalse("Non-host CONVOY_ENDED must be rejected", mgr.convoyEnded.value)
        assertNotNull("Active ride must remain intact after rejected CONVOY_ENDED", repo.state.value)

        // Non-host trying to spoof HOST_TRANSFERRED -> REJECTED (server-only!)
        val transferPayload = """{"type":"HOST_TRANSFERRED","newHostId":"rogue-rider"}""".toByteArray(Charsets.UTF_8)
        mgr.handleDataReceivedPayload(transferPayload, senderIdentity = "rogue-rider", currentUserIdProvider = { "rogue-rider" })
        assertEquals("host-uid", repo.state.value?.hostUserId)
        assertFalse("Client-spoofed HOST_TRANSFERRED must not elevate host", repo.state.value?.isHost == true)

        // Non-host trying to spoof CONVOY_ROUTE -> REJECTED
        val routePayload = """{"type":"CONVOY_ROUTE","destinationName":"Fake Town"}""".toByteArray(Charsets.UTF_8)
        mgr.handleDataReceivedPayload(routePayload, senderIdentity = "rogue-rider")
        assertNull("Non-host CONVOY_ROUTE must be rejected", repo.state.value?.route)

        // Verified host sending CONVOY_ROUTE -> ACCEPTED
        mgr.handleDataReceivedPayload(routePayload, senderIdentity = "host-uid")
        assertEquals("Fake Town", repo.state.value?.route?.destinationName)

        // Server (senderIdentity == null) sending HOST_TRANSFERRED -> ACCEPTED & updates hostUserId
        val serverTransfer = """{"type":"HOST_TRANSFERRED","newHostId":"me-uid"}""".toByteArray(Charsets.UTF_8)
        mgr.handleDataReceivedPayload(serverTransfer, senderIdentity = null, currentUserIdProvider = { "me-uid" })
        assertEquals("me-uid", repo.state.value?.hostUserId)
        assertTrue("Server-signed HOST_TRANSFERRED must update isHost", repo.state.value?.isHost == true)

        // Verified new host sending CONVOY_ENDED -> ACCEPTED
        mgr.handleDataReceivedPayload(endPayload, senderIdentity = "me-uid")
        assertTrue("Verified host CONVOY_ENDED must be accepted", mgr.convoyEnded.value)
        assertNull("Active ride must be cleared on verified CONVOY_ENDED", repo.state.value)
    }

    @Test
    fun meshControlExtension_sosControlFrame_roundTripsWithAndWithoutCoordinates() {
        val withCoords = MeshControlExtension.MeshSosAlert(
            alertId = "sos-123",
            callsign = "GhostRider",
            lat = 18.52043,
            lng = 73.85674,
            timestampMs = 1_700_000_000_000L
        )
        val encoded = MeshControlExtension.encodeSos(withCoords)
        assertTrue(MeshControlExtension.isTopologyControlPayload(encoded))
        val decoded = MeshControlExtension.decodeSos(encoded)
        assertNotNull(decoded)
        assertEquals("sos-123", decoded!!.alertId)
        assertEquals("GhostRider", decoded.callsign)
        assertEquals(18.52043, decoded.lat!!, 0.00001)
        assertEquals(73.85674, decoded.lng!!, 0.00001)
        assertEquals(1_700_000_000_000L, decoded.timestampMs)

        val noCoords = withCoords.copy(lat = null, lng = null)
        val decodedNoCoords = MeshControlExtension.decodeSos(MeshControlExtension.encodeSos(noCoords))
        assertNotNull(decodedNoCoords)
        assertNull(decodedNoCoords!!.lat)
        assertNull(decodedNoCoords.lng)
    }

    @Test
    fun roomViewModel_leaveRoom_completesLeaveLobbyEvenIfViewModelScopeCancelledImmediately() = runBlocking {
        val leaveCalled = CompletableDeferred<String>()
        val api = mockk<ApiService>(relaxed = true)
        coEvery { api.leaveLobby(any()) } coAnswers {
            delay(50L)
            leaveCalled.complete(firstArg())
            Response.success(mockk(relaxed = true))
        }
        val prefs = SecurePreferences(context = null)
        val activeRideRepo = ActiveRideRepository(prefs, api)
        activeRideRepo.enterLobby("room-exit-test", "Exit Convoy", isHost = false)
        activeRideRepo.goLive()

        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val voxEngine = VoxEngine(audioDeviceRouter = router)
        val lk = mockk<LiveKitManager>(relaxed = true).apply {
            every { isUserMuted } returns MutableStateFlow(false)
            every { participants } returns MutableStateFlow(emptyList())
            every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
            every { remoteLocations } returns MutableStateFlow(emptyMap())
            every { convoyEnded } returns MutableStateFlow(false)
            every { roomFault } returns MutableSharedFlow()
        }
        val locationService = mockk<LocationService>(relaxed = true).apply {
            every { currentLocation } returns MutableStateFlow(null)
        }
        val networkResilienceManager = mockk<NetworkResilienceManager>(relaxed = true).apply {
            every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED)
        }
        val vm = RoomViewModel(
            apiService = api,
            liveKitManager = lk,
            locationService = locationService,
            audioDeviceRouter = router,
            voxEngine = voxEngine,
            networkResilienceManager = networkResilienceManager,
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = prefs,
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = mockk(relaxed = true),
            activeRideRepository = activeRideRepo
        )

        vm.leaveRoom("room-exit-test")
        // Simulate immediate ViewModel clear / navigation away cancelling viewModelScope
        val vmScopeField = androidx.lifecycle.ViewModel::class.java.declaredMethods
            .firstOrNull { it.name.startsWith("clear") && it.parameterCount == 0 }
        if (vmScopeField != null) {
            vmScopeField.isAccessible = true
            vmScopeField.invoke(vm)
        } else {
            androidx.lifecycle.ViewModelStore().apply { clear() }
        }

        val finishedRoom = withTimeout(2_000L) { leaveCalled.await() }
        assertEquals("room-exit-test", finishedRoom)
        coVerify(exactly = 1) { api.leaveLobby("room-exit-test") }
    }
}
