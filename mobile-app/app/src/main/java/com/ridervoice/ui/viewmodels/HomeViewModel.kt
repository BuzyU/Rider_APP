package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.RouterState
import com.ridervoice.security.SecurePreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HomeState(
    val hasActiveRide: Boolean = false,
    val activeRideName: String = "",
    val activeRideRoomId: String = "",
    val activeRideIsHost: Boolean = false,
    val activeRideIsLobby: Boolean = false,
    val isRecentRejoinOnly: Boolean = false,
    val activeRideSubtitle: String = "Start or join a ride to connect",
    val deviceName: String = "No Device",
    val deviceStatus: String = "Tap to configure",
    val isDeviceConnected: Boolean = false,
    val isDeviceConfigured: Boolean = false,
    val networkStatus: String = "Strong",
    val isNetworkStrong: Boolean = true,
    val pendingInviteCount: Int = 0
)

@HiltViewModel
class HomeViewModel private constructor(
    private val securePrefs: SecurePreferences,
    private val audioDeviceRouter: AudioDeviceRouter,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository,
    private val apiService: com.ridervoice.network.ApiService?,
    private val inviteEventBus: com.ridervoice.invites.InviteEventBus?,
    @Suppress("UNUSED_PARAMETER") privateCtorMarker: Boolean
) : ViewModel() {

    @Inject
    constructor(
        securePrefs: SecurePreferences,
        audioDeviceRouter: AudioDeviceRouter,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository,
        apiService: com.ridervoice.network.ApiService,
        inviteEventBus: com.ridervoice.invites.InviteEventBus
    ) : this(
        securePrefs = securePrefs,
        audioDeviceRouter = audioDeviceRouter,
        activeRideRepository = activeRideRepository,
        apiService = apiService,
        inviteEventBus = inviteEventBus,
        privateCtorMarker = false
    )

    constructor(
        securePrefs: SecurePreferences,
        audioDeviceRouter: AudioDeviceRouter,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository
    ) : this(
        securePrefs = securePrefs,
        audioDeviceRouter = audioDeviceRouter,
        activeRideRepository = activeRideRepository,
        apiService = null,
        inviteEventBus = null,
        privateCtorMarker = false
    )

    private val isConfigured = securePrefs.isDeviceConfigured()
    private val devName = securePrefs.getDeviceName() ?: "No Device"

    private val _uiState = MutableStateFlow(HomeState(
        isDeviceConfigured = isConfigured,
        deviceName = if (isConfigured) devName else "No Device",
        deviceStatus = if (isConfigured) "Configured (Disconnected)" else "Tap to configure"
    ))
    val uiState: StateFlow<HomeState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            audioDeviceRouter.routerState.collectLatest { state ->
                val configured = securePrefs.isDeviceConfigured()
                val isConnected = state == RouterState.ACTIVE

                _uiState.value = _uiState.value.copy(
                    isDeviceConnected = isConnected,
                    deviceStatus = when {
                        isConnected -> "Connected"
                        state == RouterState.CONNECTING_BT -> "Connecting..."
                        state == RouterState.SCANNING -> "Scanning..."
                        configured -> "Configured (Disconnected)"
                        else -> "Tap to configure"
                    }
                )
            }
        }

        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                activeRideRepository.state,
                activeRideRepository.recentConvoy
            ) { ride, recent -> ride to recent }
                .collectLatest { (ride, recent) ->
                    applyRideSnapshot(ride, recent)
                }
        }

        inviteEventBus?.let { bus ->
            viewModelScope.launch {
                bus.pendingInviteCount.collectLatest { count ->
                    _uiState.value = _uiState.value.copy(pendingInviteCount = count)
                }
            }
            viewModelScope.launch {
                bus.events.collect {
                    refreshPendingInviteCount()
                }
            }
            refreshPendingInviteCount()
        }
    }

    fun refreshPendingInviteCount() {
        val api = apiService ?: return
        val uid = runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.uid }.getOrNull() ?: return
        viewModelScope.launch {
            try {
                val res = api.getPendingInvites(uid)
                if (res.isSuccessful) {
                    val count = (res.body() ?: emptyList()).distinctBy { it.id }.size
                    inviteEventBus?.updatePendingCount(count)
                    _uiState.value = _uiState.value.copy(pendingInviteCount = count)
                }
            } catch (_: Exception) {}
        }
    }

    private fun applyRideSnapshot(
        ride: com.ridervoice.state.ActiveRideRepository.ActiveRide?,
        recent: com.ridervoice.state.ActiveRideRepository.RecentConvoy?
    ) {
        val isLive = ride != null && ride.phase == com.ridervoice.state.ActiveRideRepository.Phase.LIVE
        val isLobby = ride != null && ride.phase == com.ridervoice.state.ActiveRideRepository.Phase.LOBBY
        val canRejoinRecent = !isLive && !isLobby && recent != null
        _uiState.value = _uiState.value.copy(
            hasActiveRide = isLive || isLobby || canRejoinRecent,
            activeRideName = ride?.displayName ?: recent?.displayName ?: "",
            activeRideRoomId = ride?.roomId ?: recent?.roomId ?: "",
            activeRideIsHost = ride?.isHost ?: recent?.isHost ?: false,
            activeRideIsLobby = isLobby,
            isRecentRejoinOnly = canRejoinRecent,
            activeRideSubtitle = when {
                isLive -> "Currently sharing location & audio"
                isLobby -> "Waiting in lobby"
                canRejoinRecent -> "Left by mistake? Tap to rejoin your convoy"
                else -> "Start or join a ride to connect"
            }
        )
    }

    fun refreshDeviceState() {
        val configured = securePrefs.isDeviceConfigured()
        val name = securePrefs.getDeviceName() ?: "No Device"
        _uiState.value = _uiState.value.copy(
            isDeviceConfigured = configured,
            deviceName = if (configured) name else "No Device"
        )
    }

    fun refreshActiveRideState() {
        applyRideSnapshot(
            activeRideRepository.state.value,
            activeRideRepository.recentConvoy.value
        )
    }

    @Volatile private var isRejoining = false

    fun rejoinConvoy(
        onNavigateToLobby: (String) -> Unit,
        onNavigateToRide: (roomName: String, isHost: Boolean) -> Unit,
        onUnavailable: (String) -> Unit = {}
    ) {
        val cur = activeRideRepository.state.value
        if (cur != null && cur.phase == com.ridervoice.state.ActiveRideRepository.Phase.LOBBY) {
            onNavigateToLobby(cur.roomId.ifBlank { cur.displayName })
            return
        }
        if (cur != null && cur.phase == com.ridervoice.state.ActiveRideRepository.Phase.LIVE) {
            onNavigateToRide(cur.displayName.ifBlank { cur.roomId }, cur.isHost)
            return
        }
        if (isRejoining) return
        isRejoining = true
        viewModelScope.launch {
            try {
                val res = activeRideRepository.prepareRejoinRecentConvoy()
                val joined = res.getOrNull()
                if (joined == null) {
                    onUnavailable(res.exceptionOrNull()?.message ?: "Convoy is no longer active")
                    return@launch
                }
                if (joined.phase == com.ridervoice.state.ActiveRideRepository.Phase.LOBBY) {
                    onNavigateToLobby(joined.roomId.ifBlank { joined.displayName })
                } else {
                    onNavigateToRide(joined.displayName.ifBlank { joined.roomId }, joined.isHost)
                }
            } finally {
                isRejoining = false
            }
        }
    }

    fun dismissRecentConvoy() {
        activeRideRepository.clearRecentConvoy()
    }

    fun updateNetworkStatus(isStrong: Boolean) {
        _uiState.value = _uiState.value.copy(
            isNetworkStrong = isStrong,
            networkStatus = if (isStrong) "Strong" else "Weak"
        )
    }

    fun setActiveRide(roomName: String, isHost: Boolean = true) {
        activeRideRepository.enterLobby(roomName, roomName, isHost)
        activeRideRepository.goLive()
    }

    fun clearActiveRide() {
        activeRideRepository.clear(com.ridervoice.state.ActiveRideRepository.ClearReason.LEFT)
    }
}
