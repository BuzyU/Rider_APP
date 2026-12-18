package com.ridervoice.state

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.audio.AudioDevice
import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.HardwarePTTManager
import com.ridervoice.audio.RoutedDeviceInfo
import com.ridervoice.audio.RouterState
import com.ridervoice.audio.VoxEngine
import com.ridervoice.engine.OfflineAudioRouteChoice
import com.ridervoice.engine.OfflinePeerState
import com.ridervoice.engine.OfflineRoomEnginePort
import com.ridervoice.models.Participant
import com.ridervoice.models.RiderLocation
import com.ridervoice.network.ApiService
import com.ridervoice.network.ConnectionState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.network.NetworkHealth
import com.ridervoice.network.NetworkResilienceManager
import com.ridervoice.services.LocationService
import com.ridervoice.services.RideRecorder
import com.ridervoice.services.ServiceWatchdog
import com.ridervoice.services.ThermalManager
import com.ridervoice.ui.components.UiMessage
import com.ridervoice.ui.components.UiMessageMapper
import com.ridervoice.utils.Constants
import com.ridervoice.security.SecurePreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class RoomViewModel private constructor(
    private val apiService: ApiService,
    private val liveKitManager: LiveKitManager,
    private val locationService: LocationService,
    private val audioDeviceRouter: AudioDeviceRouter,
    private val voxEngine: VoxEngine,
    private val networkResilienceManager: NetworkResilienceManager,
    private val rideRecorder: RideRecorder,
    private val thermalManager: ThermalManager,
    private val serviceWatchdog: ServiceWatchdog,
    private val securePrefs: SecurePreferences,
    private val hardwarePTTManager: HardwarePTTManager,
    private val networkDiagnosticsCollector: com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository,
    private val audioSettingsApplier: com.ridervoice.audio.AudioSettingsApplier? = null,
    private val lazyOfflineEnginePort: dagger.Lazy<OfflineRoomEnginePort>? = null,
    @Suppress("UNUSED_PARAMETER") privateCtorMarker: Boolean
) : ViewModel() {

    @Inject
    constructor(
        apiService: ApiService,
        liveKitManager: LiveKitManager,
        locationService: LocationService,
        audioDeviceRouter: AudioDeviceRouter,
        voxEngine: VoxEngine,
        networkResilienceManager: NetworkResilienceManager,
        rideRecorder: RideRecorder,
        thermalManager: ThermalManager,
        serviceWatchdog: ServiceWatchdog,
        securePrefs: SecurePreferences,
        hardwarePTTManager: HardwarePTTManager,
        networkDiagnosticsCollector: com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository,
        audioSettingsApplier: com.ridervoice.audio.AudioSettingsApplier? = null,
        offlineEnginePort: dagger.Lazy<OfflineRoomEnginePort>
    ) : this(
        apiService = apiService,
        liveKitManager = liveKitManager,
        locationService = locationService,
        audioDeviceRouter = audioDeviceRouter,
        voxEngine = voxEngine,
        networkResilienceManager = networkResilienceManager,
        rideRecorder = rideRecorder,
        thermalManager = thermalManager,
        serviceWatchdog = serviceWatchdog,
        securePrefs = securePrefs,
        hardwarePTTManager = hardwarePTTManager,
        networkDiagnosticsCollector = networkDiagnosticsCollector,
        activeRideRepository = activeRideRepository,
        audioSettingsApplier = audioSettingsApplier,
        lazyOfflineEnginePort = offlineEnginePort,
        privateCtorMarker = false
    )

    constructor(
        apiService: ApiService,
        liveKitManager: LiveKitManager,
        locationService: LocationService,
        audioDeviceRouter: AudioDeviceRouter,
        voxEngine: VoxEngine,
        networkResilienceManager: NetworkResilienceManager,
        rideRecorder: RideRecorder,
        thermalManager: ThermalManager,
        serviceWatchdog: ServiceWatchdog,
        securePrefs: SecurePreferences,
        hardwarePTTManager: HardwarePTTManager,
        networkDiagnosticsCollector: com.ridervoice.diagnostics.collector.NetworkDiagnosticsCollector,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository,
        audioSettingsApplier: com.ridervoice.audio.AudioSettingsApplier? = null,
        offlineEnginePort: OfflineRoomEnginePort? = null
    ) : this(
        apiService = apiService,
        liveKitManager = liveKitManager,
        locationService = locationService,
        audioDeviceRouter = audioDeviceRouter,
        voxEngine = voxEngine,
        networkResilienceManager = networkResilienceManager,
        rideRecorder = rideRecorder,
        thermalManager = thermalManager,
        serviceWatchdog = serviceWatchdog,
        securePrefs = securePrefs,
        hardwarePTTManager = hardwarePTTManager,
        networkDiagnosticsCollector = networkDiagnosticsCollector,
        activeRideRepository = activeRideRepository,
        audioSettingsApplier = audioSettingsApplier,
        lazyOfflineEnginePort = offlineEnginePort?.let { p -> dagger.Lazy { p } },
        privateCtorMarker = false
    )

    private val offlinePort: OfflineRoomEnginePort? by lazy { lazyOfflineEnginePort?.get() }

    internal var currentUserIdProvider: () -> String? = {
        runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid }.getOrNull()
    }
    private val knownDisplayNames = ConcurrentHashMap<String, String>()
    @Volatile private var selfDisplayName: String? = null

    val isOfflineEngineActive: StateFlow<Boolean> =
        offlinePort?.isOfflineEngineActive ?: MutableStateFlow(false).asStateFlow()

    val activeRide: StateFlow<com.ridervoice.state.ActiveRideRepository.ActiveRide?> = activeRideRepository.state
    val isCollectingDiagnostics: StateFlow<Boolean> = networkDiagnosticsCollector.isCollecting
    val latestSelfMetric: StateFlow<com.ridervoice.diagnostics.models.SelfMetricSample?> = networkDiagnosticsCollector.latestSelfMetric
    val diagSampleCount: StateFlow<Int> = networkDiagnosticsCollector.sampleCount

    private var hasConnectedOnceInRide = false
    val connectionState: StateFlow<ConnectionState> = if (offlinePort == null) {
        liveKitManager.connectionState
    } else {
        combine(liveKitManager.connectionState, isOfflineEngineActive) { lkConn, offline ->
            if (lkConn == ConnectionState.CONNECTED) {
                hasConnectedOnceInRide = true
            }
            when {
                offline -> ConnectionState.DISCONNECTED
                hasConnectedOnceInRide && (lkConn == ConnectionState.FAILED || lkConn == ConnectionState.CONNECTING) ->
                    ConnectionState.RECONNECTING
                else -> lkConn
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.connectionState.value)
    }

    val remoteLocations: StateFlow<Map<String, RiderLocation>> = run {
        val port = offlinePort
        if (port == null) {
            liveKitManager.remoteLocations
        } else {
            combine(liveKitManager.remoteLocations, port.remoteLocations) { lkLocs, meshLocs ->
                mergeLocationsNewestWins(lkLocs, meshLocs)
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.remoteLocations.value)
        }
    }

    val activeSpeaker: StateFlow<String?> = run {
        val port = offlinePort
        if (port == null) {
            liveKitManager.activeSpeaker
        } else {
            combine(liveKitManager.activeSpeaker, port.activeSpeakerIds, isOfflineEngineActive) { lkSpk, meshSpks, offline ->
                if (offline) {
                    meshSpks.firstOrNull()?.let { meshId -> port.resolveOnlineMemberId(meshId) ?: meshId }
                } else {
                    lkSpk
                }
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.activeSpeaker.value)
        }
    }

    val currentLocation: StateFlow<android.location.Location?> = locationService.currentLocation
    val networkHealth: StateFlow<NetworkHealth> = networkResilienceManager.networkHealth

    private val _onlineUserMuted = MutableStateFlow(runCatching { liveKitManager.isUserMuted.value }.getOrDefault(false))
    private val _onlineVoxEnabled = MutableStateFlow(runCatching { securePrefs.getBoolean("settings_open_mic", true) }.getOrDefault(true))
    private val _offlineUserMuted = MutableStateFlow(false)
    private val _offlineNoiseFloor = MutableStateFlow(200f)
    @Volatile private var preDeafenUserMuted: Boolean = false
    @Volatile private var preDeafenOnlineHotMic: Boolean = false
    @Volatile private var preDeafenOfflineHotMic: Boolean = false
    @Volatile private var lastKnownOnlineAudioDevice: AudioDevice? = null

    private val isActivelyTransmitting: StateFlow<Boolean> = run {
        val port = offlinePort
        if (port == null) {
            combine(liveKitManager.isMicEnabled, liveKitManager.deafened) { lkTx, deaf ->
                lkTx && !deaf
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.isMicEnabled.value)
        } else {
            combine(
                combine(liveKitManager.isMicEnabled, liveKitManager.deafened) { lkTx, deaf ->
                    lkTx && !deaf
                },
                combine(
                    combine(port.micToggleOn, port.pttHeld, port.voxEnabled, port.voxArmed) { toggleOn, ptt, voxEn, voxArm ->
                        Triple(toggleOn || (voxEn && voxArm), ptt, Unit)
                    },
                    _offlineUserMuted,
                    port.deafened
                ) { stateTriple, offMuted, offDeaf ->
                    val activeWithoutPtt = stateTriple.first
                    val ptt = stateTriple.second
                    !offDeaf && (ptt || (!offMuted && activeWithoutPtt))
                },
                isOfflineEngineActive
            ) { lkTx, meshTx, offline ->
                if (offline) meshTx else lkTx
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.isMicEnabled.value)
        }
    }

    val isMicEnabled: StateFlow<Boolean> = run {
        val port = offlinePort
        if (port == null) {
            combine(
                liveKitManager.isMicEnabled,
                _onlineUserMuted,
                _onlineVoxEnabled,
                liveKitManager.deafened
            ) { lkMic, onlineMuted, voxOn, deaf ->
                !deaf && (if (voxOn) !onlineMuted else lkMic)
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.isMicEnabled.value)
        } else {
            combine(
                combine(
                    liveKitManager.isMicEnabled,
                    _onlineUserMuted,
                    _onlineVoxEnabled,
                    liveKitManager.deafened
                ) { lkMic, onlineMuted, voxOn, deaf ->
                    !deaf && (if (voxOn) !onlineMuted else lkMic)
                },
                combine(
                    port.micToggleOn,
                    port.pttHeld,
                    port.voxEnabled,
                    _offlineUserMuted,
                    port.deafened
                ) { toggleOn, ptt, voxEn, offMuted, offDeaf ->
                    !offDeaf && (if (voxEn) !offMuted else (toggleOn || ptt))
                },
                isOfflineEngineActive
            ) { lkMic, meshMic, offline ->
                if (offline) meshMic else lkMic
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.isMicEnabled.value)
        }
    }

    val deafened: StateFlow<Boolean> = run {
        val port = offlinePort
        if (port == null) {
            liveKitManager.deafened
        } else {
            combine(liveKitManager.deafened, port.deafened, isOfflineEngineActive) { lkDeaf, meshDeaf, offline ->
                if (offline) meshDeaf else lkDeaf
            }.stateIn(viewModelScope, SharingStarted.Eagerly, liveKitManager.deafened.value)
        }
    }

    val activeAudioDevice: StateFlow<AudioDevice> = run {
        val port = offlinePort
        if (port == null) {
            audioDeviceRouter.activeDevice
        } else {
            combine(audioDeviceRouter.activeDevice, port.audioRoute, isOfflineEngineActive) { lkDev, meshRoute, offline ->
                if (offline) mapMeshRouteToAudioDevice(meshRoute, lkDev) else lkDev
            }.stateIn(viewModelScope, SharingStarted.Eagerly, audioDeviceRouter.activeDevice.value)
        }
    }

    val audioRouterState: StateFlow<RouterState> = audioDeviceRouter.routerState
    val requestedAudioDevice: StateFlow<AudioDevice?> = audioDeviceRouter.requestedDevice
    val routedInput: StateFlow<RoutedDeviceInfo> = audioDeviceRouter.routedInput
    val routedOutput: StateFlow<RoutedDeviceInfo> = audioDeviceRouter.routedOutput

    val isVoxOpen: StateFlow<Boolean> = run {
        val port = offlinePort
        if (port == null) {
            combine(voxEngine.isMicOpen, _onlineUserMuted, liveKitManager.deafened) { lkVox, onlineMuted, deaf ->
                lkVox && !onlineMuted && !deaf
            }.stateIn(viewModelScope, SharingStarted.Eagerly, voxEngine.isMicOpen.value)
        } else {
            combine(
                combine(voxEngine.isMicOpen, _onlineUserMuted, liveKitManager.deafened) { lkVox, onlineMuted, deaf ->
                    lkVox && !onlineMuted && !deaf
                },
                combine(port.voxEnabled, port.voxArmed, _offlineUserMuted, port.deafened) { voxEn, voxArm, offMuted, offDeaf ->
                    voxEn && voxArm && !offMuted && !offDeaf
                },
                isOfflineEngineActive
            ) { lkVox, meshVox, offline ->
                if (offline) meshVox else lkVox
            }.stateIn(viewModelScope, SharingStarted.Eagerly, voxEngine.isMicOpen.value)
        }
    }

    val noiseFloor: StateFlow<Float> = if (offlinePort == null) {
        voxEngine.noiseFloor
    } else {
        combine(voxEngine.noiseFloor, _offlineNoiseFloor, isOfflineEngineActive) { lkFloor, meshFloor, offline ->
            if (offline) meshFloor else lkFloor
        }.stateIn(viewModelScope, SharingStarted.Eagerly, voxEngine.noiseFloor.value)
    }

    val currentAmplitude: StateFlow<Float> = run {
        val port = offlinePort
        if (port == null) {
            voxEngine.currentAmplitude
        } else {
            combine(voxEngine.currentAmplitude, port.currentAmplitude, isOfflineEngineActive) { lkAmp, meshAmp, offline ->
                if (offline) meshAmp else lkAmp
            }.stateIn(viewModelScope, SharingStarted.Eagerly, voxEngine.currentAmplitude.value)
        }
    }

    val audioStatusLine: StateFlow<String> = combine(
        activeAudioDevice,
        connectionState,
        isActivelyTransmitting,
        isVoxOpen,
        isOfflineEngineActive
    ) { device, conn, activeTx, voxOpen, offline ->
        when {
            !offline && conn != ConnectionState.CONNECTED -> "Not connected"
            voxOpen || activeTx -> "Speaking via ${device.displayName()}"
            else -> "Listening · ${device.displayName()}"
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), "Initialising audio…")

    private val _onlineParticipants = MutableStateFlow<List<Participant>>(emptyList())
    val participants: StateFlow<List<Participant>> = run {
        val port = offlinePort
        if (port == null) {
            _onlineParticipants
        } else {
            combine(_onlineParticipants, port.offlinePeers, isOfflineEngineActive) { onlineList, meshPeers, offline ->
                if (!offline) {
                    onlineList
                } else {
                    buildOfflineParticipants(onlineList, meshPeers, port)
                }
            }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
        }
    }

    private fun mergeLocationsNewestWins(
        lkLocs: Map<String, RiderLocation>,
        meshLocs: Map<String, RiderLocation>
    ): Map<String, RiderLocation> {
        if (meshLocs.isEmpty()) return lkLocs
        if (lkLocs.isEmpty()) return meshLocs
        val merged = LinkedHashMap<String, RiderLocation>(lkLocs.size + meshLocs.size)
        merged.putAll(lkLocs)
        for ((id, meshLoc) in meshLocs) {
            val existing = merged[id]
            if (existing == null || meshLoc.timestamp >= existing.timestamp) {
                merged[id] = meshLoc
            }
        }
        return merged
    }

    private fun mapMeshRouteToAudioDevice(route: OfflineAudioRouteChoice, currentOnlineDevice: AudioDevice): AudioDevice = when (route) {
        OfflineAudioRouteChoice.BLUETOOTH -> (currentOnlineDevice as? AudioDevice.BluetoothSco)
            ?: AudioDevice.BluetoothSco("Bluetooth headset")
        OfflineAudioRouteChoice.WIRED -> AudioDevice.WiredHeadset
        OfflineAudioRouteChoice.EARPIECE -> AudioDevice.Earpiece
        OfflineAudioRouteChoice.SPEAKER -> AudioDevice.Speakerphone
    }

    private fun buildOfflineParticipants(
        onlineSnapshot: List<Participant>,
        meshPeers: List<OfflinePeerState>,
        port: OfflineRoomEnginePort
    ): List<Participant> {
        val result = ArrayList<Participant>(meshPeers.size + 1)
        val seenIds = HashSet<String>(meshPeers.size + 1)
        val selfId = currentUserIdProvider()?.takeIf { it.isNotBlank() }
        if (selfId != null) {
            val resolvedSelfName = selfDisplayName?.takeIf { it.isNotBlank() }
                ?: knownDisplayNames[selfId]
                ?: onlineSnapshot.firstOrNull { it.identity == selfId }?.displayName
            result.add(Participant(identity = selfId, isGhost = false, displayName = resolvedSelfName))
            seenIds.add(selfId)
        }
        for (peer in meshPeers) {
            val resolvedId = port.resolveOnlineMemberId(peer.id) ?: peer.id
            if (!seenIds.add(resolvedId)) continue
            val name = knownDisplayNames[resolvedId]?.takeIf { it.isNotBlank() }
                ?: peer.name.takeIf { it.isNotBlank() && it != "Rider" }
            result.add(
                Participant(
                    identity = resolvedId,
                    isGhost = !peer.isOnline,
                    disconnectedAt = null,
                    displayName = name
                )
            )
        }
        return result
    }

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _uiMessage = MutableStateFlow<UiMessage?>(null)
    val uiMessage: StateFlow<UiMessage?> = _uiMessage

    fun clearUiMessage() {
        _uiMessage.value = null
    }

    val convoyEnded: StateFlow<Boolean> = liveKitManager.convoyEnded
    val removedFromConvoy: StateFlow<Boolean> = liveKitManager.removedFromConvoy
    val duplicateIdentity: kotlinx.coroutines.flow.SharedFlow<String> = liveKitManager.duplicateIdentity
    val inRideSosAlert: StateFlow<com.ridervoice.network.InRideSosAlert?> = liveKitManager.inRideSosAlert

    internal var clock: () -> Long = { System.currentTimeMillis() }
    private val ghostExpiryJobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    companion object {
        const val GHOST_TTL_MS = 2 * 60 * 1000L
        private val appLeaveScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        )
    }

    private fun scheduleGhostExpiry(identity: String, disconnectedAtMs: Long) {
        if (ghostExpiryJobs[identity]?.isActive == true) return
        val remainingMs = (GHOST_TTL_MS - (clock() - disconnectedAtMs)).coerceAtLeast(0L)
        ghostExpiryJobs[identity] = viewModelScope.launch {
            kotlinx.coroutines.delay(remainingMs)
            ghostExpiryJobs.remove(identity)
            _onlineParticipants.value = _onlineParticipants.value.filterNot { it.identity == identity && it.isGhost }
        }
    }

    private fun cancelAllGhostExpiryJobs() {
        ghostExpiryJobs.values.forEach { it.cancel() }
        ghostExpiryJobs.clear()
    }

    fun dismissInRideSosAlert() {
        liveKitManager.dismissInRideSos()
    }

    private val offlinePrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "settings_vox_sensitivity",
            "settings_hybrid_vox",
            "settings_hardware_ptt",
            "settings_noise_cancellation",
            "settings_noise_filter_level" -> syncSettingsToOfflinePort(pushVoxEnabled = false)
            "settings_open_mic" -> syncSettingsToOfflinePort(pushVoxEnabled = true)
        }
    }

    init {
        liveKitManager.resetConvoyEnded()
        viewModelScope.launch {
            com.ridervoice.mesh.util.runCatchingCancellable {
                liveKitManager.isUserMuted.collect { _onlineUserMuted.value = it }
            }
        }
        viewModelScope.launch {
            com.ridervoice.mesh.util.runCatchingCancellable {
                audioDeviceRouter.activeDevice.collect { dev ->
                    if (audioDeviceRouter.routerState.value == RouterState.ACTIVE) {
                        lastKnownOnlineAudioDevice = dev
                    }
                }
            }
        }
        securePrefs.registerListener(offlinePrefListener)
        syncSettingsToOfflinePort(pushVoxEnabled = true)
        offlinePort?.let { port ->
            viewModelScope.launch {
                com.ridervoice.mesh.util.runCatchingCancellable {
                    port.userMuted.collect { _offlineUserMuted.value = it }
                }
            }
            viewModelScope.launch {
                com.ridervoice.mesh.util.runCatchingCancellable {
                    port.noiseFloor.collect { _offlineNoiseFloor.value = it }
                }
            }
        }
        liveKitManager.participants
            .onEach { incoming ->
                incoming.forEach { p ->
                    val name = p.displayName?.takeIf { it.isNotBlank() }
                    if (name != null) knownDisplayNames[p.identity] = name
                }
                val now = clock()
                val current = _onlineParticipants.value.toMutableList()
                val incomingById = incoming.associateBy { it.identity }
                val connState = liveKitManager.connectionState.value

                // Update or transition previously tracked participants missing from incoming
                val iterator = current.listIterator()
                while (iterator.hasNext()) {
                    val existing = iterator.next()
                    if (!incomingById.containsKey(existing.identity)) {
                        if (connState == ConnectionState.DISCONNECTED) {
                            ghostExpiryJobs.remove(existing.identity)?.cancel()
                            iterator.remove()
                        } else if (!existing.isGhost) {
                            val ghost = existing.copy(isGhost = true, disconnectedAt = now)
                            iterator.set(ghost)
                            scheduleGhostExpiry(ghost.identity, now)
                        } else {
                            val disconnectedAt = existing.disconnectedAt ?: now
                            if ((now - disconnectedAt) >= GHOST_TTL_MS) {
                                ghostExpiryJobs.remove(existing.identity)?.cancel()
                                iterator.remove()
                            } else {
                                scheduleGhostExpiry(existing.identity, disconnectedAt)
                            }
                        }
                    }
                }

                // Process incoming participants
                incoming.forEach { incomingParticipant ->
                    val idx = current.indexOfFirst { it.identity == incomingParticipant.identity }
                    if (incomingParticipant.isGhost) {
                        val existing = if (idx >= 0) current[idx] else null
                        val disconnectedAt = incomingParticipant.disconnectedAt ?: existing?.disconnectedAt ?: now
                        val ghost = incomingParticipant.copy(
                            isGhost = true,
                            disconnectedAt = disconnectedAt,
                            displayName = incomingParticipant.displayName ?: existing?.displayName
                        )
                        if ((now - disconnectedAt) >= GHOST_TTL_MS) {
                            ghostExpiryJobs.remove(ghost.identity)?.cancel()
                            if (idx >= 0) current.removeAt(idx)
                        } else {
                            if (idx >= 0) current[idx] = ghost else current.add(ghost)
                            scheduleGhostExpiry(ghost.identity, disconnectedAt)
                        }
                    } else {
                        ghostExpiryJobs.remove(incomingParticipant.identity)?.cancel()
                        if (idx >= 0) {
                            current[idx] = current[idx].copy(
                                isGhost = false,
                                disconnectedAt = null,
                                displayName = incomingParticipant.displayName ?: current[idx].displayName
                            )
                        } else {
                            current.add(incomingParticipant.copy(isGhost = false, disconnectedAt = null))
                        }
                    }
                }
                _onlineParticipants.value = current
            }
            .launchIn(viewModelScope)

        activeRideRepository.voiceServiceError
            .onEach { err ->
                if (err != null) {
                    _error.value = err
                }
            }
            .launchIn(viewModelScope)

        locationService.currentLocation
            .filterNotNull()
            .onEach { loc ->
                voxEngine.updateSpeed(loc.speed)
                offlinePort?.setSpeedKmh(loc.speed * 3.6f)
                offlinePort?.updateLocalLocation(loc)

                val myIdentity = currentUserIdProvider() ?: return@onEach
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    offlinePort?.broadcastPositionNow(myIdentity)
                }

                if (liveKitManager.connectionState.value == ConnectionState.CONNECTED) {
                    liveKitManager.publishLocation(
                        RiderLocation(
                            riderId = myIdentity,
                            lat = loc.latitude,
                            lng = loc.longitude,
                            speed = loc.speed,
                            heading = loc.bearing,
                            timestamp = loc.time.takeIf { it > 0 } ?: System.currentTimeMillis()
                        )
                    )
                }
            }
            .launchIn(viewModelScope)

        if (offlinePort != null) {
            liveKitManager.remoteLocations
                .onEach { locs ->
                    if (locs.isNotEmpty()) {
                        offlinePort?.seedOnlineRemoteLocations(locs)
                    }
                }
                .launchIn(viewModelScope)
            var prevOffline = isOfflineEngineActive.value
            isOfflineEngineActive
                .onEach { nowOffline ->
                    if (nowOffline != prevOffline) {
                        prevOffline = nowOffline
                        val port = offlinePort ?: return@onEach
                        if (nowOffline) {
                            // VoiceSessionCoordinator.fallbackToMesh() owns atomic mic/VOX/deafen handoff;
                            // only forward an online route if AudioDeviceRouter actually reached ACTIVE or user selected one.
                            val device = if (audioDeviceRouter.routerState.value == RouterState.ACTIVE) {
                                audioDeviceRouter.activeDevice.value
                            } else {
                                lastKnownOnlineAudioDevice
                            }
                            if (device != null && device !is AudioDevice.Unknown) {
                                port.setAudioRoute(mapOnlineAudioDeviceToMeshRoute(device))
                            }
                            syncSettingsToOfflinePort()
                        } else {
                            // VoiceSessionCoordinator.recoverToLiveKit() owns restoring userMuted and deafened;
                            // keep online VOX enabled in sync without racing/overwriting userMuted or deafen.
                            voxEngine.setVoxEnabled(port.voxEnabled.value)
                            _onlineVoxEnabled.value = port.voxEnabled.value
                        }
                    }
                }
                .launchIn(viewModelScope)
        }

        combine(
            liveKitManager.connectionState,
            liveKitManager.participants,
            activeRideRepository.state
        ) { conn, parts, ride ->
            Triple(conn, parts.size, ride)
        }
            .onEach { (conn, _, ride) ->
                val route = ride?.route
                if (conn == ConnectionState.CONNECTED && ride?.isHost == true && route != null && route.hasAnyRouteInfo) {
                    liveKitManager.publishConvoyRoute(route)
                }
            }
            .launchIn(viewModelScope)

        // A late join changes the index of every member sorted after that rider. Refresh only
        // when identities change, never on speaker activity or while the mesh owns the call.
        if (offlinePort != null) viewModelScope.launch {
            combine(liveKitManager.connectionState, liveKitManager.participants,
                activeRideRepository.state, isOfflineEngineActive) { conn, people, ride, offline ->
                if (conn != ConnectionState.CONNECTED || offline || ride?.phase != ActiveRideRepository.Phase.LIVE ||
                    ride.meshConfig?.optOut == true || ride.meshConfig?.offlineMeshEnabled == false) null
                else ride.roomId to people.filterNot { it.isGhost }.map { it.identity }.toSet()
            }.distinctUntilChanged().collectLatest { online ->
                val roomId = online?.first ?: return@collectLatest
                for (waitMs in listOf(500L, 2000L, 5000L)) {
                    kotlinx.coroutines.delay(waitMs)
                    try {
                        val refreshed = activeRideRepository.refreshLiveRoster(roomId) {
                            !isOfflineEngineActive.value && liveKitManager.connectionState.value == ConnectionState.CONNECTED
                        }
                        if (refreshed) break
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Keep the last verified snapshot if status is temporarily unavailable.
                    }
                }
            }
        }

        networkResilienceManager.networkHealth
            .onEach { health ->
                locationService.setNetworkDegraded(health == NetworkHealth.DEGRADED)
                if (health == NetworkHealth.CONNECTED) {
                    liveKitManager.onNetworkRestored()
                }
            }
            .launchIn(viewModelScope)

        liveKitManager.connectionState
            .onEach { connState ->
                if (connState == ConnectionState.CONNECTED) return@onEach
                val ride = activeRideRepository.state.value ?: return@onEach
                val active = ride.roomId.ifBlank { ride.displayName }
                if (!ride.isHost && active.isNotBlank() && !liveKitManager.convoyEnded.value) {
                    try {
                        val res = apiService.getLobbyStatus(active)
                        if (activeRideRepository.state.value?.roomId != ride.roomId ||
                            liveKitManager.connectionState.value == ConnectionState.CONNECTED) return@onEach
                        if (res.code() == 404 || res.code() == 410) {
                            liveKitManager.signalConvoyEnded()
                            activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                        } else if (res.code() == 403) {
                            activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.REMOVED)
                            liveKitManager.disconnect()
                        }
                    } catch (_: Exception) {}
                }
            }
            .launchIn(viewModelScope)

        viewModelScope.launch {
            liveKitManager.roomFault.collect { fault ->
                when (fault) {
                    is com.ridervoice.state.RoomFault.ConfirmedRoomMismatch -> {
                        val msg = UiMessage(
                            title = "Room Mismatch",
                            message = "Unable to join convoy audio: room identity mismatch. Please re-join the ride.",
                            actionText = "Go home",
                            isFatal = true
                        )
                        _uiMessage.value = msg
                        _error.value = msg.message
                    }
                    is com.ridervoice.state.RoomFault.RemovedByHost -> {
                        val msg = UiMessage(
                            title = "Removed",
                            message = "You were removed from this convoy by the host.",
                            actionText = "Go home",
                            isFatal = true
                        )
                        _uiMessage.value = msg
                    }
                    is com.ridervoice.state.RoomFault.RoomEnded -> {
                        val msg = UiMessage(
                            title = "Ride Ended",
                            message = "The convoy ride has ended.",
                            actionText = "Go home",
                            isFatal = true
                        )
                        _uiMessage.value = msg
                    }
                    else -> {}
                }
            }
        }
    }

    private var isJoining = false

    private fun mapOnlineAudioDeviceToMeshRoute(device: AudioDevice): OfflineAudioRouteChoice = when (device) {
        is AudioDevice.BluetoothSco -> OfflineAudioRouteChoice.BLUETOOTH
        is AudioDevice.WiredHeadset, is AudioDevice.UsbAudio -> OfflineAudioRouteChoice.WIRED
        is AudioDevice.Earpiece -> OfflineAudioRouteChoice.EARPIECE
        is AudioDevice.Speakerphone, is AudioDevice.Unknown -> OfflineAudioRouteChoice.SPEAKER
    }

    private fun mapRouteStringToMeshRoute(routeType: String): OfflineAudioRouteChoice = when (routeType.uppercase()) {
        "BLUETOOTH" -> OfflineAudioRouteChoice.BLUETOOTH
        "WIRED" -> OfflineAudioRouteChoice.WIRED
        "EARPIECE" -> OfflineAudioRouteChoice.EARPIECE
        else -> OfflineAudioRouteChoice.SPEAKER
    }

    fun joinRoom(roomName: String, userName: String) {
        liveKitManager.resetConvoyEnded()
        val ride = activeRideRepository.state.value
        val effectiveRoomId = ride?.roomId?.takeIf { it.isNotBlank() } ?: roomName
        if (userName.isNotBlank()) {
            selfDisplayName = userName
            currentUserIdProvider()?.takeIf { it.isNotBlank() }?.let { knownDisplayNames[it] = userName }
            offlinePort?.updateLocalDisplayName(userName)
        }
        if (isJoining) return
        if (liveKitManager.connectionState.value == ConnectionState.CONNECTED) {
            if (liveKitManager.currentRoomId == effectiveRoomId) {
                return
            }
            // Connected to a different ride session! Disconnect first before proceeding.
            liveKitManager.disconnect()
        }
        isJoining = true
        _onlineParticipants.value = emptyList()

        applyAudioSettings()

        val micCb: (Boolean) -> Unit = { open ->
            if (voxEngine.isHardwarePttEnabled) {
                onPttPressed(open)
            }
        }
        micToggleCallback = micCb
        hardwarePTTManager.onMicToggleRequest = micCb

        val hwEnabledCb: (Boolean) -> Unit = { enabled ->
            if (enabled) {
                hardwarePTTManager.activateSession()
            } else {
                hardwarePTTManager.deactivateSession()
            }
        }
        hardwarePttEnabledCallback = hwEnabledCb
        voxEngine.onHardwarePttEnabledChanged = hwEnabledCb
        if (voxEngine.isHardwarePttEnabled) {
            hardwarePTTManager.activateSession()
        } else {
            hardwarePTTManager.deactivateSession()
        }

        viewModelScope.launch {
            _error.value = null
            _uiMessage.value = null
            try {
                val tokenResult = activeRideRepository.ensureFreshToken()
                val token = tokenResult.getOrThrow()
                val currentRide = activeRideRepository.state.value
                val effectiveUrl = currentRide?.livekitUrl?.takeIf { it.isNotBlank() } ?: Constants.LIVEKIT_URL

                if (currentRide?.diagnosticsEnabled == true) {
                    securePrefs.setNetworkDiagnosticsEnabled(true)
                }

                liveKitManager.connect(
                    url = effectiveUrl,
                    roomId = effectiveRoomId,
                    tokenProvider = {
                        activeRideRepository.ensureFreshToken().getOrThrow()
                    },
                    expectedLkRoomName = currentRide?.takeIf { it.roomId == effectiveRoomId }?.lkRoomName
                )
            } catch (e: Exception) {
                val msg = UiMessageMapper.map(500, fallback = "Connection error: ${e.message}")
                _uiMessage.value = msg
                _error.value = msg.message
            } finally {
                isJoining = false
            }
        }
    }

    fun onPttPressed(pressed: Boolean) {
        if (isOfflineEngineActive.value) {
            offlinePort?.setPttPressed(pressed)
        } else {
            liveKitManager.onPttPressed(pressed)
        }
    }

    fun toggleMute() {
        val port = offlinePort
        val wasDeafened = deafened.value
        if (wasDeafened) {
            // Tapping Mic while deafened un-deafens and unmutes immediately so Mic control always works.
            preDeafenUserMuted = false
            preDeafenOnlineHotMic = false
            preDeafenOfflineHotMic = false
            if (isOfflineEngineActive.value && port != null) {
                viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    port.setDeafened(false)
                }
                port.setUserMuted(false)
                if (!port.voxEnabled.value) {
                    port.setMicToggled(true)
                }
            } else {
                liveKitManager.setDeafened(false)
                liveKitManager.setUserMuted(false)
                if (!_onlineVoxEnabled.value) {
                    liveKitManager.onPttPressed(true)
                }
                if (port != null) {
                    viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        port.setDeafened(false)
                    }
                    port.setUserMuted(false)
                }
            }
            liveKitManager.announceMicState(muted = false, isDeafened = false)
            return
        }
        if (isOfflineEngineActive.value && port != null) {
            if (port.voxEnabled.value) {
                val nextMuted = !_offlineUserMuted.value
                port.setUserMuted(nextMuted)
                liveKitManager.announceMicState(muted = nextMuted, isDeafened = false)
            } else {
                val nextOpen = !port.micToggleOn.value
                port.setMicToggled(nextOpen)
                liveKitManager.announceMicState(muted = !nextOpen, isDeafened = false)
            }
        } else {
            if (_onlineVoxEnabled.value) {
                val nextMuted = !liveKitManager.isUserMuted.value
                liveKitManager.setUserMuted(nextMuted)
                liveKitManager.announceMicState(muted = nextMuted, isDeafened = false)
            } else {
                val nextOpen = !liveKitManager.isMicEnabled.value
                if (nextOpen) {
                    liveKitManager.setUserMuted(false)
                }
                liveKitManager.onPttPressed(nextOpen)
                liveKitManager.announceMicState(muted = !nextOpen, isDeafened = false)
            }
        }
    }

    private fun applyActiveEngineMute(muted: Boolean) {
        val port = offlinePort
        if (isOfflineEngineActive.value && port != null) {
            port.setUserMuted(muted)
        } else {
            liveKitManager.setUserMuted(muted)
        }
    }

    fun setDeafened(deafened: Boolean) {
        val port = offlinePort
        // Silent LiveKit probes must never override the mesh controls. On recovery the
        // online flag can clear before we restore the rider's pre-deafen mute choice.
        val currentlyDeafened = if (isOfflineEngineActive.value && port != null) port.deafened.value
            else liveKitManager.deafened.value || (!deafened && port?.deafened?.value == true)
        if (isOfflineEngineActive.value && port != null) {
            if (deafened && !currentlyDeafened) {
                preDeafenUserMuted = _offlineUserMuted.value
                preDeafenOfflineHotMic = port.micToggleOn.value
                preDeafenOnlineHotMic = false
                viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    port.setDeafened(true)
                    if (!port.userMuted.value) port.setUserMuted(true)
                }
                if (!port.voxEnabled.value && preDeafenOfflineHotMic) {
                    port.setMicToggled(false)
                }
            } else if (!deafened && currentlyDeafened) {
                val restoreOfflineHotMic = preDeafenOfflineHotMic
                preDeafenOfflineHotMic = false
                preDeafenOnlineHotMic = false
                viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    port.setDeafened(false)
                    port.setUserMuted(preDeafenUserMuted)
                }
                if (!port.voxEnabled.value && restoreOfflineHotMic) {
                    port.setMicToggled(true)
                }
            }
        } else {
            if (deafened && !currentlyDeafened) {
                preDeafenUserMuted = liveKitManager.isUserMuted.value
                preDeafenOnlineHotMic = !_onlineVoxEnabled.value && liveKitManager.isMicEnabled.value
                preDeafenOfflineHotMic = false
                if (preDeafenOnlineHotMic) {
                    liveKitManager.onPttPressed(false)
                }
                liveKitManager.setDeafened(true)
                applyActiveEngineMute(true)
            } else if (!deafened && currentlyDeafened) {
                val restoreOnlineHotMic = preDeafenOnlineHotMic
                preDeafenOnlineHotMic = false
                preDeafenOfflineHotMic = false
                liveKitManager.setDeafened(false)
                applyActiveEngineMute(preDeafenUserMuted)
                if (port?.deafened?.value == true) {
                    viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                        port.setDeafened(false)
                    }
                }
                if (!_onlineVoxEnabled.value && restoreOnlineHotMic) {
                    liveKitManager.onPttPressed(true)
                }
            }
        }
    }

    private fun syncSettingsToOfflinePort(pushVoxEnabled: Boolean = false) {
        val sensitivity = when (securePrefs.getString("settings_vox_sensitivity", "Medium")) {
            "Low" -> 0.2f
            "High" -> 0.8f
            else -> 0.5f
        }
        val openMic = securePrefs.getBoolean("settings_open_mic", true)
        val hybridVoxEnabled = securePrefs.getBoolean("settings_hybrid_vox", true)
        val hardwarePttEnabled = securePrefs.getBoolean("settings_hardware_ptt", true)
        val noiseCancellationEnabled = securePrefs.getBoolean("settings_noise_cancellation", true)
        val noiseFilterLevel = com.ridervoice.audio.NoiseFilterLevel.fromPreference(
            securePrefs.getString("settings_noise_filter_level", "Medium")
        )
        _onlineVoxEnabled.value = openMic
        liveKitManager.disableAutoGainForVox = openMic
        liveKitManager.noiseSuppressionEnabled = noiseCancellationEnabled
        liveKitManager.noiseFilterLevel = noiseFilterLevel
        offlinePort?.setVoxSensitivity(sensitivity)
        offlinePort?.setHybridVoxMode(hybridVoxEnabled)
        offlinePort?.setHardwarePttEnabled(hardwarePttEnabled)
        offlinePort?.setNoiseCancellationEnabled(noiseCancellationEnabled)
        if (pushVoxEnabled) {
            if (openMic) {
                liveKitManager.onPttPressed(false)
                offlinePort?.setMicToggled(false)
            }
            voxEngine.setVoxEnabled(openMic)
            offlinePort?.setVoxEnabled(openMic)
        }
    }

    private fun applyAudioSettings() {
        val sensitivity = when (securePrefs.getString("settings_vox_sensitivity", "Medium")) {
            "Low" -> 0.2f
            "High" -> 0.8f
            else -> 0.5f
        }
        val openMic = securePrefs.getBoolean("settings_open_mic", true)
        val noiseCancellationEnabled = securePrefs.getBoolean("settings_noise_cancellation", true)
        val hardwarePttEnabled = securePrefs.getBoolean("settings_hardware_ptt", true)
        val hybridVoxEnabled = securePrefs.getBoolean("settings_hybrid_vox", true)
        val noiseFilterLevel = com.ridervoice.audio.NoiseFilterLevel.fromPreference(
            securePrefs.getString("settings_noise_filter_level", "Medium")
        )
        if (audioSettingsApplier != null) {
            audioSettingsApplier.applyAll()
            _onlineVoxEnabled.value = openMic
            liveKitManager.disableAutoGainForVox = openMic
            liveKitManager.noiseFilterLevel = noiseFilterLevel
            offlinePort?.setVoxSensitivity(sensitivity)
            offlinePort?.setVoxEnabled(openMic)
            offlinePort?.setHybridVoxMode(hybridVoxEnabled)
            offlinePort?.setHardwarePttEnabled(hardwarePttEnabled)
            offlinePort?.setNoiseCancellationEnabled(noiseCancellationEnabled)
            return
        }
        voxEngine.setSensitivity(sensitivity)
        voxEngine.setVoxEnabled(openMic)
        _onlineVoxEnabled.value = openMic
        liveKitManager.disableAutoGainForVox = openMic
        liveKitManager.noiseFilterLevel = noiseFilterLevel
        offlinePort?.setVoxSensitivity(sensitivity)
        offlinePort?.setVoxEnabled(openMic)
        offlinePort?.setHybridVoxMode(hybridVoxEnabled)
        offlinePort?.setHardwarePttEnabled(hardwarePttEnabled)
        offlinePort?.setNoiseCancellationEnabled(noiseCancellationEnabled)
        liveKitManager.noiseSuppressionEnabled = noiseCancellationEnabled
        voxEngine.setHardwarePttEnabled(hardwarePttEnabled)
        voxEngine.setHybridVoxMode(hybridVoxEnabled)
    }

    fun setVoxSensitivity(sensitivity: Float) {
        voxEngine.setSensitivity(sensitivity)
        offlinePort?.setVoxSensitivity(sensitivity)
    }

    fun setVoxEnabled(enabled: Boolean) {
        if (enabled) {
            liveKitManager.onPttPressed(false)
            offlinePort?.setMicToggled(false)
        }
        voxEngine.setVoxEnabled(enabled)
        _onlineVoxEnabled.value = enabled
        liveKitManager.disableAutoGainForVox = enabled
        offlinePort?.setVoxEnabled(enabled)
    }

    fun rescanAudioDevices() {
        if (isOfflineEngineActive.value) {
            val port = offlinePort ?: return
            viewModelScope.launch {
                port.setAudioRoute(port.audioRoute.value)
            }
            return
        }
        audioDeviceRouter.reEvaluatePriority()
    }

    fun setAudioRoute(routeType: String) {
        val normalized = routeType.uppercase()
        if (isOfflineEngineActive.value) {
            val port = offlinePort ?: return
            viewModelScope.launch {
                val target = if (normalized == "AUTO") {
                    port.audioRoute.value
                } else {
                    mapRouteStringToMeshRoute(normalized)
                }
                port.setAudioRoute(target)
            }
            return
        }

        lastKnownOnlineAudioDevice = when (normalized) {
            "AUTO" -> audioDeviceRouter.activeDevice.value
            "BLUETOOTH" -> AudioDevice.BluetoothSco("Bluetooth headset")
            "WIRED" -> AudioDevice.WiredHeadset
            "EARPIECE" -> AudioDevice.Earpiece
            else -> AudioDevice.Speakerphone
        }
        if (normalized == "AUTO") {
            audioDeviceRouter.clearManualOverride()
            audioDeviceRouter.reEvaluatePriority()
        } else {
            audioDeviceRouter.setAudioRoute(normalized)
        }
    }

    fun clearError() {
        _error.value = null
        _uiMessage.value = null
    }

    fun setError(msg: String) {
        _error.value = msg
        _uiMessage.value = UiMessageMapper.map(400, fallback = msg)
    }

    fun isDiagnosticsConsentShown(): Boolean = securePrefs.isDiagnosticsConsentShown()

    fun setDiagnosticsConsentChoice(share: Boolean) {
        securePrefs.setDiagnosticsConsentShown(true)
        securePrefs.setShareDiagnosticsWhenHostEnabled(share)
    }

    fun endRideForEveryone(roomName: String, onComplete: () -> Unit) {
        if (isOfflineEngineActive.value) {
            leaveRoom(roomName, clearReason = com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
            onComplete()
            return
        }
        viewModelScope.launch {
            try {
                val res = apiService.endRideForEveryone(roomName)
                if (res.isSuccessful) {
                    try {
                        liveKitManager.broadcastConvoyEnded(roomName)
                    } catch (e: Exception) {
                        android.util.Log.w("RoomViewModel", "Failed to broadcast convoy ended: ${e.message}")
                    }
                    networkDiagnosticsCollector.stopSession()
                    leaveRoom(roomName, clearReason = com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                    onComplete()
                } else {
                    val errorBody = res.errorBody()?.string()
                    val uiMsg = UiMessageMapper.map(
                        httpCode = res.code(),
                        errorCode = errorBody,
                        fallback = "Failed to end ride: ${res.message()}"
                    )
                    _uiMessage.value = uiMsg
                    _error.value = uiMsg.message
                }
            } catch (e: Exception) {
                android.util.Log.e("RoomViewModel", "Failed to end ride on server: ${e.message}")
                if (isOfflineEngineActive.value || liveKitManager.connectionState.value != ConnectionState.CONNECTED) {
                    leaveRoom(roomName, clearReason = com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                    onComplete()
                    return@launch
                }
                val uiMsg = UiMessageMapper.map(
                    httpCode = 500,
                    fallback = "Failed to end ride: ${e.message}"
                )
                _uiMessage.value = uiMsg
                _error.value = uiMsg.message
            }
        }
    }

    fun transferHostAndLeave(roomName: String, newHostId: String, onComplete: () -> Unit) {
        if (isOfflineEngineActive.value) {
            leaveRoom(roomName)
            onComplete()
            return
        }
        viewModelScope.launch {
            try {
                val res = apiService.transferHost(roomName, com.ridervoice.models.TransferHostRequest(newHostId))
                if (res.isSuccessful) {
                    leaveRoom(roomName)
                    onComplete()
                } else {
                    val msg = UiMessageMapper.map(res.code(), res.errorBody()?.string(), fallback = "Failed to transfer host")
                    _uiMessage.value = msg
                    _error.value = msg.message
                }
            } catch (e: Exception) {
                android.util.Log.e("RoomViewModel", "Failed to transfer host on server: ${e.message}")
                if (isOfflineEngineActive.value || liveKitManager.connectionState.value != ConnectionState.CONNECTED) {
                    leaveRoom(roomName)
                    onComplete()
                    return@launch
                }
                val msg = UiMessageMapper.map(500, fallback = "Failed to transfer host: ${e.message}")
                _uiMessage.value = msg
                _error.value = msg.message
            }
        }
    }

    fun leaveRoom(
        roomName: String? = null,
        clearReason: com.ridervoice.state.ActiveRideRepository.ClearReason = com.ridervoice.state.ActiveRideRepository.ClearReason.LEFT
    ) {
        val targetRoom = roomName ?: activeRideRepository.state.value?.roomId ?: activeRideRepository.state.value?.displayName
        // Run leaveLobby in the application scope so navigating away from RoomScreen
        // (which immediately cancels viewModelScope) never aborts the backend leave call.
        activeRideRepository.clear(clearReason)
        val departure = appLeaveScope.launch {
            try {
                networkDiagnosticsCollector.stopSession()
            } catch (e: Exception) {
                android.util.Log.w("RoomViewModel", "Failed to stop diagnostic collector: ${e.message}")
            }
            if (!targetRoom.isNullOrBlank()) {
                try {
                    apiService.leaveLobby(targetRoom)
                } catch (e: Exception) {
                    android.util.Log.w("RoomViewModel", "Failed to call leaveLobby: ${e.message}")
                }
            }
        }
        activeRideRepository.trackDeparture(departure)
        cleanup()
        liveKitManager.disconnect()
    }

    private var hardwarePttEnabledCallback: ((Boolean) -> Unit)? = null
    private var micToggleCallback: ((Boolean) -> Unit)? = null

    private fun detachHardwarePttCallbacks() {
        val hwCb = hardwarePttEnabledCallback
        val detachedHw = hwCb != null && voxEngine.onHardwarePttEnabledChanged === hwCb
        if (detachedHw) {
            voxEngine.onHardwarePttEnabledChanged = null
        }
        hardwarePttEnabledCallback = null
        val mCb = micToggleCallback
        val detachedMic = mCb != null && hardwarePTTManager.onMicToggleRequest === mCb
        if (detachedMic) {
            hardwarePTTManager.onMicToggleRequest = null
        }
        micToggleCallback = null
        // Only deactivate MediaSession if this RoomViewModel still owned it (never tear down a newer RoomViewModel or MeshVoxBridge)
        if ((detachedMic || detachedHw) && hardwarePTTManager.onMicToggleRequest == null) {
            hardwarePTTManager.deactivateSession()
        }
    }

    override fun onCleared() {
        super.onCleared()
        securePrefs.unregisterListener(offlinePrefListener)
        cancelAllGhostExpiryJobs()
        detachHardwarePttCallbacks()
    }

    private fun cleanup() {
        cancelAllGhostExpiryJobs()
        _onlineParticipants.value = emptyList()
        knownDisplayNames.clear()
        selfDisplayName = null
        detachHardwarePttCallbacks()
    }
}
