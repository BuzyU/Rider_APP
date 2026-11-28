package com.ridervoice.engine

import android.location.Location
import com.ridervoice.models.RiderLocation
import kotlinx.coroutines.flow.StateFlow

/**
 * Transport-agnostic representation of an offline mesh rider for the unified room engine.
 */
data class OfflinePeerState(
    val id: String,
    val name: String,
    val isOnline: Boolean
)

/**
 * Transport-agnostic audio output route matching offline mesh audio controller options.
 */
enum class OfflineAudioRouteChoice {
    BLUETOOTH,
    SPEAKER,
    WIRED,
    EARPIECE
}

/**
 * Pure abstraction decoupling [com.ridervoice.state.RoomViewModel] and
 * [com.ridervoice.ui.screens.map.ConvoyMapViewModel] from `com.ridervoice.mesh.*` packages.
 */
interface OfflineRoomEnginePort {
    val isOfflineEngineActive: StateFlow<Boolean>
    val offlinePeers: StateFlow<List<OfflinePeerState>>
    val activeSpeakerIds: StateFlow<Set<String>>
    val remoteLocations: StateFlow<Map<String, RiderLocation>>
    val micToggleOn: StateFlow<Boolean>
    val pttHeld: StateFlow<Boolean>
    val voxEnabled: StateFlow<Boolean>
    val voxArmed: StateFlow<Boolean>
    val deafened: StateFlow<Boolean>
    val audioRoute: StateFlow<OfflineAudioRouteChoice>
    val currentAmplitude: StateFlow<Float>

    fun resolveOnlineMemberId(meshDeviceId: String): String?
    fun updateLocalDisplayName(displayName: String)
    fun updateLocalLocation(location: Location)
    fun broadcastPositionNow(localOnlineId: String)
    fun setMicToggled(enabled: Boolean)
    fun setPttPressed(pressed: Boolean)
    fun setVoxEnabled(enabled: Boolean)
    suspend fun setDeafened(deafened: Boolean)
    suspend fun setAudioRoute(route: OfflineAudioRouteChoice)
}
