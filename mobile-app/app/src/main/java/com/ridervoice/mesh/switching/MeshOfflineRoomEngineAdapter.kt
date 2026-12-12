package com.ridervoice.mesh.switching

import android.location.Location
import com.ridervoice.engine.OfflineAudioRouteChoice
import com.ridervoice.engine.OfflinePeerState
import com.ridervoice.engine.OfflineRoomEnginePort
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.topology.MeshPositionBridge
import com.ridervoice.mesh.transport.AudioRoute
import com.ridervoice.mesh.transport.OfflineMeshVoiceTransport
import com.ridervoice.models.RiderLocation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Adapter bridging [OfflineRoomEnginePort] to the mesh subsystem (`MeshAutoSwitchManager`,
 * `OfflineMeshVoiceTransport`, `MeshPositionBridge`) without exposing `com.ridervoice.mesh.*`
 * types to `RoomViewModel` or `ConvoyMapViewModel`.
 */
class MeshOfflineRoomEngineAdapter(
    private val autoSwitchManager: MeshAutoSwitchManager,
    private val meshTransport: OfflineMeshVoiceTransport,
    private val positionBridge: MeshPositionBridge,
    dispatcher: CoroutineDispatcher = Dispatchers.Unconfined
) : OfflineRoomEnginePort {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    override val isOfflineEngineActive: StateFlow<Boolean> = combine(
        autoSwitchManager.isOfflineEngineActive,
        OfflineMeshGate.settingsFlow
    ) { offline, settings ->
        offline && OfflineMeshGate.isOfflineAllowed(offlineMeshEnabled = settings.offlineMeshEnabled)
    }.stateIn(scope, SharingStarted.Eagerly, false)

    override val offlinePeers: StateFlow<List<OfflinePeerState>> = meshTransport.participants
        .map { peers ->
            peers.map { peer ->
                OfflinePeerState(
                    id = peer.id,
                    name = peer.name,
                    isOnline = peer.isOnline
                )
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val activeSpeakerIds: StateFlow<Set<String>> get() = meshTransport.activeSpeakers
    override val remoteLocations: StateFlow<Map<String, RiderLocation>> get() = positionBridge.remoteLocations
    override val micToggleOn: StateFlow<Boolean> get() = meshTransport.micController.micToggleOn
    override val pttHeld: StateFlow<Boolean> get() = meshTransport.micController.pttHeld
    override val voxEnabled: StateFlow<Boolean> get() = meshTransport.micController.voxEnabled
    override val voxArmed: StateFlow<Boolean> get() = meshTransport.micController.voxArmed
    override val userMuted: StateFlow<Boolean>
        get() = (meshTransport.micController as? com.ridervoice.mesh.audio.MicControllerImpl)?.userMuted
            ?: OfflineRoomEnginePort.DEFAULT_FALSE
    override val noiseFloor: StateFlow<Float>
        get() = (meshTransport.micController as? com.ridervoice.mesh.audio.MicControllerImpl)?.noiseFloor
            ?: OfflineRoomEnginePort.DEFAULT_FLOOR
    override val deafened: StateFlow<Boolean> get() = meshTransport.deafened

    override val audioRoute: StateFlow<OfflineAudioRouteChoice> = meshTransport.audioRoute
        .map { route ->
            when (route) {
                AudioRoute.BLUETOOTH -> OfflineAudioRouteChoice.BLUETOOTH
                AudioRoute.SPEAKER -> OfflineAudioRouteChoice.SPEAKER
                AudioRoute.WIRED -> OfflineAudioRouteChoice.WIRED
                AudioRoute.EARPIECE -> OfflineAudioRouteChoice.EARPIECE
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, OfflineAudioRouteChoice.SPEAKER)

    override val currentAmplitude: StateFlow<Float> get() = meshTransport.currentAmplitude

    override fun resolveOnlineMemberId(meshDeviceId: String): String? =
        autoSwitchManager.resolveOnlineIdForMeshDevice(meshDeviceId)

    override fun updateLocalDisplayName(displayName: String) {
        meshTransport.updateLocalDisplayName(displayName)
    }

    override fun updateLocalLocation(location: Location) {
        positionBridge.updateLocalLocation(location)
    }

    override fun seedOnlineRemoteLocations(locations: Map<String, RiderLocation>) {
        positionBridge.seedOnlineRemoteLocations(locations)
    }

    override fun broadcastPositionNow(localOnlineId: String) {
        autoSwitchManager.broadcastPositionNow(localOnlineId)
    }

    override fun setMicToggled(enabled: Boolean) {
        meshTransport.micController.setMicToggled(enabled)
    }

    override fun setPttPressed(pressed: Boolean) {
        meshTransport.micController.setPttPressed(pressed)
    }

    override fun setVoxEnabled(enabled: Boolean) {
        meshTransport.micController.setVoxEnabled(enabled)
    }

    override fun setUserMuted(muted: Boolean) {
        meshTransport.micController.setUserMuted(muted)
    }

    override fun setVoxSensitivity(sensitivity: Float) {
        meshTransport.micController.setSensitivity(sensitivity)
    }

    override fun setHybridVoxMode(enabled: Boolean) {
        meshTransport.setHybridVoxMode(enabled)
    }

    override fun setHardwarePttEnabled(enabled: Boolean) {
        meshTransport.setHardwarePttEnabled(enabled)
    }

    override fun setNoiseCancellationEnabled(enabled: Boolean) {
        meshTransport.setNoiseCancellationEnabled(enabled)
    }

    override fun setSpeedKmh(kmh: Float) {
        meshTransport.micController.setSpeedKmh(kmh)
    }

    override fun sendSos(alertId: String, callsign: String, lat: Double?, lng: Double?): Boolean =
        meshTransport.sendSos(alertId, callsign, lat, lng)

    override suspend fun setDeafened(deafened: Boolean) {
        meshTransport.setDeafened(deafened)
    }

    override suspend fun setAudioRoute(route: OfflineAudioRouteChoice) {
        val meshRoute = when (route) {
            OfflineAudioRouteChoice.BLUETOOTH -> AudioRoute.BLUETOOTH
            OfflineAudioRouteChoice.SPEAKER -> AudioRoute.SPEAKER
            OfflineAudioRouteChoice.WIRED -> AudioRoute.WIRED
            OfflineAudioRouteChoice.EARPIECE -> AudioRoute.EARPIECE
        }
        meshTransport.setAudioRoute(meshRoute)
    }
}
