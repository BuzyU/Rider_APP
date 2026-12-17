package com.ridervoice.mesh

import android.media.AudioRecord
import com.ridervoice.audio.AudioDevice
import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.HardwarePTTManager
import com.ridervoice.audio.RoutedDeviceInfo
import com.ridervoice.audio.RouterState
import com.ridervoice.audio.VoxEngine
import com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector
import com.ridervoice.mesh.audio.AudioRecordSource
import com.ridervoice.mesh.audio.MicController
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.ConvoyMember
import com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.convoy.MemberRole
import com.ridervoice.mesh.identity.MeshIdentity
import com.ridervoice.mesh.link.CompositeMeshLink
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.MeshLink
import com.ridervoice.mesh.link.MeshLinkState
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainStatus
import com.ridervoice.mesh.session.HolderOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.switching.Clock
import com.ridervoice.mesh.switching.LocalHealthSignals
import com.ridervoice.mesh.switching.LocalHealthSignalsProvider
import com.ridervoice.mesh.switching.MeshAutoSwitchManager
import com.ridervoice.mesh.switching.MeshOfflineRoomEngineAdapter
import com.ridervoice.mesh.switching.OfflineAvailability
import com.ridervoice.mesh.topology.MeshPositionBridge
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.AudioRoute
import com.ridervoice.mesh.transport.MicState
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransportState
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
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedChainResilienceTest {

    @get:Rule
    val testTimeout: Timeout = Timeout(15, TimeUnit.SECONDS)

    private class MemorySettings(initialEnabled: Boolean = true) : MeshRuntimeSettings {
        private val _flow = MutableStateFlow(
            MeshSettingsSnapshot(
                offlineMeshEnabled = initialEnabled,
                automaticFallbackEnabled = initialEnabled,
                warmStandbyEnabled = initialEnabled
            )
        )
        override val settingsFlow: StateFlow<MeshSettingsSnapshot> = _flow.asStateFlow()
        override val offlineMeshEnabled: Boolean get() = _flow.value.offlineMeshEnabled
        override val automaticFallbackEnabled: Boolean get() = _flow.value.automaticFallbackEnabled
        override val warmStandbyEnabled: Boolean get() = _flow.value.warmStandbyEnabled
    }

    @After
    fun tearDown() {
        OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
        Dispatchers.resetMain()
    }

    @Test
    fun compositeMeshLink_restartPrimaryOnly_keepsAwareAndBleFrameForwardingAlive() = runTest(timeout = 5.seconds) {
        val primaryState = MutableStateFlow(MeshLinkState.STOPPED)
        var primaryStopCalls = 0
        var primaryStartCalls = 0
        val primary = mockk<MeshLink>(relaxed = true) {
            every { linkId } returns "udp"
            every { state } returns primaryState
            every { incomingFrames } returns MutableSharedFlow()
            coEvery { start() } answers {
                primaryStartCalls++
                primaryState.value = MeshLinkState.RUNNING
            }
            coEvery { stop() } answers {
                primaryStopCalls++
                primaryState.value = MeshLinkState.STOPPED
            }
        }
        val awareFrames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 8)
        val awareEp = MeshEndpoint("fe80::1", 45454)
        val awareCtrl = mockk<WifiAwareLinkController>(relaxed = true) {
            every { activePeerCount } returns MutableStateFlow(1)
            every { activePeerEndpoints } returns MutableStateFlow(listOf(awareEp))
            every { incomingFrames } returns awareFrames
        }
        val bleFrames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 8)
        val bleEp = MeshEndpoint("ble-aabbccdd11223344", 128)
        val bleCtrl = mockk<BleChainLinkController>(relaxed = true) {
            every { activePeerCount } returns MutableStateFlow(1)
            every { activePeerEndpoints } returns MutableStateFlow(listOf(bleEp))
            every { incomingFrames } returns bleFrames
        }

        val composite = CompositeMeshLink(
            primaryLink = primary,
            awareController = awareCtrl,
            bleController = bleCtrl,
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val received = ArrayList<MeshFrame>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            composite.incomingFrames.collect { received.add(it) }
        }

        composite.start()
        assertEquals(1, primaryStartCalls)
        assertEquals(MeshLinkState.RUNNING, composite.state.value)

        // Simulate Wi-Fi AP disconnect / roam rebinding ONLY the primary UDP socket
        composite.restartPrimaryOnly()
        assertEquals(1, primaryStopCalls)
        assertEquals(2, primaryStartCalls)
        assertEquals(MeshLinkState.RUNNING, composite.state.value)

        // Both Wi-Fi Aware and BLE L2CAP incoming frame streams stay uninterrupted
        awareFrames.emit(MeshFrame(awareEp, byteArrayOf(1, 2, 3)))
        bleFrames.emit(MeshFrame(bleEp, byteArrayOf(4, 5, 6)))
        runCurrent()
        assertEquals(2, received.size)
        collectJob.cancel()
        composite.stop()
    }

    @Test
    fun offlineMeshVoiceTransport_enableAudio_retriesTransientHardwareFailedBeforeSucceeding() = kotlinx.coroutines.runBlocking {
        OfflineMeshGate.install(MemorySettings(true))
        val attempts = AtomicInteger(0)
        val fakeRecord = object : AudioRecordSource {
            private val releaseLatch = java.util.concurrent.CountDownLatch(1)
            override val state: Int = AudioRecord.STATE_INITIALIZED
            override val audioSessionId: Int = 7
            override fun startRecording() {}
            override fun read(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
                releaseLatch.await(50, TimeUnit.MILLISECONDS)
                return if (releaseLatch.count == 0L) -1 else sizeInBytes
            }
            override fun stop() { releaseLatch.countDown() }
            override fun release() { releaseLatch.countDown() }
        }
        val mockLink = mockk<MeshLink>(relaxed = true) {
            every { linkId } returns "udp"
            every { state } returns MutableStateFlow(MeshLinkState.RUNNING)
            every { incomingFrames } returns MutableSharedFlow()
            every { datagramRates() } returns Pair(0, 0)
            every { byteRates() } returns Pair(0, 0)
        }
        val arbiter = AudioOwnershipArbiter()
        val transport = OfflineMeshVoiceTransport(
            identityProvider = { MeshIdentity("11111111-0000-4000-8000-000000000001", "Rider 1") },
            audioOwnershipArbiter = arbiter,
            linkFactory = { mockLink },
            audioRecordFactory = {
                if (attempts.incrementAndGet() < 3) null else fakeRecord
            },
            hasMicPermission = { true },
            dispatcher = Dispatchers.IO
        )

        val session = OfflineSession.create(System.currentTimeMillis())
        transport.startDiscoveryOnly(session)
        assertTrue(arbiter.tryClaimOfflineMesh())
        transport.micController.setMicToggled(true)

        val res = transport.enableAudio()
        assertTrue("Expected Success after retry settle, got $res", res is com.ridervoice.mesh.transport.EnableAudioResult.Success)
        assertEquals(3, attempts.get())
        assertEquals(MicState.ON, transport.micState.value)

        transport.stop()
    }

    @Test
    fun autoSwitchManager_neverKillsWifiAwareWhenAwareDipsUnavailableDuringWifiRoam() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings(true))
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 100_000L
        val clock = Clock { now }
        val roomId = "room-aware-roam"
        val sid = ConvoyHash.stableSessionUuid(roomId)
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-1", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-2", MemberRole.MESH_PARTICIPANT)
            )
        )
        val rideFlow = MutableStateFlow<ActiveRideRepository.ActiveRide?>(
            ActiveRideRepository.ActiveRide(
                roomId = roomId,
                displayName = "Aware Roam",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership
            )
        )
        val repo = mockk<ActiveRideRepository>(relaxed = true) {
            every { state } returns rideFlow
        }
        val holder = OfflineSessionHolder().apply {
            setBackup(OfflineSession.create(System.currentTimeMillis()))
        }
        val awareStatus = MutableStateFlow(WifiAwareStatus.UNAVAILABLE) // transient drop when AP disconnects!
        val awareCtrl = mockk<WifiAwareLinkController>(relaxed = true) {
            every { status } returns awareStatus
            every { isAwareAvailable } returns MutableStateFlow(false)
            every { activePeerCount } returns MutableStateFlow(0)
            every { discoveredPeerCount } returns MutableStateFlow(0)
            every { activePeerMemberTags } returns MutableStateFlow(emptySet())
        }
        val bleCtrl = mockk<BleChainLinkController>(relaxed = true) {
            every { status } returns MutableStateFlow(BleChainStatus.DISABLED_BT_OFF)
            every { isBleSupported } returns MutableStateFlow(true)
            every { isBluetoothAdapterEnabled() } returns false // BT OFF on Aware phone
            every { activePeerCount } returns MutableStateFlow(0)
        }
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
            every { isLinkAlive } returns MutableStateFlow(true)
            every { hasValidRoute } returns MutableStateFlow(false)
            every { participants } returns MutableStateFlow(emptyList())
        }
        val arbiter = AudioOwnershipArbiter()
        val coordinator = mockk<VoiceSessionCoordinator>(relaxed = true) {
            every { offlineAvailability } returns MutableStateFlow(OfflineAvailability.AVAILABLE)
            every { audioOwnershipArbiter } returns arbiter
        }
        val lkManager = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.CONNECTED)
            every { participants } returns MutableStateFlow(emptyList())
        }
        val health = mockk<LocalHealthSignalsProvider>(relaxed = true) {
            coEvery { sampleSignals() } returns LocalHealthSignals(
                isValidatedInternet = true,
                isLiveKitConnected = true,
                isLiveKitReconnecting = false,
                liveKitReconnectAttempts = 0,
                isHealthProbeSuccessful = true,
                hasValidMeshRoute = false,
                isMeshTransportAlive = true
            )
        }

        val manager = MeshAutoSwitchManager(
            activeRideRepository = repo,
            liveKitManager = lkManager,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = health,
            secretProvider = HolderOfflineSecretProvider(holder),
            localOnlineIdentity = { "u-1" },
            clock = clock,
            dispatcher = dispatcher,
            wifiAwareLinkController = awareCtrl,
            bleChainLinkController = bleCtrl
        )
        try {
            manager.start()
            runCurrent()
            verify(atLeast = 1) { awareCtrl.ensureActive(any(), any()) }
            verify(exactly = 0) { awareCtrl.stop() }
            verify(exactly = 0) { awareCtrl.pauseForFallback() }
            verify(atLeast = 1) { bleCtrl.ensureActive(any(), any()) }
            verify(exactly = 0) { bleCtrl.stop() }
        } finally {
            manager.close()
        }
    }

    @Test
    fun autoSwitchManager_offlineDecisionRetrying_doesNotFlickerBackToOnlineSuspect() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings(true))
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 200_000L
        val clock = Clock { now }
        val roomId = "room-no-flicker"
        val sid = ConvoyHash.stableSessionUuid(roomId)
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-1", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-2", MemberRole.MESH_PARTICIPANT)
            )
        )
        val rideFlow = MutableStateFlow<ActiveRideRepository.ActiveRide?>(
            ActiveRideRepository.ActiveRide(
                roomId = roomId,
                displayName = "No Flicker",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership
            )
        )
        val repo = mockk<ActiveRideRepository>(relaxed = true) {
            every { state } returns rideFlow
        }
        val holder = OfflineSessionHolder().apply {
            setBackup(OfflineSession.create(System.currentTimeMillis()))
        }
        val arbiter = AudioOwnershipArbiter().apply { claimLiveKit() }
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
            every { isLinkAlive } returns MutableStateFlow(true)
            every { hasValidRoute } returns MutableStateFlow(false)
            every { participants } returns MutableStateFlow(emptyList())
        }
        val coordinator = mockk<VoiceSessionCoordinator>(relaxed = true) {
            every { offlineAvailability } returns MutableStateFlow(OfflineAvailability.AVAILABLE)
            every { activeKind } returns MutableStateFlow(com.ridervoice.mesh.transport.PeerTransportKind.ONLINE_LIVEKIT)
            every { audioOwnershipArbiter } returns arbiter
            coEvery { fallbackToMesh(any()) } returns false // simulate 1st attempt backoff while LiveKit still holds LIVEKIT
        }
        val lkManager = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.RECONNECTING)
            every { participants } returns MutableStateFlow(emptyList())
        }
        val health = mockk<LocalHealthSignalsProvider>(relaxed = true) {
            coEvery { sampleSignals() } returns LocalHealthSignals(
                isValidatedInternet = false,
                isLiveKitConnected = false,
                isLiveKitReconnecting = true,
                liveKitReconnectAttempts = 1,
                isHealthProbeSuccessful = false,
                hasValidMeshRoute = false,
                isMeshTransportAlive = true
            )
        }

        val observedStates = ArrayList<LocalTransportState>()
        val manager = MeshAutoSwitchManager(
            activeRideRepository = repo,
            liveKitManager = lkManager,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = health,
            secretProvider = HolderOfflineSecretProvider(holder),
            localOnlineIdentity = { "u-1" },
            clock = clock,
            dispatcher = dispatcher
        )
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            manager.localTransportState.collect { observedStates.add(it) }
        }
        try {
            manager.start()
            runCurrent()
            repeat(5) {
                now += 1_000L
                advanceTimeBy(1_000L)
                runCurrent()
            }
            val firstStartingIdx = observedStates.indexOfFirst { it == LocalTransportState.STARTING_OFFLINE }
            assertTrue("Expected STARTING_OFFLINE transition: $observedStates", firstStartingIdx >= 0)
            val afterStart = observedStates.drop(firstStartingIdx)
            assertTrue(
                "Once offline decision started, must never flicker back to ONLINE_SUSPECT: $afterStart",
                afterStart.none { it == LocalTransportState.ONLINE_SUSPECT }
            )
            // WP-16: isOfflineEngineActive derives from coordinator.activeKind == OFFLINE_MESH;
            // while fallbackToMesh is retrying and LiveKit still owns audio, isOfflineEngineActive stays false.
            org.junit.Assert.assertFalse(manager.isOfflineEngineActive.value)
        } finally {
            job.cancel()
            manager.close()
        }
    }

    @Test
    fun roomViewModel_smoothsFailedAndConnectingToReconnectingOnceRideConnected() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings(true))
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        val lkState = MutableStateFlow(ConnectionState.CONNECTING)
        val lk = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns lkState
            every { isUserMuted } returns MutableStateFlow(false)
            every { deafened } returns MutableStateFlow(false)
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeaker } returns MutableStateFlow(null)
            every { remoteLocations } returns MutableStateFlow(emptyMap())
            every { convoyRoute } returns MutableStateFlow(null)
            every { inRideSosAlert } returns MutableStateFlow(null)
            every { convoyEnded } returns MutableStateFlow(false)
            every { removedFromConvoy } returns MutableStateFlow(false)
            every { roomFault } returns MutableSharedFlow()
        }
        val offlineActive = MutableStateFlow(false)
        val autoSwitch = mockk<MeshAutoSwitchManager>(relaxed = true) {
            every { isOfflineEngineActive } returns offlineActive
        }
        val micController = mockk<MicController>(relaxed = true) {
            every { micToggleOn } returns MutableStateFlow(false)
            every { pttHeld } returns MutableStateFlow(false)
            every { voxEnabled } returns MutableStateFlow(true)
            every { voxArmed } returns MutableStateFlow(false)
        }
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { this@mockk.micController } returns micController
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeakers } returns MutableStateFlow(emptySet())
            every { deafened } returns MutableStateFlow(false)
            every { audioRoute } returns MutableStateFlow(AudioRoute.SPEAKER)
            every { currentAmplitude } returns MutableStateFlow(0f)
        }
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
            every { currentAmplitude } returns MutableStateFlow(0f)
        }
        val api = mockk<ApiService>(relaxed = true)
        val vm = RoomViewModel(
            apiService = api,
            liveKitManager = lk,
            locationService = mockk<LocationService>(relaxed = true) {
                every { currentLocation } returns MutableStateFlow(null)
            },
            audioDeviceRouter = router,
            voxEngine = vox,
            networkResilienceManager = mockk<NetworkResilienceManager>(relaxed = true) {
                every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED)
            },
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = SecurePreferences(null),
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = mockk<NetworkDiagnosticsCollector>(relaxed = true) {
                every { isCollecting } returns MutableStateFlow(false)
                every { latestSelfMetric } returns MutableStateFlow(null)
                every { sampleCount } returns MutableStateFlow(0)
            },
            activeRideRepository = ActiveRideRepository(prefs = null, api = api),
            offlineEnginePort = MeshOfflineRoomEngineAdapter(
                autoSwitch,
                meshTransport,
                MeshPositionBridge(),
                testDispatcher
            )
        )

        // Initial connect shows CONNECTING cleanly, then CONNECTED ("ONLINE")
        assertEquals(ConnectionState.CONNECTING, vm.connectionState.value)
        lkState.value = ConnectionState.CONNECTED
        assertEquals(ConnectionState.CONNECTED, vm.connectionState.value)

        // Once connected, internet loss never flickers through CONNECTING or red FAILED ("NO SIGNAL")
        lkState.value = ConnectionState.RECONNECTING
        assertEquals(ConnectionState.RECONNECTING, vm.connectionState.value)
        lkState.value = ConnectionState.CONNECTING
        assertEquals(ConnectionState.RECONNECTING, vm.connectionState.value)
        lkState.value = ConnectionState.FAILED
        assertNotEquals(ConnectionState.FAILED, vm.connectionState.value)
        assertEquals(ConnectionState.RECONNECTING, vm.connectionState.value)

        // Offline chain switches on -> steady DISCONNECTED ("OFFLINE")
        offlineActive.value = true
        assertEquals(ConnectionState.DISCONNECTED, vm.connectionState.value)
    }

    @Test
    fun automaticSwitchStateMachine_allowOfflineWithoutRoute_retriesFromFallbackUnavailable() = runTest(timeout = 5.seconds) {
        var now = 10_000L
        var handoffAttempt = 0
        val sm = com.ridervoice.mesh.switching.AutomaticSwitchStateMachine(
            config = com.ridervoice.mesh.switching.AntiFlappingConfig(
                failureConfirmationMs = 1_000L,
                offlineRetryBaseMs = 2_000L,
                allowOfflineWithoutRoute = true
            ),
            isGateAllowed = { true },
            clock = Clock { now },
            onHandoffToOffline = {
                handoffAttempt++
                handoffAttempt >= 2
            }
        )
        sm.beginSession("solo-retry", now)
        val totalLossNoRoute = LocalHealthSignals(
            isValidatedInternet = false,
            isLiveKitConnected = false,
            isLiveKitReconnecting = true,
            liveKitReconnectAttempts = 1,
            isHealthProbeSuccessful = false,
            hasValidMeshRoute = false,
            isMeshTransportAlive = true,
            offlineAvailable = true
        )

        sm.evaluate(totalLossNoRoute, offlineAvailable = true)
        assertEquals(com.ridervoice.mesh.switching.AutoSwitchState.ONLINE_SUSPECT, sm.state.value)

        now += 1_100L
        sm.evaluate(totalLossNoRoute, offlineAvailable = true)
        assertEquals(com.ridervoice.mesh.switching.AutoSwitchState.FALLBACK_UNAVAILABLE, sm.state.value)

        // Exponential retry backoff after failure 1 is 2_000L * 2 = 4_000L
        now += 4_100L
        sm.evaluate(totalLossNoRoute, offlineAvailable = true)
        assertEquals(2, handoffAttempt)
        assertEquals(com.ridervoice.mesh.switching.AutoSwitchState.OFFLINE_ACTIVE, sm.state.value)
    }

    @Test
    fun bleChainProtocol_mixedAwareAndNonAware_bridgesNonAwareFromAnyTagOrder() {
        val awareB = "000000000000000b"
        val awareC = "000000000000000c"
        val nonAwareLower = "0000000000000001"
        val nonAwareHigher = "000000000000000f"
        val now = 1_000L

        // Case 1: non-Aware has LOWER tag (01 < 0b, 0c) -> non-Aware initiates to AwareB with 0ms wait
        val targetsFromNonAware = com.ridervoice.mesh.link.ble.BleChainProtocol.planConnectTargets(
            localTagHex = nonAwareLower,
            plannedChainTagHexes = listOf(nonAwareLower, awareB, awareC),
            discoveredPeers = listOf(
                com.ridervoice.mesh.link.ble.BleChainProtocol.BlePlannerPeer(awareB, isAwareCapable = true, firstSeenMs = now, nextRetryMs = 0L),
                com.ridervoice.mesh.link.ble.BleChainProtocol.BlePlannerPeer(awareC, isAwareCapable = true, firstSeenMs = now, nextRetryMs = 0L)
            ),
            activeTagHexes = emptySet(),
            activeAwareTagHexes = emptySet(),
            connectingTagHexes = emptySet(),
            localAwareSupported = false,
            nowMs = now
        )
        assertEquals(listOf(awareB), targetsFromNonAware)

        // Case 2: non-Aware has HIGHER tag (0b < 0c < 0f) and AwareB already talks to AwareC over NAN ->
        // AwareB skips AwareC (in activeAwareTagHexes) and connects immediately (0ms wait) to non-Aware 0f!
        val targetsFromAware = com.ridervoice.mesh.link.ble.BleChainProtocol.planConnectTargets(
            localTagHex = awareB,
            plannedChainTagHexes = listOf(awareB, awareC, nonAwareHigher),
            discoveredPeers = listOf(
                com.ridervoice.mesh.link.ble.BleChainProtocol.BlePlannerPeer(awareC, isAwareCapable = true, firstSeenMs = now, nextRetryMs = 0L),
                com.ridervoice.mesh.link.ble.BleChainProtocol.BlePlannerPeer(nonAwareHigher, isAwareCapable = false, firstSeenMs = now, nextRetryMs = 0L)
            ),
            activeTagHexes = emptySet(),
            activeAwareTagHexes = setOf(awareC),
            connectingTagHexes = emptySet(),
            localAwareSupported = true,
            nowMs = now
        )
        assertEquals(listOf(nonAwareHigher), targetsFromAware)
    }

    @Test
    fun fallbackToMesh_deviceLostLiveKitBeforeFallback_preservesVoxIntentBidirectionally() = runTest(timeout = 5.seconds) {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val lkConn = MutableStateFlow(ConnectionState.RECONNECTING)
        val muted = MutableStateFlow(false)
        val lkPort = object : com.ridervoice.mesh.transport.LiveKitPort {
            override val connectionState: StateFlow<ConnectionState> = lkConn.asStateFlow()
            override val activeSpeaker: StateFlow<String?> = MutableStateFlow(null)
            override val participants: StateFlow<List<com.ridervoice.models.Participant>> = MutableStateFlow(emptyList())
            override val isUserMuted: StateFlow<Boolean> = muted.asStateFlow()
            override val deafened: StateFlow<Boolean> = MutableStateFlow(false)
            // Simulates real LiveKitManagerPort where voxRunningCheck returns false once DISCONNECTED/RECONNECTING
            override val isVoxRunning: Boolean get() = lkConn.value == ConnectionState.CONNECTED
            override suspend fun connect(url: String, roomId: String, tokenProvider: suspend () -> String, expectedLkRoomName: String?) {}
            override fun disconnect() {}
            override fun setUserMuted(m: Boolean) { muted.value = m }
            override fun setDeafened(d: Boolean) {}
        }
        val arbiter = AudioOwnershipArbiter()
        val liveKitTransport = com.ridervoice.mesh.transport.LiveKitVoiceTransport(
            liveKitPort = lkPort,
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            dispatcher = testDispatcher,
            openMicPreferred = { true }
        )

        // Verify connected -> lost before fallback preserves both connected history and openMicPreferred intent
        lkConn.value = ConnectionState.CONNECTED
        testScheduler.runCurrent()
        lkConn.value = ConnectionState.RECONNECTING
        testScheduler.runCurrent()
        assertTrue(liveKitTransport.hadVoxActiveBeforeLoss())

        val meshVox = MutableStateFlow(false)
        val micCtrl = mockk<MicController>(relaxed = true) {
            every { voxEnabled } returns meshVox.asStateFlow()
            every { setVoxEnabled(any()) } answers { meshVox.value = firstArg<Boolean>() }
        }
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
            every { hasValidRoute } returns MutableStateFlow(true)
            every { micState } returns MutableStateFlow(MicState.OFF)
            every { micController } returns micCtrl
            coEvery { enableAudio() } returns com.ridervoice.mesh.transport.EnableAudioResult.Success
        }
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = liveKitTransport,
            meshTransport = meshTransport,
            audioOwnershipArbiter = arbiter,
            clock = { testScheduler.currentTime },
            dispatcher = testDispatcher
        )

        assertTrue(coordinator.fallbackToMesh())
        assertTrue("Device losing LiveKit before fallback must still arm mesh VOX", meshVox.value)
    }

    @Test
    fun roomViewModel_resetsStaleConvoyEnded_onInitAndJoinRoom() = runTest(timeout = 5.seconds) {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        try {
            val lkMgr = mockk<LiveKitManager>(relaxed = true) {
                every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
                every { participants } returns MutableStateFlow(emptyList())
                every { activeSpeaker } returns MutableStateFlow(null)
                every { remoteLocations } returns MutableStateFlow(emptyMap())
                every { isMicEnabled } returns MutableStateFlow(false)
                every { deafened } returns MutableStateFlow(false)
                every { convoyRoute } returns MutableStateFlow(null)
                every { convoyEnded } returns MutableStateFlow(true)
                every { removedFromConvoy } returns MutableStateFlow(false)
                every { roomFault } returns MutableSharedFlow()
                every { inRideSosAlert } returns MutableStateFlow(null)
            }
            val api = mockk<ApiService>(relaxed = true)
            com.ridervoice.state.RoomViewModel(
                apiService = api,
                liveKitManager = lkMgr,
                locationService = mockk<LocationService>(relaxed = true) {
                    every { currentLocation } returns MutableStateFlow(null)
                },
                audioDeviceRouter = mockk<AudioDeviceRouter>(relaxed = true) {
                    every { activeDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
                    every { routerState } returns MutableStateFlow(RouterState.ACTIVE)
                    every { requestedDevice } returns MutableStateFlow<AudioDevice>(AudioDevice.Speakerphone)
                    every { routedInput } returns MutableStateFlow(RoutedDeviceInfo())
                    every { routedOutput } returns MutableStateFlow(RoutedDeviceInfo())
                },
                voxEngine = mockk<VoxEngine>(relaxed = true) {
                    every { isMicOpen } returns MutableStateFlow(false)
                    every { noiseFloor } returns MutableStateFlow(300f)
                    every { currentAmplitude } returns MutableStateFlow(0f)
                },
                networkResilienceManager = mockk<NetworkResilienceManager>(relaxed = true) {
                    every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED)
                },
                rideRecorder = mockk<RideRecorder>(relaxed = true),
                thermalManager = mockk<ThermalManager>(relaxed = true),
                serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
                securePrefs = SecurePreferences(null),
                hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
                networkDiagnosticsCollector = mockk<NetworkDiagnosticsCollector>(relaxed = true) {
                    every { isCollecting } returns MutableStateFlow(false)
                    every { latestSelfMetric } returns MutableStateFlow(null)
                    every { sampleCount } returns MutableStateFlow(0)
                },
                activeRideRepository = ActiveRideRepository(prefs = null, api = api),
                offlineEnginePort = null
            )

            verify(atLeast = 1) { lkMgr.resetConvoyEnded() }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun activeRideRepository_clearLeft_retainsRecentConvoyForRejoin_andClearEndedWipesIt() = runTest(timeout = 5.seconds) {
        val api = mockk<ApiService>(relaxed = true)
        coEvery { api.getLobbyStatus("room-recent-1") } returns retrofit2.Response.success(
            com.ridervoice.models.LobbyStatus(
                roomId = "room-recent-1",
                convoyName = "Mountain Run",
                isHost = false,
                isRideStarted = true,
                joinCode = "ABCD1234"
            )
        )
        val repo = ActiveRideRepository(prefs = null, api = api)
        repo.enterLobby(roomId = "room-recent-1", name = "Mountain Run", isHost = false, joinCode = "ABCD1234")
        repo.goLive()

        repo.clear(ActiveRideRepository.ClearReason.LEFT)
        org.junit.Assert.assertNull(repo.state.value)
        org.junit.Assert.assertNotNull("Recent convoy should remain rejoinable after LEFT", repo.recentConvoy.value)
        assertEquals("Mountain Run", repo.recentConvoy.value?.displayName)

        val rejoined = repo.prepareRejoinRecentConvoy()
        assertTrue(rejoined.isSuccess)
        assertEquals(ActiveRideRepository.Phase.LIVE, repo.state.value?.phase)
        assertEquals("Mountain Run", repo.state.value?.displayName)

        repo.clear(ActiveRideRepository.ClearReason.ENDED_BY_HOST)
        org.junit.Assert.assertNull("Ended convoy must clear recent rejoin card", repo.recentConvoy.value)
    }

    @Test
    fun voiceAudioProcessor_boostsQuietSpeech_filtersWindAndPreservesSilence() {
        val proc = com.ridervoice.mesh.audio.VoiceAudioProcessor()
        // Quiet 440 Hz tone (~450 RMS) simulates weak VOICE_COMMUNICATION mic capture
        val quietSpeech = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val bb = java.nio.ByteBuffer.wrap(quietSpeech).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until MeshConfig.SAMPLES_PER_FRAME) {
            val s = (650.0 * kotlin.math.sin(2.0 * Math.PI * 440.0 * i / MeshConfig.SAMPLE_RATE)).toInt().toShort()
            bb.putShort(s)
        }
        var processed = quietSpeech.copyOf()
        repeat(8) {
            processed = proc.processFrame(quietSpeech, inPlace = false)
        }
        val outBuf = java.nio.ByteBuffer.wrap(processed).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var sumSq = 0.0
        for (i in 0 until MeshConfig.SAMPLES_PER_FRAME) {
            val s = outBuf.short.toDouble()
            sumSq += s * s
        }
        val outRms = kotlin.math.sqrt(sumSq / MeshConfig.SAMPLES_PER_FRAME)
        assertTrue("Quiet speech RMS should be boosted clearly above input ($outRms)", outRms > 900.0)

        // Low silence must NOT be amplified into loud noise
        val quietSilence = ByteArray(MeshConfig.BYTES_PER_FRAME) { i -> if (i % 2 == 0) 20 else 0 }
        val silenceOut = proc.processFrame(quietSilence, inPlace = false)
        val sBuf = java.nio.ByteBuffer.wrap(silenceOut).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var silSumSq = 0.0
        for (i in 0 until MeshConfig.SAMPLES_PER_FRAME) {
            val v = sBuf.short.toDouble()
            silSumSq += v * v
        }
        val silRms = kotlin.math.sqrt(silSumSq / MeshConfig.SAMPLES_PER_FRAME)
        assertTrue("Silence/noise floor must stay quiet ($silRms)", silRms < 120.0)
    }

    @Test
    fun bleChainProtocol_reverseFallback_connectsAsymmetricDiscoveryPastGrace() {
        val peerA = "000000000000000a"
        val localB = "000000000000000b"
        val discovered = listOf(
            com.ridervoice.mesh.link.ble.BleChainProtocol.BlePlannerPeer(
                memberTagHex = peerA,
                isAwareCapable = false,
                firstSeenMs = 1_000L,
                nextRetryMs = 0L
            )
        )
        // Before reverse grace: only lower-tag initiates
        val beforeGrace = com.ridervoice.mesh.link.ble.BleChainProtocol.planConnectTargets(
            localTagHex = localB,
            plannedChainTagHexes = listOf(peerA, localB),
            discoveredPeers = discovered,
            activeTagHexes = emptySet(),
            activeAwareTagHexes = emptySet(),
            connectingTagHexes = emptySet(),
            localAwareSupported = false,
            nowMs = 4_000L,
            allowReverseFallback = true
        )
        assertTrue(beforeGrace.isEmpty())

        // Past REVERSE_INITIATOR_GRACE_MS while still isolated: higher-tag connects to nearest lower neighbor
        val afterGrace = com.ridervoice.mesh.link.ble.BleChainProtocol.planConnectTargets(
            localTagHex = localB,
            plannedChainTagHexes = listOf(peerA, localB),
            discoveredPeers = discovered,
            activeTagHexes = emptySet(),
            activeAwareTagHexes = emptySet(),
            connectingTagHexes = emptySet(),
            localAwareSupported = false,
            nowMs = 1_000L + com.ridervoice.mesh.link.ble.BleChainProtocol.REVERSE_INITIATOR_GRACE_MS,
            allowReverseFallback = true
        )
        assertEquals(listOf(peerA), afterGrace)

        // Already has an active BLE link -> never reverse-connects blindly
        val withExistingLink = com.ridervoice.mesh.link.ble.BleChainProtocol.planConnectTargets(
            localTagHex = localB,
            plannedChainTagHexes = listOf(peerA, localB),
            discoveredPeers = discovered,
            activeTagHexes = setOf("000000000000000c"),
            activeAwareTagHexes = emptySet(),
            connectingTagHexes = emptySet(),
            localAwareSupported = false,
            nowMs = 20_000L,
            allowReverseFallback = true
        )
        assertTrue(withExistingLink.isEmpty())
    }

    @Test
    fun micController_calibratedVoxOpensOnNormalSpeechAndRespectsUserMute() = runTest {
        val controller = com.ridervoice.mesh.audio.MicControllerImpl(
            audioEnabled = { true },
            applyCapture = {},
            voxDetector = com.ridervoice.audio.VoxDetector(
                cfg = com.ridervoice.audio.VoxConfig(
                    initialFloor = 200f,
                    minFloor = 70f,
                    openRatio = 2.6f,
                    closeRatio = 1.6f,
                    attackMs = 40,
                    holdMs = 950
                )
            ),
            scope = backgroundScope,
            initialVoxEnabled = true
        )
        val speechPcm = ByteArray(MeshConfig.BYTES_PER_FRAME)
        val bb = java.nio.ByteBuffer.wrap(speechPcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until MeshConfig.SAMPLES_PER_FRAME) {
            val s = (950.0 * kotlin.math.sin(2.0 * Math.PI * 500.0 * i / MeshConfig.SAMPLE_RATE)).toInt().toShort()
            bb.putShort(s)
        }
        var now = 1_000L
        var opened = false
        repeat(4) {
            if (controller.shouldTransmitPcmFrame(speechPcm, nowMs = now)) opened = true
            now += 20L
        }
        assertTrue("Normal ~670 RMS speech must open calibrated offline VOX", opened)
        assertTrue(controller.voxArmed.value)

        controller.setUserMuted(true)
        org.junit.Assert.assertFalse("Explicit user mute must close VOX and block transmit", controller.shouldTransmitPcmFrame(speechPcm, nowMs = now + 20L))
        org.junit.Assert.assertFalse(controller.voxArmed.value)
    }

    @Test
    fun coordinator_voxAndDeafenSymmetryAcrossFallbackAndRecovery() = runTest(timeout = 5.seconds) {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val lkConn = MutableStateFlow(ConnectionState.CONNECTED)
        val lkMuted = MutableStateFlow(false)
        val lkDeaf = MutableStateFlow(false)
        var lkVoxStopped = false
        val lkPort = object : com.ridervoice.mesh.transport.LiveKitPort {
            override val connectionState: StateFlow<ConnectionState> = lkConn.asStateFlow()
            override val activeSpeaker: StateFlow<String?> = MutableStateFlow(null)
            override val participants: StateFlow<List<com.ridervoice.models.Participant>> = MutableStateFlow(emptyList())
            override val isUserMuted: StateFlow<Boolean> = lkMuted.asStateFlow()
            override val deafened: StateFlow<Boolean> = lkDeaf.asStateFlow()
            override val isVoxRunning: Boolean get() = lkConn.value == ConnectionState.CONNECTED && !lkVoxStopped
            override suspend fun connect(url: String, roomId: String, tokenProvider: suspend () -> String, expectedLkRoomName: String?) {}
            override fun disconnect() {}
            override fun setUserMuted(muted: Boolean) { lkMuted.value = muted }
            override fun setDeafened(deafened: Boolean) { lkDeaf.value = deafened }
            override fun stopVox() { lkVoxStopped = true }
            override fun restartVoxIfPreviouslyRunning() { lkVoxStopped = false }
        }
        val arbiter = AudioOwnershipArbiter()
        val liveKitTransport = com.ridervoice.mesh.transport.LiveKitVoiceTransport(
            liveKitPort = lkPort,
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            dispatcher = testDispatcher,
            openMicPreferred = { true }
        )

        val micToggle = MutableStateFlow(false)
        val micVox = MutableStateFlow(false)
        val micUserMuted = MutableStateFlow(false)
        val micCtrl = mockk<MicController>(relaxed = true) {
            every { micToggleOn } returns micToggle.asStateFlow()
            every { pttHeld } returns MutableStateFlow(false)
            every { voxEnabled } returns micVox.asStateFlow()
            every { userMuted } returns micUserMuted.asStateFlow()
            every { setMicToggled(any()) } answers { micToggle.value = firstArg<Boolean>() }
            every { setVoxEnabled(any()) } answers { micVox.value = firstArg<Boolean>() }
            every { setUserMuted(any()) } answers { micUserMuted.value = firstArg<Boolean>() }
        }
        val meshDeaf = MutableStateFlow(false)
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
            every { hasValidRoute } returns MutableStateFlow(true)
            every { micState } returns MutableStateFlow(MicState.ON)
            every { micController } returns micCtrl
            every { deafened } returns meshDeaf.asStateFlow()
            coEvery { setDeafened(any()) } answers { meshDeaf.value = firstArg<Boolean>() }
            coEvery { enableAudio() } returns com.ridervoice.mesh.transport.EnableAudioResult.Success
        }
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = liveKitTransport,
            meshTransport = meshTransport,
            audioOwnershipArbiter = arbiter,
            clock = { testScheduler.currentTime },
            dispatcher = testDispatcher
        )

        assertTrue(coordinator.fallbackToMesh())
        assertTrue("Offline VOX must arm when LiveKit VOX was active", micVox.value)
        org.junit.Assert.assertFalse("Offline hot-mic toggle must stay false so VOX gating actually works", micToggle.value)
        org.junit.Assert.assertFalse(micUserMuted.value)

        // Rider toggles both Deafen ON and User Mute ON while offline, then LiveKit recovers
        meshDeaf.value = true
        micUserMuted.value = true
        assertTrue(coordinator.recoverToLiveKit())
        assertTrue("Offline deafen=true must survive recovery to LiveKit", lkDeaf.value)
        assertTrue("Offline userMuted=true must survive recovery to LiveKit", lkMuted.value)
    }

    @Test
    fun activeRideRepository_applyTokenPayload_persistsOfflineBackupCode() {
        val repo = ActiveRideRepository(prefs = null, api = mockk(relaxed = true))
        repo.enterLobby(roomId = "room-bk-1", name = "Backup Convoy", isHost = true, joinCode = "ABCD1234")
        repo.applyTokenPayload(
            com.ridervoice.models.TokenPayload(
                token = "tok",
                livekitUrl = "wss://lk.test",
                roomId = "room-bk-1",
                roomName = "Backup Convoy",
                offlineBackupCode = "K7QXM2PA9TDE4WZH"
            )
        )
        assertEquals("K7QXM2PA9TDE4WZH", repo.state.value?.offlineBackupCode)
    }

    @Test
    fun roomViewModel_voxModeMicRepresentationAndRoutePreservationAcrossSwitch() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings(true))
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        val lkConn = MutableStateFlow(ConnectionState.CONNECTED)
        val lkUserMuted = MutableStateFlow(false)
        val lkMicEnabled = MutableStateFlow(false)
        val lk = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns lkConn
            every { isUserMuted } returns lkUserMuted
            every { isMicEnabled } returns lkMicEnabled
            every { deafened } returns MutableStateFlow(false)
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeaker } returns MutableStateFlow(null)
            every { remoteLocations } returns MutableStateFlow(emptyMap())
            every { convoyRoute } returns MutableStateFlow(null)
            every { inRideSosAlert } returns MutableStateFlow(null)
            every { convoyEnded } returns MutableStateFlow(false)
            every { removedFromConvoy } returns MutableStateFlow(false)
            every { roomFault } returns MutableSharedFlow()
        }
        val routerState = MutableStateFlow(RouterState.ACTIVE)
        val activeDevice = MutableStateFlow<AudioDevice>(AudioDevice.BluetoothSco("Cardo"))
        val router = mockk<AudioDeviceRouter>(relaxed = true) {
            every { this@mockk.routerState } returns routerState
            every { this@mockk.activeDevice } returns activeDevice
            every { requestedDevice } returns activeDevice
            every { routedInput } returns MutableStateFlow(RoutedDeviceInfo())
            every { routedOutput } returns MutableStateFlow(RoutedDeviceInfo())
        }
        val vox = mockk<VoxEngine>(relaxed = true) {
            every { isMicOpen } returns MutableStateFlow(false)
            every { noiseFloor } returns MutableStateFlow(180f)
            every { currentAmplitude } returns MutableStateFlow(0f)
        }
        val offlineActive = MutableStateFlow(false)
        val autoSwitch = mockk<MeshAutoSwitchManager>(relaxed = true) {
            every { isOfflineEngineActive } returns offlineActive
        }
        val offToggle = MutableStateFlow(false)
        val offPtt = MutableStateFlow(false)
        val offVoxEn = MutableStateFlow(true)
        val offVoxArm = MutableStateFlow(false)
        val offMuted = MutableStateFlow(false)
        val offFloor = MutableStateFlow(145f)
        val offDeaf = MutableStateFlow(false)
        val offRoute = MutableStateFlow(com.ridervoice.mesh.transport.AudioRoute.SPEAKER)
        val offAmp = MutableStateFlow(0f)
        val realMicController = com.ridervoice.mesh.audio.MicControllerImpl(
            audioEnabled = { true },
            applyCapture = {},
            scope = backgroundScope,
            initialVoxEnabled = true
        )
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { micController } returns realMicController
            every { participants } returns MutableStateFlow(emptyList())
            every { activeSpeakers } returns MutableStateFlow(emptySet())
            every { deafened } returns offDeaf.asStateFlow()
            every { audioRoute } returns offRoute.asStateFlow()
            every { currentAmplitude } returns offAmp.asStateFlow()
            coEvery { setAudioRoute(any()) } answers {
                offRoute.value = firstArg()
            }
            coEvery { setDeafened(any()) } answers {
                offDeaf.value = firstArg()
            }
        }
        val adapter = com.ridervoice.mesh.switching.MeshOfflineRoomEngineAdapter(
            autoSwitchManager = autoSwitch,
            meshTransport = meshTransport,
            positionBridge = com.ridervoice.mesh.topology.MeshPositionBridge(),
            dispatcher = testDispatcher
        )
        val prefs = SecurePreferences(null)
        val api = mockk<ApiService>(relaxed = true)
        val vm = RoomViewModel(
            apiService = api,
            liveKitManager = lk,
            locationService = mockk<LocationService>(relaxed = true) {
                every { currentLocation } returns MutableStateFlow(null)
            },
            audioDeviceRouter = router,
            voxEngine = vox,
            networkResilienceManager = mockk<NetworkResilienceManager>(relaxed = true) {
                every { networkHealth } returns MutableStateFlow(NetworkHealth.CONNECTED)
            },
            rideRecorder = mockk<RideRecorder>(relaxed = true),
            thermalManager = mockk<ThermalManager>(relaxed = true),
            serviceWatchdog = mockk<ServiceWatchdog>(relaxed = true),
            securePrefs = prefs,
            hardwarePTTManager = mockk<HardwarePTTManager>(relaxed = true),
            networkDiagnosticsCollector = mockk<com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector>(relaxed = true) {
                every { isCollecting } returns MutableStateFlow(false)
                every { latestSelfMetric } returns MutableStateFlow(null)
                every { sampleCount } returns MutableStateFlow(0)
            },
            activeRideRepository = ActiveRideRepository(prefs = null, api = api),
            offlineEnginePort = adapter
        )

        // Wait — also ensure online VOX unmuted shows MIC ON even when voice gate closed
        assertTrue("Online VOX unmuted must show MIC ON", vm.isMicEnabled.value)
        lkUserMuted.value = true
        assertTrue("Online mute must immediately show MUTED", !vm.isMicEnabled.value)
        lkUserMuted.value = false

        // Simulate AudioDeviceRouter stopping BEFORE isOfflineEngineActive flips to true
        routerState.value = RouterState.IDLE
        offlineActive.value = true
        testScheduler.runCurrent()

        io.mockk.coVerify(atLeast = 1) { meshTransport.setAudioRoute(com.ridervoice.mesh.transport.AudioRoute.BLUETOOTH) }
        assertEquals(com.ridervoice.mesh.transport.AudioRoute.BLUETOOTH, offRoute.value)
        assertTrue("Offline VOX unmuted must show MIC ON instead of stale MUTED", vm.isMicEnabled.value)
        org.junit.Assert.assertEquals(realMicController.noiseFloor.value, vm.noiseFloor.value, 0.1f)

        // Toggling mute while offline in VOX mode must mute user without turning on hot mic
        vm.toggleMute()
        assertTrue(realMicController.userMuted.value)
        org.junit.Assert.assertFalse(realMicController.micToggleOn.value)
        org.junit.Assert.assertFalse(vm.isMicEnabled.value)

        // Deafen offline does not clobber paused LiveKit and updates offline deafened cleanly
        vm.setDeafened(true)
        testScheduler.runCurrent()
        assertTrue(vm.deafened.value)
        assertTrue(offDeaf.value)

        // Suppress unused test helper locals if optimized
        assertTrue(offToggle.value == false && offPtt.value == false && offVoxEn.value && offVoxArm.value == false && offMuted.value == false && offFloor.value > 0f)
    }

    @Test
    fun liveKitVoiceTransport_resetCoordinatorPauseOnRideEnd_clearsSilentProbeAndMuteForNextRide() = runTest(timeout = 5.seconds) {
        val testDispatcher = UnconfinedTestDispatcher(testScheduler)
        val lkConn = MutableStateFlow(ConnectionState.CONNECTED)
        val lkMuted = MutableStateFlow(false)
        val lkDeaf = MutableStateFlow(false)
        var silentProbe = false
        val lkPort = object : com.ridervoice.mesh.transport.LiveKitPort {
            override val connectionState: StateFlow<ConnectionState> = lkConn.asStateFlow()
            override val activeSpeaker: StateFlow<String?> = MutableStateFlow(null)
            override val participants: StateFlow<List<com.ridervoice.models.Participant>> = MutableStateFlow(emptyList())
            override val isUserMuted: StateFlow<Boolean> = lkMuted.asStateFlow()
            override val deafened: StateFlow<Boolean> = lkDeaf.asStateFlow()
            override val isVoxRunning: Boolean get() = !silentProbe && lkConn.value == ConnectionState.CONNECTED
            override suspend fun connect(url: String, roomId: String, tokenProvider: suspend () -> String, expectedLkRoomName: String?) {}
            override fun disconnect() {}
            override fun setUserMuted(muted: Boolean) { lkMuted.value = muted }
            override fun setDeafened(deafened: Boolean) { lkDeaf.value = deafened }
            override fun setSilentProbeMode(enabled: Boolean) { silentProbe = enabled }
        }
        val transport = com.ridervoice.mesh.transport.LiveKitVoiceTransport(
            liveKitPort = lkPort,
            audioOwnershipArbiter = AudioOwnershipArbiter(),
            gateAllowed = { true },
            dispatcher = testDispatcher
        )
        transport.pause()
        assertTrue(silentProbe)
        assertTrue(lkMuted.value)
        assertTrue(lkDeaf.value)

        // User leaves/ends ride while still offline -> next ride must not inherit stuck silentProbeMode or mute/deafen
        transport.resetCoordinatorPauseOnRideEnd()
        org.junit.Assert.assertFalse("silentProbeMode must be reset for subsequent ride", silentProbe)
        org.junit.Assert.assertFalse("isUserMuted must be restored after coordinator pause cleanup", lkMuted.value)
        org.junit.Assert.assertFalse("deafened must be restored after coordinator pause cleanup", lkDeaf.value)
    }

    @Test
    fun forwardingEngine_duplicateHelloOverAware_stillNotesAuthenticatedEndpoint() {
        val now = 100_000L
        val clock = { now }
        val session = OfflineSession.create(now)
        val idSender = java.util.UUID.randomUUID().toString()
        val idRecv = java.util.UUID.randomUUID().toString()
        val senderMgr = com.ridervoice.mesh.session.SessionManager(session, idSender, clock, clock)
        val recvMgr = com.ridervoice.mesh.session.SessionManager(session, idRecv, clock, clock)
        val senderGraph = com.ridervoice.mesh.graph.MeshGraphRepository(idSender, "Sender", clock, clock)
        val recvGraph = com.ridervoice.mesh.graph.MeshGraphRepository(idRecv, "Receiver", clock, clock)
        val sentFrames = mutableListOf<Pair<com.ridervoice.mesh.link.MeshEndpoint, ByteArray>>()
        val senderLink = object : com.ridervoice.mesh.link.MeshLink {
            override val linkId: String = "sender-link"
            override val state = MutableStateFlow(com.ridervoice.mesh.link.MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<com.ridervoice.mesh.link.MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints(): Set<com.ridervoice.mesh.link.MeshEndpoint> =
                setOf(com.ridervoice.mesh.link.MeshEndpoint("ble://0001", 1))
            override fun send(endpoint: com.ridervoice.mesh.link.MeshEndpoint, payload: ByteArray): Boolean {
                sentFrames.add(endpoint to payload)
                return true
            }
        }
        val notedEndpoints = mutableListOf<com.ridervoice.mesh.link.MeshEndpoint>()
        val recvLink = object : com.ridervoice.mesh.link.MeshLink {
            override val linkId: String = "recv-link"
            override val state = MutableStateFlow(com.ridervoice.mesh.link.MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<com.ridervoice.mesh.link.MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints(): Set<com.ridervoice.mesh.link.MeshEndpoint> = emptySet()
            override fun send(endpoint: com.ridervoice.mesh.link.MeshEndpoint, payload: ByteArray) = true
            override fun noteAuthenticatedEndpoint(endpoint: com.ridervoice.mesh.link.MeshEndpoint) {
                notedEndpoints.add(endpoint)
            }
        }
        val senderEngine = com.ridervoice.mesh.forwarding.ForwardingEngine(
            selfId = idSender,
            selfName = "Sender",
            sessionManager = senderMgr,
            graphRepository = senderGraph,
            routingTable = com.ridervoice.mesh.routing.RoutingTable(),
            ttlPolicy = com.ridervoice.mesh.forwarding.TtlPolicy(clock = clock, monotonicClock = clock),
            link = senderLink,
            clock = clock,
            monotonicClock = clock,
            onLocalVoicePacket = {}
        )
        val recvEngine = com.ridervoice.mesh.forwarding.ForwardingEngine(
            selfId = idRecv,
            selfName = "Receiver",
            sessionManager = recvMgr,
            graphRepository = recvGraph,
            routingTable = com.ridervoice.mesh.routing.RoutingTable(),
            ttlPolicy = com.ridervoice.mesh.forwarding.TtlPolicy(clock = clock, monotonicClock = clock),
            link = recvLink,
            clock = clock,
            monotonicClock = clock,
            onLocalVoicePacket = {}
        )
        senderEngine.originateHello(listOf(com.ridervoice.mesh.link.MeshEndpoint("ble://0001", 1)))
        val helloBytes = sentFrames.single().second

        val bleEp = com.ridervoice.mesh.link.MeshEndpoint("ble://0001", 1)
        val awareEp = com.ridervoice.mesh.link.MeshEndpoint("fe80::1%aware_data0", 45123)
        recvEngine.onIncomingFrame(com.ridervoice.mesh.link.MeshFrame(bleEp, helloBytes))
        recvEngine.onIncomingFrame(com.ridervoice.mesh.link.MeshFrame(awareEp, helloBytes))

        assertTrue("Aware endpoint must be authenticated even when BLE delivered same HELLO seq first", awareEp in notedEndpoints)
    }
}
