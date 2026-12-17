package com.ridervoice.services

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.ridervoice.MainActivity
import com.ridervoice.R
import com.ridervoice.network.ApiService
import com.ridervoice.ui.screens.EmergencyAlertActivity
import com.ridervoice.ui.screens.RideInviteActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class FcmService : FirebaseMessagingService() {

    @Inject lateinit var apiService: ApiService
    @Inject lateinit var splitUpdates: com.ridervoice.expenses.SplitUpdates
    @Inject lateinit var activeRideRepository: com.ridervoice.state.ActiveRideRepository
    @Inject lateinit var squadSyncBus: com.ridervoice.data.repository.SquadSyncBus
    @Inject lateinit var inviteEventBus: com.ridervoice.invites.InviteEventBus
    @Inject lateinit var voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager
    @Inject lateinit var liveKitManager: dagger.Lazy<com.ridervoice.network.LiveKitManager>
    @Inject lateinit var offlineRoomEnginePort: dagger.Lazy<com.ridervoice.engine.OfflineRoomEnginePort>

    private fun isEffectivelyDeafened(): Boolean = runCatching {
        val port = if (::offlineRoomEnginePort.isInitialized) offlineRoomEnginePort.get() else null
        if (port != null && port.isOfflineEngineActive.value) {
            port.deafened.value
        } else if (::liveKitManager.isInitialized) {
            liveKitManager.get().deafened.value
        } else {
            false
        }
    }.getOrDefault(false)

    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun mainActivityTapIntent(requestCode: Int): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d(TAG, "FCM token refreshed")
        scope.launch {
            try {
                apiService.updateFcmToken(com.ridervoice.models.FcmTokenRequest(token = token, platform = "android"))
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering FCM token: ${e.message}")
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val data = message.data
        if (data.isEmpty()) return
        val type = data["type"] ?: return

        when (type) {
            "SPLIT_UPDATED" -> splitUpdates.receive(data["recipient"], data["changeId"], data["actor"])
            "RIDE_INVITE" -> handleRideInvite(data)
            "INVITE_ACCEPTED" -> handleInviteAccepted(data)
            "CONVOY_ENDED" -> handleConvoyEnded(data)
            "EMERGENCY" -> handleEmergency(data)
            "FRIEND_REQUEST", "SQUAD_REQUEST" -> handleSquadRequest(data)
            "FRIEND_ACCEPTED", "SQUAD_ACCEPTED" -> {
                if (::squadSyncBus.isInitialized) {
                    squadSyncBus.emit(com.ridervoice.data.repository.SquadSyncEvent.RequestAccepted)
                }
            }
            "FRIEND_REJECTED", "FRIEND_DECLINED", "SQUAD_REJECTED" -> {
                if (::squadSyncBus.isInitialized) {
                    squadSyncBus.emit(
                        com.ridervoice.data.repository.SquadSyncEvent.RequestRejected(
                            data["handle"] ?: data["addresseeId"]
                        )
                    )
                }
            }
            "FRIEND_REMOVED", "SQUAD_UPDATE" -> {
                if (::squadSyncBus.isInitialized) {
                    squadSyncBus.emit(com.ridervoice.data.repository.SquadSyncEvent.SquadChanged)
                }
            }
            else -> Log.d(TAG, "Unhandled FCM message type: $type")
        }
    }

    private fun handleSquadRequest(data: Map<String, String>) {
        if (::squadSyncBus.isInitialized) {
            squadSyncBus.emit(com.ridervoice.data.repository.SquadSyncEvent.IncomingRequestReceived)
        }
        val sender = data["senderHandle"] ?: data["senderName"] ?: data["handle"] ?: "A rider"
        val notifId = ("squad_req_$sender").hashCode()
        val notification = NotificationCompat.Builder(this, "CHANNEL_SQUAD")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_squad_request_title))
            .setContentText(getString(R.string.notif_squad_request_desc, sender.removePrefix("@")))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(mainActivityTapIntent(notifId))
            .setAutoCancel(true)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notification)
    }

    private fun handleConvoyEnded(data: Map<String, String>) {
        val endedRoomId = data["roomId"]
        val endedRoomName = data["convoyName"] ?: data["roomName"] ?: "Ride"
        if (::inviteEventBus.isInitialized) {
            inviteEventBus.emit(
                com.ridervoice.invites.InviteLiveEvent.RoomEnded(
                    roomId = endedRoomId.orEmpty(),
                    roomName = endedRoomName
                )
            )
        }
        if (::activeRideRepository.isInitialized) {
            val current = activeRideRepository.state.value
            if (current != null && (endedRoomId.isNullOrBlank() || current.roomId == endedRoomId || current.displayName == endedRoomName)) {
                activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
            }
        }
        val notifId = ("ended_$endedRoomName").hashCode()
        val notification = NotificationCompat.Builder(this, "CHANNEL_CONVOY")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Ride ended")
            .setContentText("$endedRoomName has ended.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(mainActivityTapIntent(notifId))
            .setAutoCancel(true)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notification)
    }

    private fun handleRideInvite(data: Map<String, String>) {
        val inviter = data["senderCallsign"] ?: data["inviterHandle"] ?: "A rider"
        val rideName = data["convoyName"] ?: data["roomName"] ?: "Ride"
        val inviteId = data["inviteId"] ?: ""
        val roomId = data["roomId"] ?: ""

        if (::inviteEventBus.isInitialized) {
            inviteEventBus.emit(
                com.ridervoice.invites.InviteLiveEvent.InviteCreated(
                    inviteId = inviteId,
                    roomId = roomId,
                    roomName = rideName,
                    inviterHandle = inviter
                )
            )
        }
        if (::voiceAnnouncementManager.isInitialized) {
            voiceAnnouncementManager.announce(
                com.ridervoice.announcements.AnnouncementEvent.InviteReceived(inviter),
                isDeafened = isEffectivelyDeafened()
            )
        }

        val intent = Intent(this, RideInviteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("inviterHandle", inviter)
            putExtra("roomName", rideName)
            putExtra("inviteId", inviteId)
            putExtra("roomId", roomId)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            inviteId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, "CHANNEL_CONVOY")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_ride_invite_title))
            .setContentText(getString(R.string.notif_ride_invite_desc, inviter, rideName))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setFullScreenIntent(pendingIntent, true)
            .setContentIntent(pendingIntent)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(inviteId.hashCode(), notification)
    }

    private fun handleInviteAccepted(data: Map<String, String>) {
        val riderName = data["senderCallsign"] ?: data["riderName"] ?: "A rider"
        val rideName = data["convoyName"] ?: data["roomName"] ?: "Ride"
        if (::inviteEventBus.isInitialized) {
            inviteEventBus.emit(
                com.ridervoice.invites.InviteLiveEvent.InviteAccepted(
                    inviteId = data["inviteId"].orEmpty(),
                    roomId = data["roomId"].orEmpty()
                )
            )
        }

        val notifId = (riderName + rideName).hashCode()
        val notification = NotificationCompat.Builder(this, "CHANNEL_CONVOY")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_rider_joined_title))
            .setContentText(getString(R.string.notif_rider_joined_desc, riderName, rideName))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(mainActivityTapIntent(notifId))
            .setAutoCancel(true)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notification)
    }

    private fun handleEmergency(data: Map<String, String>) {
        val alertType = data["alertType"] ?: "EMERGENCY SOS"
        val roomName = data["roomName"] ?: data["convoyName"] ?: "Ride"
        val sender = data["senderCallsign"] ?: data["senderName"] ?: "A rider"
        val alertId = data["alertId"] ?: ""
        val lat = data["lat"]
        val lng = data["lng"]

        if (::voiceAnnouncementManager.isInitialized) {
            voiceAnnouncementManager.announce(
                com.ridervoice.announcements.AnnouncementEvent.SosReceived(sender),
                isDeafened = isEffectivelyDeafened()
            )
        }

        val fullScreenIntent = Intent(this, EmergencyAlertActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EmergencyAlertActivity.EXTRA_MODE, EmergencyAlertActivity.MODE_INCOMING)
            putExtra(EmergencyAlertActivity.EXTRA_ALERT_TYPE, alertType)
            putExtra(EmergencyAlertActivity.EXTRA_ROOM_NAME, roomName)
            putExtra(EmergencyAlertActivity.EXTRA_SENDER_CALLSIGN, sender)
            putExtra(EmergencyAlertActivity.EXTRA_ALERT_ID, alertId)
            if (!lat.isNullOrBlank()) putExtra(EmergencyAlertActivity.EXTRA_LAT, lat)
            if (!lng.isNullOrBlank()) putExtra(EmergencyAlertActivity.EXTRA_LNG, lng)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            alertId.hashCode(),
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val builder = NotificationCompat.Builder(this, "CHANNEL_EMERGENCY")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(getString(R.string.notif_emergency_title, alertType))
            .setContentText(getString(R.string.notif_emergency_desc, sender, roomName))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setSound(soundUri)
            .setAutoCancel(true)
            .setFullScreenIntent(pendingIntent, true)
            .setContentIntent(pendingIntent)
            .addAction(0, getString(R.string.notif_open_alert), pendingIntent)

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(91100 + alertId.hashCode() % 1000, builder.build())
    }

    companion object {
        private const val TAG = "FcmService"
    }
}
