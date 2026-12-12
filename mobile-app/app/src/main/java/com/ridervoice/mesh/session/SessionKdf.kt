package com.ridervoice.mesh.session

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Slow key derivation function (PBKDF2-HMAC-SHA256 + HKDF-Expand) for offline mesh sessions.
 *
 * Derives a 32-byte master secret via single-block PBKDF2-HMAC-SHA256 (3x faster than 80-byte
 * multi-block PBKDF2) and expands independent domain-separated keys via HKDF-Expand:
 * - sessionId: 16-byte UUID v4 (variant RFC 4122)
 * - authKey: 32-byte HMAC-SHA256 key
 * - payloadKey: 32-byte AES-256-GCM payload encryption key
 */
object SessionKdf {
    const val DEFAULT_ITERATIONS = 120_000
    private val SALT = "rvmesh/v2/session".toByteArray(StandardCharsets.UTF_8)
    private val INFO_SESSION_ID = "rvmesh/v2/id".toByteArray(StandardCharsets.UTF_8)
    private val INFO_AUTH_KEY = "rvmesh/v2/auth".toByteArray(StandardCharsets.UTF_8)
    private val INFO_PAYLOAD_KEY = "rvmesh/v2/payload".toByteArray(StandardCharsets.UTF_8)

    class Derived(val sessionId: String, val authKey: ByteArray, val payloadKey: ByteArray)

    private fun hkdfExpand32(prk: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01.toByte())
        return mac.doFinal()
    }

    fun derive(normalizedCode: String, iterations: Int = DEFAULT_ITERATIONS): Derived {
        val chars = normalizedCode.toCharArray()
        val spec = PBEKeySpec(chars, SALT, iterations, 32 * 8)
        val masterKey = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
        return try {
            val idFull = hkdfExpand32(masterKey, INFO_SESSION_ID)
            val id = idFull.copyOfRange(0, 16)
            idFull.fill(0)
            id[6] = ((id[6].toInt() and 0x0f) or 0x40).toByte()
            id[8] = ((id[8].toInt() and 0x3f) or 0x80).toByte()
            val bb = ByteBuffer.wrap(id)
            val sessionId = UUID(bb.long, bb.long).toString()
            val authKey = hkdfExpand32(masterKey, INFO_AUTH_KEY)
            val payloadKey = hkdfExpand32(masterKey, INFO_PAYLOAD_KEY)
            Derived(sessionId, authKey, payloadKey)
        } finally {
            masterKey.fill(0)
        }
    }
}
