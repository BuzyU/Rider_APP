package com.ridervoice.mesh.switching

import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.ConvoyMember
import com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot
import com.ridervoice.mesh.convoy.ConvoyModeState
import com.ridervoice.mesh.convoy.CoordinatorOutput
import com.ridervoice.mesh.convoy.DecisionPhase
import com.ridervoice.mesh.convoy.LiveKitReadiness
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.convoy.MemberObservation
import com.ridervoice.mesh.convoy.MemberRole
import com.ridervoice.mesh.convoy.MeshReadiness
import com.ridervoice.mesh.convoy.NetState
import com.ridervoice.mesh.convoy.ReadinessSource
import com.ridervoice.mesh.convoy.TransportDecision
import com.ridervoice.mesh.convoy.TransportMode
import com.ridervoice.mesh.link.ActiveOfflineTransportMode
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainStatus
import com.ridervoice.mesh.notification.MeshStatusEvent
import com.ridervoice.mesh.notification.MeshStatusNotifier
import com.ridervoice.mesh.protocol.AudioFormatId
import com.ridervoice.mesh.protocol.MeshPacket
import com.ridervoice.mesh.protocol.MeshPacketType
import com.ridervoice.mesh.session.HolderOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.switching.LocalHealthSignals
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.LiveKitVoiceTransport
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.network.LiveKitManager
import com.ridervoice.state.ActiveRideRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MeshAutoSwitchManagerQueueTest {
    @Test
    fun unstableOnlineProbeKeepsMeshUntilContinuousConnection() = runTest {
        val state = MutableStateFlow(com.ridervoice.mesh.transport.VoiceTransportState.CONNECTED)
        val unstable = async { MeshAutoSwitchManager.awaitStableOnline(state, 4000) }
        advanceTimeBy(2000)
        state.value = com.ridervoice.mesh.transport.VoiceTransportState.RECONNECTING
        assertFalse(unstable.await())
        state.value = com.ridervoice.mesh.transport.VoiceTransportState.CONNECTED
        val stable = async { MeshAutoSwitchManager.awaitStableOnline(state, 4000) }
        advanceTimeBy(3999)
        assertFalse(stable.isCompleted)
        assertTrue(stable.await())
    }


    private fun createManager(
        clockNow: () -> Long = { 10_000L },
        meshTransport: OfflineMeshVoiceTransport = mockk(relaxed = true)
    ): MeshAutoSwitchManager {
        val arbiter = AudioOwnershipArbiter()
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = mockk<LiveKitVoiceTransport>(relaxed = true),
            meshTransport = meshTransport,
            audioOwnershipArbiter = arbiter
        )
        return MeshAutoSwitchManager(
            activeRideRepository = mockk<ActiveRideRepository>(relaxed = true),
            liveKitManager = mockk<LiveKitManager>(relaxed = true),
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = mockk(relaxed = true),
            clock = Clock { clockNow() }
        )
    }

    @Test
    fun decisionQueue_dropsOldestWhenExceeding18() {
        val manager = createManager()
        val sid = UUID.randomUUID()
        val tag = ConvoyHash.computeProposerTag(sid, "u-1")
        for (i in 1..25) {
            val decId = ConvoyHash.computeOfflineDecisionId(sid, i.toLong(), tag)
            manager.enqueueBoundedDecision(
                TransportDecision(i.toLong(), TransportMode.OFFLINE, DecisionPhase.ADOPTED, tag, decisionId = decId)
            )
        }
        val drained = manager.drainBoundedDecisions()
        assertEquals(MeshAutoSwitchManager.MAX_DECISION_QUEUE_SIZE, drained.size)
        assertEquals(18, drained.size)
        assertEquals(8L, drained.first().generation)
        assertEquals(25L, drained.last().generation)
    }

    @Test
    fun observationQueue_dropsOldestWhenExceeding30() {
        val manager = createManager()
        for (i in 1..40) {
            manager.enqueueBoundedObservation(
                MemberObservation(
                    memberId = "rider-${i % 6}",
                    lastStateAtMs = 10_000L,
                    netState = NetState.HEALTHY,
                    livekitReadiness = LiveKitReadiness.READY,
                    recoveryEligible = true,
                    meshReadiness = MeshReadiness.ROUTE_AVAILABLE,
                    localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                    readinessSeq = i,
                    senderIncarnation = i.toLong(),
                    baseGen = 0L,
                    ackFor = null,
                    ageMs = 0,
                    hops = 0,
                    readinessSource = ReadinessSource.AUTO_PROBE
                )
            )
        }
        val drained = manager.drainBoundedObservations()
        assertEquals(MeshAutoSwitchManager.MAX_OBSERVATION_QUEUE_SIZE, drained.size)
        assertEquals(30, drained.size)
        assertEquals(11L, drained.first().senderIncarnation)
        assertEquals(40L, drained.last().senderIncarnation)
    }

    @Test
    fun pendingControlBurst_rebuildsFreshPayloadWhenLinkRecovers() {
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true)
        every { meshTransport.sendControlFrame(any()) } returns true
        val sid = UUID.randomUUID()
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-1", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-2", MemberRole.MESH_PARTICIPANT)
            )
        )
        val initMethod = MeshAutoSwitchManager::class.java.getDeclaredMethod(
            "initConvoySessionState",
            ActiveRideRepository.ActiveRide::class.java
        ).apply { isAccessible = true }
        val mgrWithId = MeshAutoSwitchManager(
            activeRideRepository = mockk(relaxed = true),
            liveKitManager = mockk(relaxed = true),
            coordinator = VoiceSessionCoordinator(mockk(relaxed = true), meshTransport, AudioOwnershipArbiter()),
            meshTransport = meshTransport,
            healthSignalsProvider = mockk(relaxed = true),
            localOnlineIdentity = { "u-1" }
        )
        initMethod.invoke(
            mgrWithId,
            ActiveRideRepository.ActiveRide(
                roomId = sid.toString(),
                displayName = "Test",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership,
                hostUserId = "u-1"
            )
        )

        val tag = ConvoyHash.computeProposerTag(sid, "u-1")
        val decId = ConvoyHash.computeOfflineDecisionId(sid, 1L, tag)
        val decision = TransportDecision(1L, TransportMode.OFFLINE, DecisionPhase.ADOPTED, tag, decisionId = decId)
        val out = CoordinatorOutput(
            acceptedDecision = decision,
            decisionToAdvertise = decision,
            convoyModeState = ConvoyModeState.OFFLINE,
            actions = emptyList(),
            generationToReserve = null,
            generationHighWater = 1L,
            generationExhausted = false,
            generationUnknown = false,
            ackFor = null,
            localRecoveryEligible = false,
            readinessSource = ReadinessSource.AUTO_PROBE,
            baseOfflineGen = 1L,
            diagnostics = emptyList()
        )
        val deadLink = LocalHealthSignals(
            isValidatedInternet = false,
            isLiveKitConnected = false,
            isLiveKitReconnecting = false,
            liveKitReconnectAttempts = 0,
            isHealthProbeSuccessful = false,
            hasValidMeshRoute = false,
            isMeshTransportAlive = false
        )
        assertFalse(mgrWithId.flushControlBurstIfAlive(membership, out, deadLink, "u-1", needsBurst = true))
        assertTrue(mgrWithId.pendingControlBurst)
        verify(exactly = 0) { meshTransport.sendControlFrame(any()) }

        val aliveLink = deadLink.copy(isMeshTransportAlive = true, hasValidMeshRoute = true)
        assertTrue(mgrWithId.flushControlBurstIfAlive(membership, out, aliveLink, "u-1", needsBurst = false))
        assertFalse(mgrWithId.pendingControlBurst)
        verify(exactly = 1) { meshTransport.sendControlFrame(any()) }
    }

    @Test
    fun inboundDecision_wakesLoopViaSignalBefore1sTick() = runTest {
        val manager = createManager()
        val waiter = async { manager.awaitNextTickOrWakeForTest(tickDelayMs = 1_000L) }
        val sid = UUID.randomUUID()
        val tag = ConvoyHash.computeProposerTag(sid, "u-2")
        val decId = ConvoyHash.computeOfflineDecisionId(sid, 1L, tag)
        manager.enqueueBoundedDecision(
            TransportDecision(1L, TransportMode.OFFLINE, DecisionPhase.ADOPTED, tag, decisionId = decId)
        )
        assertTrue("Wakeup signal must unblock loop immediately", waiter.await())
    }

    @Test
    fun ensureChainLinks_activatesHybridAwareAndBleAndEmitsNotifications() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val now = 500_000L
        val sid = UUID.randomUUID()
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-host", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-r2", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-r3", MemberRole.MESH_PARTICIPANT)
            )
        )
        val rideRepo = mockk<ActiveRideRepository>(relaxed = true)
        every { rideRepo.state } returns MutableStateFlow(
            ActiveRideRepository.ActiveRide(
                roomId = sid.toString(),
                displayName = "Chain Ride",
                isHost = false,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = membership,
                hostUserId = "u-host"
            )
        )
        val holder = OfflineSessionHolder()
        holder.setBackup(OfflineSession.create(now))

        val awareController = mockk<WifiAwareLinkController>(relaxed = true)
        every { awareController.status } returns MutableStateFlow(WifiAwareStatus.DISCOVERING)
        every { awareController.isAwareAvailable } returns MutableStateFlow(true)
        every { awareController.discoveredPeerCount } returns MutableStateFlow(0)
        every { awareController.activePeerCount } returns MutableStateFlow(0)
        every { awareController.activePeerMemberTags } returns MutableStateFlow(emptySet())
        every { awareController.lastErrorDetail } returns MutableStateFlow(null)

        val bleController = mockk<BleChainLinkController>(relaxed = true)
        every { bleController.status } returns MutableStateFlow(BleChainStatus.LISTENING)
        every { bleController.isBleSupported } returns MutableStateFlow(true)
        every { bleController.activePeerCount } returns MutableStateFlow(0)
        every { bleController.discoveredPeerCount } returns MutableStateFlow(0)
        every { bleController.lastErrorDetail } returns MutableStateFlow(null)
        every { bleController.isBluetoothAdapterEnabled() } returns true

        val notifier = mockk<MeshStatusNotifier>(relaxed = true)
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true)
        every { meshTransport.participants } returns MutableStateFlow(emptyList())
        every { meshTransport.deafened } returns MutableStateFlow(false)
        every { meshTransport.isLinkAlive } returns MutableStateFlow(false)

        val mgr = MeshAutoSwitchManager(
            activeRideRepository = rideRepo,
            liveKitManager = mockk(relaxed = true),
            coordinator = VoiceSessionCoordinator(mockk(relaxed = true), meshTransport, AudioOwnershipArbiter()),
            meshTransport = meshTransport,
            healthSignalsProvider = mockk(relaxed = true),
            secretProvider = HolderOfflineSecretProvider(holder) { now },
            clock = Clock { now },
            dispatcher = dispatcher,
            localOnlineIdentity = { "u-r2" },
            wifiAwareLinkController = awareController,
            bleChainLinkController = bleController,
            statusNotifier = notifier
        )

        val initMethod = MeshAutoSwitchManager::class.java.getDeclaredMethod(
            "initConvoySessionState",
            ActiveRideRepository.ActiveRide::class.java
        ).apply { isAccessible = true }
        val ensureMethod = MeshAutoSwitchManager::class.java.getDeclaredMethod(
            "ensureChainLinks",
            ActiveRideRepository.ActiveRide::class.java,
            ConvoyMembershipSnapshot::class.java,
            OfflineSession::class.java,
            String::class.java,
            Long::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val ride = rideRepo.state.value!!
        initMethod.invoke(mgr, ride)
        ensureMethod.invoke(mgr, ride, membership, holder.backup.value!!, "u-r2", now)
        assertEquals(ActiveOfflineTransportMode.HYBRID_AWARE_BLE_CHAIN, mgr.activeOfflineTransportMode.value)
        verify(atLeast = 1) { awareController.ensureActive(any(), any()) }
        verify(atLeast = 1) { bleController.ensureActive(any(), any()) }

        // Test STARTING_OFFLINE alert fires before handoff completes and close releases notifier
        val emitMethod = MeshAutoSwitchManager::class.java.getDeclaredMethod("emitEdgeStatusNotifications").apply {
            isAccessible = true
        }
        val stateField = MeshAutoSwitchManager::class.java.getDeclaredField("_localTransportState").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        (stateField.get(mgr) as kotlinx.coroutines.flow.MutableStateFlow<LocalTransportState>).value =
            LocalTransportState.STARTING_OFFLINE
        emitMethod.invoke(mgr)
        verify(exactly = 1) { notifier.notify(MeshStatusEvent.STARTING_OFFLINE, false, 0) }

        mgr.close()
        verify(exactly = 1) { notifier.release() }
    }

    @Test
    fun observationWithRecoveryEligible_wakesLoopImmediately() = runTest {
        val manager = createManager()
        val waiter = async { manager.awaitNextTickOrWakeForTest(tickDelayMs = 1_000L) }
        manager.enqueueBoundedObservation(
            MemberObservation(
                memberId = "u-2",
                lastStateAtMs = 10_000L,
                netState = NetState.HEALTHY,
                livekitReadiness = LiveKitReadiness.READY,
                recoveryEligible = true,
                meshReadiness = MeshReadiness.ROUTE_AVAILABLE,
                localExecutionState = LocalTransportState.OFFLINE_ACTIVE,
                readinessSeq = 1,
                senderIncarnation = 1L,
                baseGen = 1L,
                ackFor = null,
                ageMs = 0,
                hops = 0,
                readinessSource = ReadinessSource.AUTO_PROBE
            )
        )
        assertTrue("Recovery-eligible observation must wake loop before 1s tick", waiter.await())
    }
}
