package com.ridervoice.mesh.link

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.forwarding.ForwardingEngine
import com.ridervoice.mesh.forwarding.ReceiveOutcome
import com.ridervoice.mesh.forwarding.TtlPolicy
import com.ridervoice.mesh.graph.MeshGraphRepository
import com.ridervoice.mesh.link.aware.AwareSignalingMessage
import com.ridervoice.mesh.link.aware.NoOpWifiAwareLinkController
import com.ridervoice.mesh.link.ble.BleChainProtocol
import com.ridervoice.mesh.discovery.HelloCodec
import com.ridervoice.mesh.discovery.HelloPayload
import com.ridervoice.mesh.protocol.MeshPacket
import com.ridervoice.mesh.protocol.MeshPacketCodec
import com.ridervoice.mesh.protocol.MeshPacketType
import com.ridervoice.mesh.protocol.PayloadCrypto
import com.ridervoice.mesh.protocol.ReplayWindow
import com.ridervoice.mesh.protocol.ShortIdDirectory
import com.ridervoice.mesh.routing.RoutingTable
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.session.SessionManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MeshRadioHardeningWp19Test {

    @Test
    fun compositeMeshLink_ipv6FramesAfterAwareDrop_neverPoisonUdpPrimaryLink() = runBlocking {
        val udp = UdpMeshLink(bindPort = 0, gateAllowed = { true })
        val composite = CompositeMeshLink(
            primaryLink = udp,
            awareController = NoOpWifiAwareLinkController
        )
        try {
            composite.start()
            assertEquals(MeshLinkState.RUNNING, udp.state.value)

            val droppedAwareEp = MeshEndpoint("fe80::1234:5678:9abc:def0%aware_data0", 45454)
            repeat(15) {
                assertFalse(composite.send(droppedAwareEp, byteArrayOf(1, 2, 3, 4)))
            }
            assertEquals("UdpMeshLink must remain RUNNING after IPv6 sends to dropped Aware endpoint", MeshLinkState.RUNNING, udp.state.value)
        } finally {
            composite.stop()
        }
    }

    @Test
    fun forwardingEngine_rejectsHopFlippedHelloReplay_andAllowsBleToAwareDiscovery() {
        val t = 10_000L
        val session = OfflineSession.create(t)
        val selfId = UUID.randomUUID().toString()
        val peerB = UUID.randomUUID().toString()
        val peerC = UUID.randomUUID().toString()
        val notedEndpoints = mutableListOf<MeshEndpoint>()
        val fakeLink = object : MeshLink {
            override val linkId = "fake"
            override val state: StateFlow<MeshLinkState> = MutableStateFlow(MeshLinkState.RUNNING)
            override val incomingFrames: Flow<MeshFrame> = MutableSharedFlow()
            override suspend fun start() {}
            override suspend fun stop() {}
            override fun send(endpoint: MeshEndpoint, payload: ByteArray): Boolean = true
            override fun endpoints(): Set<MeshEndpoint> = emptySet()
            override fun noteAuthenticatedEndpoint(endpoint: MeshEndpoint) { notedEndpoints.add(endpoint) }
        }

        val shortIds = ShortIdDirectory()
        shortIds.register(peerB)
        shortIds.register(peerC)
        val sessionMgr = SessionManager(session, selfId, { t }, { t }).apply {
            admit(peerB)
            admit(peerC)
        }
        val graph = MeshGraphRepository(selfId, "Self", { t })
        val engine = ForwardingEngine(
            selfId = selfId,
            selfName = "Self",
            sessionManager = sessionMgr,
            graphRepository = graph,
            routingTable = RoutingTable(),
            replayWindow = ReplayWindow(),
            shortIdDirectory = shortIds,
            ttlPolicy = TtlPolicy(clock = { t }),
            link = fakeLink,
            clock = { t },
            monotonicClock = { t },
            onLocalVoicePacket = {}
        )

        val helloBytes = HelloCodec.encode(HelloPayload(deviceId = peerB, name = "B", graphVersion = 1, neighborIds = emptyList()))
        val relayed = MeshPacket(
            type = MeshPacketType.HELLO,
            sessionId = session.sessionId,
            sourceId = peerB,
            sequence = 7,
            captureTimestamp = t,
            ttl = 3,
            hopCount = 1,
            previousHopId = peerC,
            payload = helloBytes
        )
        val relayedWire = MeshPacketCodec.encode(relayed, session.payloadKey())
        assertTrue(engine.onIncomingFrame(MeshFrame(MeshEndpoint("10.0.0.3", 45454), relayedWire)) is ReceiveOutcome.Accepted)

        // Attack: flip unauthenticated byte 1 (ttlHop) so hop = 0 while prevShort is still C -> MUST BE REJECTED
        val hopFlipped = relayedWire.copyOf()
        hopFlipped[1] = (hopFlipped[1].toInt() and 0xF0).toByte() // hop bits = 0
        val attackOutcome = engine.onIncomingFrame(MeshFrame(MeshEndpoint("10.0.0.99", 45454), hopFlipped))
        assertTrue("Hop-flipped HELLO replay must be dropped", attackOutcome is ReceiveOutcome.Dropped)

        // Legitimate BLE -> Aware secondary-link discovery: direct HELLO on BLE then same HELLO on Aware IPv6
        val directSeq8 = MeshPacket(
            type = MeshPacketType.HELLO,
            sessionId = session.sessionId,
            sourceId = peerB,
            sequence = 8,
            captureTimestamp = t,
            ttl = MeshConfig.HELLO_TTL,
            hopCount = 0,
            previousHopId = peerB,
            payload = helloBytes
        )
        val directWire = MeshPacketCodec.encode(directSeq8, session.payloadKey())
        val bleEp = MeshEndpoint("ble:0011223344556677", 0)
        val awareEp = MeshEndpoint("fe80::2222:3333:4444:5555", 45454)
        assertTrue(engine.onIncomingFrame(MeshFrame(bleEp, directWire)) is ReceiveOutcome.Accepted)
        engine.onIncomingFrame(MeshFrame(awareEp, directWire))
        assertTrue("Secondary Aware endpoint must be noted authenticated", notedEndpoints.contains(awareEp))
        engine.close()
        session.close()
    }

    @Test
    fun awareSignaling_rejectsForgedAndReplayedLinkTeardown() {
        val session = OfflineSession.create(10_000L)
        val otherSession = OfflineSession.create(10_000L)
        val tag = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val td = AwareSignalingMessage.LinkTeardown(tag, AwareSignalingMessage.REASON_ZOMBIE)

        // Unauthenticated raw bytes must be rejected
        assertNull("Unauthenticated LinkTeardown must be rejected", AwareSignalingMessage.decodeAuthenticated(session, td.encode()))

        // Forged with wrong session key must be rejected
        val forged = AwareSignalingMessage.encodeAuthenticated(td, otherSession, nonce = 42)!!
        assertNull("Forged LinkTeardown with wrong session key must be rejected", AwareSignalingMessage.decodeAuthenticated(session, forged))

        // Valid signed teardown accepted once, replay rejected
        val valid = AwareSignalingMessage.encodeAuthenticated(td, session, nonce = 42)!!
        val seen = HashSet<Long>()
        val decoded = AwareSignalingMessage.decodeAuthenticated(session, valid, seen)
        assertNotNull("Valid signed LinkTeardown must be accepted", decoded)
        assertNull("Replayed LinkTeardown with same nonce must be rejected", AwareSignalingMessage.decodeAuthenticated(session, valid, seen))

        session.close()
        otherSession.close()
    }

    @Test
    fun bleChallengeHandshake_acceptsFreshChallengeAndRejectsReplayedHandshake() {
        val session = OfflineSession.create(10_000L)
        val localTag = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80)
        val challenge1 = BleChainProtocol.generateChallenge()
        val challenge2 = BleChainProtocol.generateChallenge()
        assertFalse(challenge1.contentEquals(challenge2))

        val hsForChallenge1 = BleChainProtocol.buildChallengeHandshake(session, localTag, challenge1)!!
        assertNotNull(
            "Handshake bound to challenge1 must verify against challenge1",
            BleChainProtocol.verifyChallengeHandshake(session, hsForChallenge1, challenge1)
        )
        assertNull(
            "Replayed handshake from challenge1 must be rejected against fresh challenge2",
            BleChainProtocol.verifyChallengeHandshake(session, hsForChallenge1, challenge2)
        )

        // Verify OfflineSession.close() clears PayloadCrypto v4KeyCache without error
        PayloadCrypto.sourceKeySpecV4(session.payloadKey(), 123, 1)
        session.close()
        assertTrue(session.isClosed)
    }
}
