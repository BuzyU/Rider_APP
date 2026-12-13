package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.models.LobbyStatus
import com.ridervoice.models.RideSession
import com.ridervoice.models.TransferHostRequest
import com.ridervoice.network.ApiService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed class LobbyLoadState {
    object Loading : LobbyLoadState()
    data class Ready(val status: LobbyStatus) : LobbyLoadState()
    data class Retrying(val attempt: Int, val maxAttempts: Int = 5, val message: String? = null) : LobbyLoadState()
    data class Failed(
        val reason: String,
        val isRetryable: Boolean = true,
        val isSchemaDegraded: Boolean = false,
        val requestId: String? = null
    ) : LobbyLoadState()
    data class Terminal(val terminal: LobbyViewModel.Terminal) : LobbyLoadState()
}

@HiltViewModel
class LobbyViewModel @Inject constructor(
    private val apiService: ApiService,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository,
    private val sessionHolder: com.ridervoice.mesh.session.OfflineSessionHolder = com.ridervoice.mesh.session.OfflineSessionHolder(),
    private val configCoordinator: com.ridervoice.mesh.offline.OfflineConfigCoordinator = com.ridervoice.mesh.offline.OfflineConfigCoordinator(sessionHolder = sessionHolder),
    private val wifiAwareLinkController: com.ridervoice.mesh.link.aware.WifiAwareLinkController = com.ridervoice.mesh.link.aware.NoOpWifiAwareLinkController,
    private val bleChainLinkController: com.ridervoice.mesh.link.ble.BleChainLinkController = com.ridervoice.mesh.link.ble.NoOpBleChainLinkController
) : ViewModel() {

    internal var kdfDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default

    val offlineConfigState = configCoordinator.state
    val wifiAwareStatus: StateFlow<com.ridervoice.mesh.link.aware.WifiAwareStatus> = wifiAwareLinkController.status
    val wifiAwareActivePeerCount: StateFlow<Int> = wifiAwareLinkController.activePeerCount
    val bleChainStatus: StateFlow<com.ridervoice.mesh.link.ble.BleChainStatus> = bleChainLinkController.status
    val bleActivePeerCount: StateFlow<Int> = bleChainLinkController.activePeerCount
    private val _activeOfflineTransportMode = MutableStateFlow(com.ridervoice.mesh.link.ActiveOfflineTransportMode.MANUAL_OR_NONE)
    val activeOfflineTransportMode: StateFlow<com.ridervoice.mesh.link.ActiveOfflineTransportMode> = _activeOfflineTransportMode.asStateFlow()
    private var lastKnownBackupCode: String? = null

    private val _loadState = MutableStateFlow<LobbyLoadState>(LobbyLoadState.Loading)
    val loadState: StateFlow<LobbyLoadState> = _loadState.asStateFlow()

    private val _lobbyStatus = MutableStateFlow<LobbyStatus?>(null)
    val lobbyStatus: StateFlow<LobbyStatus?> = _lobbyStatus.asStateFlow()

    val activeRideState = activeRideRepository.state

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _uiMessage = MutableStateFlow<com.ridervoice.ui.components.UiMessage?>(null)
    val uiMessage: StateFlow<com.ridervoice.ui.components.UiMessage?> = _uiMessage.asStateFlow()

    /** Why polling stopped for good, or null while the room is still live/pollable (H3). */
    enum class Terminal { ENDED, REMOVED, NOT_FOUND }

    private val _terminal = MutableStateFlow<Terminal?>(null)
    val terminal: StateFlow<Terminal?> = _terminal.asStateFlow()

    private var pollingJob: Job? = null
    private var configObserverJob: Job? = null
    private var awareObserverJob: Job? = null
    internal var fallbackUserIdProvider: () -> String? = {
        try {
            com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid
        } catch (_: Exception) {
            null
        }
    }

    private fun isMeshCapableStatus(status: String?): Boolean =
        status == null || status in setOf("READY", "CONFIGURING", "CHECKING", "PROVISIONING", "NOT_STARTED", "NEEDS_PERMISSION")

    internal fun buildConvoyMembershipSnapshot(
        status: LobbyStatus?,
        localUserId: String? = fallbackUserIdProvider(),
        localOptOut: Boolean = activeRideRepository.state.value?.meshConfig?.optOut == true
    ): com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot? {
        val roomId = status?.roomId?.takeIf { it.isNotBlank() }
            ?: activeRideRepository.state.value?.roomId?.takeIf { it.isNotBlank() }
            ?: return null
        val sessionUuid = com.ridervoice.mesh.convoy.ConvoyHash.stableSessionUuid(roomId)
        val roomOfflineEnabled = status?.offlineMeshEnabled
            ?: (activeRideRepository.state.value?.meshConfig?.offlineMeshEnabled != false)
        val isLocalHost = status?.isHost ?: (activeRideRepository.state.value?.isHost == true)
        val seen = HashSet<String>()
        val rawMembers = ArrayList<com.ridervoice.mesh.convoy.ConvoyMember>()

        val hostId = status?.host?.id?.takeIf { it.isNotBlank() } ?: localUserId?.takeIf { isLocalHost && it.isNotBlank() }
        if (!hostId.isNullOrBlank() && seen.add(hostId)) {
            val hostOfflineStatus = if (isLocalHost) {
                configCoordinator.state.value.status
                    .takeIf { it != com.ridervoice.mesh.offline.OfflineConfigStatus.NOT_STARTED }
                    ?.wireName ?: status?.host?.offlineConfigStatus
            } else {
                status?.host?.offlineConfigStatus
            }
            val hostCapable = isMeshCapableStatus(hostOfflineStatus)
            val hostRole = if (roomOfflineEnabled && !(isLocalHost && localOptOut) && hostCapable) {
                com.ridervoice.mesh.convoy.MemberRole.MESH_PARTICIPANT
            } else {
                com.ridervoice.mesh.convoy.MemberRole.NON_MESH_PARTICIPANT
            }
            rawMembers.add(com.ridervoice.mesh.convoy.ConvoyMember(hostId, hostRole))
        }

        status?.invites
            ?.filter { it.status == "ACCEPTED" }
            ?.forEach { inv ->
                val uid = inv.invitee.id
                if (uid.isNotBlank() && seen.add(uid)) {
                    val isSelf = localUserId != null && uid == localUserId
                    val effectiveGuestStatus = if (isSelf) {
                        configCoordinator.state.value.status
                            .takeIf { it != com.ridervoice.mesh.offline.OfflineConfigStatus.NOT_STARTED }
                            ?.wireName ?: inv.offlineConfigStatus
                    } else {
                        inv.offlineConfigStatus
                    }
                    val isReady = if (isSelf && localOptOut) {
                        false
                    } else {
                        isMeshCapableStatus(effectiveGuestStatus)
                    }
                    val role = if (roomOfflineEnabled && isReady) {
                        com.ridervoice.mesh.convoy.MemberRole.MESH_PARTICIPANT
                    } else {
                        com.ridervoice.mesh.convoy.MemberRole.NON_MESH_PARTICIPANT
                    }
                    rawMembers.add(com.ridervoice.mesh.convoy.ConvoyMember(uid, role))
                }
            }

        if (rawMembers.isEmpty()) return null
        return com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot.create(sessionUuid, rawMembers)
    }

    private fun syncConvoyMembershipSnapshot(status: LobbyStatus?) {
        val snap = buildConvoyMembershipSnapshot(status)
        if (snap != null) {
            activeRideRepository.setConvoyMembershipSnapshot(snap)
        }
    }

    private fun syncLiveMeshGateMirror() {
        val ride = activeRideRepository.state.value ?: return
        val cfg = ride.meshConfig ?: com.ridervoice.mesh.RoomMeshConfig.DEFAULT
        com.ridervoice.mesh.OfflineMeshGate.syncMirror(
            com.ridervoice.mesh.RoomMeshMirrorSnapshot(
                isLive = ride.phase == com.ridervoice.state.ActiveRideRepository.Phase.LIVE,
                offlineMeshEnabled = cfg.offlineMeshEnabled,
                optOut = cfg.optOut,
                automaticFallbackEnabled = cfg.automaticFallbackEnabled,
                warmStandbyEnabled = cfg.warmStandbyEnabled
            )
        )
    }

    private fun syncChainForLobby(
        offlineEnabled: Boolean = _lobbyStatus.value?.offlineMeshEnabled
            ?: (activeRideRepository.state.value?.meshConfig?.offlineMeshEnabled != false)
    ) {
        val ride = activeRideRepository.state.value
        val optOut = ride?.meshConfig?.optOut == true
        val cfgState = configCoordinator.state.value
        val autoSupported = cfgState.linkLevel.supportsAutoLink
        val session = sessionHolder.backup.value
        if (com.ridervoice.mesh.OfflineMeshGate.isBuildGateOpen() &&
            offlineEnabled &&
            !optOut &&
            autoSupported &&
            session != null
        ) {
            val snap = ride?.convoyMembershipSnapshot ?: buildConvoyMembershipSnapshot(_lobbyStatus.value)
            val localUid = fallbackUserIdProvider()?.takeIf { it.isNotBlank() } ?: "local"
            val awareSt = wifiAwareLinkController.status.value
            val awareDisc = wifiAwareLinkController.discoveredPeerCount.value
            val awareAct = wifiAwareLinkController.activePeerCount.value
            val bleSupported = cfgState.bleChainSupported ||
                bleChainLinkController.isBleSupported.value ||
                bleChainLinkController.status.value !in setOf(
                    com.ridervoice.mesh.link.ble.BleChainStatus.UNSUPPORTED,
                    com.ridervoice.mesh.link.ble.BleChainStatus.MISSING_PERMISSION
                )

            val mode = com.ridervoice.mesh.link.OfflineLinkOrchestrator.decide(
                com.ridervoice.mesh.link.OfflineLinkOrchestrator.Input(
                    linkLevel = cfgState.linkLevel,
                    awareStatus = awareSt,
                    bleSupported = bleSupported,
                    bleAdapterEnabled = bleChainLinkController.isBluetoothAdapterEnabled(),
                    awareActivePeers = awareAct,
                    awareDiscoveredPeers = awareDisc
                )
            )
            _activeOfflineTransportMode.value = mode

            val participants = if (snap != null && !snap.isMeshCapExceeded) {
                snap.meshParticipants
            } else {
                listOf(localUid)
            }

            val keepAwareAlive = (cfgState.linkLevel == com.ridervoice.mesh.offline.RiderLinkLevel.AUTO_AWARE_BLE_CHAIN ||
                cfgState.linkLevel == com.ridervoice.mesh.offline.RiderLinkLevel.AUTO_AWARE_CHAIN) &&
                awareSt !in setOf(
                    com.ridervoice.mesh.link.aware.WifiAwareStatus.UNSUPPORTED,
                    com.ridervoice.mesh.link.aware.WifiAwareStatus.MISSING_PERMISSION
                )
            if (keepAwareAlive) {
                wifiAwareLinkController.ensureActive(
                    session = session,
                    runtimeContext = com.ridervoice.mesh.link.aware.AwareRuntimeContext(
                        localMemberId = localUid,
                        meshParticipants = participants,
                        plannedChain = participants,
                        isLiveOfflineVoice = false,
                        p2pFallbackReady = false,
                        expectUdpTraffic = false
                    )
                )
            } else {
                wifiAwareLinkController.pauseForFallback()
            }

            val bleSt = bleChainLinkController.status.value
            val keepBleAlive = (cfgState.linkLevel == com.ridervoice.mesh.offline.RiderLinkLevel.AUTO_AWARE_BLE_CHAIN ||
                cfgState.linkLevel == com.ridervoice.mesh.offline.RiderLinkLevel.AUTO_BLE_CHAIN) &&
                bleSupported &&
                bleSt !in setOf(
                    com.ridervoice.mesh.link.ble.BleChainStatus.UNSUPPORTED,
                    com.ridervoice.mesh.link.ble.BleChainStatus.MISSING_PERMISSION
                )
            if (keepBleAlive) {
                val awareUsable = keepAwareAlive && awareSt in setOf(
                    com.ridervoice.mesh.link.aware.WifiAwareStatus.ATTACHING,
                    com.ridervoice.mesh.link.aware.WifiAwareStatus.DISCOVERING,
                    com.ridervoice.mesh.link.aware.WifiAwareStatus.ACTIVE_CHAIN
                )
                bleChainLinkController.ensureActive(
                    session = session,
                    runtimeContext = com.ridervoice.mesh.link.ble.BleRuntimeContext(
                        localMemberId = localUid,
                        meshParticipants = participants,
                        plannedChain = participants,
                        isWifiAwareSupported = awareUsable,
                        activeAwarePeerTags = wifiAwareLinkController.activePeerMemberTags.value,
                        isLiveOfflineVoice = false
                    )
                )
            } else {
                bleChainLinkController.stop()
            }
        } else if (!offlineEnabled || optOut || !autoSupported) {
            _activeOfflineTransportMode.value = com.ridervoice.mesh.link.ActiveOfflineTransportMode.MANUAL_OR_NONE
            wifiAwareLinkController.stop()
            bleChainLinkController.stop()
        }
    }

    fun retryChainLink() {
        if (configCoordinator.state.value.status == com.ridervoice.mesh.offline.OfflineConfigStatus.NEEDS_PERMISSION) {
            configCoordinator.retryStep(
                viewModelScope,
                com.ridervoice.mesh.offline.OfflineConfigStep.PERMISSIONS,
                lastKnownBackupCode
            )
        }
        syncChainForLobby()
    }

    private fun computeBackoff(attempt: Int): Long {
        return when (attempt) {
            1 -> 2000L
            2 -> 4000L
            3 -> 8000L
            else -> 15000L
        }
    }

    fun startPolling(roomName: String) {
        val currentRide = activeRideRepository.state.value
        if (currentRide != null && currentRide.roomId != roomName && currentRide.displayName != roomName) {
            // Room switch: purge prior room's offline session per WP-129 / FX-04
            sessionHolder.clearAll()
            configCoordinator.reset()
            activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.LEFT)
        }
        pollingJob?.cancel()
        configObserverJob?.cancel()
        awareObserverJob?.cancel()
        awareObserverJob = viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                wifiAwareLinkController.status,
                wifiAwareLinkController.activePeerCount,
                bleChainLinkController.status,
                bleChainLinkController.activePeerCount
            ) { aSt, aCnt, bSt, bCnt -> listOf(aSt, aCnt, bSt, bCnt) }.collect {
                if (_lobbyStatus.value != null || activeRideRepository.state.value != null) {
                    syncChainForLobby()
                }
            }
        }
        configObserverJob = viewModelScope.launch {
            var lastReportedStatus: String? = null
            configCoordinator.state.collect { cfgState ->
                val current = activeRideRepository.state.value?.meshConfig ?: com.ridervoice.mesh.RoomMeshConfig.DEFAULT
                activeRideRepository.setMeshConfig(
                    current.copy(
                        configCompleted = cfgState.isReady,
                        status = cfgState.status,
                        stepResults = cfgState.stepResults,
                        optOut = cfgState.optOut,
                        linkLevel = cfgState.linkLevel,
                        wifiAwareSupported = cfgState.wifiAwareSupported,
                        bleChainSupported = cfgState.bleChainSupported
                    )
                )
                syncConvoyMembershipSnapshot(_lobbyStatus.value)
                if (!cfgState.optOut) {
                    syncChainForLobby()
                } else {
                    wifiAwareLinkController.stop()
                    bleChainLinkController.stop()
                }

                val wireStatus = cfgState.status.wireName
                if (wireStatus != lastReportedStatus) {
                    lastReportedStatus = wireStatus
                    val currentRoom = _lobbyStatus.value?.convoyName ?: activeRideRepository.state.value?.roomId
                    if (!currentRoom.isNullOrBlank()) {
                        launch {
                            try {
                                apiService.reportOfflineConfig(
                                    currentRoom,
                                    com.ridervoice.models.OfflineConfigRequest(wireStatus)
                                )
                            } catch (_: Exception) {
                                // D15: Graceful fallback if backend does not support endpoint (404/405)
                            }
                        }
                    }
                }
            }
        }
        pollingJob = viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            var consecutiveErrors = 0
            var authRefreshedOnce = false
            var reportedConfigStatus: String? = null
            if (_lobbyStatus.value == null) {
                _loadState.value = LobbyLoadState.Loading
            }

            while (isActive) {
                var delayMs = 3000L
                try {
                    com.ridervoice.diagnostics.PowerProbe.recordPoll()
                    val response = apiService.getLobbyStatus(roomName)
                    val body = response.body()
                    if (response.isSuccessful && body != null) {
                        consecutiveErrors = 0
                        _lobbyStatus.value = body
                        _loadState.value = LobbyLoadState.Ready(body)
                        _error.value = null

                        val resolvedRoomId = body.roomId ?: roomName
                        val statusBackupCode = body.offlineBackupCode
                        lastKnownBackupCode = statusBackupCode
                        val hostMeshEnabled = body.offlineMeshEnabled
                        val normalizedStatusCode = statusBackupCode?.let { com.ridervoice.mesh.session.OfflineSession.normalize(it) }
                        if (normalizedStatusCode != null) {
                            kotlinx.coroutines.withContext(kdfDispatcher) {
                                sessionHolder.provisionFromBackupCode(normalizedStatusCode, roomId = resolvedRoomId)
                            }
                        }

                        if (activeRideRepository.state.value?.meshConfig == null) {
                            activeRideRepository.setMeshConfig(
                                com.ridervoice.mesh.RoomMeshConfig.DEFAULT.copy(
                                    offlineMeshEnabled = hostMeshEnabled
                                )
                            )
                        }

                        // Automatically execute real per-room offline configuration (D10 / FX-03)
                        val currentConfigStatus = configCoordinator.state.value.status
                        if (hostMeshEnabled && currentConfigStatus == com.ridervoice.mesh.offline.OfflineConfigStatus.NOT_STARTED) {
                            configCoordinator.startConfig(this, statusBackupCode, isHostMeshEnabled = true)
                        } else if (!hostMeshEnabled && currentConfigStatus != com.ridervoice.mesh.offline.OfflineConfigStatus.OPTED_OUT) {
                            configCoordinator.optOut()
                        } else if (hostMeshEnabled && !statusBackupCode.isNullOrBlank() && currentConfigStatus == com.ridervoice.mesh.offline.OfflineConfigStatus.PROVISIONING) {
                            configCoordinator.startConfig(this, statusBackupCode, isHostMeshEnabled = true)
                        }

                        val lobbyRoute = com.ridervoice.models.ConvoyRoute(
                            originName = body.origin,
                            destinationName = body.destination,
                            meetupPoint = body.meetupPoint,
                            estimatedDurationMin = body.estimatedDurationMin
                        ).takeIf { it.hasAnyRouteInfo }
                        activeRideRepository.enterLobby(
                            roomId = body.roomId ?: roomName,
                            name = body.convoyName ?: roomName,
                            isHost = body.isHost ?: false,
                            joinCode = body.joinCode,
                            route = lobbyRoute,
                            hostUserId = body.host?.id
                        )
                        syncConvoyMembershipSnapshot(body)
                        syncChainForLobby(offlineEnabled = hostMeshEnabled)

                        if (body.isRideStarted == true) {
                            // Provision token and offline backup secret BEFORE switching phase to LIVE
                            // so UI navigation out of Lobby does not cancel in-flight token fetch.
                            if (activeRideRepository.state.value?.token.isNullOrBlank()) {
                                try {
                                    val tokenRes = apiService.getJoinToken(
                                        com.ridervoice.models.JoinTokenRequest(
                                            roomName = if (body.roomId != null) null else body.convoyName,
                                            roomId = body.roomId
                                        )
                                    )
                                    val tb = tokenRes.body()
                                    if (tokenRes.isSuccessful && tb != null) {
                                        val rawCode = tb.offlineBackupCode ?: body.offlineBackupCode
                                        val targetRoom = tb.roomId ?: body.roomId ?: roomName
                                        val normCode = rawCode?.let { com.ridervoice.mesh.session.OfflineSession.normalize(it) }
                                        if (normCode != null) {
                                            kotlinx.coroutines.withContext(kdfDispatcher) {
                                                sessionHolder.provisionFromBackupCode(normCode, roomId = targetRoom)
                                            }
                                        }
                                        activeRideRepository.applyTokenPayload(
                                            com.ridervoice.models.TokenPayload(
                                                token = tb.token,
                                                livekitUrl = tb.livekitUrl,
                                                roomId = tb.roomId ?: body.roomId,
                                                roomName = tb.roomName ?: body.convoyName,
                                                lkRoomName = tb.lkRoomName ?: body.lkRoomName,
                                                offlineBackupCode = normCode ?: rawCode,
                                                diagnosticsEnabled = tb.diagnosticsEnabled,
                                                testNumber = tb.testNumber
                                            )
                                        )
                                    }
                                } catch (_: Exception) {}
                            }
                            activeRideRepository.goLive()
                            syncLiveMeshGateMirror()
                        }
                    } else {
                        val code = response.code()
                        when (code) {
                            410 -> {
                                wifiAwareLinkController.stop()
                                bleChainLinkController.stop()
                                activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
                                _terminal.value = Terminal.ENDED
                                _loadState.value = LobbyLoadState.Terminal(Terminal.ENDED)
                                val msg = com.ridervoice.ui.components.UiMessageMapper.map(410)
                                _uiMessage.value = msg
                                _error.value = msg.message
                                break
                            }
                            403 -> {
                                wifiAwareLinkController.stop()
                                bleChainLinkController.stop()
                                activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.REMOVED)
                                _terminal.value = Terminal.REMOVED
                                _loadState.value = LobbyLoadState.Terminal(Terminal.REMOVED)
                                val msg = com.ridervoice.ui.components.UiMessageMapper.map(403, "REMOVED_BY_HOST")
                                _uiMessage.value = msg
                                _error.value = msg.message
                                break
                            }
                            404 -> {
                                wifiAwareLinkController.stop()
                                bleChainLinkController.stop()
                                activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.NOT_FOUND)
                                _terminal.value = Terminal.NOT_FOUND
                                _loadState.value = LobbyLoadState.Terminal(Terminal.NOT_FOUND)
                                val msg = com.ridervoice.ui.components.UiMessageMapper.map(404)
                                _uiMessage.value = msg
                                _error.value = msg.message
                                break
                            }
                            401 -> {
                                if (!authRefreshedOnce) {
                                    authRefreshedOnce = true
                                    val refreshed = activeRideRepository.ensureFreshToken().isSuccess
                                    if (refreshed) {
                                        continue
                                    }
                                }
                                val msg = "Session expired. Please sign in again."
                                _error.value = msg
                                val reqId = response.headers()["X-Request-Id"]
                                _loadState.value = LobbyLoadState.Failed(msg, isRetryable = false, requestId = reqId)
                                break
                            }
                            429 -> {
                                consecutiveErrors++
                                val reqId = response.headers()["X-Request-Id"]
                                val retryAfterSec = response.headers()["Retry-After"]?.toLongOrNull() ?: 5L
                                delayMs = (retryAfterSec * 1000L).coerceAtLeast(2000L)
                                val msg = "Rate limited. Retrying..."
                                _error.value = msg
                                if (_lobbyStatus.value == null && consecutiveErrors >= 5) {
                                    _loadState.value = LobbyLoadState.Failed(msg, isRetryable = true, requestId = reqId)
                                } else if (_lobbyStatus.value == null) {
                                    _loadState.value = LobbyLoadState.Retrying(consecutiveErrors, 5, msg)
                                }
                            }
                            503 -> {
                                consecutiveErrors++
                                val headerReqId = response.headers()["X-Request-Id"]
                                val errStr = try { response.errorBody()?.string() ?: "" } catch (_: Exception) { "" }
                                val bodyReqId = try { org.json.JSONObject(errStr).optString("requestId", null) } catch (_: Exception) { null }
                                val reqId = headerReqId ?: bodyReqId
                                val isDegraded = errStr.contains("SCHEMA_DEGRADED") || errStr.contains("schema")
                                val reason = if (isDegraded) "Service is updating, try again shortly" else "Server temporarily unavailable"
                                _error.value = reason
                                delayMs = computeBackoff(consecutiveErrors)
                                val elapsed = System.currentTimeMillis() - startTime
                                if (_lobbyStatus.value == null && (consecutiveErrors >= 5 || elapsed >= 30000L)) {
                                    _loadState.value = LobbyLoadState.Failed(reason, isRetryable = true, isSchemaDegraded = isDegraded, requestId = reqId)
                                } else if (_lobbyStatus.value == null) {
                                    _loadState.value = LobbyLoadState.Retrying(consecutiveErrors, 5, reason)
                                }
                            }
                            else -> {
                                consecutiveErrors++
                                val headerReqId = response.headers()["X-Request-Id"]
                                val errStr = try { response.errorBody()?.string() ?: "" } catch (_: Exception) { "" }
                                val bodyReqId = try { org.json.JSONObject(errStr).optString("requestId", null) } catch (_: Exception) { null }
                                val reqId = headerReqId ?: bodyReqId
                                val reason = "Server error ($code)"
                                _error.value = reason
                                delayMs = computeBackoff(consecutiveErrors)
                                val elapsed = System.currentTimeMillis() - startTime
                                if (_lobbyStatus.value == null && (consecutiveErrors >= 5 || elapsed >= 30000L)) {
                                    _loadState.value = LobbyLoadState.Failed(reason, isRetryable = true, requestId = reqId)
                                } else if (_lobbyStatus.value == null) {
                                    _loadState.value = LobbyLoadState.Retrying(consecutiveErrors, 5, reason)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    consecutiveErrors++
                    val reason = e.localizedMessage ?: "Network connection issue"
                    val msg = com.ridervoice.ui.components.UiMessageMapper.map(500, fallback = reason)
                    _uiMessage.value = msg
                    _error.value = msg.message
                    delayMs = computeBackoff(consecutiveErrors)
                    val elapsed = System.currentTimeMillis() - startTime
                    if (_lobbyStatus.value == null && (consecutiveErrors >= 5 || elapsed >= 30000L)) {
                        _loadState.value = LobbyLoadState.Failed(reason, isRetryable = true)
                    } else if (_lobbyStatus.value == null) {
                        _loadState.value = LobbyLoadState.Retrying(consecutiveErrors, 5, reason)
                    }
                }
                delay(delayMs)
            }
        }
    }

    fun retryPolling(roomName: String) {
        _loadState.value = LobbyLoadState.Loading
        startPolling(roomName)
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
        configObserverJob?.cancel()
        configObserverJob = null
        awareObserverJob?.cancel()
        awareObserverJob = null
        configCoordinator.cancel()
    }

    private val _shareLink = MutableStateFlow<String?>(null)
    val shareLink: StateFlow<String?> = _shareLink.asStateFlow()

    private val _isGeneratingLink = MutableStateFlow(false)
    val isGeneratingLink: StateFlow<Boolean> = _isGeneratingLink.asStateFlow()

    private val _linkError = MutableStateFlow<String?>(null)
    val linkError: StateFlow<String?> = _linkError.asStateFlow()

    fun generateShareLink(roomName: String) {
        val safeRoom = roomName.ifBlank { "Ride" }
        viewModelScope.launch {
            _isGeneratingLink.value = true
            _linkError.value = null
            try {
                val res = apiService.generateShareLink(safeRoom)
                val body = res.body()
                if (res.isSuccessful && body != null) {
                    _shareLink.value = body.shareUrl?.takeIf { it.isNotBlank() }
                        ?: body.deepLink?.takeIf { it.isNotBlank() }
                } else {
                    _linkError.value = "Failed to generate link (${res.code()})"
                }
            } catch (e: Exception) {
                _linkError.value = e.localizedMessage ?: "Failed to generate link"
            } finally {
                _isGeneratingLink.value = false
            }
        }
    }

    fun removeRider(roomName: String, userId: String) {
        viewModelScope.launch {
            try {
                val res = apiService.removeRiderFromConvoy(roomName, userId)
                if (res.isSuccessful) {
                    val statusRes = apiService.getLobbyStatus(roomName)
                    if (statusRes.isSuccessful) {
                        _lobbyStatus.value = statusRes.body()
                    }
                } else {
                    _error.value = "Failed to remove rider"
                }
            } catch (e: Exception) {
                _error.value = e.localizedMessage ?: "Failed to remove rider"
            }
        }
    }

    fun endRide(roomName: String, onEnded: () -> Unit) {
        viewModelScope.launch {
            try {
                wifiAwareLinkController.stop()
                bleChainLinkController.stop()
                sessionHolder.clearAll()
                configCoordinator.reset()
                apiService.endRideForEveryone(roomName)
            } catch (e: Exception) {
                _error.value = e.localizedMessage ?: "Failed to end ride"
            }
            activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.ENDED_BY_HOST)
            onEnded()
        }
    }

    fun transferHost(roomName: String, newHostId: String, onSuccess: () -> Unit) {
        viewModelScope.launch {
            try {
                val res = apiService.transferHost(roomName, TransferHostRequest(newHostId))
                if (res.isSuccessful) {
                    onSuccess()
                } else {
                    _error.value = "Failed to transfer ride host"
                }
            } catch (e: Exception) {
                _error.value = e.localizedMessage ?: "Failed to transfer leadership"
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    fun toggleOfflineMesh(enabled: Boolean) {
        if (enabled) {
            activeRideRepository.setMeshConfig(
                com.ridervoice.mesh.RoomMeshConfig.DEFAULT.copy(
                    offlineMeshEnabled = true,
                    configCompleted = false
                )
            )
            configCoordinator.optIn(viewModelScope, lastKnownBackupCode)
        } else {
            wifiAwareLinkController.stop()
            bleChainLinkController.stop()
            activeRideRepository.setMeshConfig(com.ridervoice.mesh.RoomMeshConfig.DISABLED)
            configCoordinator.optOut()
        }
    }

    fun optOutOfOfflineMesh() {
        wifiAwareLinkController.stop()
        bleChainLinkController.stop()
        val current = activeRideRepository.state.value?.meshConfig ?: com.ridervoice.mesh.RoomMeshConfig.DEFAULT
        activeRideRepository.setMeshConfig(
            current.copy(
                optOut = true,
                status = com.ridervoice.mesh.offline.OfflineConfigStatus.OPTED_OUT
            )
        )
        configCoordinator.optOut()
    }

    fun optInToOfflineMesh() {
        val current = activeRideRepository.state.value?.meshConfig ?: com.ridervoice.mesh.RoomMeshConfig.DEFAULT
        activeRideRepository.setMeshConfig(
            current.copy(
                optOut = false,
                status = com.ridervoice.mesh.offline.OfflineConfigStatus.CHECKING
            )
        )
        configCoordinator.optIn(viewModelScope, lastKnownBackupCode)
    }

    fun retryOfflineStep(step: com.ridervoice.mesh.offline.OfflineConfigStep) {
        configCoordinator.retryStep(viewModelScope, step, lastKnownBackupCode)
    }

    fun toggleAutomaticFallback(enabled: Boolean) {
        val current = activeRideRepository.state.value?.meshConfig ?: return
        activeRideRepository.setMeshConfig(current.copy(automaticFallbackEnabled = enabled))
    }

    fun toggleWarmStandby(enabled: Boolean) {
        val current = activeRideRepository.state.value?.meshConfig ?: return
        activeRideRepository.setMeshConfig(current.copy(warmStandbyEnabled = enabled))
    }

    fun toggleRoomOfflineMesh(roomName: String, enabled: Boolean) {
        viewModelScope.launch {
            try {
                apiService.toggleOfflineMesh(roomName, com.ridervoice.models.ToggleOfflineMeshRequest(enabled))
                val res = apiService.getLobbyStatus(roomName)
                if (res.isSuccessful && res.body() != null) {
                    _lobbyStatus.value = res.body()
                }
            } catch (e: Exception) {
                _error.value = e.localizedMessage
            }
        }
    }

    fun startRide(roomName: String, allowSolo: Boolean = false, onStartSuccess: () -> Unit) {
        viewModelScope.launch {
            try {
                val res = apiService.startRide(roomName, com.ridervoice.models.StartRideRequest(allowSolo = allowSolo))
                val body = res.body()
                if (res.isSuccessful && body != null) {
                    val normCode = body.offlineBackupCode?.let { com.ridervoice.mesh.session.OfflineSession.normalize(it) }
                    if (normCode != null) {
                        kotlinx.coroutines.withContext(kdfDispatcher) {
                            sessionHolder.provisionFromBackupCode(normCode, roomId = body.roomId ?: roomName)
                        }
                    }
                    activeRideRepository.applyTokenPayload(
                        com.ridervoice.models.TokenPayload(
                            token = body.token,
                            livekitUrl = body.livekitUrl,
                            roomId = body.roomId,
                            roomName = body.roomName,
                            lkRoomName = body.lkRoomName,
                            offlineBackupCode = body.offlineBackupCode,
                            diagnosticsEnabled = body.diagnosticsEnabled,
                            testNumber = body.testNumber
                        )
                    )
                    syncConvoyMembershipSnapshot(_lobbyStatus.value)
                    activeRideRepository.goLive()
                    syncLiveMeshGateMirror()
                    syncChainForLobby(offlineEnabled = true)
                    onStartSuccess()
                } else {
                    val raw = try { res.errorBody()?.string() } catch (_: Exception) { null }
                    val msg = raw?.let {
                        try { org.json.JSONObject(it).optString("error", "").takeIf { e -> e.isNotBlank() } } catch (_: Exception) { null }
                    } ?: "Failed to start ride (${res.code()})"
                    _error.value = msg
                }
            } catch (e: Exception) {
                _error.value = e.message
            }
        }
    }

    fun leaveRoom(roomRef: String, onLeaveSuccess: () -> Unit) {
        viewModelScope.launch {
            try {
                wifiAwareLinkController.stop()
                bleChainLinkController.stop()
                sessionHolder.clearAll()
                configCoordinator.reset()
                apiService.leaveLobby(roomRef)
            } catch (_: Exception) {}
            activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.LEFT)
            onLeaveSuccess()
        }
    }

    override fun onCleared() {
        super.onCleared()
        stopPolling()
    }
}
