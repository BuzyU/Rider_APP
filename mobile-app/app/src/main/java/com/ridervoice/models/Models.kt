package com.ridervoice.models

import androidx.compose.runtime.Immutable

data class ConvoyCreateRequest(
    val convoyName: String,
    val origin: String? = null,
    val destination: String? = null,
    val estimatedDurationMin: Int? = null,
    val meetupPoint: String? = null,
    val diagnosticsEnabled: Boolean = false,
    val clientRequestId: String? = null
)

data class ConvoyCreateResponse(
    val roomId: String,
    val convoyName: String,
    val hostId: String,
    val diagnosticsEnabled: Boolean = false,
    val joinCode: String? = null,
    val status: String? = null
)

@Immutable
data class LobbyStatus(
    val roomId: String,
    val convoyName: String,
    val lkRoomName: String? = null,
    val invites: List<LobbyInviteEntry> = emptyList(),
    val acceptedCount: Int = 0,
    val pendingCount: Int = 0,
    val declinedCount: Int = 0,
    val canStart: Boolean = false,
    val isRideStarted: Boolean = false,
    val isHost: Boolean = false,
    val status: String? = null,
    val isOwner: Boolean? = null,
    val startedAt: String? = null,
    val diagnosticsEnabled: Boolean = false,
    val host: LobbyHost? = null,
    val joinCode: String? = null,
    val offlineBackupCode: String? = null,
    val origin: String? = null,
    val destination: String? = null,
    val meetupPoint: String? = null,
    val estimatedDurationMin: Int? = null,
    val offlineMeshEnabled: Boolean = true,
    val blockingRidersCount: Int = 0,
    val serverTime: String? = null,
    val rosterHash8: String? = null
)

@Immutable
data class LobbyHost(
    val id: String,
    val callsign: String? = null,
    val handle: String? = null,
    val displayName: String? = null,
    val bikeModel: String? = null,
    val offlineConfigStatus: String? = null
)

@Immutable
data class LobbyInviteEntry(
    val inviteId: String,
    val status: String,
    val invitee: LobbyRiderInfo,
    val source: String? = null,
    val offlineConfigStatus: String? = null,
    val offlineConfigUpdatedAt: String? = null,
    val isPresent: Boolean = false
)

data class StartRideRequest(
    val allowSolo: Boolean = false
)

data class OfflineConfigRequest(
    val status: String
)

data class ToggleOfflineMeshRequest(
    val enabled: Boolean
)

@Immutable
data class LobbyRiderInfo(
    val id: String,
    val handle: String?,
    val displayName: String?,
    val bikeModel: String?,
    val callsign: String? = null
)

data class StartRideResponse(
    val token: String,
    val roomName: String,
    val roomId: String? = null,
    val lkRoomName: String? = null,
    val livekitUrl: String,
    val offlineBackupCode: String? = null,
    val diagnosticsEnabled: Boolean = false,
    val testNumber: Int? = null,
    val expiresAt: String? = null,
    val rosterHash8: String? = null
)

data class JoinTokenRequest(
    val roomName: String? = null,
    val roomId: String? = null
)

data class SosAlertRequest(
    val roomName: String,
    val lat: Double?,
    val lng: Double?,
    /** Idempotency key: retries of the same SOS reuse it, so the server never creates duplicates. */
    val clientAlertId: String = java.util.UUID.randomUUID().toString(),
    val createdAtMs: Long = System.currentTimeMillis()
)

data class CancelAlertRequest(
    val roomName: String? = null,
    val alertId: String? = null,
    val reason: String = "FALSE_ALARM"
)

data class InviteRespondRequest(
    val inviteId: String,
    val response: String
)

data class SendInviteRequest(
    val roomId: String,
    val inviteeId: String
)

data class FriendRequest(
    val addresseeId: String? = null,
    val handle: String? = null
)

data class ProfileRequest(
    val handle: String? = null,
    val displayName: String? = null,
    val bikeModel: String? = null,
    val bio: String? = null,
    val phone: String? = null
)

@Immutable
data class ProfileResponse(
    val id: String,
    val handle: String?,
    val displayName: String?,
    val bikeModel: String?,
    val bio: String? = null,
    val email: String? = null,
    val phone: String? = null,
    val createdAt: String? = null
)

@Immutable
data class DeviceHandshakeResult(
    val deviceName: String,
    val deviceType: DeviceType,
    val scoConnected: Boolean,
    val signalStrengthDbm: Int?
)

enum class DeviceType { BLUETOOTH_SCO, BLUETOOTH_A2DP, WIRED, USB, EARPIECE }

@Immutable
data class RoomData(
    val roomName: String,
    val token: String,
    val roomId: String? = null,
    val lkRoomName: String? = null,
    val livekitUrl: String? = null,
    val diagnosticsEnabled: Boolean = false,
    val testNumber: Int? = null
)
data class RoomTokenRequest(val roomName: String)
data class FcmTokenRequest(val token: String, val platform: String = "android", val userId: String = "")

@Immutable
data class PostRideSnapshot(
    val convoyName: String,
    val testNumber: Int? = null,
    val diagnosticsEnabled: Boolean = false,
    val endedBy: String = "USER"
)

data class TokenPayload(
    val token: String,
    val livekitUrl: String? = null,
    val roomId: String? = null,
    val roomName: String? = null,
    val lkRoomName: String? = null,
    val offlineBackupCode: String? = null,
    val expiresAtEpochSec: Long? = null,
    val diagnosticsEnabled: Boolean = false,
    val testNumber: Int? = null
)

data class RefreshTokenRequest(
    val roomId: String? = null,
    val roomName: String? = null
)

data class LobbyJoinRequest(
    val kind: String, // "TOKEN", "CODE", "MEMBER"
    val value: String
)

data class AppConfigResponse(
    val roomIdMode: Boolean? = null,
    val minAppVersion: String? = null,
    val latestVersion: String? = null,
    val apkUrl: String? = null,
    val maintenance: Boolean? = null
)

@Deprecated("Use ActiveRideRepository instead")
object RideSession {
    var livekitUrl: String = ""
    var livekitToken: String = ""
    var activeRoomName: String? = null
    var activeRoomId: String? = null
    var isHost: Boolean = false
    var diagnosticsEnabled: Boolean = false
    var testNumber: Int? = null

    fun clear() {
        livekitUrl = ""
        livekitToken = ""
        activeRoomName = null
        activeRoomId = null
        isHost = false
        diagnosticsEnabled = false
        testNumber = null
    }
}

@Immutable
data class ShareLinkResponse(
    val token: String,
    val shareUrl: String? = null,
    val deepLink: String? = null,
    val expiresAt: String,
    val roomId: String? = null,
    val roomName: String? = null
)

data class JoinViaTokenRequest(
    val token: String
)

data class TransferHostRequest(
    val newHostId: String
)

@Immutable
data class Friend(
    val id: String,
    val handle: String,
    val displayName: String?,
    val bikeModel: String?
)

data class AcceptFriendRequestBody(
    val requesterId: String
)

data class DeclineFriendRequestBody(
    val requesterId: String,
    val requestId: String? = null
)

@Immutable
data class IncomingSquadRequest(
    val id: String,
    val requesterId: String,
    val addresseeId: String? = null,
    val status: String = "PENDING",
    val createdAt: String? = null,
    val requester: Friend? = null
)

data class SentSquadRequestDto(
    val id: String,
    val requesterId: String? = null,
    val addresseeId: String,
    val status: String = "PENDING",
    val createdAt: String? = null,
    val updatedAt: String? = null,
    val addressee: Friend? = null
)

@Immutable
data class SentSquadRequest(
    val id: String,
    val addresseeId: String,
    val handle: String,
    val displayName: String? = null,
    val bikeModel: String? = null,
    val status: String = "PENDING",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val rejectedAtMillis: Long? = null
) {
    val isRejected: Boolean
        get() = status.equals("REJECTED", ignoreCase = true) || status.equals("DECLINED", ignoreCase = true)
}

enum class RiderRelation {
    AVAILABLE,
    ALREADY_IN_SQUAD,
    PENDING_SENT,
    INCOMING_REQUEST,
    SELF
}

sealed class RiderSearchState {
    object Idle : RiderSearchState()
    object Searching : RiderSearchState()
    data class Found(val profile: ProfileResponse, val relation: RiderRelation) : RiderSearchState()
    data class NotFound(val query: String) : RiderSearchState()
    data class Error(val message: String) : RiderSearchState()
}

@Immutable
data class RideInvite(
    val id: String,
    val roomId: String,
    val inviterId: String,
    val inviteeId: String,
    val status: String,
    val inviter: InviterDetails,
    val room: RoomDetails
)

@Immutable
data class InviterDetails(val handle: String, val displayName: String?)
@Immutable
data class RoomDetails(val name: String)

@androidx.compose.runtime.Immutable
data class Participant(
    val identity: String,
    val isGhost: Boolean = false,
    val disconnectedAt: Long? = null,
    val displayName: String? = null
)

@Immutable
data class ConvoyRoute(
    val originName: String? = null,
    val originLat: Double? = null,
    val originLng: Double? = null,
    val destinationName: String? = null,
    val destinationLat: Double? = null,
    val destinationLng: Double? = null,
    val meetupPoint: String? = null,
    val meetupLat: Double? = null,
    val meetupLng: Double? = null,
    val estimatedDurationMin: Int? = null,
    val distanceMeters: Int? = null,
    val encodedPolyline: String? = null
) {
    val hasOriginCoords: Boolean
        get() = originLat != null && originLng != null && !originLat.isNaN() && !originLng.isNaN()

    val hasDestinationCoords: Boolean
        get() = destinationLat != null && destinationLng != null && !destinationLat.isNaN() && !destinationLng.isNaN()

    val hasMeetupCoords: Boolean
        get() = meetupLat != null && meetupLng != null && !meetupLat.isNaN() && !meetupLng.isNaN()

    val hasAnyRouteInfo: Boolean
        get() = !originName.isNullOrBlank() ||
            !destinationName.isNullOrBlank() ||
            !meetupPoint.isNullOrBlank() ||
            hasOriginCoords ||
            hasDestinationCoords ||
            hasMeetupCoords

    fun mergeWith(incoming: ConvoyRoute?): ConvoyRoute {
        if (incoming == null) return this
        val nextOriginName = incoming.originName?.takeIf { it.isNotBlank() } ?: originName
        val nextDestName = incoming.destinationName?.takeIf { it.isNotBlank() } ?: destinationName
        val nextMeetupPoint = incoming.meetupPoint?.takeIf { it.isNotBlank() } ?: meetupPoint
        val originChanged = incoming.originName != null &&
            originName != null &&
            !incoming.originName.equals(originName, ignoreCase = true)
        val destChanged = incoming.destinationName != null &&
            destinationName != null &&
            !incoming.destinationName.equals(destinationName, ignoreCase = true)
        val meetupChanged = incoming.meetupPoint != null &&
            meetupPoint != null &&
            !incoming.meetupPoint.equals(meetupPoint, ignoreCase = true)

        return ConvoyRoute(
            originName = nextOriginName,
            originLat = if (incoming.originLat != null) incoming.originLat else if (originChanged) null else originLat,
            originLng = if (incoming.originLng != null) incoming.originLng else if (originChanged) null else originLng,
            destinationName = nextDestName,
            destinationLat = if (incoming.destinationLat != null) incoming.destinationLat else if (destChanged) null else destinationLat,
            destinationLng = if (incoming.destinationLng != null) incoming.destinationLng else if (destChanged) null else destinationLng,
            meetupPoint = nextMeetupPoint,
            meetupLat = if (incoming.meetupLat != null) incoming.meetupLat else if (meetupChanged) null else meetupLat,
            meetupLng = if (incoming.meetupLng != null) incoming.meetupLng else if (meetupChanged) null else meetupLng,
            estimatedDurationMin = incoming.estimatedDurationMin ?: if (originChanged || destChanged || meetupChanged) null else estimatedDurationMin,
            distanceMeters = incoming.distanceMeters ?: if (originChanged || destChanged || meetupChanged) null else distanceMeters,
            encodedPolyline = incoming.encodedPolyline?.takeIf { it.isNotBlank() }
                ?: if (originChanged || destChanged || meetupChanged) null else encodedPolyline
        )
    }
}

@Immutable
data class RiderLocation(
    val riderId: String,
    val lat: Double,
    val lng: Double,
    val speed: Float?,
    val heading: Float?,
    val timestamp: Long
)

@Immutable
data class RideHistoryResponse(
    val id: String,
    val riderId: String,
    val startTime: String,
    val endTime: String?,
    val distanceKm: Float,
    val privacyState: String,
    val routeJson: String?,
    val roomName: String? = null,
    val clientRideId: String? = null
)

@Immutable
data class SosAlertResponse(
    val sent: Boolean,
    val alertId: String? = null,
    val recipientsCount: Int? = null,
    val reason: String? = null,
    val emergencyNumber: String? = null,
    val emergencyName: String? = null,
    val message: String? = null
)

data class CancelAlertResponse(
    val cancelled: Boolean,
    val reason: String? = null
)

data class SyncRideRequest(
    val roomName: String? = null,
    val startTime: String,
    val endTime: String? = null,
    val distanceKm: Float = 0f,
    val privacyState: String = "PRIVATE",
    val routeJson: String? = null,
    val events: List<SyncRideEvent>? = null,
    val clientRideId: String? = null
)

@Immutable
data class SyncRideEvent(
    val eventType: String,
    val lat: Double,
    val lng: Double,
    val timestamp: String
)

data class SyncRideResponse(
    val success: Boolean,
    val rideId: String
)
