package com.ridervoice.navigation

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object DeepLinkHolder {
    private val _pendingToken = MutableStateFlow<String?>(null)
    val pendingToken: StateFlow<String?> = _pendingToken.asStateFlow()

    private val _pendingNavRoute = MutableStateFlow<String?>(null)
    val pendingNavRoute: StateFlow<String?> = _pendingNavRoute.asStateFlow()

    fun set(token: String?) {
        _pendingToken.value = token
    }

    fun consume(): String? {
        val t = _pendingToken.value
        _pendingToken.value = null
        return t
    }

    // Matches RFC-2396 characters left unencoded by android.net.Uri.encode() plus valid %XX escapes.
    private const val URI_SEGMENT_PATTERN = "(?:[A-Za-z0-9_\\-.!~*'()+]|%[0-9A-Fa-f]{2})+"
    private val ALLOWED_LOBBY_ROUTE_REGEX = Regex(
        "^lobby/($URI_SEGMENT_PATTERN)(?:\\?name=($URI_SEGMENT_PATTERN))?$"
    )

    private fun percentDecode(input: String): String {
        val bytes = java.io.ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%' && i + 2 < input.length) {
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            bytes.write(ch.code and 0xFF)
            i++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun isSafeLobbyPathSegment(encodedSegment: String): Boolean {
        val decoded = percentDecode(encodedSegment)
        if (decoded.isBlank()) return false
        if (decoded == "." || decoded == "..") return false
        if (decoded.contains('/') || decoded.contains('\\') || decoded.contains('\u0000')) return false
        return true
    }

    fun isAllowedNavRoute(route: String?): Boolean {
        val clean = route?.trim() ?: return false
        if (clean.isEmpty() || clean.length > 256) return false
        if (clean == Routes.INVITES_INBOX || clean == Routes.expensesPath()) return true
        val match = ALLOWED_LOBBY_ROUTE_REGEX.matchEntire(clean) ?: return false
        val pathSegment = match.groupValues[1]
        return isSafeLobbyPathSegment(pathSegment)
    }

    fun sanitizeNavRoute(route: String?): String? {
        val clean = route?.trim() ?: return null
        return if (isAllowedNavRoute(clean)) clean else null
    }

    fun setNavRoute(route: String?) {
        val clean = sanitizeNavRoute(route) ?: return
        _pendingNavRoute.value = clean
    }

    fun consumeNavRoute(): String? {
        val r = _pendingNavRoute.value
        _pendingNavRoute.value = null
        return r
    }

    fun parseDeepLinkToken(uri: Uri?): String? {
        if (uri == null) return null
        return parseDeepLinkToken(uri.toString())
    }

    fun parseDeepLinkToken(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val clean = rawUrl.trim()
        return when {
            clean.startsWith("ridervoice://join/") -> {
                clean.substringAfter("ridervoice://join/").substringBefore("?").substringBefore("#").trim().ifBlank { null }
            }
            clean.startsWith("ridervoice://join") -> {
                val tokenQuery = clean.substringAfter("token=", "")
                if (tokenQuery.isNotBlank()) tokenQuery.substringBefore("&").substringBefore("#").trim().ifBlank { null } else null
            }
            clean.contains("/j/") -> {
                clean.substringAfter("/j/").substringBefore("?").substringBefore("#").trim().ifBlank { null }
            }
            clean.contains("/join/") -> {
                clean.substringAfter("/join/").substringBefore("?").substringBefore("#").trim().ifBlank { null }
            }
            else -> null
        }
    }
}
