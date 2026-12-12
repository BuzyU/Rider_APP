package com.ridervoice.di

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.ridervoice.audio.HardwarePTTManager
import com.ridervoice.audio.VoxEngine
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.MeshRuntimeSettings
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.PrefsMeshRuntimeSettings
import com.ridervoice.mesh.audio.AndroidAudioManagerPort
import com.ridervoice.mesh.audio.AndroidHardwarePttPort
import com.ridervoice.mesh.audio.HardwarePttPort
import com.ridervoice.mesh.audio.MeshAudioRouteController
import com.ridervoice.mesh.diagnostics.MeshDiagnosticsRepository
import com.ridervoice.mesh.identity.MeshIdentityRepository
import com.ridervoice.mesh.identity.RiderNameProvider
import com.ridervoice.mesh.identity.SharedPrefsMeshKeyValueStore
import com.ridervoice.mesh.link.AndroidNetworkLocks
import com.ridervoice.mesh.link.AndroidWifiNetworkWatcher
import com.ridervoice.mesh.link.CompositeMeshLink
import com.ridervoice.mesh.link.NetworkLocks
import com.ridervoice.mesh.link.UdpMeshLink
import com.ridervoice.mesh.link.WifiNetworkWatcher
import com.ridervoice.mesh.link.aware.AndroidWifiAwareLinkController
import com.ridervoice.mesh.link.aware.WifiAwareLinkController
import com.ridervoice.mesh.link.ble.AndroidBleChainLinkController
import com.ridervoice.mesh.link.ble.BleChainLinkController
import com.ridervoice.mesh.notification.AndroidMeshAudioCuePlayer
import com.ridervoice.mesh.notification.MeshAudioCuePlayer
import com.ridervoice.mesh.notification.MeshStatusNotifier
import com.ridervoice.mesh.topology.AndroidPositionSource
import com.ridervoice.mesh.topology.MeshPositionBridge
import com.ridervoice.mesh.session.EncryptedPrefsBackupSessionStore
import com.ridervoice.mesh.session.HolderOfflineSecretProvider
import com.ridervoice.mesh.session.NullOfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSessionHolder
import com.ridervoice.mesh.session.OfflineSecretProvider
import com.ridervoice.mesh.switching.AndroidNetworkCapsReader
import com.ridervoice.mesh.switching.AutomaticSwitchStateMachine
import com.ridervoice.mesh.switching.LocalHealthSignalsProvider
import com.ridervoice.mesh.switching.MeshAutoSwitchManager
import com.ridervoice.mesh.switching.ValidatedInternetSource
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.LiveKitVoiceTransport
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.ui.MeshApplicationScope
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.state.ActiveRideRepository
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object MeshModule {

    @Provides
    @Singleton
    fun provideMeshRuntimeSettings(
        @ApplicationContext context: Context
    ): MeshRuntimeSettings = PrefsMeshRuntimeSettings(context)

    @Provides
    @Singleton
    fun provideAudioOwnershipArbiter(): AudioOwnershipArbiter = AudioOwnershipArbiter()

    @Provides
    @Singleton
    fun provideNetworkLocks(
        @ApplicationContext context: Context
    ): NetworkLocks = AndroidNetworkLocks(context)

    @Provides
    @Singleton
    fun provideRiderNameProvider(
        @ApplicationContext context: Context
    ): RiderNameProvider = RiderNameProvider {
        val firebaseName = runCatching {
            FirebaseAuth.getInstance().currentUser?.displayName
        }.getOrNull()?.takeIf { it.isNotBlank() }

        if (firebaseName != null) return@RiderNameProvider firebaseName

        val prefName = runCatching {
            context.getSharedPreferences("user_profile", Context.MODE_PRIVATE)
                .getString("display_name", null)
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (prefName != null) return@RiderNameProvider prefName

        "Rider"
    }

    @Provides
    @Singleton
    fun provideMeshIdentityRepository(
        @ApplicationContext context: Context,
        riderNameProvider: RiderNameProvider
    ): MeshIdentityRepository = MeshIdentityRepository(
        store = SharedPrefsMeshKeyValueStore(context),
        riderNameProvider = riderNameProvider
    )

    @Provides
    @Singleton
    fun provideHardwarePttPort(
        hardwarePTTManager: HardwarePTTManager
    ): HardwarePttPort = AndroidHardwarePttPort(hardwarePTTManager)

    @Provides
    @Singleton
    fun provideMeshAudioRouteController(
        @ApplicationContext context: Context,
        arbiter: AudioOwnershipArbiter
    ): MeshAudioRouteController = MeshAudioRouteController(
        port = AndroidAudioManagerPort(context),
        arbiter = arbiter
    )

    @Provides
    @Singleton
    @MeshApplicationScope
    fun provideMeshApplicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Provides
    @Singleton
    fun provideOfflineSessionHolder(
        @ApplicationContext context: Context
    ): OfflineSessionHolder = OfflineSessionHolder(
        backupStore = EncryptedPrefsBackupSessionStore(context)
    )

    @Provides
    @Singleton
    fun provideOfflineSecretProvider(
        holder: OfflineSessionHolder
    ): OfflineSecretProvider = HolderOfflineSecretProvider(holder)

    @Provides
    @Singleton
    fun provideLiveKitVoiceTransport(
        liveKitManager: LiveKitManager,
        arbiter: AudioOwnershipArbiter,
        voxEngine: VoxEngine,
        securePreferences: SecurePreferences
    ): LiveKitVoiceTransport = LiveKitVoiceTransport(
        liveKitManager = liveKitManager,
        audioOwnershipArbiter = arbiter,
        voxStopper = { voxEngine.stop() },
        voxRestarter = { voxEngine.start() },
        voxRunningCheck = {
            securePreferences.getBoolean("settings_open_mic", true) &&
                liveKitManager.connectionState.value == ConnectionState.CONNECTED
        },
        openMicPreferred = {
            securePreferences.getBoolean("settings_open_mic", true)
        }
    )

    @Provides
    @Singleton
    fun provideWifiAwareLinkController(
        @ApplicationContext context: Context
    ): WifiAwareLinkController = AndroidWifiAwareLinkController(context)

    @Provides
    @Singleton
    fun provideBleChainLinkController(
        @ApplicationContext context: Context
    ): BleChainLinkController = AndroidBleChainLinkController(context)

    @Provides
    @Singleton
    fun provideWifiNetworkWatcher(
        @ApplicationContext context: Context
    ): WifiNetworkWatcher = AndroidWifiNetworkWatcher(context)

    @Provides
    @Singleton
    fun provideMeshDiagnosticsRepository(): MeshDiagnosticsRepository = MeshDiagnosticsRepository()

    @Provides
    @Singleton
    fun provideOfflineMeshVoiceTransport(
        identityRepo: MeshIdentityRepository,
        arbiter: AudioOwnershipArbiter,
        locks: NetworkLocks,
        routeController: MeshAudioRouteController,
        hardwarePttPort: HardwarePttPort,
        wifiWatcher: WifiNetworkWatcher,
        diagnosticsRepo: MeshDiagnosticsRepository,
        @ApplicationContext context: Context,
        wifiAwareLinkController: WifiAwareLinkController,
        bleChainLinkController: BleChainLinkController,
        voiceAnnouncementManager: dagger.Lazy<com.ridervoice.announcements.VoiceAnnouncementManager>,
        securePreferences: com.ridervoice.security.SecurePreferences
    ): OfflineMeshVoiceTransport = OfflineMeshVoiceTransport(
        identityProvider = { identityRepo.get() },
        audioOwnershipArbiter = arbiter,
        locks = locks,
        routeController = routeController,
        hardwarePttPort = hardwarePttPort,
        wifiWatcher = wifiWatcher,
        diagnosticsRepo = diagnosticsRepo,
        broadcastProvider = {
            UdpMeshLink.discoverBroadcastEndpoints(
                port = MeshConfig.MESH_PORT,
                wifiGatewayAddress = resolveWifiGatewayIpv4(context)
            ) + wifiAwareLinkController.activePeerEndpoints.value + bleChainLinkController.activePeerEndpoints.value
        },
        peerFilterPort = com.ridervoice.mesh.forwarding.PeerFilterHolder.delegating,
        linkFactory = {
            CompositeMeshLink(
                primaryLink = UdpMeshLink(
                    bindPort = MeshConfig.MESH_PORT,
                    gateAllowed = { OfflineMeshGate.isOfflineAllowed() },
                    monotonicClock = {
                        runCatching { android.os.SystemClock.elapsedRealtime() }.getOrNull()?.takeIf { it != 0L }
                            ?: (System.nanoTime() / 1_000_000L)
                    },
                    networkBinder = { socket ->
                        locks.bindSocketToWifi(socket)
                    },
                    onBufferDropped = { diagnosticsRepo.recordBufferDrop() }
                ),
                awareController = wifiAwareLinkController,
                bleController = bleChainLinkController
            )
        },
        hasMicPermission = {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        }
    ).apply {
        onPeerPresenceAnnouncement = { connected, displayName, deafened ->
            runCatching {
                val event = if (connected) {
                    com.ridervoice.announcements.AnnouncementEvent.RiderConnected(displayName)
                } else {
                    com.ridervoice.announcements.AnnouncementEvent.RiderDisconnected(displayName)
                }
                voiceAnnouncementManager.get().announce(event, isDeafened = deafened)
            }
        }
        onHowlingAnnouncement = { deafened ->
            runCatching {
                voiceAnnouncementManager.get().announce(
                    com.ridervoice.announcements.AnnouncementEvent.FeedbackMuted,
                    isDeafened = deafened
                )
            }
        }
        onWarmUpAnnouncements = {
            runCatching { voiceAnnouncementManager.get().warmUpCommonPhrases() }
        }
        onSosReceived = { sos ->
            runCatching {
                voiceAnnouncementManager.get().announce(
                    com.ridervoice.announcements.AnnouncementEvent.SosReceived(sos.callsign),
                    isDeafened = false
                )
            }
            runCatching {
                val intent = android.content.Intent(
                    context,
                    com.ridervoice.ui.screens.EmergencyAlertActivity::class.java
                ).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(
                        com.ridervoice.ui.screens.EmergencyAlertActivity.EXTRA_MODE,
                        com.ridervoice.ui.screens.EmergencyAlertActivity.MODE_INCOMING
                    )
                    putExtra(com.ridervoice.ui.screens.EmergencyAlertActivity.EXTRA_SENDER_CALLSIGN, sos.callsign)
                    putExtra(com.ridervoice.ui.screens.EmergencyAlertActivity.EXTRA_ALERT_ID, sos.alertId)
                    if (sos.lat != null && sos.lng != null) {
                        putExtra(com.ridervoice.ui.screens.EmergencyAlertActivity.EXTRA_LAT, sos.lat.toString())
                        putExtra(com.ridervoice.ui.screens.EmergencyAlertActivity.EXTRA_LNG, sos.lng.toString())
                    }
                }
                context.startActivity(intent)
            }
        }
        hardwarePttEnabledProvider = {
            securePreferences.getBoolean("settings_hardware_ptt", true)
        }
    }

    @Provides
    @Singleton
    fun provideVoiceSessionCoordinator(
        liveKitTransport: LiveKitVoiceTransport,
        meshTransport: OfflineMeshVoiceTransport,
        arbiter: AudioOwnershipArbiter,
        secretProvider: OfflineSecretProvider,
        voiceAnnouncementManager: dagger.Lazy<com.ridervoice.announcements.VoiceAnnouncementManager>
    ): VoiceSessionCoordinator = VoiceSessionCoordinator(
        liveKitTransport = liveKitTransport,
        meshTransport = meshTransport,
        audioOwnershipArbiter = arbiter,
        secretProvider = secretProvider,
        onAnnouncement = { event, deafened ->
            runCatching { voiceAnnouncementManager.get().announce(event, isDeafened = deafened) }
        }
    )

    @Provides
    @Singleton
    fun provideValidatedInternetSource(
        @ApplicationContext context: Context
    ): ValidatedInternetSource = ValidatedInternetSource(
        reader = AndroidNetworkCapsReader(context),
        context = context
    )

    @Provides
    @Singleton
    fun provideLocalHealthSignalsProvider(
        liveKitManager: LiveKitManager,
        liveKitVoiceTransport: LiveKitVoiceTransport,
        meshTransport: OfflineMeshVoiceTransport,
        validated: ValidatedInternetSource
    ): LocalHealthSignalsProvider = LocalHealthSignalsProvider(
        liveKitConnectionState = liveKitManager.connectionState,
        liveKitReconnectAttempts = { liveKitVoiceTransport.reconnectAttempts.value },
        meshControl = meshTransport,
        isInternetValidated = { validated.isValidated() },
        validatedSource = validated
    )

    @Provides
    @Singleton
    fun provideEncryptedConvoyStateStore(
        @ApplicationContext context: Context
    ): com.ridervoice.mesh.convoy.EncryptedConvoyStateStore =
        com.ridervoice.mesh.convoy.EncryptedConvoyStateStore(context)

    @Provides
    @Singleton
    fun provideMeshAudioCuePlayer(
        @ApplicationContext context: Context,
        securePreferences: SecurePreferences,
        voxEngine: dagger.Lazy<com.ridervoice.audio.VoxEngine>,
        meshTransport: dagger.Lazy<OfflineMeshVoiceTransport>,
        liveKitManager: dagger.Lazy<LiveKitManager>
    ): MeshAudioCuePlayer = AndroidMeshAudioCuePlayer(
        context = context,
        preferredLanguageProvider = { securePreferences.getAppLanguage() },
        volumeProvider = { securePreferences.getAnnouncementVolume() },
        onPlaybackActiveChanged = { playing ->
            runCatching { voxEngine.get().setLocalCueActive(playing) }
            runCatching { meshTransport.get().micController.setLocalCueActive(playing) }
            runCatching { liveKitManager.get().setDucking(playing) }
            runCatching { meshTransport.get().setDucking(playing) }
        },
        isConnectionCueAllowedProvider = {
            securePreferences.isAnnouncementsEnabled() &&
                securePreferences.isAnnouncementCategoryEnabled(SecurePreferences.KEY_ANNOUNCEMENTS_CAT_CONNECTION)
        }
    )

    @Provides
    @Singleton
    fun provideVoiceAnnouncementManager(
        audioCuePlayer: MeshAudioCuePlayer,
        securePreferences: SecurePreferences
    ): com.ridervoice.announcements.VoiceAnnouncementManager =
        com.ridervoice.announcements.VoiceAnnouncementManager(
            cuePlayer = audioCuePlayer,
            securePrefs = securePreferences
        )

    @Provides
    @Singleton
    fun provideMeshStatusNotifier(
        @ApplicationContext context: Context,
        audioCuePlayer: MeshAudioCuePlayer,
        securePreferences: SecurePreferences
    ): MeshStatusNotifier = MeshStatusNotifier(
        context = context,
        audioCuePlayer = audioCuePlayer,
        languageProvider = { securePreferences.getAppLanguage() }
    )

    @Provides
    @Singleton
    fun provideMeshPositionBridge(
        @ApplicationContext context: Context
    ): MeshPositionBridge = MeshPositionBridge(AndroidPositionSource(context))

    @Provides
    @Singleton
    fun provideMeshAutoSwitchManager(
        activeRideRepository: ActiveRideRepository,
        liveKitManager: LiveKitManager,
        coordinator: VoiceSessionCoordinator,
        meshTransport: OfflineMeshVoiceTransport,
        healthSignalsProvider: LocalHealthSignalsProvider,
        secretProvider: OfflineSecretProvider,
        sessionHolder: OfflineSessionHolder,
        runtimeSettings: com.ridervoice.mesh.MeshRuntimeSettings,
        convoyStateStore: com.ridervoice.mesh.convoy.EncryptedConvoyStateStore,
        statusNotifier: MeshStatusNotifier,
        positionBridge: MeshPositionBridge,
        wifiAwareLinkController: WifiAwareLinkController,
        bleChainLinkController: BleChainLinkController
    ): MeshAutoSwitchManager = MeshAutoSwitchManager(
        activeRideRepository = activeRideRepository,
        liveKitManager = liveKitManager,
        coordinator = coordinator,
        meshTransport = meshTransport,
        healthSignalsProvider = healthSignalsProvider,
        secretProvider = secretProvider,
        isStandaloneSessionActive = { sessionHolder.current.value != null },
        sessionHolder = sessionHolder,
        meshRuntimeSettings = runtimeSettings,
        convoyPersistence = convoyStateStore,
        statusNotifier = statusNotifier,
        positionBridge = positionBridge,
        wifiAwareLinkController = wifiAwareLinkController,
        bleChainLinkController = bleChainLinkController
    )

    @Provides
    @Singleton
    fun provideAutomaticSwitchStateMachine(
        autoSwitchManager: MeshAutoSwitchManager
    ): AutomaticSwitchStateMachine = autoSwitchManager.stateMachine

    @Provides
    @Singleton
    fun provideWifiCapabilityChecker(
        @ApplicationContext context: Context
    ): com.ridervoice.mesh.ui.WifiCapabilityChecker = com.ridervoice.mesh.ui.SystemWifiCapabilityChecker(context)

    @Provides
    @Singleton
    fun provideOfflineConfigCoordinator(
        sessionHolder: OfflineSessionHolder,
        @ApplicationContext context: Context
    ): com.ridervoice.mesh.offline.OfflineConfigCoordinator = com.ridervoice.mesh.offline.OfflineConfigCoordinator(
        sessionHolder = sessionHolder,
        deviceCapabilityChecker = com.ridervoice.mesh.offline.DefaultDeviceCapabilityChecker(
            sdkInt = Build.VERSION.SDK_INT,
            hasWifiAwareFeature = {
                context.packageManager?.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE) == true
            },
            hasBleChainFeature = {
                context.packageManager?.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) == true
            }
        ),
        permissionChecker = com.ridervoice.mesh.offline.DefaultPermissionChecker(
            checkAudio = {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
            },
            checkWifiAware = {
                val hasChangeWifi = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CHANGE_WIFI_STATE
                ) == PackageManager.PERMISSION_GRANTED
                val awarePerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Manifest.permission.NEARBY_WIFI_DEVICES
                } else {
                    Manifest.permission.ACCESS_FINE_LOCATION
                }
                val hasAwarePerm = ContextCompat.checkSelfPermission(
                    context,
                    awarePerm
                ) == PackageManager.PERMISSION_GRANTED
                hasChangeWifi && hasAwarePerm
            },
            checkBleChain = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH_SCAN
                    ) == PackageManager.PERMISSION_GRANTED &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.BLUETOOTH_CONNECT
                        ) == PackageManager.PERMISSION_GRANTED &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.BLUETOOTH_ADVERTISE
                        ) == PackageManager.PERMISSION_GRANTED
                } else {
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.BLUETOOTH
                    ) == PackageManager.PERMISSION_GRANTED &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.BLUETOOTH_ADMIN
                        ) == PackageManager.PERMISSION_GRANTED &&
                        ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.ACCESS_FINE_LOCATION
                        ) == PackageManager.PERMISSION_GRANTED
                }
            }
        ),
        batteryOptimizationChecker = com.ridervoice.mesh.offline.DefaultBatteryOptimizationChecker {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
        },
        transportReadinessChecker = com.ridervoice.mesh.offline.DefaultTransportReadinessChecker(),
        dispatcher = Dispatchers.Default
    )

    @Provides
    @Singleton
    fun provideOfflineRoomEnginePort(
        autoSwitchManager: MeshAutoSwitchManager,
        meshTransport: OfflineMeshVoiceTransport,
        positionBridge: MeshPositionBridge
    ): com.ridervoice.engine.OfflineRoomEnginePort =
        com.ridervoice.mesh.switching.MeshOfflineRoomEngineAdapter(
            autoSwitchManager = autoSwitchManager,
            meshTransport = meshTransport,
            positionBridge = positionBridge
        )

    private fun resolveWifiGatewayIpv4(context: Context): String? = runCatching {
        val appCtx = context.applicationContext ?: context
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        if (cm != null) {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            for (net in networks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
                val lp = cm.getLinkProperties(net) ?: continue
                val gw = lp.routes
                    .firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }
                    ?.gateway
                if (gw != null && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                    return@runCatching gw.hostAddress
                }
            }
        }
        val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        val gwInt = wm?.dhcpInfo?.gateway ?: 0
        if (gwInt != 0) {
            val ip = "${gwInt and 0xFF}.${(gwInt ushr 8) and 0xFF}.${(gwInt ushr 16) and 0xFF}.${(gwInt ushr 24) and 0xFF}"
            if (ip != "0.0.0.0") ip else null
        } else {
            null
        }
    }.getOrNull()
}
