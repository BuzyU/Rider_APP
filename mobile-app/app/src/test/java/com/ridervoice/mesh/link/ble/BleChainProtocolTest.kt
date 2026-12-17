package com.ridervoice.mesh.link.ble

import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.session.OfflineSession
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleChainProtocolTest {

    @Test
    fun advertEncodeDecode_fitsWithin16BytesAndLegacy31ByteBudget() {
        val now = 1_000_000L
        val session = OfflineSession.create(now)
        val sessionTag = BleChainProtocol.computeSessionTag4(session)!!
        val memberTag = ConvoyHash.computeProposerTag(ConvoyHash.stableSessionUuid(session.sessionId), "rider-1")

        val advert = BleChainProtocol.AdvertPayload(
            flags = BleChainProtocol.FLAG_AWARE_CAPABLE or BleChainProtocol.FLAG_LIVE_VOICE,
            psm = 0x0085,
            sessionTag = sessionTag,
            memberTag = memberTag
        )
        val encoded = advert.encode()
        assertEquals(16, encoded.size)
        val decoded = BleChainProtocol.decodeAdvert(encoded)
        assertNotNull(decoded)
        assertEquals(0x0085, decoded!!.psm)
        assertTrue(decoded.isAwareCapable)
        assertTrue(decoded.isLiveVoice)
        assertArrayEquals(sessionTag, decoded.sessionTag)
        assertArrayEquals(memberTag, decoded.memberTag)
    }

    @Test
    fun handshakeAuth_acceptsSameSessionAndRejectsTamperedOrDifferentSession() {
        val now = 2_000_000L
        val sessionA = OfflineSession.create(now)
        val sessionB = OfflineSession.create(now)
        val tag = ConvoyHash.computeProposerTag(ConvoyHash.stableSessionUuid(sessionA.sessionId), "rider-1")

        val hs = BleChainProtocol.buildHandshake(sessionA, tag)!!
        assertEquals(BleChainProtocol.HANDSHAKE_SIZE_BYTES, hs.size)

        val ok = BleChainProtocol.verifyHandshake(sessionA, hs)
        assertNotNull(ok)
        assertArrayEquals(tag, ok!!.memberTag)

        // Wrong session rejects
        assertNull(BleChainProtocol.verifyHandshake(sessionB, hs))

        // Tampered byte rejects
        val tampered = hs.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertNull(BleChainProtocol.verifyHandshake(sessionA, tampered))
    }

    @Test
    fun lengthPrefixedFraming_roundTripsAndRejectsOversizeFrames() {
        val out = ByteArrayOutputStream()
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
        BleChainProtocol.writeFrame(out, payload)

        val input = ByteArrayInputStream(out.toByteArray())
        val readBack = BleChainProtocol.readFrame(input)
        assertArrayEquals(payload, readBack)
        assertNull(BleChainProtocol.readFrame(input)) // clean EOF

        var threw = false
        try {
            BleChainProtocol.writeFrame(ByteArrayOutputStream(), ByteArray(2000), maxBytes = 1400)
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun planConnectTargets_formsConnectedSixNodeLinearChainWithoutIsolatedIslands() {
        val tags = listOf("0001", "0002", "0003", "0004", "0005", "0006")
        val now = 20_000L
        val peers = tags.map { BleChainProtocol.BlePlannerPeer(it, isAwareCapable = false, firstSeenMs = 1_000L, nextRetryMs = 0L) }

        val edges = LinkedHashSet<Pair<String, String>>()
        // Even with NO planned GPS chain, each node picks at most the single nearest higher tag -> 1-2-3-4-5-6
        for (local in tags) {
            val targets = BleChainProtocol.planConnectTargets(
                localTagHex = local,
                plannedChainTagHexes = emptyList(),
                discoveredPeers = peers.filter { it.memberTagHex != local },
                activeTagHexes = emptySet(),
                activeAwareTagHexes = emptySet(),
                connectingTagHexes = emptySet(),
                localAwareSupported = false,
                nowMs = now
            )
            for (t in targets) {
                edges.add(minOf(local, t) to maxOf(local, t))
            }
        }

        val expectedEdges = setOf(
            "0001" to "0002",
            "0002" to "0003",
            "0003" to "0004",
            "0004" to "0005",
            "0005" to "0006"
        )
        assertEquals(expectedEdges, edges)
    }

    @Test
    fun planConnectTargets_respectsAwareHeadstartAndSkipsAwareActivePeers() {
        val now = 2_000L
        val peerAware = BleChainProtocol.BlePlannerPeer("bbbb", isAwareCapable = true, firstSeenMs = 0L, nextRetryMs = 0L)
        // Inside 4s Aware headstart grace -> skip BLE connect
        assertEquals(
            emptyList<String>(),
            BleChainProtocol.planConnectTargets(
                localTagHex = "aaaa",
                plannedChainTagHexes = listOf("aaaa", "bbbb"),
                discoveredPeers = listOf(peerAware),
                activeTagHexes = emptySet(),
                activeAwareTagHexes = emptySet(),
                connectingTagHexes = emptySet(),
                localAwareSupported = true,
                nowMs = 3_000L
            )
        )
        // Past 4s Aware headstart grace if Aware still didn't connect -> connect BLE bridge
        assertEquals(
            listOf("bbbb"),
            BleChainProtocol.planConnectTargets(
                localTagHex = "aaaa",
                plannedChainTagHexes = listOf("aaaa", "bbbb"),
                discoveredPeers = listOf(peerAware),
                activeTagHexes = emptySet(),
                activeAwareTagHexes = emptySet(),
                connectingTagHexes = emptySet(),
                localAwareSupported = true,
                nowMs = 5_000L
            )
        )
        // Already connected over Aware -> skip BLE
        assertEquals(
            emptyList<String>(),
            BleChainProtocol.planConnectTargets(
                localTagHex = "aaaa",
                plannedChainTagHexes = listOf("aaaa", "bbbb"),
                discoveredPeers = listOf(peerAware),
                activeTagHexes = emptySet(),
                activeAwareTagHexes = setOf("bbbb"),
                connectingTagHexes = emptySet(),
                localAwareSupported = true,
                nowMs = 10_000L
            )
        )
    }
}
