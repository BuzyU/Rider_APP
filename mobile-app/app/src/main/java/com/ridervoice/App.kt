package com.ridervoice

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.ridervoice.diagnostics.data.dao.DiagSessionDao
import com.ridervoice.diagnostics.upload.DiagnosticUploadManager
import dagger.hilt.android.HiltAndroidApp
import dagger.Lazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltAndroidApp
class App : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var sosOutbox: com.ridervoice.services.PersistentSosOutbox

    @Inject
    lateinit var sessionDao: DiagSessionDao

    @Inject
    lateinit var uploadManager: DiagnosticUploadManager

    @Inject
    lateinit var meshRuntimeSettings: com.ridervoice.mesh.MeshRuntimeSettings

    @Inject
    lateinit var meshAutoSwitch: dagger.Lazy<com.ridervoice.mesh.switching.MeshAutoSwitchManager>

    @Inject
    lateinit var activeRideRepository: com.ridervoice.state.ActiveRideRepository

    @Inject
    lateinit var offlineSessionHolder: com.ridervoice.mesh.session.OfflineSessionHolder

    @Inject
    lateinit var voiceAnnouncementManager: dagger.Lazy<com.ridervoice.announcements.VoiceAnnouncementManager>

    @Inject
    lateinit var liveKitManager: dagger.Lazy<com.ridervoice.network.LiveKitManager>

    @Inject
    lateinit var offlineMeshVoiceTransport: dagger.Lazy<com.ridervoice.mesh.transport.OfflineMeshVoiceTransport>

    private val appScope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
    @Volatile private var meshAutoSwitchStarted = false

    @Volatile private var batteryLowArmed = false

    // Process-scoped battery receiver so low/critical battery announcements continue working
    // while the rider's screen is locked/pocketed (under VoiceForegroundService / MeshForegroundService)
    // and during standalone offline mesh rides, without instantiating unused dagger.Lazy transports.
    private val localBatteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: android.content.Intent?) {
            if (intent == null) return
            val hasOnlineRide = ::activeRideRepository.isInitialized && activeRideRepository.state.value != null
            val hasOfflineRide = ::offlineSessionHolder.isInitialized && offlineSessionHolder.current.value != null
            if (!hasOnlineRide && !hasOfflineRide) return
            val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return
            val percent = (level * 100) / scale
            val status = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                status == android.os.BatteryManager.BATTERY_STATUS_FULL
            // Fast-path return before touching any dagger.Lazy singleton on the Main Thread
            if (isCharging || percent > 20) {
                if (!batteryLowArmed) return
                if (isCharging || percent > 25) {
                    batteryLowArmed = false
                    if (::voiceAnnouncementManager.isInitialized) {
                        voiceAnnouncementManager.get().onLocalBatteryLevel(percent, isCharging, isDeafened = false)
                    }
                }
                return
            }
            if (percent <= 0) return
            batteryLowArmed = true
            // Only read deafened state from the transport(s) actually active for this ride (preserves flag-off DI isolation)
            val isDeafened = (hasOnlineRide && ::liveKitManager.isInitialized && liveKitManager.get().deafened.value) ||
                (hasOfflineRide && ::offlineMeshVoiceTransport.isInitialized && offlineMeshVoiceTransport.get().deafened.value)
            if (::voiceAnnouncementManager.isInitialized) {
                voiceAnnouncementManager.get().onLocalBatteryLevel(percent, isCharging, isDeafened = isDeafened)
            }
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    companion object {
        private const val TAG = "RiderVoiceApp"
        const val CRASH_FILE_NAME = "last_crash.txt"
    }

    override fun onCreate() {
        super.onCreate()
        // Deliver any SOS that was queued before the process died.
        runCatching { if (sosOutbox.pending().isNotEmpty()) sosOutbox.scheduleFlush() }
        com.ridervoice.mesh.OfflineMeshGate.install(meshRuntimeSettings)
        fun com.ridervoice.state.ActiveRideRepository.ActiveRide?.toMirrorSnapshot(): com.ridervoice.mesh.RoomMeshMirrorSnapshot? =
            this?.let { ride ->
                val cfg = ride.meshConfig ?: com.ridervoice.mesh.RoomMeshConfig.DEFAULT
                com.ridervoice.mesh.RoomMeshMirrorSnapshot(
                    isLive = ride.phase == com.ridervoice.state.ActiveRideRepository.Phase.LIVE,
                    offlineMeshEnabled = cfg.offlineMeshEnabled,
                    optOut = cfg.optOut,
                    automaticFallbackEnabled = cfg.automaticFallbackEnabled,
                    warmStandbyEnabled = cfg.warmStandbyEnabled
                )
            }
        com.ridervoice.mesh.RoomMeshFlagMirror.observe(
            snapshots = activeRideRepository.state.map { it.toMirrorSnapshot() },
            initialSnapshot = activeRideRepository.state.value.toMirrorSnapshot(),
            settings = meshRuntimeSettings,
            scope = appScope
        )
        com.ridervoice.mesh.switching.MeshAutoSwitchLauncher(
            settingsFlow = com.ridervoice.mesh.OfflineMeshGate.settingsFlow,
            isBuildGateOpen = { com.ridervoice.mesh.OfflineMeshGate.isBuildGateOpen() },
            lazyManager = meshAutoSwitch,
            scope = appScope
        ).start()
        setupCrashHandler()
        createNotificationChannels()
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                localBatteryReceiver,
                android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
        finalizeOrphanedDiagnosticSessions()
    }

    private fun finalizeOrphanedDiagnosticSessions() {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val orphaned = sessionDao.getOrphanedSessions()
                for (session in orphaned) {
                    Log.i(TAG, "Finalizing orphaned diagnostic session from previous run: ${session.localSessionId}")
                    uploadManager.enqueueStop(session.localSessionId)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to finalize orphaned diagnostic sessions: ${e.message}")
            }
        }
    }

    private fun setupCrashHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e(TAG, "FATAL UNCAUGHT EXCEPTION in thread: ${thread.name}", throwable)

                // 1. Record in Firebase Crashlytics if initialized
                try {
                    FirebaseCrashlytics.getInstance().recordException(throwable)
                } catch (_: Throwable) {}

                // 2. Persist diagnostic dump to filesDir
                val crashFile = File(filesDir, CRASH_FILE_NAME)
                val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                val report = buildString {
                    appendLine("=== RIDERVOICE CRASH REPORT ===")
                    appendLine("Time: $timeStr")
                    appendLine("Version: ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
                    appendLine("Thread: ${thread.name} (id ${thread.id})")
                    appendLine()
                    appendLine("Exception: ${throwable::class.java.name}")
                    appendLine("Message: ${throwable.message}")
                    appendLine()
                    appendLine("Stack Trace:")
                    appendLine(throwable.stackTraceToString())
                }
                crashFile.writeText(report)
            } catch (loggingEx: Throwable) {
                Log.e(TAG, "Failed to persist crash report: ${loggingEx.message}")
            }

            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val emergencyChannel = NotificationChannel(
                "CHANNEL_EMERGENCY",
                "Emergency & SOS Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Critical crash and SOS alerts from your squad."
                setBypassDnd(true)
            }

            val convoyChannel = NotificationChannel(
                "CHANNEL_CONVOY",
                "Convoy Invites & Drops",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Tactical ride invites and unexpected disconnects."
            }

            val squadChannel = NotificationChannel(
                "CHANNEL_SQUAD",
                "Squad Activity",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Friend requests and squad presence."
            }

            val systemChannel = NotificationChannel(
                "CHANNEL_SYSTEM",
                "System Status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background service persistence indicators."
            }

            notificationManager.createNotificationChannels(
                listOf(emergencyChannel, convoyChannel, squadChannel, systemChannel)
            )
        }
    }
}
