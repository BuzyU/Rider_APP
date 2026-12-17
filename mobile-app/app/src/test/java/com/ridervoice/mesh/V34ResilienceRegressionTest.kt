package com.ridervoice.mesh

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.net.wifi.aware.PeerHandle
import android.net.wifi.aware.WifiAwareManager
import com.ridervoice.mesh.audio.SourceJitterBuffer
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.ConvoyMember
import com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot
import com.ridervoice.mesh.convoy.ConvoyProtocolConfig
import com.ridervoice.mesh.convoy.ConvoyTransportCoordinator
import com.ridervoice.mesh.convoy.DecisionPhase
import com.ridervoice.mesh.convoy.EncryptedConvoyStateStore
import com.ridervoice.mesh.convoy.EncryptedPrefsConvoyBackend
import com.ridervoice.mesh.convoy.InMemoryConvoyKeyValueBackend
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.convoy.MemberRole
import com.ridervoice.mesh.convoy.MonotonicClock
import com.ridervoice.mesh.convoy.TransportDecision
import com.ridervoice.mesh.convoy.TransportMode
import com.ridervoice.mesh.forwarding.ForwardingEngine
import com.ridervoice.mesh.forwarding.TtlPolicy
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.identity.MeshIdentity
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.link.MeshFrame
import com.ridervoice.mesh.link.MeshLink
import com.ridervoice.mesh.link.MeshLinkState
import com.ridervoice.mesh.link.UdpMeshLink
import com.ridervoice.mesh.link.aware.AndroidWifiAwareLinkController
import com.ridervoice.mesh.link.aware.AwareChainLinkPlanner
import com.ridervoice.mesh.link.aware.AwareRuntimeContext
import com.ridervoice.mesh.link.ble.BleChainProtocol
import com.ridervoice.mesh.notification.AndroidMeshAudioCuePlayer
import com.ridervoice.mesh.notification.HapticPort
import com.ridervoice.mesh.notification.MeshAudioCuePlayer
import com.ridervoice.mesh.notification.MeshStatusEvent
import com.ridervoice.mesh.notification.MeshStatusNotifier
import com.ridervoice.mesh.notification.StatusNotificationPort
import com.ridervoice.mesh.protocol.AudioFormatId
import com.ridervoice.mesh.protocol.PayloadCrypto
import com.ridervoice.mesh.protocol.ReplayWindow
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.HolderOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.session.SessionManager
import com.ridervoice.mesh.switching.Clock
import com.ridervoice.mesh.switching.LocalHealthSignalsProvider
import com.ridervoice.mesh.switching.MeshAutoSwitchManager
import com.ridervoice.mesh.switching.OfflineAvailability
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.models.LobbyHost
import com.ridervoice.models.LobbyInviteEntry
import com.ridervoice.models.LobbyRiderInfo
import com.ridervoice.models.LobbyStatus
import com.ridervoice.network.ApiService
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.state.ActiveRideRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import retrofit2.Response
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class V34ResilienceRegressionTest {

    @get:Rule
    val perTestTimeout: Timeout = Timeout(10, TimeUnit.SECONDS)

    private class MemorySettings : MeshRuntimeSettings {
        private val _flow = MutableStateFlow(
            MeshSettingsSnapshot(
                offlineMeshEnabled = true,
                automaticFallbackEnabled = true,
                warmStandbyEnabled = true
            )
        )
        override val settingsFlow: StateFlow<MeshSettingsSnapshot> = _flow.asStateFlow()
        override val offlineMeshEnabled: Boolean = true
        override val automaticFallbackEnabled: Boolean = true
        override val warmStandbyEnabled: Boolean = true
    }

    @After
    fun tearDown() {
        OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
        Dispatchers.resetMain()
    }

    @Test
    fun holder_provisionFromBackupCode_scopesToRoomIdAndReprovisionsNewRide() {
        val holder = OfflineSessionHolder(kdfIterations = 1)
        val provider = HolderOfflineSecretProvider(holder)

        assertTrue(holder.provisionFromBackupCode("ABCD-1234-EFGH-5678", roomId = "room-A"))
        val sessionA = provider.getSessionForOnlineRide("room-A")
        assertNotNull(sessionA)
        assertNull("Different room must NOT reuse room-A backup credentials", provider.getSessionForOnlineRide("room-B"))

        assertTrue(holder.provisionFromBackupCode("K7QX-M2PA-9TDE-4WZH", roomId = "room-B"))
        val sessionB = provider.getSessionForOnlineRide("room-B")
        assertNotNull(sessionB)
        assertNull("Previous room-A credentials must be replaced when room-B is provisioned", provider.getSessionForOnlineRide("room-A"))
        assertFalse(sessionA!!.sessionId == sessionB!!.sessionId)

        // Manual / legacy calls without roomId remain usable across rooms
        assertTrue(holder.provisionFromBackupCode("ABCD1234EFGH5678"))
        assertNotNull(provider.getSessionForOnlineRide("any-room"))
    }

    @Test
    fun encryptedPrefsConvoyBackend_usesDedicatedMasterKeyAlias() {
        assertNotEquals(
            "Convoy state store must not share KeyStore MasterKey alias with backup session store",
            "rvmesh_backup_master_key",
            EncryptedPrefsConvoyBackend.CONVOY_MASTER_KEY_ALIAS
        )
    }

    @Test
    fun payloadCrypto_sourceKeyCache_usesContentEqualityNotIdentityOrHashCollision() {
        val k1 = ByteArray(32) { i -> (i + 1).toByte() }
        val k2 = ByteArray(32) { i -> (i + 100).toByte() }
        val nonce = ByteArray(PayloadCrypto.NONCE_LEN_V4) { 0x05 }
        val aad = ByteArray(PayloadCrypto.AAD_LEN_V4) { 0x02 }
        val plain = "chain-voice-frame".toByteArray()

        val spec1 = PayloadCrypto.sourceKeySpecV4(k1, srcShort = 10, epoch = 1)
        val spec1Copy = PayloadCrypto.sourceKeySpecV4(k1.copyOf(), srcShort = 10, epoch = 1)
        val spec2 = PayloadCrypto.sourceKeySpecV4(k2, srcShort = 10, epoch = 1)

        val sealed1 = PayloadCrypto.sealV4(spec1, nonce, aad, plain)
        assertArrayEquals(plain, PayloadCrypto.openV4(spec1Copy, nonce, aad, sealed1))
        assertNull(PayloadCrypto.openV4(spec2, nonce, aad, sealed1))
    }

    @Test
    fun activeRideRepository_guestWithNullOfflineConfigStatus_includedInMeshParticipants() = runTest {
        val status = LobbyStatus(
            roomId = "room-guest-null",
            convoyName = "Chain Ride",
            lkRoomName = "lk-chain",
            isRideStarted = false,
            isHost = true,
            host = LobbyHost(id = "host-1", displayName = "Host", offlineConfigStatus = "READY"),
            invites = listOf(
                LobbyInviteEntry(
                    inviteId = "inv-1",
                    status = "ACCEPTED",
                    invitee = LobbyRiderInfo(id = "guest-pending", handle = "g1", displayName = "Guest", bikeModel = null),
                    offlineConfigStatus = null
                )
            ),
            offlineMeshEnabled = true,
            offlineBackupCode = "ABCD1234EFGH5678"
        )
        val api = mockk<ApiService>(relaxed = true) {
            coEvery { getLobbyStatus("room-guest-null") } returns Response.success(status)
        }
        val prefs = mockk<com.ridervoice.security.SecurePreferences>(relaxed = true) {
            every { getActiveRideRoom() } returns "room-guest-null"
            every { getString(any(), any()) } answers { secondArg() }
        }
        val repo = ActiveRideRepository(prefs = prefs, api = api, ctx = null)
        repo.enterLobby("room-guest-null", "Chain Ride", isHost = true)
        repo.validateOnStart()

        val snap = repo.state.value?.convoyMembershipSnapshot
        assertNotNull(snap)
        assertTrue(snap!!.isMeshParticipant("host-1"))
        assertTrue("Accepted guest with pending/null offlineConfigStatus must stay in meshParticipants", snap.isMeshParticipant("guest-pending"))
    }

    @Test
    fun udpMeshLink_globalBroadcastSendFailure_neverMarksLinkFailed() = runTest {
        OfflineMeshGate.install(MemorySettings())
        val throwingSock = mockk<DatagramSocket>(relaxed = true) {
            every { send(any<DatagramPacket>()) } throws java.io.IOException("ENETUNREACH")
        }
        val link = UdpMeshLink(
            gateAllowed = { true },
            clock = { 10_000L }
        )
        val stateField = UdpMeshLink::class.java.getDeclaredField("_state").apply { isAccessible = true }
        val sockField = UdpMeshLink::class.java.getDeclaredField("socket").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (stateField.get(link) as MutableStateFlow<MeshLinkState>).value = MeshLinkState.RUNNING
        sockField.set(link, throwingSock)

        val payload = byteArrayOf(1, 2, 3, 4)
        repeat(15) {
            assertFalse(link.send(MeshEndpoint("255.255.255.255", 45454), payload))
        }
        assertEquals(
            "255.255.255.255 broadcast ENETUNREACH must never mark UdpMeshLink FAILED and break Aware/BLE forwarder",
            MeshLinkState.RUNNING,
            link.state.value
        )
    }

    @Test
    fun meshGraphRepository_adjacencyStubDoesNotBreakCodec_andAwareIpv6BeatsBleEndpoint() {
        var now = 10_000L
        val clock = { now }
        val selfId = UUID.nameUUIDFromBytes("v34-a".toByteArray()).toString()
        val peerB = UUID.nameUUIDFromBytes("v34-b".toByteArray()).toString()
        val peerC = UUID.nameUUIDFromBytes("v34-c".toByteArray()).toString()

        val session = OfflineSession.create(now)
        val graph = MeshGraphRepository(selfId, "NodeA", clock)
        graph.selfSupportedFormatsProvider = { AudioFormatId.BITMASK_PCM or AudioFormatId.BITMASK_OPUS }

        val mockLink = object : MeshLink {
            override val linkId = "test"
            override val state = MutableStateFlow(MeshLinkState.RUNNING)
            override val incomingFrames = MutableSharedFlow<MeshFrame>()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun endpoints() = emptySet<MeshEndpoint>()
            override fun send(endpoint: MeshEndpoint, payload: ByteArray) = true
        }
        val engine = ForwardingEngine(
            selfId = selfId,
            selfName = "NodeA",
            sessionManager = SessionManager(session, selfId, clock),
            graphRepository = graph,
            routingTable = RoutingTable(),
            replayWindow = ReplayWindow(),
            ttlPolicy = TtlPolicy(clock = clock),
            link = mockLink,
            clock = clock,
            monotonicClock = clock
        )
        engine.selfSupportedFormatsProvider = { AudioFormatId.BITMASK_PCM or AudioFormatId.BITMASK_OPUS }

        // Peer B directly connects over BLE and reports multi-hop neighbor C (C hasn't sent direct HELLO)
        val bleEp = MeshEndpoint("ble-0011223344556677", 45454)
        graph.onHello(
            sourceId = peerB,
            name = "NodeB",
            hopCount = 0,
            endpoint = bleEp,
            neighborIds = listOf(peerC),
            sequence = 1,
            epoch = 1,
            supportedFormats = AudioFormatId.BITMASK_PCM or AudioFormatId.BITMASK_OPUS
        )
        val snap = graph.snapshots.value
        val nodeC = snap.nodes[peerC]!!
        assertTrue("Synthesized multi-hop neighbor must be flagged isAdjacencyStub=true", nodeC.isAdjacencyStub)
        assertEquals(
            "Inferred adjacency stub with null supportedFormats must NOT stall Opus codec negotiation",
            AudioFormatId.OPUS_16K_MONO_20MS,
            engine.currentNegotiatedFormat()
        )

        // Upgrade B's link to Wi-Fi Aware IPv6 and ensure slower BLE HELLO does NOT overwrite Aware IPv6
        now += 500L
        val awareEp = MeshEndpoint("fe80::1%wlan0", 45454)
        graph.onHello(peerB, "NodeB", 0, awareEp, listOf(peerC), sequence = 2, epoch = 1, supportedFormats = AudioFormatId.BITMASK_PCM or AudioFormatId.BITMASK_OPUS)
        assertEquals(awareEp, graph.forwardingView().neighbors.first { it.deviceId == peerB }.endpoint)
        now += 500L
        graph.onHello(peerB, "NodeB", 0, bleEp, listOf(peerC), sequence = 3, epoch = 1, supportedFormats = AudioFormatId.BITMASK_PCM or AudioFormatId.BITMASK_OPUS)
        assertEquals(
            "Slow BLE HELLO must NOT overwrite higher-priority Wi-Fi Aware IPv6 endpoint",
            awareEp,
            graph.forwardingView().neighbors.first { it.deviceId == peerB }.endpoint
        )
    }

    @Test
    fun bleChainProtocol_planPruneTargets_dropsShortcutWithoutPartitioningChain() {
        val chain = listOf("0001", "0002", "0003", "0004")
        val now = 20_000L
        val admitted = mapOf("0002" to 5_000L, "0003" to 5_000L)

        // Triangle shortcut 0001-0003 exists alongside 0002-0003 -> leaf 0001 safely prunes 0003
        val nonCutGraph = mapOf(
            "0001" to setOf("0002", "0003"),
            "0002" to setOf("0001", "0003"),
            "0003" to setOf("0001", "0002", "0004"),
            "0004" to setOf("0003")
        )
        assertEquals(
            listOf("0003"),
            BleChainProtocol.planPruneTargets(
                localTagHex = "0001",
                plannedChainTagHexes = chain,
                activeTagHexes = setOf("0002", "0003"),
                activeAwareTagHexes = emptySet(),
                connectedGraphByTagHex = nonCutGraph,
                admittedAtByTagHex = admitted,
                nowMs = now
            )
        )

        // If 0002-0003 doesn't exist, 0001-0003 is a cut-edge -> MUST NOT prune and partition 0003!
        val cutGraph = mapOf(
            "0001" to setOf("0002", "0003"),
            "0002" to setOf("0001"),
            "0003" to setOf("0001", "0004"),
            "0004" to setOf("0003")
        )
        assertEquals(
            emptyList<String>(),
            BleChainProtocol.planPruneTargets(
                localTagHex = "0001",
                plannedChainTagHexes = chain,
                activeTagHexes = setOf("0002", "0003"),
                activeAwareTagHexes = emptySet(),
                connectedGraphByTagHex = cutGraph,
                admittedAtByTagHex = admitted,
                nowMs = now
            )
        )

        // If 0002 connects over Wi-Fi Aware, BLE link to 0002 is always pruned
        assertEquals(
            listOf("0002"),
            BleChainProtocol.planPruneTargets(
                localTagHex = "0001",
                plannedChainTagHexes = chain,
                activeTagHexes = setOf("0002", "0003"),
                activeAwareTagHexes = setOf("0002"),
                connectedGraphByTagHex = cutGraph,
                admittedAtByTagHex = admitted,
                nowMs = now
            )
        )
    }

    @Test
    fun awareController_resolvesAndMigratesTagChannelWhenRosterArrives_andPlannerAllowsLiveSwap() {
        val awareMgr = mockk<WifiAwareManager>(relaxed = true)
        val wifiMgr = mockk<WifiManager>(relaxed = true) { every { isWifiEnabled } returns true }
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val pm = mockk<android.content.pm.PackageManager>(relaxed = true) {
            every { hasSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_AWARE) } returns true
        }
        val ctx = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
            every { packageManager } returns pm
            every { getSystemService(Context.WIFI_AWARE_SERVICE) } returns awareMgr
            every { getSystemService(Context.WIFI_SERVICE) } returns wifiMgr
            every { getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        }
        val controller = AndroidWifiAwareLinkController(ctx, gateOpen = { true }, clock = { 10_000L })
        try {
            val session = OfflineSession.create(10_000L)
            val uuid = ConvoyHash.stableSessionUuid(session.sessionId)
            val tagB = ConvoyHash.computeProposerTag(uuid, "rider-b")
            val tagHexB = tagB.joinToString("") { "%02x".format(it) }
            val peerHandle = mockk<PeerHandle>(relaxed = true)

            val handleDiscovered = AndroidWifiAwareLinkController::class.java.getDeclaredMethod(
                "handleDiscoveredBeacon",
                PeerHandle::class.java,
                ByteArray::class.java
            ).apply { isAccessible = true }
            val resolveMethod = AndroidWifiAwareLinkController::class.java.getDeclaredMethod(
                "resolveMemberId",
                String::class.java,
                List::class.java,
                ByteArray::class.java
            ).apply { isAccessible = true }

            val sessField = AndroidWifiAwareLinkController::class.java.getDeclaredField("activeSession").apply { isAccessible = true }
            val ctxField = AndroidWifiAwareLinkController::class.java.getDeclaredField("latestContext").apply { isAccessible = true }
            val peersField = AndroidWifiAwareLinkController::class.java.getDeclaredField("peersByMemberId").apply { isAccessible = true }
            sessField.set(controller, session)
            ctxField.set(controller, AwareRuntimeContext("rider-a", meshParticipants = listOf("rider-a"), plannedChain = listOf("rider-a")))

            // Initially resolved as temporary tag:<hex> because rider-b isn't in participants yet
            val initialId = resolveMethod.invoke(controller, session.sessionId, listOf("rider-a"), tagB) as String
            assertEquals("tag:$tagHexB", initialId)

            // Seed a tag:<hex> peer record and now resolve once participants includes rider-b
            val beaconBytes = com.ridervoice.mesh.link.aware.AwareDiscoveryBeacon(
                rosterIdx = 1,
                flags = 0,
                activeNdpCount = 0,
                maxNdpSessions = 2,
                memberTag = tagB,
                componentRootTag = ConvoyHash.computeProposerTag(uuid, "rider-a"),
                latE6 = 0,
                lonE6 = 0,
                connectedMask = 0,
                reachableMask = 0
            ).encode()
            handleDiscovered.invoke(controller, peerHandle, beaconBytes)
            @Suppress("UNCHECKED_CAST")
            val peersMap = peersField.get(controller) as MutableMap<String, Any>
            assertTrue(peersMap.containsKey("tag:$tagHexB"))

            val resolvedId = resolveMethod.invoke(controller, session.sessionId, listOf("rider-a", "rider-b"), tagB) as String
            assertEquals("rider-b", resolvedId)
            assertFalse("Temporary tag:<hex> key must migrate to real UID", peersMap.containsKey("tag:$tagHexB"))
            assertTrue(peersMap.containsKey("rider-b"))
        } finally {
            controller.stop()
        }

        // Verify AwareChainLinkPlanner allows settled non-cut-edge swaps even when isLiveOfflineVoice = true
        val chain = listOf("r1", "r2", "r3", "r4")
        val uuid = ConvoyHash.stableSessionUuid("live-swap")
        fun t(id: String) = ConvoyHash.computeProposerTag(uuid, id)
        val decision = AwareChainLinkPlanner.planLinks(
            AwareChainLinkPlanner.PlannerInput(
                localMemberId = "r1",
                localRosterIdx = 0,
                localComponentRootTag = t("r1"),
                maxNdpSessions = 2,
                plannedChain = chain,
                discoveredPeers = mapOf(
                    "r2" to AwareChainLinkPlanner.DiscoveredAwarePeer("r2", 1, t("r1"), 1, 2, 10.0, 1_000L, 19_000L),
                    "r3" to AwareChainLinkPlanner.DiscoveredAwarePeer("r3", 2, t("r1"), 2, 2, 20.0, 1_000L, 19_000L),
                    "r4" to AwareChainLinkPlanner.DiscoveredAwarePeer("r4", 3, t("r1"), 1, 2, 40.0, 1_000L, 19_000L)
                ),
                activeLinks = mapOf(
                    "r3" to AwareChainLinkPlanner.ActiveAwareLink("r3", AwareChainLinkPlanner.AwareLinkState.ACTIVE, 1_000L, 19_500L, true),
                    "r4" to AwareChainLinkPlanner.ActiveAwareLink("r4", AwareChainLinkPlanner.AwareLinkState.ACTIVE, 1_000L, 19_500L, true)
                ),
                graphAdjacency = mapOf(
                    "r1" to setOf("r3", "r4"),
                    "r2" to setOf("r3"),
                    "r3" to setOf("r1", "r2", "r4"),
                    "r4" to setOf("r1", "r3")
                ),
                reachableMemberIds = setOf("r1", "r2", "r3", "r4"),
                nowMs = 20_000L,
                isLiveOfflineVoice = true,
                expectUdpTraffic = true
            )
        )
        assertEquals("Live offline voice must still allow non-cut-edge settled swaps to ideal neighbor", 1, decision.peersToEvict.size)
    }

    @Test
    fun audioAlertPlayer_decodesIeeeFloat32Wav_andNotifierWarmUpPopulatesPlayer() {
        val ctx = mockk<Context>(relaxed = true) {
            every { applicationContext } returns this
        }
        val player = AndroidMeshAudioCuePlayer(ctx)
        val tmpWav = File.createTempFile("v34_float", ".wav")
        try {
            // Write valid 32-bit IEEE float (audioFormat=3) WAV header + 1600 samples (~100ms at 16kHz)
            val samples = 1600
            val dataBytes = samples * 4
            val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray(Charsets.US_ASCII))
            bb.putInt(36 + dataBytes)
            bb.put("WAVE".toByteArray(Charsets.US_ASCII))
            bb.put("fmt ".toByteArray(Charsets.US_ASCII))
            bb.putInt(16)
            bb.putShort(3) // IEEE float
            bb.putShort(1) // mono
            bb.putInt(16_000)
            bb.putInt(16_000 * 4)
            bb.putShort(4)
            bb.putShort(32)
            bb.put("data".toByteArray(Charsets.US_ASCII))
            bb.putInt(dataBytes)
            repeat(samples) { i -> bb.putFloat(if (i % 2 == 0) 0.25f else -0.25f) }
            tmpWav.writeBytes(bb.array())

            val decodeMethod = AndroidMeshAudioCuePlayer::class.java
                .getDeclaredMethod("decodeNormalizedPcmWav", File::class.java)
                .apply { isAccessible = true }
            val pcmCue = decodeMethod.invoke(player, tmpWav)
            assertNotNull("IEEE float32 TTS WAV output must decode cleanly instead of dropping voice", pcmCue)
        } finally {
            tmpWav.delete()
            player.release()
        }

        val warmedPhrases = mutableListOf<String>()
        val deliveredCues = mutableListOf<Triple<MeshStatusEvent, String, String>>()
        val fakeCuePlayer = object : MeshAudioCuePlayer {
            override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) {}
            override fun playCue(event: MeshStatusEvent, spokenText: String, fallbackEnglishText: String, isDeafened: Boolean) {
                deliveredCues += Triple(event, spokenText, fallbackEnglishText)
            }
            override fun warmUp(phrases: List<String>) { warmedPhrases += phrases }
        }
        val notifier = MeshStatusNotifier(
            context = ctx,
            audioCuePlayer = fakeCuePlayer,
            notificationPort = object : StatusNotificationPort { override fun notify(title: String, body: String) {} },
            hapticPort = object : HapticPort { override fun pulse(timingsMs: LongArray) {} },
            stringResolver = { resId, _ -> "loc-$resId" },
            englishResolver = { resId, _ -> "en-$resId" }
        )
        notifier.warmUp()
        assertTrue("warmUp() must enqueue pre-synthesis phrases for offline switch alerts", warmedPhrases.size >= 6)

        notifier.notify(MeshStatusEvent.STARTING_OFFLINE, isDeafened = false)
        assertEquals(1, deliveredCues.size)
        assertEquals(MeshStatusEvent.STARTING_OFFLINE, deliveredCues[0].first)
        assertTrue(deliveredCues[0].third.startsWith("en-"))
    }

    @Test
    fun localHealthSignals_singleProbeFailureIgnored_andAutoSwitchEmitsStartingOfflineBeforeHandoffAndReprovisions() = runTest(timeout = 5.seconds) {
        OfflineMeshGate.install(MemorySettings())

        // 1. Single probe failure on healthy LiveKit must NOT drop isHealthProbeSuccessful
        var nowHealth = 10_000L
        var probeCalls = 0
        val provider = LocalHealthSignalsProvider(
            liveKitConnectionState = MutableStateFlow(ConnectionState.CONNECTED),
            isInternetValidated = { true },
            healthProbe = {
                probeCalls++
                probeCalls != 2 // Only probe #2 fails once, #1 and #3+ would fail/pass separately
            },
            clock = Clock { nowHealth },
            dispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        assertTrue(provider.sampleSignals().isHealthProbeSuccessful) // sets wasHealthyWhenLastSampled = true
        nowHealth += 2_100L
        // Probe #2 returns false once -> must stay true while fast confirm re-probe arms at 600ms
        val afterFirstMiss = provider.sampleSignals()
        runCurrent()
        assertTrue("Single transient HTTP probe miss must not immediately drop LiveKit health", afterFirstMiss.isHealthProbeSuccessful)

        // 2. AutoSwitch emits STARTING_OFFLINE before blocking fallbackToMesh(), and reprovisions on new roomId
        var now = 200_000L
        val clock = Clock { now }
        val room1 = "room-1"
        val room2 = "room-2"
        val snap1 = ConvoyMembershipSnapshot.create(
            ConvoyHash.stableSessionUuid(room1),
            listOf(ConvoyMember("u1", MemberRole.MESH_PARTICIPANT), ConvoyMember("u2", MemberRole.MESH_PARTICIPANT))
        )
        val snap2 = ConvoyMembershipSnapshot.create(
            ConvoyHash.stableSessionUuid(room2),
            listOf(ConvoyMember("u1", MemberRole.MESH_PARTICIPANT), ConvoyMember("u2", MemberRole.MESH_PARTICIPANT))
        )
        val rideFlow = MutableStateFlow<ActiveRideRepository.ActiveRide?>(
            ActiveRideRepository.ActiveRide(
                roomId = room1,
                displayName = "Ride 1",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = snap1,
                offlineBackupCode = "ABCD1234EFGH5678"
            )
        )
        val rideRepo = mockk<ActiveRideRepository>(relaxed = true) { every { state } returns rideFlow }
        val lkManager = mockk<LiveKitManager>(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
        }
        val arbiter = AudioOwnershipArbiter().apply { claimLiveKit() }
        val eventsBeforeHandoffReturned = mutableListOf<MeshStatusEvent>()
        val eventsLog = mutableListOf<MeshStatusEvent>()
        val coordinator = mockk<VoiceSessionCoordinator>(relaxed = true) {
            every { audioOwnershipArbiter } returns arbiter
            every { offlineAvailability } returns MutableStateFlow(OfflineAvailability.AVAILABLE)
            coEvery { fallbackToMesh(any()) } coAnswers {
                // Capture events already emitted BEFORE fallbackToMesh() completes!
                eventsBeforeHandoffReturned.addAll(eventsLog)
                arbiter.release(AudioOwner.LIVEKIT)
                arbiter.tryClaimOfflineMesh()
                true
            }
        }
        val meshTransport = mockk<OfflineMeshVoiceTransport>(relaxed = true) {
            every { state } returns MutableStateFlow(VoiceTransportState.CONNECTED)
            every { hasValidRoute } returns MutableStateFlow(false)
            every { isLinkAlive } returns MutableStateFlow(true)
            every { participants } returns MutableStateFlow(emptyList())
        }
        val holder = OfflineSessionHolder(kdfIterations = 1)
        val fakeCue = object : MeshAudioCuePlayer {
            override fun playCue(event: MeshStatusEvent, spokenText: String, isDeafened: Boolean) { eventsLog += event }
            override fun playCue(event: MeshStatusEvent, spokenText: String, fallbackEnglishText: String, isDeafened: Boolean) { eventsLog += event }
        }
        val fakeCtx = mockk<Context>(relaxed = true) { every { applicationContext } returns this }
        val notifier = MeshStatusNotifier(
            context = fakeCtx,
            audioCuePlayer = fakeCue,
            notificationPort = object : StatusNotificationPort { override fun notify(title: String, body: String) {} },
            hapticPort = object : HapticPort { override fun pulse(timingsMs: LongArray) {} },
            stringResolver = { id, _ -> "s-$id" },
            englishResolver = { id, _ -> "e-$id" }
        )
        val signalsProvider = mockk<LocalHealthSignalsProvider>(relaxed = true) {
            coEvery { sampleSignals() } returns com.ridervoice.mesh.switching.LocalHealthSignals(
                isValidatedInternet = false,
                isLiveKitConnected = false,
                isLiveKitReconnecting = false,
                liveKitReconnectAttempts = 3,
                isHealthProbeSuccessful = false,
                hasValidMeshRoute = false,
                isMeshTransportAlive = true
            )
        }
        val secretProvider = HolderOfflineSecretProvider(holder) { now }
        val manager = MeshAutoSwitchManager(
            activeRideRepository = rideRepo,
            liveKitManager = lkManager,
            coordinator = coordinator,
            meshTransport = meshTransport,
            healthSignalsProvider = signalsProvider,
            secretProvider = secretProvider,
            sessionHolder = holder,
            localOnlineIdentity = { "u1" },
            clock = clock,
            dispatcher = StandardTestDispatcher(testScheduler),
            convoyConfig = ConvoyProtocolConfig(failureConfirmationMs = 1_000L),
            statusNotifier = notifier
        )
        try {
            manager.start()
            runCurrent()
            repeat(15) {
                now += 200L
                advanceTimeBy(200L)
                runCurrent()
            }
            assertTrue("STARTING_OFFLINE cue must fire BEFORE blocking fallbackToMesh completes", eventsBeforeHandoffReturned.contains(MeshStatusEvent.STARTING_OFFLINE))
            assertTrue(eventsLog.contains(MeshStatusEvent.OFFLINE_ACTIVE))
            assertNotNull(secretProvider.getSessionForOnlineRide(room1))

            // Switch to Ride 2 -> must clear stale Ride 1 key and reprovision Ride 2 code automatically
            val room1SessionId = secretProvider.getSessionForOnlineRide(room1)!!.sessionId
            rideFlow.value = null
            runCurrent()
            rideFlow.value = ActiveRideRepository.ActiveRide(
                roomId = room2,
                displayName = "Ride 2",
                isHost = true,
                phase = ActiveRideRepository.Phase.LIVE,
                convoyMembershipSnapshot = snap2,
                offlineBackupCode = "K7QXM2PA9TDE4WZH"
            )
            runCurrent()
            val room2Session = secretProvider.getSessionForOnlineRide(room2)
            assertNotNull("New Ride 2 must reprovision fresh offline session automatically", room2Session)
            assertNull("Expired Ride 1 must not reuse Ride 2 credentials", secretProvider.getSessionForOnlineRide(room1))
            assertNotEquals(room1SessionId, room2Session!!.sessionId)
        } finally {
            manager.close()
            provider.close()
        }
    }

    @Test
    fun convoyCoordinator_soloRecoveryPersistsClearedDecision_andJitterBufferResetsTimingAcrossSilence() {
        val sid = ConvoyHash.stableSessionUuid("solo-persist")
        val backend = InMemoryConvoyKeyValueBackend()
        val store = EncryptedConvoyStateStore(backend) { 1_000_000L }
        val decision = TransportDecision(
            generation = 3L,
            mode = TransportMode.OFFLINE,
            phase = DecisionPhase.ADOPTED,
            proposerTag = ByteArray(8) { 0x11 },
            decisionId = ByteArray(8) { 0x42 }
        )
        store.saveAcceptedDecisionAtomically(sid, decision, 3L)

        val coord = ConvoyTransportCoordinator("u1", MonotonicClock { 5_000L }, persistence = store)
        assertNotNull(coord.restoreFromPersistence(sid)?.acceptedDecision)
        coord.resetToOnlineAfterSoloRecovery(6_000L)

        // Fresh coordinator restoring from disk MUST see online (null acceptedDecision), NOT stale OFFLINE!
        val coordReloaded = ConvoyTransportCoordinator("u1", MonotonicClock { 7_000L }, persistence = store)
        val restored = coordReloaded.restoreFromPersistence(sid)
        assertNull("Solo online recovery must persist null acceptedDecision to disk", restored?.acceptedDecision)
        assertEquals(3L, restored?.generationHighWater)

        // SourceJitterBuffer must reset prevEnqueueTimeMs across a 3s silence gap without inflating jitterEmaMs
        var now = 1_000L
        val jb = SourceJitterBuffer("peer-vox", targetDelayFrames = 2, maxQueueFrames = 8, clock = { now })
        val frame = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x1A }
        jb.enqueue(1, frame)
        now += 20L
        jb.enqueue(2, frame)
        assertTrue(jb.isPrimed())
        // Poll both audio frames, then 3 seconds of VOX silence
        jb.pollFrame()
        jb.pollFrame()
        jb.enqueue(3, byteArrayOf(0)) // DTX silence marker
        now += 3_000L
        jb.pollFrame()
        jb.pollFrame()
        jb.enqueue(4, frame) // resume talking after 3s pause!
        val jitterField = SourceJitterBuffer::class.java.getDeclaredField("jitterEmaMs").apply { isAccessible = true }
        val jitterEma = jitterField.getDouble(jb)
        assertTrue(
            "3-second silence gap must NOT inflate jitterEmaMs (was $jitterEma)",
            jitterEma < 100.0
        )
    }
}
