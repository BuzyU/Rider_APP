package com.ridervoice.mesh.topology

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Topology CONTROL payload codecs using high-bit Byte-0 discriminators (`0x81`, `0x82`),
 * leaving legacy `ConvoyStateCodec` (`EXT_VERSION = 0x01`) 100% untouched.
 */
object MeshControlExtension {
    const val DISCRIMINATOR_CONVOY_STATE: Byte = 0x01
    const val DISCRIMINATOR_POSITION: Byte = 0x81.toByte()
    const val DISCRIMINATOR_GO_ANNOUNCE: Byte = 0x82.toByte()
    const val DISCRIMINATOR_MEMBER_IDENTITY: Byte = 0x83.toByte()
    const val DISCRIMINATOR_POSITION_V2: Byte = 0x84.toByte()
    const val DISCRIMINATOR_SOS: Byte = 0x85.toByte()

    const val POSITION_SIZE_BYTES = 15
    const val POSITION_V2_SIZE_BYTES = 19
    const val GO_ANNOUNCE_SIZE_BYTES = 14
    const val MEMBER_IDENTITY_SIZE_BYTES = 10
    const val GO_TAG_BYTES = 8

    data class MemberIdentity(
        val rosterIdx: Int,
        val memberTag: ByteArray
    ) {
        init {
            require(rosterIdx in 0..255) { "rosterIdx must fit uint8" }
            require(memberTag.size == GO_TAG_BYTES) { "memberTag must be $GO_TAG_BYTES bytes" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MemberIdentity) return false
            return rosterIdx == other.rosterIdx && memberTag.contentEquals(other.memberTag)
        }

        override fun hashCode(): Int = 31 * rosterIdx + memberTag.contentHashCode()
    }

    data class GoAnnounce(
        val electionEpoch: Int,
        val electedGoTag: ByteArray,
        val electedRosterIdx: Int
    ) {
        init {
            require(electedGoTag.size == GO_TAG_BYTES) { "electedGoTag must be $GO_TAG_BYTES bytes" }
            require(electedRosterIdx in 0..255) { "electedRosterIdx must fit uint8" }
        }

        /** Deterministic winner comparison: higher epoch -> lower rosterIdx -> lower unsigned tag. */
        fun beats(other: GoAnnounce): Boolean {
            if (electionEpoch != other.electionEpoch) return electionEpoch > other.electionEpoch
            if (electedRosterIdx != other.electedRosterIdx) return electedRosterIdx < other.electedRosterIdx
            for (i in 0 until GO_TAG_BYTES) {
                val a = electedGoTag[i].toInt() and 0xFF
                val b = other.electedGoTag[i].toInt() and 0xFF
                if (a != b) return a < b
            }
            return false
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is GoAnnounce) return false
            return electionEpoch == other.electionEpoch &&
                electedRosterIdx == other.electedRosterIdx &&
                electedGoTag.contentEquals(other.electedGoTag)
        }

        override fun hashCode(): Int {
            var res = electionEpoch
            res = 31 * res + electedGoTag.contentHashCode()
            res = 31 * res + electedRosterIdx
            return res
        }
    }

    data class MeshSosAlert(
        val alertId: String,
        val callsign: String,
        val lat: Double?,
        val lng: Double?,
        val timestampMs: Long
    )

    fun isTopologyControlPayload(bytes: ByteArray): Boolean {
        val first = bytes.firstOrNull() ?: return false
        return first == DISCRIMINATOR_POSITION ||
            first == DISCRIMINATOR_POSITION_V2 ||
            first == DISCRIMINATOR_GO_ANNOUNCE ||
            first == DISCRIMINATOR_MEMBER_IDENTITY ||
            first == DISCRIMINATOR_SOS
    }

    fun encodePosition(fix: PositionFix): ByteArray {
        val clampedAcc = fix.accuracyDecimeters.coerceIn(0, PositionFix.UNKNOWN_ACCURACY_DECIMETERS)
        return ByteBuffer.allocate(POSITION_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DISCRIMINATOR_POSITION)
            .putInt(fix.timestampSec)
            .putInt(fix.latE6)
            .putInt(fix.lonE6)
            .putShort(clampedAcc.toShort())
            .array()
    }

    fun encodeRichPosition(fix: PositionFix): ByteArray {
        val clampedAcc = fix.accuracyDecimeters.coerceIn(0, PositionFix.UNKNOWN_ACCURACY_DECIMETERS)
        val clampedSpeed = fix.speedCms.coerceIn(0, 0xFFFF)
        val clampedHeading = fix.headingDeciDeg.coerceIn(0, 3600)
        return ByteBuffer.allocate(POSITION_V2_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DISCRIMINATOR_POSITION_V2)
            .putInt(fix.timestampSec)
            .putInt(fix.latE6)
            .putInt(fix.lonE6)
            .putShort(clampedAcc.toShort())
            .putShort(clampedSpeed.toShort())
            .putShort(clampedHeading.toShort())
            .array()
    }

    fun decodePosition(bytes: ByteArray, memberId: String): PositionFix? {
        if (bytes.isEmpty()) return null
        return when (bytes[0]) {
            DISCRIMINATOR_POSITION -> {
                if (bytes.size != POSITION_SIZE_BYTES) return null
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                bb.get()
                val ts = bb.int
                val latE6 = bb.int
                val lonE6 = bb.int
                val acc = bb.short.toInt() and 0xFFFF
                PositionFix(
                    memberId = memberId,
                    timestampSec = ts,
                    latE6 = latE6,
                    lonE6 = lonE6,
                    accuracyDecimeters = acc
                )
            }
            DISCRIMINATOR_POSITION_V2 -> {
                if (bytes.size != POSITION_V2_SIZE_BYTES) return null
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                bb.get()
                val ts = bb.int
                val latE6 = bb.int
                val lonE6 = bb.int
                val acc = bb.short.toInt() and 0xFFFF
                val speedCms = bb.short.toInt() and 0xFFFF
                val headingDeciDeg = bb.short.toInt() and 0xFFFF
                PositionFix(
                    memberId = memberId,
                    timestampSec = ts,
                    latE6 = latE6,
                    lonE6 = lonE6,
                    accuracyDecimeters = acc,
                    speedCms = speedCms,
                    headingDeciDeg = headingDeciDeg
                )
            }
            else -> null
        }
    }

    fun encodeGoAnnounce(announce: GoAnnounce): ByteArray {
        return ByteBuffer.allocate(GO_ANNOUNCE_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DISCRIMINATOR_GO_ANNOUNCE)
            .putInt(announce.electionEpoch)
            .put(announce.electedGoTag)
            .put(announce.electedRosterIdx.toByte())
            .array()
    }

    fun decodeGoAnnounce(bytes: ByteArray): GoAnnounce? {
        if (bytes.size != GO_ANNOUNCE_SIZE_BYTES || bytes[0] != DISCRIMINATOR_GO_ANNOUNCE) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        bb.get() // discriminator
        val epoch = bb.int
        val tag = ByteArray(GO_TAG_BYTES)
        bb.get(tag)
        val rosterIdx = bb.get().toInt() and 0xFF
        return GoAnnounce(
            electionEpoch = epoch,
            electedGoTag = tag,
            electedRosterIdx = rosterIdx
        )
    }

    fun encodeMemberIdentity(identity: MemberIdentity): ByteArray {
        return ByteBuffer.allocate(MEMBER_IDENTITY_SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .put(DISCRIMINATOR_MEMBER_IDENTITY)
            .put(identity.rosterIdx.toByte())
            .put(identity.memberTag)
            .array()
    }

    fun decodeMemberIdentity(bytes: ByteArray): MemberIdentity? {
        if (bytes.size != MEMBER_IDENTITY_SIZE_BYTES || bytes[0] != DISCRIMINATOR_MEMBER_IDENTITY) return null
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        bb.get()
        val rosterIdx = bb.get().toInt() and 0xFF
        val tag = ByteArray(GO_TAG_BYTES)
        bb.get(tag)
        return MemberIdentity(rosterIdx = rosterIdx, memberTag = tag)
    }

    fun encodeSos(alert: MeshSosAlert): ByteArray {
        val idBytes = alert.alertId.trim().toByteArray(Charsets.UTF_8).let { if (it.size > 64) it.copyOf(64) else it }
        val nameBytes = alert.callsign.trim().ifBlank { "A rider" }.toByteArray(Charsets.UTF_8).let { if (it.size > 64) it.copyOf(64) else it }
        val hasCoords = alert.lat != null && alert.lng != null && alert.lat.isFinite() && alert.lng.isFinite()
        val flags: Byte = if (hasCoords) 0x01 else 0x00
        val size = 1 + 1 + (if (hasCoords) 8 else 0) + 8 + 1 + idBytes.size + 1 + nameBytes.size
        val bb = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
        bb.put(DISCRIMINATOR_SOS)
        bb.put(flags)
        if (hasCoords) {
            bb.putInt((alert.lat!! * 1_000_000.0).toInt())
            bb.putInt((alert.lng!! * 1_000_000.0).toInt())
        }
        bb.putLong(alert.timestampMs)
        bb.put(idBytes.size.toByte())
        bb.put(idBytes)
        bb.put(nameBytes.size.toByte())
        bb.put(nameBytes)
        return bb.array()
    }

    fun decodeSos(bytes: ByteArray): MeshSosAlert? {
        if (bytes.size < 12 || bytes[0] != DISCRIMINATOR_SOS) return null
        return runCatching {
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            bb.get() // discriminator
            val flags = bb.get().toInt() and 0xFF
            val hasCoords = (flags and 0x01) != 0
            val lat: Double?
            val lng: Double?
            if (hasCoords) {
                if (bb.remaining() < 8) return null
                lat = bb.int / 1_000_000.0
                lng = bb.int / 1_000_000.0
            } else {
                lat = null
                lng = null
            }
            if (bb.remaining() < 10) return null
            val ts = bb.long
            val idLen = bb.get().toInt() and 0xFF
            if (idLen <= 0 || bb.remaining() < idLen + 1) return null
            val idBuf = ByteArray(idLen)
            bb.get(idBuf)
            val nameLen = bb.get().toInt() and 0xFF
            if (bb.remaining() < nameLen) return null
            val nameBuf = ByteArray(nameLen)
            bb.get(nameBuf)
            MeshSosAlert(
                alertId = String(idBuf, Charsets.UTF_8),
                callsign = String(nameBuf, Charsets.UTF_8).ifBlank { "A rider" },
                lat = lat,
                lng = lng,
                timestampMs = ts
            )
        }.getOrNull()
    }
}
