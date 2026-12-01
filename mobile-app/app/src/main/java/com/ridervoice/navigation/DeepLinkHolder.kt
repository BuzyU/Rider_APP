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

    private val ALLOWED_LOBBY_ROUTE_REGEX = Regex(
        "^lobby/[A-Za-z0-9_\\-%.+]+(?:\\?name=[A-Za-z0-9_\\-%.+]+)?$"
    )

    fun isAllowedNavRoute(route: String?): Boolean {
        val clean = route?.trim() ?: return false
        if (clean.isEmpty() || clean.length > 256 || clean.contains("..")) return false
        return clean == Routes.INVITES_INBOX || ALLOWED_LOBBY_ROUTE_REGEX.matches(clean)
    }

    fun setNavRoute(route: String?) {
        val clean = route?.trim()?.takeIf { isAllowedNavRoute(it) } ?: return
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
