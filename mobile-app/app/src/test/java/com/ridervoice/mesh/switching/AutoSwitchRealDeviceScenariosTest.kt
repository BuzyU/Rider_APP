package com.ridervoice.mesh.switching

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.MeshRuntimeSettings
import com.ridervoice.mesh.MeshSettingsSnapshot
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.ConvoyMember
import com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot
import com.ridervoice.mesh.convoy.ConvoyModeState
import com.ridervoice.mesh.convoy.ConvoyProtocolConfig
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.convoy.MemberRole
import com.ridervoice.mesh.session.HolderOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.network.ApiService
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.state.ActiveRideRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSwitchRealDeviceScenariosTest {

    private class MemorySettings(initialEnabled: Boolean) : MeshRuntimeSettings {
        private val _flow = MutableStateFlow(
            MeshSettingsSnapshot(
                offlineMeshEnabled = initialEnabled,
                automaticFallbackEnabled = initialEnabled,
                warmStandbyEnabled = false
            )
        )
        override val settingsFlow: StateFlow<MeshSettingsSnapshot> = _flow.asStateFlow()
        override val offlineMeshEnabled: Boolean get() = _flow.value.offlineMeshEnabled
        override val automaticFallbackEnabled: Boolean get() = _flow.value.automaticFallbackEnabled
        override val warmStandbyEnabled: Boolean get() = _flow.value.warmStandbyEnabled

        fun setAll(enabled: Boolean) {
            _flow.value = MeshSettingsSnapshot(
                offlineMeshEnabled = enabled,
                automaticFallbackEnabled = enabled,
                warmStandbyEnabled = enabled
            )
        }
    }

    @Test
    fun staleLiveKitConnectedAndStaleValidatedInternet_switchesImmediatelyToOfflineActive() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings(true))
        var now = 100_000L
        val clock = Clock { now }
        val roomId = "real-dev-stale-lk"
        val sid = ConvoyHash.stableSessionUuid(roomId)
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-host", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-rider", MemberRole.MESH_PARTICIPANT)
            )
        )

        val rideFlow = MutableStateFlow<ActiveRideRepository.ActiveRide?>(
            ActiveRideRepository.ActiveRide(
                roomId = roomId,
                displayName = "Stale LK",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership
            )
        )
        val rideRepo = mockk<ActiveRideRepository>(relaxed = true)
        every { rideRepo.state } returns rideFlow

        val lkManager = mockk<LiveKitManager>(relaxed = true)
        // LiveKit WebRTC still reports CONNECTED while internet died silently!
        every { lkManager.connectionState } returns MutableStateFlow(ConnectionState.CONNECTED)

        val arbiter = AudioOwnershipArbiter().apply { claimLiveKit() }
        val coordinator = mockk<VoiceSessionCoordinator>(relaxed = true)
        every { coordinator.audioOwnershipArbiter } returns arbiter
        every { coordinator.offlineAvailability } returns MutableStateFlow(OfflineAvailability.AVAILABLE)
        coEvery { coordinator.fallbackToMesh(any()) } coAnswers {
            arbiter.release(AudioOwner.LIVEKIT)
            arbiter.tryClaimOfflineMesh()
            true
        }

        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true)
        every { meshTransport.state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
        every { meshTransport.hasValidRoute } returns MutableStateFlow(false)
        every { meshTransport.isLinkAlive } returns MutableStateFlow(true)
        every { meshTransport.participants } returns MutableStateFlow(emptyList())

        val holder = OfflineSessionHolder().apply { setBackup(OfflineSession.create(now)) }
        val healthSignalsProvider = mockk<LocalHealthSignalsProvider>(relaxed = true)
        var osValidated = true
        // First: OS validated=true AND LiveKit CONNECTED, only /health probe fails -> MUST NOT false-fallback!
        coEvery { healthSignalsProvider.sampleSignals() } answers {
            LocalHealthSignals(
                isValidatedInternet = osValidated,
                isLiveKitConnected = true,
                isLiveKitReconnecting = false,
                liveKitReconnectAttempts = 0,
                isHealthProbeSuccessful = false,
                hasValidMeshRoute = false,
                isMeshTransportAlive = true
            )
        }

        val manager = MeshAutoSwitchManager(
            activeRideRepository = rideRepo,
            liveKitManager = lkManager,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = healthSignalsProvider,
            secretProvider = HolderOfflineSecretProvider(holder) { now },
            localOnlineIdentity = { "u-host" },
            clock = clock,
            dispatcher = StandardTestDispatcher(testScheduler),
            convoyConfig = ConvoyProtocolConfig(failureConfirmationMs = 3_000L)
        )

        try {
            manager.start()
            runCurrent()

            // Emit ride metadata update while healthy on LiveKit despite /health failures: 0 false fallbacks
            rideFlow.value = rideFlow.value!!.copy(token = "refreshed-token-1")
            repeat(30) {
                now += 200L
                advanceTimeBy(200L)
                runCurrent()
            }
            coVerify(exactly = 0) { coordinator.fallbackToMesh(any()) }
            assertEquals(LocalTransportState.ONLINE_ACTIVE, manager.localTransportState.value)

            // Now OS drops validated internet while LiveKit stays stale CONNECTED and /health fails:
            // switches cleanly to OFFLINE_ACTIVE (and ride metadata updates do NOT reset timer!)
            osValidated = false
            rideFlow.value = rideFlow.value!!.copy(token = "refreshed-token-2")
            repeat(25) {
                now += 200L
                advanceTimeBy(200L)
                runCurrent()
            }

            coVerify(exactly = 1) { coordinator.fallbackToMesh(requireValidRoute = false) }
            assertEquals(LocalTransportState.OFFLINE_ACTIVE, manager.localTransportState.value)
        } finally {
            manager.close()
        }
    }

    @Test
    fun enterLobby_preservesExistingConvoyMembershipSnapshotForSameRoom() {
        val repo = ActiveRideRepository(prefs = null, api = mockk<ApiService>(relaxed = true), ctx = null)
        val snap = ConvoyMembershipSnapshot.create(
            ConvoyHash.stableSessionUuid("room-lobby"),
            listOf(ConvoyMember("u1", MemberRole.MESH_PARTICIPANT))
        )
        repo.enterLobby("room-lobby", "Convoy", isHost = true)
        repo.setConvoyMembershipSnapshot(snap)

        // Subsequent lobby poll calls enterLobby again for same roomId -> snapshot MUST NOT be wiped!
        repo.enterLobby("room-lobby", "Convoy", isHost = true)
        assertNotNull(repo.state.value?.convoyMembershipSnapshot)
        // rosterHash8 is an 8-byte opaque ByteArray — compare via contentEquals since ConvoyMembershipSnapshot.equals() uses it
        assertTrue(
            "enterLobby for same room must preserve convoyMembershipSnapshot",
            snap.rosterHash8.contentEquals(repo.state.value!!.convoyMembershipSnapshot!!.rosterHash8)
        )
    }

    @Test
    fun soloOfflinePhone_recoversBackToOnlineWhenInternetRestoresEvenWithoutMeshPeers() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings(true))
        var now = 200_000L
        val clock = Clock { now }
        val roomId = "solo-recovery-room"
        val sid = ConvoyHash.stableSessionUuid(roomId)
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-host", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-rider", MemberRole.MESH_PARTICIPANT)
            )
        )

        val rideRepo = mockk<ActiveRideRepository>(relaxed = true)
        every { rideRepo.state } returns MutableStateFlow(
            ActiveRideRepository.ActiveRide(
                roomId = roomId,
                displayName = "Solo Recovery",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership
            )
        )

        val lkState = MutableStateFlow(ConnectionState.RECONNECTING)
        val lkManager = mockk<LiveKitManager>(relaxed = true)
        every { lkManager.connectionState } returns lkState

        val arbiter = AudioOwnershipArbiter().apply { claimLiveKit() }
        val coordinator = mockk<VoiceSessionCoordinator>(relaxed = true)
        every { coordinator.audioOwnershipArbiter } returns arbiter
        every { coordinator.offlineAvailability } returns MutableStateFlow(OfflineAvailability.AVAILABLE)
        coEvery { coordinator.fallbackToMesh(any()) } coAnswers {
            arbiter.release(AudioOwner.LIVEKIT)
            arbiter.tryClaimOfflineMesh()
            true
        }
        coEvery { coordinator.recoverToLiveKit() } coAnswers {
            arbiter.release(AudioOwner.OFFLINE_MESH)
            arbiter.claimLiveKit()
            true
        }

        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true)
        every { meshTransport.state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
        every { meshTransport.hasValidRoute } returns MutableStateFlow(false)
        every { meshTransport.isLinkAlive } returns MutableStateFlow(true)
        every { meshTransport.participants } returns MutableStateFlow(emptyList())

        val holder = OfflineSessionHolder().apply { setBackup(OfflineSession.create(now)) }
        var onlineNow = false
        val healthSignalsProvider = mockk<LocalHealthSignalsProvider>(relaxed = true)
        coEvery { healthSignalsProvider.sampleSignals() } answers {
            LocalHealthSignals(
                isValidatedInternet = onlineNow,
                isLiveKitConnected = onlineNow,
                isLiveKitReconnecting = !onlineNow,
                liveKitReconnectAttempts = if (onlineNow) 0 else 2,
                isHealthProbeSuccessful = onlineNow,
                hasValidMeshRoute = false,
                isMeshTransportAlive = true
            )
        }

        val manager = MeshAutoSwitchManager(
            activeRideRepository = rideRepo,
            liveKitManager = lkManager,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = healthSignalsProvider,
            secretProvider = HolderOfflineSecretProvider(holder) { now },
            localOnlineIdentity = { "u-host" },
            clock = clock,
            dispatcher = StandardTestDispatcher(testScheduler),
            convoyConfig = ConvoyProtocolConfig(failureConfirmationMs = 3_000L, recoveryStabilityMs = 2_000L)
        )

        try {
            manager.start()
            runCurrent()
            repeat(20) {
                now += 200L
                advanceTimeBy(200L)
                runCurrent()
            }
            assertEquals(LocalTransportState.OFFLINE_ACTIVE, manager.localTransportState.value)

            // Internet + LiveKit recover on solo phone -> recovers back to ONLINE after SOLO_OFFLINE_RECOVERY_DWELL_MS
            onlineNow = true
            lkState.value = ConnectionState.CONNECTED
            repeat(15) {
                now += 1_000L
                advanceTimeBy(1_000L)
                runCurrent()
            }

            coVerify(exactly = 1) { coordinator.recoverToLiveKit() }
            assertEquals(LocalTransportState.ONLINE_ACTIVE, manager.localTransportState.value)
            assertEquals(ConvoyModeState.ONLINE, manager.convoyModeState.value)

            // Regression: staying online for more ticks after solo recovery MUST NOT bounce back to OFFLINE_ACTIVE
            repeat(5) {
                now += 1_000L
                advanceTimeBy(1_000L)
                runCurrent()
            }
            coVerify(exactly = 1) { coordinator.fallbackToMesh(any()) }
            assertEquals(LocalTransportState.ONLINE_ACTIVE, manager.localTransportState.value)
        } finally {
            manager.close()
        }
    }

    @Test
    fun runtimeGateEnabledMidRide_startsChainStandbyDiscovery() = runTest(timeout = 5.seconds) {
        val settings = MemorySettings(false)
        OfflineMeshGate.install(settings)
        var now = 300_000L
        val clock = Clock { now }
        val roomId = "runtime-gate-toggle"
        val sid = ConvoyHash.stableSessionUuid(roomId)
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-host", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-rider", MemberRole.MESH_PARTICIPANT)
            )
        )

        val rideRepo = mockk<ActiveRideRepository>(relaxed = true)
        every { rideRepo.state } returns MutableStateFlow(
            ActiveRideRepository.ActiveRide(
                roomId = roomId,
                displayName = "Gate Toggle",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership
            )
        )
        val lkManager = mockk<LiveKitManager>(relaxed = true)
        every { lkManager.connectionState } returns MutableStateFlow(ConnectionState.CONNECTED)
        val coordinator = mockk<VoiceSessionCoordinator>(relaxed = true)
        every { coordinator.audioOwnershipArbiter } returns AudioOwnershipArbiter().apply { claimLiveKit() }
        every { coordinator.offlineAvailability } returns MutableStateFlow(OfflineAvailability.AVAILABLE)
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true)
        every { meshTransport.state } returns MutableStateFlow(VoiceTransportState.STOPPED)
        every { meshTransport.participants } returns MutableStateFlow(emptyList())
        val holder = OfflineSessionHolder().apply { setBackup(OfflineSession.create(now)) }
        val healthSignalsProvider = mockk<LocalHealthSignalsProvider>(relaxed = true)
        coEvery { healthSignalsProvider.sampleSignals() } returns LocalHealthSignals(
            isValidatedInternet = true,
            isLiveKitConnected = true,
            isLiveKitReconnecting = false,
            liveKitReconnectAttempts = 0,
            isHealthProbeSuccessful = true,
            hasValidMeshRoute = false,
            isMeshTransportAlive = false
        )

        val manager = MeshAutoSwitchManager(
            activeRideRepository = rideRepo,
            liveKitManager = lkManager,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = healthSignalsProvider,
            secretProvider = HolderOfflineSecretProvider(holder) { now },
            localOnlineIdentity = { "u-host" },
            clock = clock,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        try {
            manager.start()
            runCurrent()
            advanceTimeBy(1_500L)
            runCurrent()
            coVerify(exactly = 0) { coordinator.ensureWarmStandbyDiscovery(any()) }

            settings.setAll(true)
            now += 1_500L
            advanceTimeBy(1_500L)
            runCurrent()
            coVerify(atLeast = 1) { coordinator.ensureWarmStandbyDiscovery(any()) }
        } finally {
            OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
            manager.close()
        }
    }
}
