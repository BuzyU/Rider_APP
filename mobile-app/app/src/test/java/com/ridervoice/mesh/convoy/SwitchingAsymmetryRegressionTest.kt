package com.ridervoice.mesh.convoy

import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.models.InviterDetails
import com.ridervoice.models.LobbyHost
import com.ridervoice.models.LobbyInviteEntry
import com.ridervoice.models.LobbyRiderInfo
import com.ridervoice.models.LobbyStatus
import com.ridervoice.models.RideInvite
import com.ridervoice.models.RoomDetails
import com.ridervoice.models.StartRideResponse
import com.ridervoice.network.ApiService
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.ui.viewmodels.InvitesInboxViewModel
import com.ridervoice.ui.viewmodels.JoinRoomViewModel
import com.ridervoice.ui.viewmodels.LobbyViewModel
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class SwitchingAsymmetryRegressionTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun singleFlightExecutor_retriesPeriodicallyAfterMaxConsecutiveFailuresInsteadOfPermanentLockout() {
        val exec = SingleFlightHandoffExecutor(
            baseRetryBackoffMs = 2_000L,
            maxRetryBackoffMs = 32_000L,
            maxConsecutiveFailures = 3
        )
        val sid = UUID.randomUUID()
        val tag = ConvoyHash.computeProposerTag(sid, "u-a")
        val dec = TransportDecision(
            generation = 1L,
            mode = TransportMode.OFFLINE,
            phase = DecisionPhase.ADOPTED,
            proposerTag = tag,
            decisionId = ConvoyHash.computeOfflineDecisionId(sid, 1L, tag)
        )
        exec.onDesiredDecision(dec)

        assertNotNull(exec.pollNextCommand(0, true, false))
        exec.interruptHandoff(500)
        assertFalse(exec.isInFlight())
        assertNull(exec.pollNextCommand(1000, true, false))
        var now = 3_000L
        repeat(3) {
            val cmd = exec.pollNextCommand(now, canFallbackToMesh = true, canRecoverToLiveKit = false)
            assertNotNull("Attempt ${it + 1} should return fallback command", cmd)
            exec.onHandoffFinished(dec.decisionId, success = false, nowMs = now)
            now += 35_000L
        }
        assertTrue(exec.hasExhaustedRetries())

        // Before backoff elapses -> still null
        assertNull(exec.pollNextCommand(now - 34_000L, canFallbackToMesh = true, canRecoverToLiveKit = false))

        // After capped backoff elapses -> MUST allow periodic retry so phone is never permanently stuck
        val retryCmd = exec.pollNextCommand(now, canFallbackToMesh = true, canRecoverToLiveKit = false)
        assertTrue("Executor must allow periodic retry after maxConsecutiveFailures", retryCmd is SingleFlightHandoffExecutor.Command.RunFallback)
    }

    @Test
    fun convoyCoordinator_afterSoloRecovery_ignoresStaleOfflineAndAcksPeersOnlineProposal() {
        var now = 10_000L
        val sid = UUID.randomUUID()
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-a", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-b", MemberRole.MESH_PARTICIPANT)
            )
        )
        val coordA = ConvoyTransportCoordinator("u-a", MonotonicClock { now })

        // Episode 1: Convoy drops to OFFLINE at gen 1
        val tagA = ConvoyHash.computeProposerTag(sid, "u-a")
        val tagB = ConvoyHash.computeProposerTag(sid, "u-b")
        val offDec1 = TransportDecision(
            generation = 1L,
            mode = TransportMode.OFFLINE,
            phase = DecisionPhase.ADOPTED,
            proposerTag = tagA,
            decisionId = ConvoyHash.computeOfflineDecisionId(sid, 1L, tagA)
        )
        coordA.setInitialStateForTest(accepted = offDec1, highWater = 1L)

        // Phone A solo-recovers back to ONLINE while Phone B was temporarily out of BLE/Wi-Fi range
        now += 5_000L
        coordA.resetToOnlineAfterSoloRecovery(now)
        assertNull(coordA.currentAcceptedDecision())

        // Phone B comes back in range still replaying stale OFFLINE gen 1 -> Phone A must NOT re-enter OFFLINE!
        now += 1_000L
        val afterStale = coordA.evaluate(
            CoordinatorInput(
                localMemberId = "u-a",
                membership = membership,
                currentDecision = null,
                observations = emptyList(),
                localNetLost = false,
                localTotalLossConfirmed = false,
                localLiveKitReadiness = LiveKitReadiness.READY,
                localRecoveryStable = true,
                localMeshRouteAvailable = true,
                localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                generationHighWater = 1L,
                generationUnknown = false,
                incomingDecisions = listOf(offDec1)
            )
        )
        assertNull("Solo-recovered phone must ignore stale OFFLINE replay <= soloGen", afterStale.acceptedDecision)

        // Phone B now proposes ONLINE_PROPOSED (gen 2) based on offDec1 -> Phone A MUST ACK it to unblock Phone B!
        val propId = ConvoyHash.computeOnlineProposedId(
            sessionId = sid,
            generation = 2L,
            proposerTag = tagB,
            rosterHash8 = membership.rosterHash8,
            baseOfflineId = offDec1.decisionId,
            excludedBitmap = 0,
            manualExclusion = false
        )
        val onlineProp = TransportDecision(
            generation = 2L,
            mode = TransportMode.ONLINE,
            phase = DecisionPhase.ONLINE_PROPOSED,
            proposerTag = tagB,
            rosterHash8 = membership.rosterHash8,
            baseOfflineId = offDec1.decisionId,
            excludedBitmap = 0,
            manualExclusion = false,
            decisionId = propId
        )
        now += 1_000L
        val afterProp = coordA.evaluate(
            CoordinatorInput(
                localMemberId = "u-a",
                membership = membership,
                currentDecision = null,
                observations = emptyList(),
                localNetLost = false,
                localTotalLossConfirmed = false,
                localLiveKitReadiness = LiveKitReadiness.READY,
                localRecoveryStable = true,
                localMeshRouteAvailable = true,
                localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                generationHighWater = 1L,
                generationUnknown = false,
                incomingDecisions = listOf(onlineProp)
            )
        )
        assertNotNull("Solo-recovered phone must ACK peer's ONLINE_PROPOSED for lastOfflineDecision", afterProp.ackFor)
        assertTrue(afterProp.ackFor!!.contentEquals(propId))

        // CRITICAL-2: Peer with an INDEPENDENT gen=1 baseOfflineId (idB != idA) must ALSO be ACKed
        val offDecB = TransportDecision(
            generation = 1L,
            mode = TransportMode.OFFLINE,
            phase = DecisionPhase.ADOPTED,
            proposerTag = tagB,
            decisionId = ConvoyHash.computeOfflineDecisionId(sid, 1L, tagB)
        )
        val propBId = ConvoyHash.computeOnlineProposedId(
            sessionId = sid,
            generation = 3L,
            proposerTag = tagB,
            rosterHash8 = membership.rosterHash8,
            baseOfflineId = offDecB.decisionId,
            excludedBitmap = 0,
            manualExclusion = false
        )
        val onlinePropB = TransportDecision(
            generation = 3L,
            mode = TransportMode.ONLINE,
            phase = DecisionPhase.ONLINE_PROPOSED,
            proposerTag = tagB,
            rosterHash8 = membership.rosterHash8,
            baseOfflineId = offDecB.decisionId,
            excludedBitmap = 0,
            manualExclusion = false,
            decisionId = propBId
        )
        now += 1_000L
        val afterIndepProp = coordA.evaluate(
            CoordinatorInput(
                localMemberId = "u-a",
                membership = membership,
                currentDecision = null,
                observations = emptyList(),
                localNetLost = false,
                localTotalLossConfirmed = false,
                localLiveKitReadiness = LiveKitReadiness.READY,
                localRecoveryStable = true,
                localMeshRouteAvailable = true,
                localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                generationHighWater = 2L,
                generationUnknown = false,
                incomingDecisions = listOf(onlinePropB)
            )
        )
        assertNotNull("Solo-recovered phone must ACK peer's ONLINE_PROPOSED even for distinct gen=1 baseOfflineId", afterIndepProp.ackFor)
        assertTrue(afterIndepProp.ackFor!!.contentEquals(propBId))

        // HIGH-2: Brand new outage > 15 s after solo recovery (even from a lower-gen peer at gen=1) MUST be accepted!
        now += 20_000L
        val afterNewOutage = coordA.evaluate(
            CoordinatorInput(
                localMemberId = "u-a",
                membership = membership,
                currentDecision = null,
                observations = emptyList(),
                localNetLost = false,
                localTotalLossConfirmed = false,
                localLiveKitReadiness = LiveKitReadiness.READY,
                localRecoveryStable = true,
                localMeshRouteAvailable = true,
                localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                generationHighWater = 3L,
                generationUnknown = false,
                incomingDecisions = listOf(offDecB)
            )
        )
        assertEquals(TransportMode.OFFLINE, afterNewOutage.acceptedDecision?.mode)
    }

    @Test
    fun convoyCoordinator_concurrentEvaluateAndReAdvertise_neverThrowsConcurrentModificationException() {
        var now = 10_000L
        val sid = UUID.randomUUID()
        val membership = ConvoyMembershipSnapshot.create(
            sid,
            listOf(
                ConvoyMember("u-a", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-b", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("u-c", MemberRole.MESH_PARTICIPANT)
            )
        )
        val coord = ConvoyTransportCoordinator("u-a", MonotonicClock { now })
        val failure = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            pool.submit {
                try {
                    for (i in 1..400) {
                        val obs = MemberObservation(
                            memberId = if (i % 2 == 0) "u-b" else "u-c",
                            lastStateAtMs = now,
                            netState = NetState.HEALTHY,
                            livekitReadiness = LiveKitReadiness.READY,
                            recoveryEligible = true,
                            meshReadiness = MeshReadiness.ROUTE_AVAILABLE,
                            localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                            readinessSeq = i,
                            senderIncarnation = 1L,
                            baseGen = 0L,
                            ackFor = null,
                            readinessSource = ReadinessSource.AUTO_PROBE,
                            ageMs = 50,
                            hops = 0
                        )
                        coord.evaluate(
                            CoordinatorInput(
                                localMemberId = "u-a",
                                membership = membership,
                                currentDecision = null,
                                observations = listOf(obs),
                                localNetLost = false,
                                localTotalLossConfirmed = false,
                                localLiveKitReadiness = LiveKitReadiness.READY,
                                localRecoveryStable = true,
                                localMeshRouteAvailable = true,
                                localExecutionState = LocalTransportState.ONLINE_ACTIVE,
                                generationHighWater = 0L,
                                generationUnknown = false
                            )
                        )
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
            pool.submit {
                try {
                    for (i in 1..400) {
                        coord.getReAdvertisableObservations(now + i)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    latch.countDown()
                }
            }
            latch.await()
        } finally {
            pool.shutdownNow()
        }
        assertNull("Concurrent evaluate + getReAdvertisableObservations threw: ${failure.get()}", failure.get())
    }

    @Test
    fun lobbyViewModel_configuringAndProvisioningStatuses_countAsMeshParticipants() {
        val api = mockk<ApiService>(relaxed = true)
        val repo = ActiveRideRepository(prefs = null, api = api)
        val vm = LobbyViewModel(api, repo, OfflineSessionHolder())
        val sid = UUID.randomUUID().toString()
        val status = LobbyStatus(
            roomId = sid,
            convoyName = "DualPhoneTest",
            invites = listOf(
                LobbyInviteEntry("i1", "ACCEPTED", LobbyRiderInfo("u-guest-cfg", "g1", "Guest 1", null), offlineConfigStatus = "CONFIGURING"),
                LobbyInviteEntry("i2", "ACCEPTED", LobbyRiderInfo("u-guest-chk", "g2", "Guest 2", null), offlineConfigStatus = "CHECKING"),
                LobbyInviteEntry("i3", "ACCEPTED", LobbyRiderInfo("u-guest-opt", "g3", "Guest 3", null), offlineConfigStatus = "OPTED_OUT")
            ),
            isHost = true,
            host = LobbyHost(id = "u-host", displayName = "Host", offlineConfigStatus = "PROVISIONING"),
            offlineMeshEnabled = true
        )
        val snap = vm.buildConvoyMembershipSnapshot(status, localUserId = "u-host", localOptOut = false)
        assertNotNull(snap)
        assertTrue(snap!!.isMeshParticipant("u-host"))
        assertTrue(snap.isMeshParticipant("u-guest-cfg"))
        assertTrue(snap.isMeshParticipant("u-guest-chk"))
        assertEquals(false, snap.isMeshParticipant("u-guest-opt"))
    }

    @Test
    fun joinAndAcceptFlows_propagateOfflineBackupCodeAndLkRoomNameToActiveRide() = runTest {
        val api = mockk<ApiService>(relaxed = true)
        val resp = StartRideResponse(
            token = "tok-123",
            roomName = "SunsetRide",
            roomId = "room-99",
            lkRoomName = "rv_room-99",
            livekitUrl = "wss://lk.example.com",
            offlineBackupCode = "ABCD-EFGH"
        )
        coEvery { api.joinLobbyUnified(any()) } returns Response.success(resp)
        coEvery { api.acceptRideInvite("inv-1") } returns Response.success(resp)

        val repo1 = ActiveRideRepository(prefs = null, api = api)
        val joinVm = JoinRoomViewModel(api, repo1)
        joinVm.smartJoin("ABCD1234", "RiderA") {}
        advanceUntilIdle()
        assertEquals("ABCD-EFGH", repo1.state.value?.offlineBackupCode)
        assertEquals("rv_room-99", repo1.state.value?.lkRoomName)

        val repo2 = ActiveRideRepository(prefs = null, api = api)
        val inboxVm = InvitesInboxViewModel(api, repo2)
        val invite = RideInvite(
            id = "inv-1",
            roomId = "room-99",
            inviterId = "u-host",
            inviteeId = "u-guest",
            status = "PENDING",
            inviter = InviterDetails(handle = "h1", displayName = "Host"),
            room = RoomDetails(name = "SunsetRide")
        )
        inboxVm.respondToInvite(invite, accept = true) {}
        advanceUntilIdle()
        assertEquals("ABCD-EFGH", repo2.state.value?.offlineBackupCode)
        assertEquals("rv_room-99", repo2.state.value?.lkRoomName)
    }

    @Test
    fun localHealthSignalsProvider_discardsStaleAsyncProbeResultAfterInterfaceChange() = runTest {
        var nowMs = 1_000L
        val netFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
        val lkState = kotlinx.coroutines.flow.MutableStateFlow(com.ridervoice.network.ConnectionState.RECONNECTING)
        val probeRelease = kotlinx.coroutines.CompletableDeferred<Boolean>()
        var probeCallCount = 0
        val provider = com.ridervoice.mesh.switching.LocalHealthSignalsProvider(
            liveKitConnectionState = lkState,
            healthProbe = {
                probeCallCount++
                when (probeCallCount) {
                    1 -> true
                    2 -> probeRelease.await()
                    else -> true
                }
            },
            isInternetValidated = { netFlow.value },
            clock = com.ridervoice.mesh.switching.Clock { nowMs },
            dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
            validatedSource = object : com.ridervoice.mesh.switching.ValidatedInternetSource(
                com.ridervoice.mesh.switching.NetworkCapsReader { null }
            ) {
                override val validatedFlow: kotlinx.coroutines.flow.Flow<Boolean> = netFlow
            }
        )
        provider.setFastProbeMode(true)
        provider.startWatching()
        advanceUntilIdle()

        // First synchronous probe succeeds -> lastProbeResult = true
        val s0 = provider.sampleSignals()
        assertTrue(s0.isHealthProbeSuccessful)
        assertEquals(1, probeCallCount)

        // Advance past fastProbeMode throttle -> launches async probe #2 which suspends on probeRelease
        nowMs += com.ridervoice.mesh.MeshConfig.FAST_PROBE_THROTTLE_MS + 100L
        provider.sampleSignals()
        advanceUntilIdle()
        assertEquals(2, probeCallCount)

        // Interface flaps while async probe #2 is still in flight -> increments interfaceChangeEpoch
        netFlow.value = false
        advanceUntilIdle()
        netFlow.value = true
        advanceUntilIdle()

        // Stale async probe #2 finishes with FALSE -> MUST be discarded because epoch changed!
        probeRelease.complete(false)
        advanceUntilIdle()

        // Verify next sample sees healthy probe result (stale probe #2 was NOT written to lastProbeResult)
        lkState.value = com.ridervoice.network.ConnectionState.CONNECTED
        val sAfter = provider.sampleSignals()
        assertTrue("Stale pre-flap async probe failure must not poison post-flap health", sAfter.isHealthProbeSuccessful)
        provider.close()
    }

    @Test
    fun cadenceTimeoutPolicy_repeatedSameCadenceCalls_doNotExtendGraceWindowForever() {
        var nowMs = 1_000L
        val policy = com.ridervoice.mesh.transport.CadenceTimeoutPolicy(monotonicClock = { nowMs })
        // STANDBY -> ACTIVE arms 6 s grace window
        policy.onCadenceChanged(com.ridervoice.mesh.transport.MeshCadence.ACTIVE)
        assertEquals(com.ridervoice.mesh.MeshConfig.STANDBY_NEIGHBOR_TIMEOUT_MS, policy.directTimeoutMs())

        // Repeated idempotent calls every 1 s must NOT extend graceUntilMs!
        for (i in 1..8) {
            nowMs += 1_000L
            policy.onCadenceChanged(com.ridervoice.mesh.transport.MeshCadence.ACTIVE)
        }
        assertEquals(
            "After > 6 s grace expires, repeated ACTIVE cadence calls must settle at ACTIVE timeout",
            com.ridervoice.mesh.MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS,
            policy.directTimeoutMs()
        )
    }
}
