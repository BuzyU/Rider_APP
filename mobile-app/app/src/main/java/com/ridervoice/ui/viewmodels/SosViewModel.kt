package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.models.CancelAlertRequest
import com.ridervoice.models.SosAlertRequest
import com.ridervoice.network.ApiService
import com.ridervoice.services.InMemorySosOutbox
import com.ridervoice.services.LocationService
import com.ridervoice.services.PersistentSosOutbox
import com.ridervoice.services.SosDeliveryPolicy
import com.ridervoice.services.SosOutbox
import com.ridervoice.services.SosOutcome
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed class SosState {
    object Idle : SosState()
    object Sending : SosState()
    data class Sent(val alertId: String? = null, val recipientsCount: Int = 0) : SosState()
    data class NotSent(
        val reason: String = "NO_ACTIVE_RIDE",
        val emergencyNumber: String = "112",
        val message: String = "SOS NOT SENT. Call $emergencyNumber now."
    ) : SosState()
    data class Failed(val message: String, val emergencyNumber: String = "112") : SosState()
}

@HiltViewModel
class SosViewModel(
    private val apiService: ApiService,
    private val locationService: LocationService?,
    private val locationProvider: (() -> Pair<Double?, Double?>)? = null,
    private val outbox: SosOutbox = InMemorySosOutbox(),
    private val voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager? = null,
    private val isDeafenedProvider: () -> Boolean = { false },
    private val emergencyNumberProvider: () -> String = { "112" },
    private val onOnlineSosBroadcast: ((alertId: String, lat: Double?, lng: Double?, callsign: String) -> Unit)? = null,
    private val onOfflineSosBroadcast: ((alertId: String, callsign: String, lat: Double?, lng: Double?) -> Boolean)? = null,
    private val isOfflineActiveProvider: () -> Boolean = { false },
    private val localCallsignProvider: () -> String = {
        runCatching { com.google.firebase.auth.FirebaseAuth.getInstance().currentUser?.displayName?.takeIf { it.isNotBlank() } }.getOrNull() ?: "A rider"
    }
) : ViewModel() {

    @Inject
    constructor(
        @dagger.hilt.android.qualifiers.ApplicationContext appContext: android.content.Context,
        apiService: ApiService,
        locationService: LocationService,
        outbox: PersistentSosOutbox,
        voiceAnnouncementManager: com.ridervoice.announcements.VoiceAnnouncementManager,
        liveKitManager: dagger.Lazy<com.ridervoice.network.LiveKitManager>,
        offlineRoomEnginePort: dagger.Lazy<com.ridervoice.engine.OfflineRoomEnginePort>
    ) : this(
        apiService = apiService,
        locationService = locationService,
        locationProvider = null,
        outbox = outbox,
        voiceAnnouncementManager = voiceAnnouncementManager,
        isDeafenedProvider = {
            kotlin.runCatching {
                val port = offlineRoomEnginePort.get()
                if (port.isOfflineEngineActive.value) {
                    port.deafened.value
                } else {
                    liveKitManager.get().deafened.value
                }
            }.getOrDefault(false)
        },
        emergencyNumberProvider = {
            kotlin.runCatching { com.ridervoice.utils.EmergencyNumbers.resolve(appContext).number }
                .getOrDefault("112")
        },
        onOnlineSosBroadcast = { alertId, lat, lng, callsign ->
            kotlin.runCatching { liveKitManager.get().broadcastSos(alertId, lat, lng, callsign) }
        },
        onOfflineSosBroadcast = { alertId, callsign, lat, lng ->
            kotlin.runCatching { offlineRoomEnginePort.get().sendSos(alertId, callsign, lat, lng) }.getOrDefault(false)
        },
        isOfflineActiveProvider = {
            kotlin.runCatching { offlineRoomEnginePort.get().isOfflineEngineActive.value }.getOrDefault(false)
        }
    )

    constructor(
        apiService: ApiService,
        locationProvider: () -> Pair<Double?, Double?>
    ) : this(apiService, null, locationProvider, InMemorySosOutbox(), null)

    constructor(
        apiService: ApiService,
        locationProvider: () -> Pair<Double?, Double?>,
        outbox: SosOutbox
    ) : this(apiService, null, locationProvider, outbox, null)

    private val _state = MutableStateFlow<SosState>(SosState.Idle)
    val state: StateFlow<SosState> = _state.asStateFlow()

    private var activeAlertId: String? = null
    private var activeClientAlertId: String? = null

    private fun queuedState(offline: Boolean): SosState.NotSent {
        val num = emergencyNumberProvider()
        return SosState.NotSent(
            reason = "QUEUED_OFFLINE",
            emergencyNumber = num,
            message = if (offline) "Offline: SOS saved and will be sent automatically. Call $num now."
            else "SOS saved and will be retried automatically. Call $num now."
        )
    }

    /** Retry everything in the outbox now (also scheduled via WorkManager on reconnect). */
    fun flushPendingAlerts() {
        viewModelScope.launch {
            for (req in outbox.pending()) {
                val outcome = try {
                    val res = apiService.sendSosAlert(req)
                    SosDeliveryPolicy.classify(res.code(), res.body()?.let { it.sent || it.alertId != null } == true)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    SosOutcome.RETRY
                }
                when (outcome) {
                    SosOutcome.DELIVERED, SosOutcome.DROP -> outbox.remove(req.clientAlertId)
                    SosOutcome.RETRY -> {}
                }
            }
            if (outbox.pending().isNotEmpty()) outbox.scheduleFlush()
        }
    }

    fun sendAlert(roomName: String, clientAlertId: String? = null) {
        val currentState = _state.value
        if (currentState is SosState.Sending || currentState is SosState.Sent) {
            return
        }
        val effectiveClientAlertId = clientAlertId ?: activeClientAlertId ?: java.util.UUID.randomUUID().toString()
        activeClientAlertId = effectiveClientAlertId
        _state.value = SosState.Sending
        viewModelScope.launch {
            _state.value = SosState.Sending
            val (lat, lng) = locationProvider?.invoke() ?: run {
                val loc = locationService?.currentLocation?.value
                Pair(loc?.latitude, loc?.longitude)
            }
            val effectiveId = activeClientAlertId ?: java.util.UUID.randomUUID().toString()
            val alertReq = SosAlertRequest(roomName = roomName, lat = lat, lng = lng, clientAlertId = effectiveId)
            activeClientAlertId = alertReq.clientAlertId
            val callsign = localCallsignProvider()
            // Immediately broadcast P0 SOS over the active real-time voice channel (online LiveKit or offline Mesh)
            if (isOfflineActiveProvider()) {
                onOfflineSosBroadcast?.invoke(effectiveId, callsign, lat, lng)
            } else {
                onOnlineSosBroadcast?.invoke(effectiveId, lat, lng, callsign)
            }
            try {
                val response = apiService.sendSosAlert(alertReq)
                val body = response.body()
                if (response.isSuccessful && body != null) {
                    if (body.sent) {
                        activeAlertId = body.alertId
                        _state.value = SosState.Sent(alertId = body.alertId, recipientsCount = body.recipientsCount ?: 0)
                        voiceAnnouncementManager?.announce(
                            com.ridervoice.announcements.AnnouncementEvent.SosSent,
                            isDeafened = isDeafenedProvider()
                        )
                    } else {
                        val num = body.emergencyNumber ?: emergencyNumberProvider()
                        _state.value = SosState.NotSent(
                            reason = body.reason ?: "NO_ACTIVE_RIDE",
                            emergencyNumber = num,
                            message = "SOS NOT SENT. Call $num now."
                        )
                    }
                } else if (SosDeliveryPolicy.classify(response.code()) == SosOutcome.RETRY) {
                    outbox.enqueue(alertReq)
                    outbox.scheduleFlush()
                    _state.value = queuedState(offline = false)
                } else {
                    // 4xx other than 401/408/429 can never succeed on retry (not a member, ended, bad request).
                    val num = emergencyNumberProvider()
                    _state.value = SosState.NotSent(
                        reason = "SERVER_ERROR",
                        emergencyNumber = num,
                        message = "SOS NOT SENT. Call $num now."
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                outbox.enqueue(alertReq)
                outbox.scheduleFlush()
                throw ce
            } catch (_: Exception) {
                onOfflineSosBroadcast?.invoke(effectiveId, callsign, lat, lng)
                outbox.enqueue(alertReq)
                outbox.scheduleFlush()
                _state.value = queuedState(offline = true)
            }
        }
    }
    fun cancelAlert(roomName: String, reason: String = "FALSE_ALARM") {
        activeClientAlertId?.let { outbox.remove(it) }
        viewModelScope.launch {
            try {
                apiService.cancelEmergencyAlert(
                    CancelAlertRequest(
                        roomName = roomName,
                        alertId = activeAlertId,
                        reason = reason
                    )
                )
            } catch (_: Exception) {
            } finally {
                activeAlertId = null
                activeClientAlertId = null
                _state.value = SosState.Idle
            }
        }
    }
}
