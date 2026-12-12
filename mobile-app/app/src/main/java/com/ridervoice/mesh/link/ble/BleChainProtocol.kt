package com.ridervoice.mesh.link.ble

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.session.OfflineSession
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin wire protocol, 16-byte legacy BLE advertisement, 18-byte L2CAP handshake authenticator,
 * and length-prefixed framing for the universal BLE L2CAP CoC pure-chain transport (API 29+).
 */
object BleChainProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("0000F4A1-0000-1000-8000-00805F9B34FB")
    const val MANUFACTURER_ID = 0xF4A1

    const val VERSION_V1: Byte = 0x01
    const val ADVERT_SIZE_BYTES = 16
    const val SESSION_TAG_BYTES = 4
    const val MEMBER_TAG_BYTES = 8
    const val CHALLENGE_BYTES = 8
    const val HANDSHAKE_MAC_BYTES = 6
    const val HANDSHAKE_SIZE_BYTES = SESSION_TAG_BYTES + MEMBER_TAG_BYTES + HANDSHAKE_MAC_BYTES // 18 bytes
    const val CHALLENGE_HANDSHAKE_SIZE_BYTES = SESSION_TAG_BYTES + MEMBER_TAG_BYTES + CHALLENGE_BYTES + HANDSHAKE_MAC_BYTES // 26 bytes

    const val FLAG_AWARE_CAPABLE = 0x01
    const val FLAG_LIVE_VOICE = 0x02

    data class AdvertPayload(
        val version: Byte = VERSION_V1,
        val flags: Int = 0,
        val psm: Int,
        val sessionTag: ByteArray,
        val memberTag: ByteArray
    ) {
        init {
            require(psm in 1..0xFFFF) { "Invalid L2CAP PSM: $psm" }
            require(sessionTag.size == SESSION_TAG_BYTES)
            require(memberTag.size == MEMBER_TAG_BYTES)
        }

        val isAwareCapable: Boolean get() = (flags and FLAG_AWARE_CAPABLE) != 0
        val isLiveVoice: Boolean get() = (flags and FLAG_LIVE_VOICE) != 0
        val memberTagHex: String get() = memberTag.toHex()

        fun encode(): ByteArray = ByteBuffer.allocate(ADVERT_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(version)
            .put(flags.toByte())
            .putShort(psm.toShort())
            .put(sessionTag)
            .put(memberTag)
            .array()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AdvertPayload) return false
            return version == other.version &&
                flags == other.flags &&
                psm == other.psm &&
                sessionTag.contentEquals(other.sessionTag) &&
                memberTag.contentEquals(other.memberTag)
        }

        override fun hashCode(): Int {
            var r = version.toInt()
            r = 31 * r + flags
            r = 31 * r + psm
            r = 31 * r + sessionTag.contentHashCode()
            r = 31 * r + memberTag.contentHashCode()
            return r
        }
    }

    data class HandshakeFrame(
        val sessionTag: ByteArray,
        val memberTag: ByteArray,
        val mac6: ByteArray
    ) {
        val memberTagHex: String get() = memberTag.toHex()

        fun encode(): ByteArray = ByteBuffer.allocate(HANDSHAKE_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(sessionTag)
            .put(memberTag)
            .put(mac6)
            .array()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is HandshakeFrame) return false
            return sessionTag.contentEquals(other.sessionTag) &&
                memberTag.contentEquals(other.memberTag) &&
                mac6.contentEquals(other.mac6)
        }

        override fun hashCode(): Int {
            var r = sessionTag.contentHashCode()
            r = 31 * r + memberTag.contentHashCode()
            r = 31 * r + mac6.contentHashCode()
            return r
        }
    }

    fun decodeAdvert(bytes: ByteArray): AdvertPayload? {
        if (bytes.size != ADVERT_SIZE_BYTES || bytes[0] != VERSION_V1) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val ver = bb.get()
        val flags = bb.get().toInt() and 0xFF
        val psm = bb.short.toInt() and 0xFFFF
        if (psm <= 0) return null
        val sessionTag = ByteArray(SESSION_TAG_BYTES)
        bb.get(sessionTag)
        val memberTag = ByteArray(MEMBER_TAG_BYTES)
        bb.get(memberTag)
        return AdvertPayload(ver, flags, psm, sessionTag, memberTag)
    }

    fun computeSessionTag4(session: OfflineSession): ByteArray? {
        if (session.isClosed) return null
        val authKey = try {
            session.authKey()
        } catch (_: IllegalStateException) {
            return null
        }
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(authKey, "HmacSHA256"))
        }
        val digest = mac.doFinal("RV-BLE-SVC-V1|${session.sessionId}".toByteArray(Charsets.UTF_8))
        return digest.copyOfRange(0, SESSION_TAG_BYTES)
    }

    fun buildHandshake(session: OfflineSession, localMemberTag: ByteArray): ByteArray? {
        if (session.isClosed || localMemberTag.size != MEMBER_TAG_BYTES) return null
        val authKey = try {
            session.authKey()
        } catch (_: IllegalStateException) {
            return null
        }
        val sessionTag = computeSessionTag4(session) ?: return null
        val mac6 = computeHandshakeMac(authKey, session.sessionId, sessionTag, localMemberTag)
        return HandshakeFrame(sessionTag, localMemberTag, mac6).encode()
    }

    fun generateChallenge(random: java.security.SecureRandom = java.security.SecureRandom()): ByteArray =
        ByteArray(CHALLENGE_BYTES).also { random.nextBytes(it) }

    fun buildChallengeHandshake(
        session: OfflineSession,
        localMemberTag: ByteArray,
        peerChallenge: ByteArray
    ): ByteArray? {
        if (session.isClosed || localMemberTag.size != MEMBER_TAG_BYTES || peerChallenge.size != CHALLENGE_BYTES) return null
        val authKey = try {
            session.authKey()
        } catch (_: IllegalStateException) {
            return null
        }
        val sessionTag = computeSessionTag4(session) ?: return null
        val mac6 = computeChallengeHandshakeMac(authKey, session.sessionId, sessionTag, localMemberTag, peerChallenge)
        authKey.fill(0)
        return ByteBuffer.allocate(CHALLENGE_HANDSHAKE_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(sessionTag)
            .put(localMemberTag)
            .put(peerChallenge)
            .put(mac6)
            .array()
    }

    fun verifyChallengeHandshake(
        session: OfflineSession,
        rawBytes: ByteArray,
        expectedChallenge: ByteArray
    ): HandshakeFrame? {
        if (session.isClosed || rawBytes.size != CHALLENGE_HANDSHAKE_SIZE_BYTES || expectedChallenge.size != CHALLENGE_BYTES) return null
        val authKey = try {
            session.authKey()
        } catch (_: IllegalStateException) {
            return null
        }
        return try {
            val expectedSessionTag = computeSessionTag4(session) ?: return null
            val sessionTag = rawBytes.copyOfRange(0, SESSION_TAG_BYTES)
            if (!constantTimeEquals(expectedSessionTag, sessionTag)) return null
            val memberTag = rawBytes.copyOfRange(SESSION_TAG_BYTES, SESSION_TAG_BYTES + MEMBER_TAG_BYTES)
            val echoedChallenge = rawBytes.copyOfRange(
                SESSION_TAG_BYTES + MEMBER_TAG_BYTES,
                SESSION_TAG_BYTES + MEMBER_TAG_BYTES + CHALLENGE_BYTES
            )
            if (!constantTimeEquals(expectedChallenge, echoedChallenge)) return null
            val mac6 = rawBytes.copyOfRange(
                SESSION_TAG_BYTES + MEMBER_TAG_BYTES + CHALLENGE_BYTES,
                CHALLENGE_HANDSHAKE_SIZE_BYTES
            )
            val expectedMac6 = computeChallengeHandshakeMac(authKey, session.sessionId, sessionTag, memberTag, expectedChallenge)
            if (!constantTimeEquals(expectedMac6, mac6)) return null
            HandshakeFrame(sessionTag, memberTag, mac6)
        } finally {
            authKey.fill(0)
        }
    }

    private fun computeChallengeHandshakeMac(
        authKey: ByteArray,
        sessionId: String,
        sessionTag: ByteArray,
        memberTag: ByteArray,
        peerChallenge: ByteArray
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(authKey, "HmacSHA256"))
        }
        mac.update("RV-BLE-HS-V2|$sessionId|".toByteArray(Charsets.UTF_8))
        mac.update(sessionTag)
        mac.update(memberTag)
        val full = mac.doFinal(peerChallenge)
        return full.copyOfRange(0, HANDSHAKE_MAC_BYTES)
    }

    fun verifyHandshake(session: OfflineSession, rawBytes: ByteArray): HandshakeFrame? {
        if (session.isClosed || rawBytes.size != HANDSHAKE_SIZE_BYTES) return null
        val authKey = try {
            session.authKey()
        } catch (_: IllegalStateException) {
            return null
        }
        val expectedSessionTag = computeSessionTag4(session) ?: return null
        val sessionTag = rawBytes.copyOfRange(0, SESSION_TAG_BYTES)
        if (!constantTimeEquals(expectedSessionTag, sessionTag)) return null
        val memberTag = rawBytes.copyOfRange(SESSION_TAG_BYTES, SESSION_TAG_BYTES + MEMBER_TAG_BYTES)
        val mac6 = rawBytes.copyOfRange(SESSION_TAG_BYTES + MEMBER_TAG_BYTES, HANDSHAKE_SIZE_BYTES)
        val expectedMac6 = computeHandshakeMac(authKey, session.sessionId, sessionTag, memberTag)
        if (!constantTimeEquals(expectedMac6, mac6)) return null
        return HandshakeFrame(sessionTag, memberTag, mac6)
    }

    private fun computeHandshakeMac(
        authKey: ByteArray,
        sessionId: String,
        sessionTag: ByteArray,
        memberTag: ByteArray
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(authKey, "HmacSHA256"))
        }
        mac.update("RV-BLE-HS-V1|$sessionId|".toByteArray(Charsets.UTF_8))
        mac.update(sessionTag)
        val full = mac.doFinal(memberTag)
        return full.copyOfRange(0, HANDSHAKE_MAC_BYTES)
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    fun isInitiatorByTags(localTag: ByteArray, peerTag: ByteArray): Boolean =
        ConvoyHash.compareUnsignedBytes(localTag, peerTag) < 0

    fun isInitiatorByTagHex(localTagHex: String, peerTagHex: String): Boolean =
        localTagHex.compareTo(peerTagHex) < 0

    data class BlePlannerPeer(
        val memberTagHex: String,
        val isAwareCapable: Boolean,
        val firstSeenMs: Long,
        val nextRetryMs: Long
    )

    const val REVERSE_INITIATOR_GRACE_MS = 6_000L

    /**
     * Pure-chain connection target selector preventing 3..6 BLE nodes from forming disconnected
     * star/pair islands. Prefers planned ideal chain neighbors; otherwise connects to at most the
     * single nearest higher tag `B` such that `A -> B -> C -> D -> E -> F` forms one contiguous chain.
     * When [allowReverseFallback] is enabled and this node has no active links past
     * [REVERSE_INITIATOR_GRACE_MS], initiates toward the nearest lower neighbor so one-way scan
     * visibility cannot strand two peers.
     */
    fun planConnectTargets(
        localTagHex: String,
        plannedChainTagHexes: List<String>,
        discoveredPeers: List<BlePlannerPeer>,
        activeTagHexes: Set<String>,
        activeAwareTagHexes: Set<String>,
        connectingTagHexes: Set<String>,
        localAwareSupported: Boolean,
        nowMs: Long,
        maxLinks: Int = MeshConfig.BLE_MAX_LINKS,
        allowReverseFallback: Boolean = false
    ): List<String> {
        val idx = plannedChainTagHexes.indexOf(localTagHex)
        val idealNeighborTags = LinkedHashSet<String>(2).apply {
            if (idx > 0) add(plannedChainTagHexes[idx - 1])
            if (idx >= 0 && idx < plannedChainTagHexes.lastIndex) add(plannedChainTagHexes[idx + 1])
        }
        val freeSlots = (maxLinks - activeTagHexes.size).coerceAtLeast(0)
        val canMakeBeforeBreakIdeal = freeSlots == 0 &&
            plannedChainTagHexes.size >= 3 &&
            activeTagHexes.size < MeshConfig.BLE_MAX_LINKS_MAKE_BEFORE_BREAK &&
            activeTagHexes.any { it !in idealNeighborTags }
        if (freeSlots == 0 && !canMakeBeforeBreakIdeal) return emptyList()

        val eligible = discoveredPeers
            .filter { peer ->
                peer.memberTagHex !in activeTagHexes &&
                    peer.memberTagHex !in activeAwareTagHexes &&
                    peer.memberTagHex !in connectingTagHexes &&
                    nowMs >= peer.nextRetryMs &&
                    isInitiatorByTagHex(localTagHex, peer.memberTagHex) &&
                    (!localAwareSupported || !peer.isAwareCapable ||
                        (nowMs - peer.firstSeenMs) >= MeshConfig.BLE_AWARE_HEADSTART_GRACE_MS)
            }
            .sortedBy { it.memberTagHex }

        if (eligible.isNotEmpty()) {
            val idealCandidates = eligible.filter { it.memberTagHex in idealNeighborTags }
            if (idealCandidates.isNotEmpty()) {
                val cap = if (freeSlots > 0) freeSlots else 1
                return idealCandidates.take(cap).map { it.memberTagHex }
            }
            if (freeSlots == 0) return emptyList()

            // No ideal GPS neighbor in range yet: bridge to ONLY the single nearest higher tag
            // so all riders form one contiguous linear chain A-B-C-D-E-F with zero isolated pairs.
            return listOf(eligible.first().memberTagHex)
        }

        if (allowReverseFallback && activeTagHexes.isEmpty()) {
            val reverseEligible = discoveredPeers
                .filter { peer ->
                    peer.memberTagHex !in activeAwareTagHexes &&
                        peer.memberTagHex !in connectingTagHexes &&
                        nowMs >= peer.nextRetryMs &&
                        !isInitiatorByTagHex(localTagHex, peer.memberTagHex) &&
                        peer.memberTagHex != localTagHex &&
                        (nowMs - peer.firstSeenMs) >= REVERSE_INITIATOR_GRACE_MS &&
                        (!localAwareSupported || !peer.isAwareCapable ||
                            (nowMs - peer.firstSeenMs) >= maxOf(MeshConfig.BLE_AWARE_HEADSTART_GRACE_MS, REVERSE_INITIATOR_GRACE_MS))
                }
                .sortedBy { it.memberTagHex }
            if (reverseEligible.isNotEmpty()) {
                val idealReverse = reverseEligible.filter { it.memberTagHex in idealNeighborTags }
                return listOf((idealReverse.lastOrNull() ?: reverseEligible.last()).memberTagHex)
            }
        }

        return emptyList()
    }

    /**
     * Prunes redundant non-ideal BLE L2CAP links once ideal chain edges have settled or when
     * Wi-Fi Aware has superseded a peer, without splitting connected linear chain components.
     */
    fun planPruneTargets(
        localTagHex: String,
        plannedChainTagHexes: List<String>,
        activeTagHexes: Set<String>,
        activeAwareTagHexes: Set<String>,
        connectedGraphByTagHex: Map<String, Set<String>>,
        admittedAtByTagHex: Map<String, Long>,
        nowMs: Long,
        maxLinks: Int = MeshConfig.BLE_MAX_LINKS,
        settleMs: Long = 4_000L
    ): List<String> {
        val toPrune = LinkedHashSet<String>()
        val remaining = LinkedHashSet(activeTagHexes)
        for (tag in activeTagHexes) {
            if (tag in activeAwareTagHexes) {
                toPrune.add(tag)
                remaining.remove(tag)
            }
        }
        val idx = plannedChainTagHexes.indexOf(localTagHex)
        val idealNeighborTags = LinkedHashSet<String>(2).apply {
            if (idx > 0) add(plannedChainTagHexes[idx - 1])
            if (idx >= 0 && idx < plannedChainTagHexes.lastIndex) add(plannedChainTagHexes[idx + 1])
        }
        val isLeaf = plannedChainTagHexes.size >= 3 && idx >= 0 &&
            (idx == 0 || idx == plannedChainTagHexes.lastIndex)
        val steadyBudget = if (isLeaf) 1 else maxLinks
        if (remaining.size <= steadyBudget) return toPrune.toList()

        val allPresentIdealSettled = remaining
            .filter { it in idealNeighborTags }
            .all { (nowMs - (admittedAtByTagHex[it] ?: nowMs)) >= settleMs }
        if (!allPresentIdealSettled) return toPrune.toList()

        val nonIdeal = remaining.filter { it !in idealNeighborTags }.sortedDescending()
        for (candidate in nonIdeal) {
            if (remaining.size <= steadyBudget) break
            val isHardSurplus = remaining.size > maxLinks
            val isKnownNonCut = connectedGraphByTagHex[localTagHex]?.contains(candidate) == true &&
                !isTagCutEdge(localTagHex, candidate, connectedGraphByTagHex)
            if (isHardSurplus || isKnownNonCut) {
                toPrune.add(candidate)
                remaining.remove(candidate)
            }
        }
        return toPrune.toList()
    }

    private fun isTagCutEdge(
        localTagHex: String,
        peerTagHex: String,
        adjacency: Map<String, Set<String>>
    ): Boolean {
        if (localTagHex == peerTagHex) return false
        val localNeighbors = adjacency[localTagHex].orEmpty()
        if (peerTagHex !in localNeighbors) return false
        val visited = HashSet<String>(adjacency.size.coerceAtLeast(4))
        val queue = java.util.ArrayDeque<String>()
        visited.add(localTagHex)
        for (n in localNeighbors) {
            if (n != peerTagHex && visited.add(n)) {
                queue.addLast(n)
            }
        }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            if (cur == peerTagHex) return false
            for (next in adjacency[cur].orEmpty()) {
                if (visited.add(next)) {
                    queue.addLast(next)
                }
            }
        }
        return true
    }

    fun writeFrame(out: OutputStream, payload: ByteArray, maxBytes: Int = MeshConfig.BLE_MAX_FRAME_BYTES) {
        if (payload.isEmpty() || payload.size > maxBytes) {
            throw IOException("BLE frame size out of bounds: ${payload.size}")
        }
        val framed = ByteArray(2 + payload.size)
        framed[0] = ((payload.size ushr 8) and 0xFF).toByte()
        framed[1] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, framed, 2, payload.size)
        out.write(framed)
        out.flush()
    }

    fun readFrame(input: InputStream, maxBytes: Int = MeshConfig.BLE_MAX_FRAME_BYTES): ByteArray? {
        val dis = DataInputStream(input)
        val len: Int = try {
            dis.readUnsignedShort()
        } catch (_: EOFException) {
            return null
        }
        if (len <= 0 || len > maxBytes) {
            throw IOException("Invalid BLE frame length: $len")
        }
        val buf = ByteArray(len)
        dis.readFully(buf)
        return buf
    }

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
