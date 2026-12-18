package com.ridervoice.state

import android.content.Context
import com.ridervoice.models.ConvoyRoute
import com.ridervoice.models.PostRideSnapshot
import com.ridervoice.models.RefreshTokenRequest
import com.ridervoice.models.TokenPayload
import com.ridervoice.network.ApiService
import com.ridervoice.security.SecurePreferences
import com.ridervoice.utils.JwtRoomClaimDecoder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

typealias ActiveRideState = ActiveRideRepository.ActiveRide

@Singleton
class ActiveRideRepository @Inject constructor(
    private val prefs: SecurePreferences?,
    private val api: ApiService,
    @ApplicationContext private val ctx: Context? = null
) {
    enum class Phase { LOBBY, LIVE, ENDING }
    enum class ClearReason { LEFT, ENDED_BY_HOST, REMOVED, SIGNED_OUT, NOT_FOUND, TOKEN_FAILURE }

    data class RecentConvoy(
        val roomId: String,
        val displayName: String,
        val isHost: Boolean,
        val phase: Phase,
        val joinCode: String? = null,
        val leftAtEpochMs: Long = System.currentTimeMillis()
    )

    data class ActiveRide(
        val roomId: String,
        val displayName: String,
        val isHost: Boolean,
        val phase: Phase,
        val lkRoomName: String? = null,
        val livekitUrl: String? = null,
        val token: String? = null,
        val tokenExpEpochSec: Long? = null,
        val diagnosticsEnabled: Boolean = false,
        val testNumber: Int? = null,
        val joinCode: String? = null,
        val meshConfig: com.ridervoice.mesh.RoomMeshConfig? = null,
        val voiceServiceError: String? = null,
        val convoyMembershipSnapshot: com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot? = null,
        val route: ConvoyRoute? = null,
        val hostUserId: String? = null,
        val offlineBackupCode: String? = null
    )

    fun setMeshConfig(config: com.ridervoice.mesh.RoomMeshConfig) {
        _state.update { current ->
            val updated = current?.copy(meshConfig = config)
            if (updated != null) persist(updated)
            updated
        }
    }

    fun setConvoyMembershipSnapshot(snapshot: com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot?) {
        _state.update { current ->
            val updated = current?.copy(convoyMembershipSnapshot = snapshot)
            if (updated != null) persist(updated)
            updated
        }
    }

    // Use the server roster for late arrivals and rejoins. The roster indices on the wire
    // must be identical on every phone, even if they entered the lobby at different times.
    internal suspend fun refreshLiveRoster(roomId: String, stillOnline: () -> Boolean): Boolean {
        val initial = state.value ?: return false
        if (initial.phase != Phase.LIVE || initial.roomId != roomId || !stillOnline()) return false
        val response = api.getLobbyStatus(roomId)
        val status = response.body() ?: return false
        if (!response.isSuccessful || status.roomId != roomId || !status.isRideStarted ||
            status.host?.id.isNullOrBlank() || !status.offlineMeshEnabled) return false
        val snapshot = buildMembershipSnapshot(roomId, status, true) ?: return false
        val current = state.value ?: return false
        if (current.phase != Phase.LIVE || current.roomId != roomId || !stillOnline() ||
            current.meshConfig?.optOut == true || current.meshConfig?.offlineMeshEnabled == false) return false
        if (current.convoyMembershipSnapshot == snapshot) return true
        val updated = current.copy(convoyMembershipSnapshot = snapshot)
        if (!_state.compareAndSet(current, updated)) return false
        persist(updated)
        return true
    }

    private val terminalClearedRoomIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val _state = MutableStateFlow<ActiveRide?>(restoreFromPrefs())
    val state: StateFlow<ActiveRide?> = _state.asStateFlow()
    private val _recentConvoy = MutableStateFlow<RecentConvoy?>(restoreRecentConvoy())
    val recentConvoy: StateFlow<RecentConvoy?> = _recentConvoy.asStateFlow()
    private val _lastEnded = MutableStateFlow<PostRideSnapshot?>(null)
    val lastEnded: StateFlow<PostRideSnapshot?> = _lastEnded.asStateFlow()
    private val _voiceServiceError = MutableStateFlow<String?>(null)
    val voiceServiceError: StateFlow<String?> = _voiceServiceError.asStateFlow()

    fun setVoiceServiceError(error: String?) {
        _voiceServiceError.value = error
        _state.update { current ->
            current?.copy(voiceServiceError = error)
        }
    }

    fun enterLobby(
        roomId: String,
        name: String,
        isHost: Boolean,
        joinCode: String? = null,
        lkRoomName: String? = null,
        route: ConvoyRoute? = null,
        hostUserId: String? = null
    ) {
        if (roomId.isNotBlank()) {
            terminalClearedRoomIds.remove(roomId)
        }
        _state.update { current ->
            val sameRoom = current != null && current.roomId == roomId
            val existingRoute = if (sameRoom) current?.route else null
            val mergedRoute = when {
                existingRoute != null && route != null -> existingRoute.mergeWith(route)
                route != null -> route
                else -> existingRoute
            }
            val effectiveHostUserId = hostUserId?.takeIf { it.isNotBlank() }
                ?: if (sameRoom) current?.hostUserId else null
            val ride = ActiveRide(
                roomId = roomId,
                displayName = name,
                isHost = isHost,
                phase = if (sameRoom && current?.phase == Phase.LIVE) Phase.LIVE else Phase.LOBBY,
                lkRoomName = lkRoomName ?: if (sameRoom) current?.lkRoomName else null,
                livekitUrl = if (sameRoom) current?.livekitUrl else null,
                token = if (sameRoom) current?.token else null,
                tokenExpEpochSec = if (sameRoom) current?.tokenExpEpochSec else null,
                diagnosticsEnabled = if (sameRoom) current?.diagnosticsEnabled ?: false else false,
                testNumber = if (sameRoom) current?.testNumber else null,
                joinCode = joinCode ?: if (sameRoom) current?.joinCode else null,
                meshConfig = if (sameRoom) current?.meshConfig else null,
                voiceServiceError = if (sameRoom) current?.voiceServiceError else _voiceServiceError.value,
                convoyMembershipSnapshot = if (sameRoom) current?.convoyMembershipSnapshot else null,
                route = mergedRoute,
                hostUserId = effectiveHostUserId,
                offlineBackupCode = if (sameRoom) current?.offlineBackupCode else null
            )
            persist(ride)
            ride
        }
    }

    fun updateRoute(route: ConvoyRoute?) {
        if (route == null || !route.hasAnyRouteInfo) return
        _state.update { current ->
            if (current == null) return@update null
            val merged = current.route?.mergeWith(route) ?: route
            val updated = current.copy(route = merged)
            persist(updated)
            updated
        }
    }

    fun applyTokenPayload(p: TokenPayload) {
        // M8a: If cleared or rideId does not match incoming payload, do not resurrect ghost ride
        _state.update { current ->
            if (current == null) return@update null
            val payloadRoomId = p.roomId
            if (!payloadRoomId.isNullOrBlank() && current.roomId.isNotBlank() && current.roomId != payloadRoomId) {
                return@update current
            }
            val updated = current.copy(
                roomId = p.roomId ?: current.roomId,
                displayName = p.roomName ?: current.displayName,
                lkRoomName = p.lkRoomName ?: current.lkRoomName,
                livekitUrl = p.livekitUrl ?: current.livekitUrl,
                token = p.token,
                tokenExpEpochSec = p.expiresAtEpochSec ?: current.tokenExpEpochSec,
                diagnosticsEnabled = p.diagnosticsEnabled,
                testNumber = p.testNumber ?: current.testNumber,
                offlineBackupCode = p.offlineBackupCode ?: current.offlineBackupCode
            )
            persist(updated)
            updated
        }
    }

    fun updateHost(isHost: Boolean) {
        _state.update { current ->
            if (current == null) return@update null
            val updated = current.copy(isHost = isHost)
            persist(updated)
            updated
        }
    }

    fun updateHostUserId(hostUserId: String) {
        if (hostUserId.isBlank()) return
        _state.update { current ->
            if (current == null) return@update null
            val updated = current.copy(hostUserId = hostUserId)
            persist(updated)
            updated
        }
    }

    fun goLive() {
        _state.update { current ->
            if (current == null) return@update null
            val updated = current.copy(phase = Phase.LIVE)
            persist(updated)
            updated
        }
    }

    fun invalidateCachedToken(roomId: String? = null) {
        _state.update { current ->
            if (current == null) return@update null
            if (roomId != null && current.roomId != roomId) return@update current
            current.copy(token = null, tokenExpEpochSec = null)
        }
    }

    suspend fun ensureFreshToken(): Result<String> {
        val current = _state.value ?: return Result.failure(IllegalStateException("No active ride"))
        val existingToken = current.token
        val nowSec = System.currentTimeMillis() / 1000

        if (!existingToken.isNullOrBlank()) {
            val check = JwtRoomClaimDecoder.validate(
                token = existingToken,
                expectedRoomId = current.roomId,
                expectedRoomName = current.displayName,
                nowEpochSeconds = nowSec,
                skewSeconds = 60,
                refreshWindowSeconds = 300,
                expectedLkRoomName = current.lkRoomName
            )
            if (check == JwtRoomClaimDecoder.TokenCheck.VALID) {
                return Result.success(existingToken)
            }
        }

        return try {
            val res = api.refreshToken(
                RefreshTokenRequest(
                    roomId = current.roomId.ifBlank { null },
                    roomName = current.displayName.ifBlank { null }
                )
            )
            val body = res.body()
            if (res.isSuccessful && body != null) {
                val expSec = body.expiresAt?.let { parseEpochSec(it) } ?: JwtRoomClaimDecoder.extractExpiry(body.token)
                applyTokenPayload(
                    TokenPayload(
                        token = body.token,
                        livekitUrl = body.livekitUrl,
                        roomId = body.roomId ?: current.roomId,
                        roomName = body.roomName ?: current.displayName,
                        lkRoomName = body.lkRoomName ?: current.lkRoomName,
                        expiresAtEpochSec = expSec,
                        diagnosticsEnabled = body.diagnosticsEnabled,
                        testNumber = body.testNumber
                    )
                )
                Result.success(body.token)
            } else {
                val code = res.code()
                val errBody = try { res.errorBody()?.string() } catch (_: Exception) { null }
                when (code) {
                    403 -> {
                        clear(ClearReason.REMOVED)
                        val msg = if (errBody?.contains("NOT_A_MEMBER") == true) "NOT_A_MEMBER" else "REMOVED_FROM_CONVOY"
                        Result.failure(Exception(msg))
                    }
                    410 -> {
                        clear(ClearReason.ENDED_BY_HOST)
                        Result.failure(Exception("CONVOY_ENDED"))
                    }
                    404 -> {
                        var reallyNotFound = true
                        try {
                            val statusRes = api.getLobbyStatus(current.roomId)
                            if (statusRes.isSuccessful && statusRes.body() != null) {
                                reallyNotFound = false
                            }
                        } catch (_: Exception) {}
                        if (reallyNotFound) {
                            clear(ClearReason.ENDED_BY_HOST)
                            Result.failure(Exception("ROOM_NOT_FOUND"))
                        } else {
                            Result.failure(Exception("Token refresh failed: transient 404"))
                        }
                    }
                    else -> Result.failure(Exception("Token refresh failed with HTTP $code"))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun clear(reason: ClearReason) {
        val current = _state.value
        val nowMs = System.currentTimeMillis()
        terminalClearedRoomIds.entries.removeIf { (nowMs - it.value) > 15_000L }
        val clearedRoomId = current?.roomId ?: _recentConvoy.value?.roomId
        if (current != null) {
            _lastEnded.value = PostRideSnapshot(
                convoyName = current.displayName,
                testNumber = current.testNumber,
                diagnosticsEnabled = current.diagnosticsEnabled,
                endedBy = reason.name
            )
        }
        val suppressedTerminal = clearedRoomId != null && terminalClearedRoomIds[clearedRoomId]?.let {
            (nowMs - it) <= 15_000L
        } == true
        if (reason == ClearReason.LEFT && !suppressedTerminal) {
            val savedRecent = current?.let {
                RecentConvoy(
                    roomId = it.roomId,
                    displayName = it.displayName,
                    isHost = it.isHost,
                    phase = it.phase,
                    joinCode = it.joinCode,
                    leftAtEpochMs = nowMs
                )
            } ?: _recentConvoy.value
            if (savedRecent != null) {
                persistRecentConvoy(savedRecent)
            }
        } else {
            if (!clearedRoomId.isNullOrBlank() && reason in setOf(
                    ClearReason.ENDED_BY_HOST,
                    ClearReason.REMOVED,
                    ClearReason.NOT_FOUND,
                    ClearReason.SIGNED_OUT
                )
            ) {
                terminalClearedRoomIds[clearedRoomId] = nowMs
            }
            clearRecentConvoy()
        }
        _state.update { null }
        _voiceServiceError.value = null
        prefs?.saveString("active_ride_offline_backup_code", "")
        prefs?.saveString("active_ride_host_user_id", "")
        prefs?.saveString("active_ride_route_json", "")
        prefs?.saveString("active_ride_convoy_members_json", "")
        prefs?.clearActiveRide()
    }

    fun clearRecentConvoy() {
        _recentConvoy.value = null
        prefs?.saveString("recent_convoy_room_id", "")
        prefs?.saveString("recent_convoy_display_name", "")
        prefs?.saveString("recent_convoy_join_code", "")
        prefs?.saveString("recent_convoy_phase", "")
        prefs?.saveBoolean("recent_convoy_is_host", false)
    }

    @Volatile private var pendingLeave: kotlinx.coroutines.Job? = null

    internal fun trackDeparture(job: kotlinx.coroutines.Job) {
        pendingLeave = job
    }

    suspend fun prepareRejoinRecentConvoy(): Result<RecentConvoy> {
        pendingLeave?.join()
        val current = _state.value
        if (current != null && current.phase != Phase.ENDING) {
            return Result.success(
                RecentConvoy(
                    roomId = current.roomId,
                    displayName = current.displayName,
                    isHost = current.isHost,
                    phase = current.phase,
                    joinCode = current.joinCode
                )
            )
        }
        val recent = _recentConvoy.value
            ?: return Result.failure(IllegalStateException("No recent convoy to rejoin"))
        val targetRef = recent.roomId.ifBlank { recent.displayName }
        return try {
            val statusRes = api.getLobbyStatus(targetRef)
            val code = statusRes.code()
            val body = statusRes.body()
            when {
                code == 410 || code == 404 -> {
                    clearRecentConvoy()
                    Result.failure(IllegalStateException("This convoy has ended"))
                }
                code == 403 -> {
                    val joinCode = recent.joinCode?.takeIf { it.isNotBlank() }
                    if (recent.phase == Phase.LIVE || joinCode != null) {
                        val request = if (recent.phase == Phase.LIVE) {
                            com.ridervoice.models.LobbyJoinRequest(kind = "REJOIN", value = targetRef)
                        } else {
                            com.ridervoice.models.LobbyJoinRequest(kind = "CODE", value = requireNotNull(joinCode))
                        }
                        var joinRes = api.joinLobbyUnified(request)
                        if (joinRes.code() == 400 && request.kind == "REJOIN" && joinCode != null) {
                            joinRes = api.joinLobbyUnified(com.ridervoice.models.LobbyJoinRequest(kind = "CODE", value = joinCode))
                        }
                        if (joinRes.code() == 410) {
                            clearRecentConvoy()
                            return Result.failure(IllegalStateException("This convoy has ended"))
                        }
                        if (joinRes.code() == 403) {
                            val reason = joinRes.errorBody()?.string().orEmpty()
                            if (reason.contains("REMOVED_BY_HOST")) clearRecentConvoy()
                            return Result.failure(IllegalStateException("You need a new invitation from the host"))
                        }
                        val joinBody = joinRes.body()
                        if (joinRes.isSuccessful && joinBody != null &&
                            (joinBody.roomId == null || joinBody.roomId == recent.roomId)) {
                            enterLobby(
                                roomId = joinBody.roomId ?: recent.roomId,
                                name = joinBody.roomName,
                                isHost = false,
                                joinCode = joinCode,
                                lkRoomName = joinBody.lkRoomName
                            )
                            applyTokenPayload(
                                TokenPayload(
                                    token = joinBody.token,
                                    livekitUrl = joinBody.livekitUrl,
                                    roomId = joinBody.roomId,
                                    roomName = joinBody.roomName,
                                    lkRoomName = joinBody.lkRoomName,
                                    offlineBackupCode = joinBody.offlineBackupCode,
                                    diagnosticsEnabled = joinBody.diagnosticsEnabled,
                                    testNumber = joinBody.testNumber
                                )
                            )
                            goLive()
                            return Result.success(
                                recent.copy(
                                    roomId = joinBody.roomId ?: recent.roomId,
                                    displayName = joinBody.roomName,
                                    isHost = false,
                                    phase = Phase.LIVE
                                )
                            )
                        }
                    }
                    Result.failure(IllegalStateException("Unable to rejoin convoy ($code)"))
                }
                statusRes.isSuccessful && body != null -> {
                    val livePhase = if (body.isRideStarted == true) Phase.LIVE else Phase.LOBBY
                    val restoredHost = body.isHost ?: recent.isHost
                    val restoredName = body.convoyName ?: recent.displayName
                    val restoredId = body.roomId ?: recent.roomId
                    val restoredSnapshot = buildMembershipSnapshot(
                        roomId = restoredId,
                        status = body,
                        offlineEnabled = body.offlineMeshEnabled
                    )
                    enterLobby(
                        roomId = restoredId,
                        name = restoredName,
                        isHost = restoredHost,
                        joinCode = body.joinCode ?: recent.joinCode,
                        lkRoomName = body.lkRoomName,
                        hostUserId = body.host?.id
                    )
                    if (restoredSnapshot != null) {
                        setConvoyMembershipSnapshot(restoredSnapshot)
                    }
                    if (livePhase == Phase.LIVE) {
                        runCatching {
                            val tokRes = api.getJoinToken(
                                com.ridervoice.models.JoinTokenRequest(
                                    roomId = restoredId,
                                    roomName = if (restoredId.isBlank()) restoredName else null
                                )
                            )
                            val tb = tokRes.body()
                            if (tokRes.isSuccessful && tb != null) {
                                applyTokenPayload(
                                    TokenPayload(
                                        token = tb.token,
                                        livekitUrl = tb.livekitUrl,
                                        roomId = tb.roomId ?: restoredId,
                                        roomName = tb.roomName ?: restoredName,
                                        lkRoomName = tb.lkRoomName ?: body.lkRoomName,
                                        offlineBackupCode = tb.offlineBackupCode ?: body.offlineBackupCode,
                                        diagnosticsEnabled = tb.diagnosticsEnabled,
                                        testNumber = tb.testNumber
                                    )
                                )
                            } else if (!body.offlineBackupCode.isNullOrBlank()) {
                                _state.update { s ->
                                    val upd = s?.copy(offlineBackupCode = body.offlineBackupCode)
                                    if (upd != null) persist(upd)
                                    upd
                                }
                            }
                        }
                        goLive()
                    }
                    Result.success(
                        recent.copy(
                            roomId = restoredId,
                            displayName = restoredName,
                            isHost = restoredHost,
                            phase = livePhase,
                            joinCode = body.joinCode ?: recent.joinCode
                        )
                    )
                }
                else -> Result.failure(IllegalStateException("Unable to reach convoy (HTTP $code)"))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            enterLobby(
                roomId = recent.roomId,
                name = recent.displayName,
                isHost = recent.isHost,
                joinCode = recent.joinCode
            )
            if (recent.phase == Phase.LIVE) {
                goLive()
            }
            Result.success(recent)
        }
    }

    suspend fun validateOnStart() {
        val savedRoomId = prefs?.getActiveRideRoom() ?: return
        val savedLkRoom = prefs?.getActiveRideLkRoom()
        val isHost = prefs?.isActiveRideHost() ?: false
        val phaseName = prefs?.getString("active_ride_phase", Phase.LOBBY.name) ?: Phase.LOBBY.name
        val phase = runCatching { Phase.valueOf(phaseName) }.getOrDefault(Phase.LOBBY)
        val restoredConfig = _state.value?.meshConfig ?: loadPersistedMeshConfig()

        try {
            val res = api.getLobbyStatus(savedRoomId)
            val code = res.code()
            if (code == 410) {
                clear(ClearReason.ENDED_BY_HOST)
            } else if (code == 404) {
                clear(ClearReason.NOT_FOUND)
            } else if (code == 403) {
                clear(ClearReason.REMOVED)
            } else {
                val status = res.body()
                if (res.isSuccessful && status != null) {
                    val serverMeshEnabled = status.offlineMeshEnabled
                    val effectiveConfig = when {
                        restoredConfig != null -> restoredConfig.copy(
                            offlineMeshEnabled = serverMeshEnabled,
                            optOut = restoredConfig.optOut || !serverMeshEnabled
                        )
                        !serverMeshEnabled -> com.ridervoice.mesh.RoomMeshConfig.DISABLED
                        else -> null
                    }
                    val serverRoute = ConvoyRoute(
                        originName = status.origin,
                        destinationName = status.destination,
                        meetupPoint = status.meetupPoint,
                        estimatedDurationMin = status.estimatedDurationMin
                    ).takeIf { it.hasAnyRouteInfo }
                    val existingRoute = _state.value?.takeIf { it.roomId == (status.roomId ?: savedRoomId) }?.route
                        ?: restoredRouteIfSameRoom(savedRoomId)
                    val mergedRoute = when {
                        existingRoute != null && serverRoute != null -> existingRoute.mergeWith(serverRoute)
                        serverRoute != null -> serverRoute
                        else -> existingRoute
                    }
                    val resolvedRoomId = status.roomId ?: savedRoomId
                    val existingRide = _state.value?.takeIf { it.roomId == resolvedRoomId }
                    val rebuiltSnapshot = buildMembershipSnapshot(
                        roomId = resolvedRoomId,
                        status = status,
                        offlineEnabled = serverMeshEnabled && (effectiveConfig?.optOut != true)
                    ) ?: existingRide?.convoyMembershipSnapshot ?: loadPersistedMembershipSnapshot(resolvedRoomId)
                    val activeRide = ActiveRide(
                        roomId = resolvedRoomId,
                        displayName = status.convoyName ?: savedRoomId,
                        isHost = status.isHost ?: isHost,
                        phase = if (status.isRideStarted == true) Phase.LIVE else phase,
                        lkRoomName = status.lkRoomName ?: savedLkRoom,
                        livekitUrl = existingRide?.livekitUrl,
                        token = existingRide?.token,
                        tokenExpEpochSec = existingRide?.tokenExpEpochSec,
                        diagnosticsEnabled = status.diagnosticsEnabled ?: existingRide?.diagnosticsEnabled ?: false,
                        testNumber = existingRide?.testNumber,
                        joinCode = status.joinCode,
                        meshConfig = effectiveConfig,
                        convoyMembershipSnapshot = rebuiltSnapshot,
                        route = mergedRoute,
                        hostUserId = status.host?.id?.takeIf { it.isNotBlank() }
                            ?: prefs?.getString("active_ride_host_user_id", "")?.takeIf { it.isNotBlank() },
                        offlineBackupCode = status.offlineBackupCode?.takeIf { it.isNotBlank() }
                            ?: prefs?.getString("active_ride_offline_backup_code", "")?.takeIf { it.isNotBlank() }
                    )
                    persist(activeRide)
                    _state.update { activeRide }
                }
            }
        } catch (e: Exception) {
            // M8c: Offline relaunch: restore optimistically from saved preferences if state is null
            _state.update { current ->
                current ?: ActiveRide(
                    roomId = savedRoomId,
                    displayName = prefs?.getString("active_ride_display_name", savedRoomId) ?: savedRoomId,
                    isHost = isHost,
                    phase = phase,
                    lkRoomName = savedLkRoom,
                    meshConfig = restoredConfig,
                    convoyMembershipSnapshot = loadPersistedMembershipSnapshot(savedRoomId),
                    hostUserId = prefs?.getString("active_ride_host_user_id", "")?.takeIf { it.isNotBlank() },
                    offlineBackupCode = prefs?.getString("active_ride_offline_backup_code", "")?.takeIf { it.isNotBlank() }
                )
            }
        }
    }

    private fun loadPersistedMeshConfig(): com.ridervoice.mesh.RoomMeshConfig? {
        val p = prefs ?: return null
        if (!p.getBoolean("active_ride_mesh_present", false)) return null
        val statusName = p.getString(
            "active_ride_mesh_status",
            com.ridervoice.mesh.offline.OfflineConfigStatus.NOT_STARTED.name
        )
        val status = runCatching {
            com.ridervoice.mesh.offline.OfflineConfigStatus.valueOf(statusName)
        }.getOrDefault(com.ridervoice.mesh.offline.OfflineConfigStatus.NOT_STARTED)
        val linkLevelName = p.getString(
            "active_ride_mesh_link_level",
            com.ridervoice.mesh.offline.RiderLinkLevel.AUTO_AWARE_BLE_CHAIN.name
        )
        val linkLevel = runCatching {
            com.ridervoice.mesh.offline.RiderLinkLevel.valueOf(linkLevelName)
        }.getOrDefault(com.ridervoice.mesh.offline.RiderLinkLevel.AUTO_AWARE_BLE_CHAIN)
        return com.ridervoice.mesh.RoomMeshConfig(
            offlineMeshEnabled = p.getBoolean("active_ride_mesh_enabled", true),
            automaticFallbackEnabled = p.getBoolean("active_ride_mesh_auto", true),
            warmStandbyEnabled = p.getBoolean("active_ride_mesh_warm", true),
            configCompleted = p.getBoolean("active_ride_mesh_completed", false),
            status = status,
            optOut = p.getBoolean("active_ride_mesh_opt_out", false),
            linkLevel = linkLevel,
            wifiAwareSupported = p.getBoolean("active_ride_mesh_wifi_aware", false),
            bleChainSupported = p.getBoolean("active_ride_mesh_ble_chain", false)
        )
    }

    private fun restoreFromPrefs(): ActiveRide? {
        val savedRoomId = prefs?.getActiveRideRoom()?.takeIf { it.isNotBlank() } ?: return null
        val savedDisplayName = prefs?.getString("active_ride_display_name", savedRoomId)?.takeIf { it.isNotBlank() } ?: savedRoomId
        val savedLkRoom = prefs?.getActiveRideLkRoom()
        val isHost = prefs?.isActiveRideHost() ?: false
        val phaseName = prefs?.getString("active_ride_phase", Phase.LOBBY.name) ?: Phase.LOBBY.name
        val phase = runCatching { Phase.valueOf(phaseName) }.getOrDefault(Phase.LOBBY)
        val cfg = loadPersistedMeshConfig()
        val route = loadPersistedRoute()
        val savedHostUserId = prefs?.getString("active_ride_host_user_id", "")?.takeIf { it.isNotBlank() }
        val savedBackupCode = prefs?.getString("active_ride_offline_backup_code", "")?.takeIf { it.isNotBlank() }
        val savedSnapshot = loadPersistedMembershipSnapshot(savedRoomId)
        return ActiveRide(
            roomId = savedRoomId,
            displayName = savedDisplayName,
            isHost = isHost,
            phase = phase,
            lkRoomName = savedLkRoom,
            meshConfig = cfg,
            convoyMembershipSnapshot = savedSnapshot,
            route = route,
            hostUserId = savedHostUserId,
            offlineBackupCode = savedBackupCode
        )
    }

    internal data class PersistedConvoyMember(
        @com.google.gson.annotations.SerializedName("id") val id: String,
        @com.google.gson.annotations.SerializedName("role") val role: String
    )

    private fun loadPersistedMembershipSnapshot(roomId: String): com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot? {
        val raw = prefs?.getString("active_ride_convoy_members_json", "")?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val type = object : com.google.gson.reflect.TypeToken<List<PersistedConvoyMember>>() {}.type
            val list: List<PersistedConvoyMember> = com.google.gson.Gson().fromJson(raw, type) ?: return null
            if (list.isEmpty()) return null
            val members = list.mapNotNull { item ->
                if (item.id.isBlank()) null
                else {
                    val role = runCatching {
                        com.ridervoice.mesh.convoy.MemberRole.valueOf(item.role)
                    }.getOrDefault(com.ridervoice.mesh.convoy.MemberRole.MESH_PARTICIPANT)
                    com.ridervoice.mesh.convoy.ConvoyMember(item.id, role)
                }
            }
            if (members.isEmpty()) return null
            com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot.create(
                com.ridervoice.mesh.convoy.ConvoyHash.stableSessionUuid(roomId),
                members
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun isMeshCapableStatus(status: String?): Boolean =
        status == null || status in setOf("READY", "CONFIGURING", "CHECKING", "PROVISIONING", "NOT_STARTED", "NEEDS_PERMISSION")

    private fun buildMembershipSnapshot(
        roomId: String,
        status: com.ridervoice.models.LobbyStatus,
        offlineEnabled: Boolean
    ): com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot? {
        if (roomId.isBlank()) return null
        val seen = HashSet<String>()
        val rawMembers = ArrayList<com.ridervoice.mesh.convoy.ConvoyMember>()
        val hostId = status.host?.id?.takeIf { it.isNotBlank() }
        if (hostId != null && seen.add(hostId)) {
            val hostCapable = isMeshCapableStatus(status.host.offlineConfigStatus)
            val role = if (offlineEnabled && hostCapable) {
                com.ridervoice.mesh.convoy.MemberRole.MESH_PARTICIPANT
            } else {
                com.ridervoice.mesh.convoy.MemberRole.NON_MESH_PARTICIPANT
            }
            rawMembers.add(com.ridervoice.mesh.convoy.ConvoyMember(hostId, role))
        }
        status.invites.filter { it.status == "ACCEPTED" }.forEach { inv ->
            val uid = inv.invitee.id
            if (uid.isNotBlank() && seen.add(uid)) {
                val guestCapable = isMeshCapableStatus(inv.offlineConfigStatus)
                val role = if (offlineEnabled && guestCapable) {
                    com.ridervoice.mesh.convoy.MemberRole.MESH_PARTICIPANT
                } else {
                    com.ridervoice.mesh.convoy.MemberRole.NON_MESH_PARTICIPANT
                }
                rawMembers.add(com.ridervoice.mesh.convoy.ConvoyMember(uid, role))
            }
        }
        if (rawMembers.isEmpty()) return null
        val serverHash8 = status.rosterHash8?.trim()?.takeIf { it.length == 16 }?.let { hex ->
            runCatching {
                ByteArray(8) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }.getOrNull()
        }
        return com.ridervoice.mesh.convoy.ConvoyMembershipSnapshot.create(
            sessionId = com.ridervoice.mesh.convoy.ConvoyHash.stableSessionUuid(roomId),
            rawMembers = rawMembers,
            canonicalRosterHash8 = serverHash8
        )
    }

    private fun restoredRouteIfSameRoom(expectedRoomId: String): ConvoyRoute? {
        val current = _state.value
        if (current != null && current.roomId == expectedRoomId) return current.route
        val restoredRoom = prefs?.getActiveRideRoom()?.takeIf { it == expectedRoomId } ?: return null
        return if (restoredRoom == expectedRoomId) loadPersistedRoute() else null
    }

    private fun loadPersistedRoute(): ConvoyRoute? {
        val raw = prefs?.getString("active_ride_route_json", "")?.takeIf { it.isNotBlank() } ?: return null
        return try {
            com.google.gson.Gson().fromJson(raw, ConvoyRoute::class.java)?.takeIf { it.hasAnyRouteInfo }
        } catch (_: Exception) {
            null
        }
    }

    private fun restoreRecentConvoy(): RecentConvoy? {
        val roomId = prefs?.getString("recent_convoy_room_id", "")?.takeIf { it.isNotBlank() } ?: return null
        val displayName = prefs.getString("recent_convoy_display_name", roomId).takeIf { it.isNotBlank() } ?: roomId
        val joinCode = prefs.getString("recent_convoy_join_code", "").takeIf { it.isNotBlank() }
        val isHost = prefs.getBoolean("recent_convoy_is_host", false)
        val phaseName = prefs.getString("recent_convoy_phase", Phase.LIVE.name)
        val phase = runCatching { Phase.valueOf(phaseName) }.getOrDefault(Phase.LIVE)
        return RecentConvoy(roomId = roomId, displayName = displayName, isHost = isHost, phase = phase, joinCode = joinCode)
    }

    private fun persistRecentConvoy(recent: RecentConvoy) {
        _recentConvoy.value = recent
        prefs?.saveString("recent_convoy_room_id", recent.roomId)
        prefs?.saveString("recent_convoy_display_name", recent.displayName)
        prefs?.saveString("recent_convoy_join_code", recent.joinCode ?: "")
        prefs?.saveBoolean("recent_convoy_is_host", recent.isHost)
        prefs?.saveString("recent_convoy_phase", recent.phase.name)
    }

    private fun persist(ride: ActiveRide) {
        if (ride.phase != Phase.ENDING && ride.roomId.isNotBlank()) {
            persistRecentConvoy(
                RecentConvoy(
                    roomId = ride.roomId,
                    displayName = ride.displayName,
                    isHost = ride.isHost,
                    phase = ride.phase,
                    joinCode = ride.joinCode
                )
            )
        }
        prefs?.saveActiveRide(ride.roomId, ride.isHost, ride.lkRoomName)
        prefs?.saveString("active_ride_display_name", ride.displayName)
        prefs?.saveString("active_ride_phase", ride.phase.name)
        prefs?.saveString("active_ride_host_user_id", ride.hostUserId ?: "")
        prefs?.saveString("active_ride_offline_backup_code", ride.offlineBackupCode ?: "")
        val cfg = ride.meshConfig
        if (cfg != null) {
            prefs?.saveBoolean("active_ride_mesh_present", true)
            prefs?.saveBoolean("active_ride_mesh_enabled", cfg.offlineMeshEnabled)
            prefs?.saveBoolean("active_ride_mesh_auto", cfg.automaticFallbackEnabled)
            prefs?.saveBoolean("active_ride_mesh_warm", cfg.warmStandbyEnabled)
            prefs?.saveBoolean("active_ride_mesh_completed", cfg.configCompleted)
            prefs?.saveBoolean("active_ride_mesh_opt_out", cfg.optOut)
            prefs?.saveString("active_ride_mesh_status", cfg.status.name)
            prefs?.saveString("active_ride_mesh_link_level", cfg.linkLevel.name)
            prefs?.saveBoolean("active_ride_mesh_wifi_aware", cfg.wifiAwareSupported)
            prefs?.saveBoolean("active_ride_mesh_ble_chain", cfg.bleChainSupported)
        } else {
            prefs?.saveBoolean("active_ride_mesh_present", false)
        }
        val routeJson = ride.route?.takeIf { it.hasAnyRouteInfo }?.let {
            runCatching { com.google.gson.Gson().toJson(it) }.getOrNull()
        } ?: ""
        prefs?.saveString("active_ride_route_json", routeJson)
        val membersJson = ride.convoyMembershipSnapshot?.members?.takeIf { it.isNotEmpty() }?.let { list ->
            val serialized = list.map { PersistedConvoyMember(it.stableMemberId, it.role.name) }
            runCatching { com.google.gson.Gson().toJson(serialized) }.getOrNull()
        } ?: ""
        prefs?.saveString("active_ride_convoy_members_json", membersJson)
    }

    private fun parseEpochSec(isoString: String): Long? {
        return try {
            Instant.parse(isoString).epochSecond
        } catch (e: Exception) {
            null
        }
    }
}
