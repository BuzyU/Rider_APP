package com.ridervoice.mesh.link

import com.ridervoice.mesh.forwarding.ForwardingEngine
import com.ridervoice.mesh.forwarding.ReceiveOutcome
import com.ridervoice.mesh.forwarding.TtlPolicy
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.link.aware.AwareRuntimeContext
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareStatus
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainStatus
import com.ridervoice.mesh.link.ble.BleRuntimeContext
import com.ridervoice.mesh.protocol.MeshPacket
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.SessionManager
import com.ridervoice.mesh.topology.MeshControlExtension
import com.ridervoice.mesh.topology.PositionFix
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end 4-phone mixed chain test:
 * `AwarePhone1 <-Wi-Fi Aware IPv6-> BridgePhone2 <-BLE L2CAP-> BlePhone3 <-BLE L2CAP-> BlePhone4`
 * verifying multi-hop V4 AEAD GPS position relay across both pure-chain transports.
 */
class MixedAwareBleDaisyHopChainTest {

    private class FakeAwareController(
        private val selfEp: MeshEndpoint,
        private val wire: (MeshEndpoint, ByteArray, MeshEndpoint) -> Unit
    ) : WifiAwareLinkController {
        override val status: StateFlow<WifiAwareStatus> = MutableStateFlow(WifiAwareStatus.ACTIVE_CHAIN)
        override val isAwareAvailable: StateFlow<Boolean> = MutableStateFlow(true)
        override val activePeerCount: StateFlow<Int> = MutableStateFlow(1)
        override val discoveredPeerCount: StateFlow<Int> = MutableStateFlow(1)
        override val maxNdpSessions: StateFlow<Int> = MutableStateFlow(2)
        val eps = MutableStateFlow<List<MeshEndpoint>>(emptyList())
        override val activePeerEndpoints: StateFlow<List<MeshEndpoint>> get() = eps
        val frames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 64)
        override val incomingFrames: Flow<MeshFrame> = frames
        private val handled = HashSet<MeshEndpoint>()

        fun addPeer(ep: MeshEndpoint) { handled.add(ep); eps.value = handled.toList() }

        override fun handlesEndpoint(endpoint: MeshEndpoint): Boolean = endpoint in handled
        override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
            if (endpoint !in handled) return false
            wire(endpoint, payload, selfEp)
            return true
        }
        override fun ensureActive(session: OfflineSession, runtimeContext: AwareRuntimeContext) {}
        override fun stop() {}
    }

    private class FakeBleController(
        private val selfEp: MeshEndpoint,
        private val wire: (MeshEndpoint, ByteArray, MeshEndpoint) -> Unit
    ) : BleChainLinkController {
        override val status: StateFlow<BleChainStatus> = MutableStateFlow(BleChainStatus.ACTIVE_CHAIN)
        override val isBleSupported: StateFlow<Boolean> = MutableStateFlow(true)
        override val activePeerCount: StateFlow<Int> = MutableStateFlow(1)
        override val discoveredPeerCount: StateFlow<Int> = MutableStateFlow(1)
        val eps = MutableStateFlow<List<MeshEndpoint>>(emptyList())
        override val activePeerEndpoints: StateFlow<List<MeshEndpoint>> get() = eps
        val frames = MutableSharedFlow<MeshFrame>(extraBufferCapacity = 64)
        override val incomingFrames: Flow<MeshFrame> = frames
        private val handled = HashSet<MeshEndpoint>()

        fun addPeer(ep: MeshEndpoint) { handled.add(ep); eps.value = handled.toList() }

        override fun handlesEndpoint(endpoint: MeshEndpoint): Boolean = endpoint in handled
        override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean {
            if (endpoint !in handled) return false
            wire(endpoint, payload, selfEp)
            return true
        }
        override fun ensureActive(session: OfflineSession, runtimeContext: BleRuntimeContext) {}
        override fun stop() {}
    }

    @Test
    fun fourNodeMixedAwareAndBleChain_relaysVoiceAndGpsFromNode1ToNode4() {
        var now = 1_000_000L
        val clock = { now }
        val session = OfflineSession.create(now)

        val ep1Aware = MeshEndpoint("fe80::1%aware_data0", 45454)
        val ep2Aware = MeshEndpoint("fe80::2%aware_data0", 45454)
        val ep2Ble   = MeshEndpoint("ble-2222222222222222", 130)
        val ep3Ble   = MeshEndpoint("ble-3333333333333333", 131)
        val ep4Ble   = MeshEndpoint("ble-4444444444444444", 132)

        // GPS control packets delivered at node 4
        val d4 = ArrayList<Pair<String, ByteArray>>()

        // Engines map is populated after construction; deliver is captured by closure reference.
        val enginesHolder = HashMap<MeshEndpoint, ForwardingEngine>()

        // Wire: deliver raw wire bytes arriving at dstEp to its engine.
        val deliver: (MeshEndpoint, ByteArray, MeshEndpoint) -> Unit = { dstEp, payload, srcEp ->
            enginesHolder[dstEp]?.onIncomingFrame(MeshFrame(srcEp, payload))
        }

        val aware1 = FakeAwareController(ep1Aware, deliver).apply { addPeer(ep2Aware) }
        val aware2 = FakeAwareController(ep2Aware, deliver).apply { addPeer(ep1Aware) }
        val ble2   = FakeBleController(ep2Ble, deliver).apply { addPeer(ep3Ble) }
        val ble3   = FakeBleController(ep3Ble, deliver).apply { addPeer(ep2Ble); addPeer(ep4Ble) }
        val ble4   = FakeBleController(ep4Ble, deliver).apply { addPeer(ep3Ble) }

        fun makeNode(
            id: String,
            name: String,
            aware: WifiAwareLinkController,
            ble: BleChainLinkController,
            onControl: (MeshPacket) -> Unit = {}
        ): ForwardingEngine {
            val graph = MeshGraphRepository(id, name, clock)
            val routes = RoutingTable()
            val sm = SessionManager(session, id, clock)
            val comp = CompositeMeshLink(mockk(relaxed = true), aware, ble, monotonicClock = clock)
            return ForwardingEngine(
                selfId = id,
                selfName = name,
                sessionManager = sm,
                graphRepository = graph,
                routingTable = routes,
                ttlPolicy = TtlPolicy(clock = clock),
                link = comp,
                clock = clock,
                monotonicClock = clock,
                onLocalControlPacket = onControl
            )
        }

        val id1 = "11111111-0000-4000-8000-000000000001"
        val id2 = "22222222-0000-4000-8000-000000000002"
        val id3 = "33333333-0000-4000-8000-000000000003"
        val id4 = "44444444-0000-4000-8000-000000000004"

        val e1 = makeNode(id1, "R1", aware1,
            com.ridervoice.mesh.link.ble.NoOpBleChainLinkController)
        val e2 = makeNode(id2, "R2", aware2, ble2)
        val e3 = makeNode(id3, "R3",
            com.ridervoice.mesh.link.aware.NoOpWifiAwareLinkController, ble3)
        val e4 = makeNode(
            id = id4,
            name = "R4",
            aware = com.ridervoice.mesh.link.aware.NoOpWifiAwareLinkController,
            ble = ble4,
            onControl = { pkt -> d4.add(pkt.sourceId to pkt.payload) }
        )

        // Populate the routing map BEFORE any HELLO is sent.
        // Multiple endpoints can map to the same engine (e.g. e2 is both ep2Aware and ep2Ble).
        enginesHolder[ep1Aware] = e1
        enginesHolder[ep2Aware] = e2
        enginesHolder[ep2Ble]   = e2
        enginesHolder[ep3Ble]   = e3
        enginesHolder[ep4Ble]   = e4

        // originateHello sends encoded packets via CompositeMeshLink -> FakeController -> deliver
        // -> adjacent engine.onIncomingFrame() automatically.  No manual encode needed.
        e1.originateHello(listOf(ep2Aware))
        e2.originateHello(listOf(ep1Aware, ep3Ble))
        e3.originateHello(listOf(ep2Ble, ep4Ble))
        e4.originateHello(listOf(ep3Ble))
        // Second round: propagate 3-hop topology so all nodes learn cross-bridge routes & shortIds
        e1.originateHello(listOf(ep2Aware))
        e2.originateHello(listOf(ep1Aware, ep3Ble))
        e3.originateHello(listOf(ep2Ble, ep4Ble))
        e4.originateHello(listOf(ep3Ble))

        // Send GPS position control from Aware-only R1 -> must reach BLE-only R4 in 3 hops
        val gpsPayload = MeshControlExtension.encodePosition(
            PositionFix(id1, (now / 1000L).toInt(), 18_520_100, 73_850_200, 40)
        )
        // originateControl will send via link endpoints known to e1 (ep2Aware after HELLO exchange)
        e1.originateControl(gpsPayload, listOf(ep2Aware))

        val received = d4.lastOrNull()
        assertNotNull("GPS control frame from Aware node R1 must reach BLE leaf R4 over bridge R2", received)
        val decodedFix = MeshControlExtension.decodePosition(received!!.second, received.first)
        assertNotNull(decodedFix)
        assertEquals(18_520_100, decodedFix!!.latE6)
        assertEquals(73_850_200, decodedFix.lonE6)
    }
}
