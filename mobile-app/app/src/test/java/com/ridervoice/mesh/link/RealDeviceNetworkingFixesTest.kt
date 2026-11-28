package com.ridervoice.mesh.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import com.ridervoice.mesh.diagnostics.MeshDiagnosticsRepository
import com.ridervoice.mesh.forwarding.ForwardingEngine
import com.ridervoice.mesh.forwarding.ReceiveOutcome
import com.ridervoice.mesh.forwarding.TtlPolicy
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.identity.MeshIdentity
import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.offline.RiderLinkLevel
import com.ridervoice.mesh.protocol.MeshPacketCodec
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.SessionManager
import com.ridervoice.mesh.transport.MeshPeerProjector
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RealDeviceNetworkingFixesTest {

    @Test
    fun androidManifest_declaresChangeNetworkStateAndWifiPermissionsForAwareAndP2p() {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
            File("mobile-app/app/src/main/AndroidManifest.xml")
        )
        val manifestFile = candidates.firstOrNull { it.exists() }
            ?: error("Unable to locate AndroidManifest.xml from ${File(".").absolutePath}")
        val xml = manifestFile.readText()
        assertTrue(xml.contains("android.permission.CHANGE_NETWORK_STATE"))
        assertTrue(xml.contains("android.permission.CHANGE_WIFI_STATE"))
        assertTrue(xml.contains("android.permission.NEARBY_WIFI_DEVICES"))
        assertTrue(xml.contains("android.permission.ACCESS_FINE_LOCATION"))
    }

    @Test
    fun discoverBroadcastEndpoints_includesWifiGatewayAddressUnlessLocalOrBlank() {
        val gatewayIp = "192.168.43.1"
        val withGateway = UdpMeshLink.discoverBroadcastEndpoints(
            port = 45454,
            wifiGatewayAddress = gatewayIp
        )
        assertTrue(
            "Expected Hotspot gateway IP $gatewayIp in broadcast list: $withGateway",
            withGateway.any { it.host == gatewayIp && it.port == 45454 }
        )

        val zeroGateway = UdpMeshLink.discoverBroadcastEndpoints(
            port = 45454,
            wifiGatewayAddress = "0.0.0.0"
        )
        assertFalse(zeroGateway.any { it.host == "0.0.0.0" })

        val loopbackGateway = UdpMeshLink.discoverBroadcastEndpoints(
            port = 45454,
            wifiGatewayAddress = "   "
        )
        assertTrue(loopbackGateway.isNotEmpty())
    }

    @Test
    fun udpMeshLink_marksFailedAfterFiveConsecutiveSendFailuresForSupervisorRecovery() = kotlinx.coroutines.runBlocking {
        val link = UdpMeshLink(
            bindPort = 0,
            gateAllowed = { true },
            dispatcher = Dispatchers.IO
        )
        link.start()
        assertEquals(MeshLinkState.RUNNING, link.state.value)

        val badEndpoint = MeshEndpoint("127.0.0.1", -1)
        repeat(4) {
            assertFalse(link.send(badEndpoint, byteArrayOf(1, 2, 3)))
            assertEquals(MeshLinkState.RUNNING, link.state.value)
        }
        assertFalse(link.send(badEndpoint, byteArrayOf(1, 2, 3)))
        assertEquals(MeshLinkState.FAILED, link.state.value)

        link.stop()
    }

    @Test
    fun wifiDirectController_clientPollsConnectionInfoAndRecoversWhenWifiTurnsOn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var virtualTime = 1_000_000L
        var wifiOn = true
        val context = mockk<Context>(relaxed = true)
        every { context.applicationContext } returns context
        val p2pMgr = mockk<WifiP2pManager>(relaxed = true)
        val channel = mockk<WifiP2pManager.Channel>(relaxed = true)
        val wifiMgr = mockk<WifiManager>(relaxed = true)
        every { wifiMgr.isWifiEnabled } answers { wifiOn }

        var capturedReceiver: BroadcastReceiver? = null
        var connectCalls = 0
        var simulateFormedOnPoll = false

        every { p2pMgr.connect(any(), any(), any()) } answers {
            connectCalls++
        }
        every { p2pMgr.requestConnectionInfo(any(), any()) } answers {
            val listener = secondArg<WifiP2pManager.ConnectionInfoListener>()
            val info = WifiP2pInfo().apply {
                groupFormed = simulateFormedOnPoll
                isGroupOwner = false
                groupOwnerAddress = if (simulateFormedOnPoll) InetAddress.getByName("192.168.49.1") else null
            }
            listener.onConnectionInfoAvailable(info)
        }
        every { p2pMgr.requestGroupInfo(any(), any()) } answers {
            val listener = secondArg<WifiP2pManager.GroupInfoListener>()
            listener.onGroupInfoAvailable(null)
        }

        val controller = AndroidWifiDirectGroupController(
            context = context,
            gateOpen = { true },
            dispatcher = dispatcher,
            clock = { virtualTime },
            sdkInt = 33,
            p2pManagerOverride = p2pMgr,
            wifiManagerOverride = wifiMgr,
            hasPermissionsOverride = { true },
            registerReceiverOverride = { r, _ -> capturedReceiver = r },
            unregisterReceiverOverride = { _ -> capturedReceiver = null },
            initializeChannelOverride = { channel },
            buildConfigOverride = { mockk<WifiP2pConfig>(relaxed = true) }
        )

        val session = OfflineSession.create(virtualTime)
        controller.ensureActive(session, isHost = false)
        // Exhaust 8 attempts (78s + 1.5s = 79.5s) without connection broadcast
        advanceTimeBy(85_000L)
        runCurrent()
        assertEquals(WifiDirectStatus.FAILED, controller.status.value)
        assertEquals(AndroidWifiDirectGroupController.MAX_SETUP_ATTEMPTS, connectCalls)

        // Simulate Wi-Fi re-enabled broadcast clearing cooldown & client succeeding via requestConnectionInfo poll
        wifiOn = true
        simulateFormedOnPoll = true
        val wifiIntent = mockk<Intent>(relaxed = true)
        every { wifiIntent.action } returns WifiManager.WIFI_STATE_CHANGED_ACTION
        every { wifiIntent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, any()) } returns WifiManager.WIFI_STATE_ENABLED
        capturedReceiver?.onReceive(context, wifiIntent)

        advanceTimeBy(7_000L)
        runCurrent()
        assertEquals(WifiDirectStatus.CONNECTED, controller.status.value)
        assertTrue(controller.isGroupConnected.value)
        controller.stop()
    }

    @Test
    fun offlineLinkOrchestrator_strictlyPrefersAwareChainInside30sWindowAndFallsBackAfter() {
        val stillChain = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_CHAIN,
                awareStatus = WifiAwareStatus.ATTACHING,
                awareActivePeers = 0,
                awareDiscoveredPeers = 0,
                awareEmptyDurationMs = 25_000L,
                expectedParticipantCount = 4,
                isLiveOfflineVoice = false
            )
        )
        assertEquals(ActiveOfflineTransportMode.WIFI_AWARE_CHAIN, stillChain)

        val fallback = OfflineLinkOrchestrator.decide(
            OfflineLinkOrchestrator.Input(
                linkLevel = RiderLinkLevel.AUTO_AWARE_CHAIN,
                awareStatus = WifiAwareStatus.DISCOVERING,
                awareActivePeers = 0,
                awareDiscoveredPeers = 0,
                awareEmptyDurationMs = 30_000L,
                expectedParticipantCount = 4,
                isLiveOfflineVoice = false
            )
        )
        assertEquals(ActiveOfflineTransportMode.WIFI_DIRECT_STAR, fallback)
    }

    @Test
    fun forwardingAndProjection_computeValidRouteWhenWallClockDiffersFromMonotonicUptime() {
        val wallClock = { 1_795_884_000_000L } // ~year 2026 epoch ms
        val monoClock = { 900_000L }           // ~15 minutes device uptime ms
        val session = OfflineSession.create(wallClock())
        val epB = MeshEndpoint("192.168.49.207", 45454)

        val idA = "11111111-0000-4000-8000-00000000000a"
        val idB = "22222222-0000-4000-8000-00000000000b"
        val graphA = MeshGraphRepository(idA, "Rider A", wallClock, monoClock)
        val routesA = RoutingTable()
        val diagA = MeshDiagnosticsRepository()
        val smA = SessionManager(session, idA, wallClock, monoClock)
        val linkA = mockk<MeshLink>(relaxed = true)
        val engineA = ForwardingEngine(
            selfId = idA,
            selfName = "Rider A",
            sessionManager = smA,
            graphRepository = graphA,
            routingTable = routesA,
            ttlPolicy = TtlPolicy(clock = wallClock, monotonicClock = monoClock),
            link = linkA,
            clock = wallClock,
            monotonicClock = monoClock
        )

        val graphB = MeshGraphRepository(idB, "Rider B", wallClock, monoClock)
        val smB = SessionManager(session, idB, wallClock, monoClock)
        val capturedWire = ArrayList<ByteArray>()
        val linkB = mockk<MeshLink>(relaxed = true)
        every { linkB.send(any(), any()) } answers {
            capturedWire.add(secondArg())
            true
        }
        val engineB = ForwardingEngine(
            selfId = idB,
            selfName = "Rider B",
            sessionManager = smB,
            graphRepository = graphB,
            routingTable = RoutingTable(),
            ttlPolicy = TtlPolicy(clock = wallClock, monotonicClock = monoClock),
            link = linkB,
            clock = wallClock,
            monotonicClock = monoClock
        )

        engineB.originateHello(listOf(MeshEndpoint("192.168.49.255", 45454)))
        assertTrue(capturedWire.isNotEmpty())
        val outcome = engineA.onIncomingFrame(MeshFrame(epB, capturedWire.last()))
        assertTrue("Expected Accepted HELLO frame, got $outcome", outcome is ReceiveOutcome.Accepted)

        val projector = MeshPeerProjector(MeshIdentity(idA, "Rider A"), diagA, monoClock)
        val projected = projector.project(
            snapshot = graphA.currentSnapshot(),
            sessionManager = smA,
            routingTable = routesA,
            forwardingEngine = engineA,
            speakers = emptySet(),
            localIp = "192.168.49.1",
            broadcastAddress = "192.168.49.255",
            authenticatedNeighborsLast10s = 1
        )!!

        assertTrue("Route must remain valid when wallClock >> monotonicClock", projected.hasValidRoute)
        assertEquals(1, diagA.snapshot.value.routeCount)
        assertEquals(1, projected.participants.count { it.isOnline })
    }
}
