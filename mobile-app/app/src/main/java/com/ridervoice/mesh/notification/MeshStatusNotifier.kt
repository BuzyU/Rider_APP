package com.ridervoice.mesh.notification

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.ridervoice.R
import com.ridervoice.mesh.MeshConfig

enum class MeshStatusEvent {
    STARTING_OFFLINE,
    OFFLINE_ACTIVE,
    STARTING_ONLINE,
    ONLINE_RECOVERED,
    WIFI_OFF,
    LINK_FAILED
}

interface StatusNotificationPort {
    fun notify(title: String, body: String)
    fun notifyWifiOff(title: String, body: String) {
        notify(title, body)
    }
    fun clearWifiOff() {}
}

interface HapticPort {
    fun pulse(timingsMs: LongArray)
}

class AndroidStatusNotificationPort(
    context: Context,
    private val channelNameProvider: () -> String = {
        runCatching { context.getString(R.string.mesh_status_notif_channel_name) }
            .getOrDefault("Convoy Status Alerts")
    }
) : StatusNotificationPort {
    private val appContext = context.applicationContext ?: context
    @Volatile private var channelCreated = false
    @Volatile private var wifiOffChannelCreated = false

    private fun ensureChannel() {
        if (channelCreated) return
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            MeshConfig.MESH_STATUS_CHANNEL_ID,
            channelNameProvider(),
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(channel)
        channelCreated = true
    }

    private fun ensureWifiOffChannel() {
        if (wifiOffChannelCreated) return
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            MeshConfig.MESH_WIFI_OFF_CHANNEL_ID,
            channelNameProvider(),
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(channel)
        wifiOffChannelCreated = true
    }

    override fun notifyWifiOff(title: String, body: String) {
        val intent = Intent(appContext, WifiSettingsTrampolineActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = runCatching {
            PendingIntent.getActivity(
                appContext,
                9101,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }.getOrNull()
        postInternal(
            title = title,
            body = body,
            channelId = MeshConfig.MESH_WIFI_OFF_CHANNEL_ID,
            notificationId = MeshConfig.MESH_WIFI_OFF_NOTIF_ID,
            contentIntent = pi,
            highPriority = true
        )
    }

    override fun clearWifiOff() {
        runCatching {
            NotificationManagerCompat.from(appContext).cancel(MeshConfig.MESH_WIFI_OFF_NOTIF_ID)
        }
    }

    @SuppressLint("MissingPermission")
    override fun notify(title: String, body: String) {
        postInternal(
            title = title,
            body = body,
            channelId = MeshConfig.MESH_STATUS_CHANNEL_ID,
            notificationId = MeshConfig.MESH_STATUS_NOTIF_ID,
            contentIntent = null,
            highPriority = false
        )
    }

    @SuppressLint("MissingPermission")
    private fun postInternal(
        title: String,
        body: String,
        channelId: String,
        notificationId: Int,
        contentIntent: PendingIntent?,
        highPriority: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        if (highPriority) {
            ensureWifiOffChannel()
        } else {
            ensureChannel()
        }
        val builder = NotificationCompat.Builder(appContext, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(if (highPriority) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setOnlyAlertOnce(!highPriority)
            .setAutoCancel(true)
        if (contentIntent != null) {
            builder.setContentIntent(contentIntent)
        }
        runCatching {
            NotificationManagerCompat.from(appContext).notify(notificationId, builder.build())
        }
    }
}

class AndroidHapticPort(context: Context) : HapticPort {
    private val appContext = context.applicationContext ?: context

    @SuppressLint("MissingPermission")
    override fun pulse(timingsMs: LongArray) {
        if (timingsMs.isEmpty()) return
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        vibrator ?: return
        runCatching {
            vibrator.vibrate(VibrationEffect.createWaveform(timingsMs, -1))
        }
    }
}

class MeshStatusNotifier(
    context: Context,
    private val audioCuePlayer: MeshAudioCuePlayer = NoOpMeshAudioCuePlayer,
    private val announceTransitions: Boolean = true,
    private val notificationPort: StatusNotificationPort = AndroidStatusNotificationPort(context),
    private val hapticPort: HapticPort = AndroidHapticPort(context),
    private val languageProvider: () -> String = { "" },
    private val stringResolver: (Int, Array<out Any>) -> String = { resId, args ->
        val appCtx = context.applicationContext ?: context
        val lang = runCatching { languageProvider() }.getOrDefault("")
        val localizedCtx = if (lang.isNotBlank()) {
            runCatching { com.ridervoice.utils.LocaleHelper.getLocalizedContext(appCtx, lang) }.getOrDefault(appCtx)
        } else {
            appCtx
        }
        if (args.isEmpty()) localizedCtx.getString(resId) else localizedCtx.getString(resId, *args)
    },
    private val englishResolver: (Int, Array<out Any>) -> String = { resId, args ->
        val appCtx = context.applicationContext ?: context
        val enCtx = runCatching {
            val cfg = android.content.res.Configuration(appCtx.resources.configuration).apply {
                setLocale(java.util.Locale.ENGLISH)
            }
            appCtx.createConfigurationContext(cfg)
        }.getOrDefault(appCtx)
        runCatching {
            if (args.isEmpty()) enCtx.getString(resId) else enCtx.getString(resId, *args)
        }.getOrDefault(
            if (args.isEmpty()) appCtx.getString(resId) else appCtx.getString(resId, *args)
        )
    }
) {
    fun warmUp() {
        val phrases = buildList {
            for (resId in listOf(
                R.string.mesh_convoy_starting_offline,
                R.string.mesh_convoy_offline_active,
                R.string.mesh_convoy_starting_online,
                R.string.mesh_convoy_online_active,
                R.string.mesh_convoy_wifi_off,
                R.string.mesh_convoy_wifi_off_ble_active
            )) {
                runCatching { stringResolver(resId, emptyArray()) }.getOrNull()?.let { add(it) }
                runCatching { englishResolver(resId, emptyArray()) }.getOrNull()?.let { add(it) }
            }
        }
        if (phrases.isNotEmpty()) {
            audioCuePlayer.warmUp(phrases)
        }
    }

    fun notify(
        event: MeshStatusEvent,
        isDeafened: Boolean = false,
        attempts: Int = 0
    ) {
        val (body, fallbackEn) = when (event) {
            MeshStatusEvent.STARTING_OFFLINE -> stringResolver(R.string.mesh_convoy_starting_offline, emptyArray()) to
                englishResolver(R.string.mesh_convoy_starting_offline, emptyArray())
            MeshStatusEvent.OFFLINE_ACTIVE -> stringResolver(R.string.mesh_convoy_offline_active, emptyArray()) to
                englishResolver(R.string.mesh_convoy_offline_active, emptyArray())
            MeshStatusEvent.STARTING_ONLINE -> stringResolver(R.string.mesh_convoy_starting_online, emptyArray()) to
                englishResolver(R.string.mesh_convoy_starting_online, emptyArray())
            MeshStatusEvent.ONLINE_RECOVERED -> stringResolver(R.string.mesh_convoy_online_active, emptyArray()) to
                englishResolver(R.string.mesh_convoy_online_active, emptyArray())
            MeshStatusEvent.WIFI_OFF -> stringResolver(R.string.mesh_convoy_wifi_off, emptyArray()) to
                englishResolver(R.string.mesh_convoy_wifi_off, emptyArray())
            MeshStatusEvent.LINK_FAILED -> stringResolver(R.string.mesh_convoy_link_failed, arrayOf(attempts)) to
                englishResolver(R.string.mesh_convoy_link_failed, arrayOf(attempts))
        }
        val title = stringResolver(R.string.mesh_status_notif_channel_name, emptyArray())
        if (event == MeshStatusEvent.WIFI_OFF) {
            notificationPort.notifyWifiOff(title, body)
        } else {
            notificationPort.notify(title, body)
        }

        when (event) {
            MeshStatusEvent.WIFI_OFF -> hapticPort.pulse(longArrayOf(0L, 50L, 60L, 50L, 60L, 50L))
            MeshStatusEvent.LINK_FAILED -> hapticPort.pulse(longArrayOf(0L, 60L, 80L, 60L))
            MeshStatusEvent.OFFLINE_ACTIVE, MeshStatusEvent.ONLINE_RECOVERED -> hapticPort.pulse(longArrayOf(0L, 60L))
            MeshStatusEvent.STARTING_OFFLINE, MeshStatusEvent.STARTING_ONLINE -> Unit
        }

        // In a live ride the voice coordinator speaks once, after ownership has actually changed.
        if (announceTransitions || event == MeshStatusEvent.WIFI_OFF || event == MeshStatusEvent.LINK_FAILED) {
            audioCuePlayer.playCue(event, body, fallbackEn, isDeafened)
        }
    }

    fun notifyWifiOffStatus(
        bleBackupActive: Boolean,
        isDeafened: Boolean = false
    ) {
        val resId = if (bleBackupActive) R.string.mesh_convoy_wifi_off_ble_active else R.string.mesh_convoy_wifi_off
        val body = stringResolver(resId, emptyArray())
        val fallbackEn = englishResolver(resId, emptyArray())
        val title = stringResolver(R.string.mesh_status_notif_channel_name, emptyArray())
        notificationPort.notifyWifiOff(title, body)
        hapticPort.pulse(longArrayOf(0L, 50L, 60L, 50L, 60L, 50L))
        audioCuePlayer.playCue(MeshStatusEvent.WIFI_OFF, body, fallbackEn, isDeafened)
    }

    fun clearWifiOffAlert() {
        notificationPort.clearWifiOff()
    }

    fun release() {
        audioCuePlayer.release()
    }
}
