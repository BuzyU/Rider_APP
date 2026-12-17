package com.ridervoice.navigation

object Routes {
    const val SPLASH         = "splash"
    const val LOGIN          = "login"
    const val HOME           = "home"
    const val EXPENSES       = "expenses?rideId={rideId}"
    const val SQUAD          = "squad"
    const val SQUAD_REQUESTS = "squad_requests"
    const val RIDE_STATS     = "ride_stats"
    const val SETTINGS       = "settings"
    const val ACCOUNT        = "account"

    const val HOST_SETUP     = "host_setup"
    const val INVITE_FRIENDS = "invite_friends/{convoyName}"
    const val LOBBY          = "lobby/{convoyName}?name={name}"

    const val INVITES_INBOX  = "invites_inbox"
    const val REGISTER       = "register"

    const val DEVICE_SETUP   = "device_setup/{convoyName}/{isHost}?callsign={callsign}"
    const val ACTIVE_RIDE_HUD = "active_ride_hud/{roomName}/{userName}"
    const val SOS            = "sos/{roomName}"
    const val POST_RIDE_SUMMARY = "post_ride_summary"
    const val JOIN_ROOM       = "join_room"
    const val JOIN_VIA_TOKEN  = "join_via_token/{token}"
    const val RIDE_REPLAY     = "ride_replay/{rideId}"
    const val OFFLINE_MESH_LOBBY = "offline_mesh_lobby"
    const val OFFLINE_MESH_HUD   = "offline_mesh_hud"

    fun inviteFriendsPath(convoyName: String): String {
        val safe = convoyName.ifBlank { "Convoy" }
        return "invite_friends/${android.net.Uri.encode(safe)}"
    }

    fun lobbyPath(convoyName: String, name: String? = null): String {
        val safe = convoyName.ifBlank { "Convoy" }
        return if (!name.isNullOrBlank()) {
            "lobby/${android.net.Uri.encode(safe)}?name=${android.net.Uri.encode(name)}"
        } else {
            "lobby/${android.net.Uri.encode(safe)}"
        }
    }

    fun deviceSetupPath(convoyName: String, isHost: Boolean, callsign: String? = null): String {
        val safe = convoyName.ifBlank { "Convoy" }
        return if (!callsign.isNullOrBlank()) {
            "device_setup/${android.net.Uri.encode(safe)}/$isHost?callsign=${android.net.Uri.encode(callsign)}"
        } else {
            "device_setup/${android.net.Uri.encode(safe)}/$isHost"
        }
    }

    fun activeRideHudPath(roomName: String, userName: String): String {
        val safeRoom = roomName.ifBlank { "Convoy" }
        val safeUser = userName.ifBlank { "Rider" }
        return "active_ride_hud/${android.net.Uri.encode(safeRoom)}/${android.net.Uri.encode(safeUser)}"
    }

    fun sosPath(roomName: String): String {
        val safe = roomName.ifBlank { "Convoy" }
        return "sos/${android.net.Uri.encode(safe)}"
    }

    fun expensesPath(rideId: String? = null): String =
        if (rideId == null) "expenses" else "expenses?rideId=${android.net.Uri.encode(rideId)}"

    fun rideReplayPath(rideId: String): String {
        val safe = rideId.ifBlank { "latest" }
        return "ride_replay/${android.net.Uri.encode(safe)}"
    }

    fun joinViaTokenPath(token: String): String {
        return "join_via_token/${android.net.Uri.encode(token)}"
    }

    fun offlineMeshHudPath(): String = OFFLINE_MESH_HUD

}
