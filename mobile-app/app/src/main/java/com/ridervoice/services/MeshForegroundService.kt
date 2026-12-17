package com.ridervoice.services

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ridervoice.MainActivity
import com.ridervoice.R
import com.ridervoice.mesh.MeshLog
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.mesh.ui.MeshApplicationScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MeshForegroundService : Service() {

    @Inject
    lateinit var meshTransport: OfflineMeshVoiceTransport

    @Inject
    lateinit var sessionHolder: OfflineSessionHolder

    @Inject
    @MeshApplicationScope
    lateinit var appScope: CoroutineScope

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var observerJob: Job? = null
    private var stateJob: Job? = null
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var wifiLockTimeoutJob: Job? = null

    private fun acquireWakeAndWifiLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            wakeLock = pm?.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK,
                "RiderVoice:MeshWakeLock"
            )?.apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L) // 4 hours max (WP-120)
                com.ridervoice.diagnostics.PowerProbe.recordWakeLockAcquired("MeshFGS")
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = runCatching {
                wm?.createWifiLock(mode, "RiderVoice:MeshWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
            if (wifiLock != null) {
                wifiLockTimeoutJob?.cancel()
                wifiLockTimeoutJob = serviceScope.launch {
                    delay(4 * 60 * 60 * 1000L) // 4 hours safety cap (WP-29)
                    MeshLog.w(TAG, "MeshFGS WifiLock reached 4h safety cap; auto-releasing")
                    releaseWakeLock()
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wifiLockTimeoutJob?.cancel()
        wifiLockTimeoutJob = null
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    com.ridervoice.diagnostics.PowerProbe.recordWakeLockReleased("MeshFGS")
                }
            }
        } catch (e: Exception) {
            MeshLog.w(TAG, "WakeLock release error: ${e.javaClass.simpleName}")
        }
        wakeLock = null
        try {
            wifiLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (e: Exception) {
            MeshLog.w(TAG, "WifiLock release error: ${e.javaClass.simpleName}")
        }
        wifiLock = null
    }

    sealed interface FgsDecision {
        data class Start(val withType: Boolean) : FgsDecision
        object Stop : FgsDecision
    }

    companion object {
        private const val TAG = "MeshFgs"
        const val CHANNEL_ID = "CHANNEL_OFFLINE_MESH"
        const val NOTIFICATION_ID = 45454
        const val ACTION_START = "com.ridervoice.mesh.action.START"
        const val ACTION_STOP = "com.ridervoice.mesh.ACTION_STOP"
        const val ACTION_STOP_SERVICE = ACTION_STOP
        const val ACTION_DISCONNECT = "com.ridervoice.mesh.action.DISCONNECT"

        fun decideForeground(action: String?): FgsDecision {
            return if (action == ACTION_STOP || action == ACTION_STOP_SERVICE || action == ACTION_DISCONNECT) {
                FgsDecision.Stop
            } else {
                FgsDecision.Start(withType = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            }
        }

        /**
         * Computes the Android foreground service type mask strictly from granted permissions
         * so API 34+ never throws a SecurityException for an ungranted FGS type.
         * Returns -1 when no valid FGS type can be started under the current permissions.
         */
        @android.annotation.SuppressLint("InlinedApi")
        fun computeForegroundServiceType(
            sdkInt: Int,
            hasMicPerm: Boolean,
            hasBtConnectPerm: Boolean,
            enableConnectedDevice: Boolean = com.ridervoice.mesh.FeatureFlags.OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED
        ): Int {
            if (!enableConnectedDevice) {
                if (!hasMicPerm) return -1
                return if (sdkInt >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
            }
            if (sdkInt < Build.VERSION_CODES.Q) {
                return if (hasMicPerm || hasBtConnectPerm) 0 else -1
            }
            var mask = 0
            if (hasMicPerm) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (hasBtConnectPerm) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            return if (mask != 0) mask else -1
        }

        private fun hasBtConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED
            }
        }

        fun start(context: Context) {
            if (!OfflineMeshGate.isOfflineAllowed()) return
            val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val hasBt = hasBtConnectPermission(context)
            val fgsType = computeForegroundServiceType(Build.VERSION.SDK_INT, hasMic, hasBt)
            if (fgsType < 0) {
                MeshLog.w(TAG, "start refused: required FGS permissions missing (mic=$hasMic, bt=$hasBt)")
                return
            }
            val intent = Intent(context, MeshForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                MeshLog.w(TAG, "startForegroundService failed: ${e.javaClass.simpleName}")
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MeshForegroundService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            try {
                context.stopService(intent)
            } catch (e: Exception) {
                MeshLog.w(TAG, "stopService failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private var currentPeerCount: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val decision = decideForeground(intent?.action)
        if (decision is FgsDecision.Stop) {
            if (intent?.action == ACTION_DISCONNECT) {
                if (::sessionHolder.isInitialized) {
                    sessionHolder.clearCurrent()
                }
                if (::meshTransport.isInitialized && ::appScope.isInitialized) {
                    appScope.launch {
                        meshTransport.stop()
                    }
                }
            }
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasBt = hasBtConnectPermission(this)
        val fgsType = computeForegroundServiceType(Build.VERSION.SDK_INT, hasMic, hasBt)
        if (fgsType < 0) {
            MeshLog.w(TAG, "Required FGS permissions missing (mic=$hasMic, bt=$hasBt); refusing startForeground")
            releaseWakeLock()
            stopSelf()
            return START_NOT_STICKY
        }

        val session = sessionHolder.get()
        val sessionDisplay = session?.let { "ID: ${it.sessionId.take(8)}" } ?: "Active"
        val notification = buildNotification(sessionDisplay, currentPeerCount)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: SecurityException) {
            MeshLog.w(TAG, "startForeground denied: ${e.javaClass.simpleName}")
            releaseWakeLock()
            stopSelf()
            return START_NOT_STICKY
        } catch (e: IllegalStateException) {
            MeshLog.w(TAG, "startForeground not allowed: ${e.javaClass.simpleName}")
            releaseWakeLock()
            stopSelf()
            return START_NOT_STICKY
        }

        acquireWakeAndWifiLocks()

        if (!OfflineMeshGate.isOfflineAllowed() || meshTransport.state.value != VoiceTransportState.CONNECTED) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        observerJob?.cancel()
        observerJob = serviceScope.launch {
            meshTransport.participants.collectLatest { peers ->
                val onlineCount = peers.count { it.isOnline }
                if (onlineCount != currentPeerCount) {
                    currentPeerCount = onlineCount
                    val updated = buildNotification(sessionDisplay, currentPeerCount)
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, updated)
                }
            }
        }

        stateJob?.cancel()
        stateJob = serviceScope.launch {
            meshTransport.state.collectLatest { state ->
                if (state == VoiceTransportState.FAILED || state == VoiceTransportState.STOPPED) {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        observerJob?.cancel()
        stateJob?.cancel()
        serviceScope.cancel()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.mesh_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.mesh_notif_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(sessionDisplay: String, peerCount: Int): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, MeshForegroundService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = getString(R.string.mesh_notif_content, sessionDisplay, peerCount)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.mesh_notif_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.mesh_notif_disconnect), stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }
}
