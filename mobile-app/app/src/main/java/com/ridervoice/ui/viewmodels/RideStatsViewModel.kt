package com.ridervoice.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ridervoice.data.local.RideDao
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import java.util.Locale
import com.ridervoice.ui.theme.RvDateFormat

data class RideStatsState(
    val totalDistance: String = "0.0",
    val totalTime: String = "00:00:00",
    val avgSpeed: String = "0",
    val topSpeed: String = "0",
    val speedDataPoints: List<Float> = listOf(0f, 28f, 45f, 64f, 88f, 76f, 95f, 68f, 42f, 0f),
    val elevationDataPoints: List<Float> = listOf(620f, 680f, 740f, 890f, 1120f, 1340f, 1420f, 1280f, 950f, 650f),
    val totalRidesCount: Int = 0,
    val sessions: List<com.ridervoice.data.local.entities.RideSessionEntity> = emptyList()
)

@HiltViewModel
class RideStatsViewModel @Inject constructor(
    private val rideDao: RideDao,
    private val apiService: com.ridervoice.network.ApiService
) : ViewModel() {

    private val _uiState = MutableStateFlow(RideStatsState())
    val uiState: StateFlow<RideStatsState> = _uiState.asStateFlow()

    data class ReplayData(
        val sessionId: String,
        val session: com.ridervoice.data.local.entities.RideSessionEntity? = null,
        val waypoints: List<com.ridervoice.data.local.entities.RawWaypointEntity> = emptyList(),
        val events: List<com.ridervoice.data.local.entities.ConvoyEventEntity> = emptyList(),
        val errorMessage: String? = null
    )

    private val _replayData = MutableStateFlow<ReplayData?>(null)
    val replayData: StateFlow<ReplayData?> = _replayData.asStateFlow()

    private val _latestSessionId = MutableStateFlow<String?>(null)
    val latestSessionId: StateFlow<String?> = _latestSessionId.asStateFlow()

    fun loadReplay(requestedRideId: String) {
        viewModelScope.launch {
            val targetId = if (requestedRideId == "latest" || requestedRideId.isBlank()) {
                _latestSessionId.value ?: runCatching {
                    rideDao.getAllSessions().first().firstOrNull()?.id
                }.getOrNull() ?: run {
                    _replayData.value = ReplayData(
                        sessionId = "",
                        session = null,
                        waypoints = emptyList(),
                        events = emptyList(),
                        errorMessage = "No recorded rides available yet"
                    )
                    return@launch
                }
            } else {
                requestedRideId
            }
            val sessionResult = runCatching { rideDao.getSessionById(targetId) }
            val wptsResult = runCatching { rideDao.getWaypointsForSession(targetId) }
            val evtsResult = runCatching { rideDao.getEventsForSession(targetId) }

            val firstError = sessionResult.exceptionOrNull()
                ?: wptsResult.exceptionOrNull()
                ?: evtsResult.exceptionOrNull()

            _replayData.value = ReplayData(
                sessionId = targetId,
                session = sessionResult.getOrNull(),
                waypoints = wptsResult.getOrDefault(emptyList()),
                events = evtsResult.getOrDefault(emptyList()),
                errorMessage = firstError?.let { it.localizedMessage ?: it.message ?: "Failed to load ride replay" }
            )
        }
    }

    init {
        viewModelScope.launch {
            val maxSpeedMps = rideDao.getAllTimeMaxSpeed() ?: 0f
            val topSpeedKmh = maxSpeedMps * 3.6f
            val appLocale = Locale.getDefault()
            val topSpeedStr = RvDateFormat.formatDecimal(topSpeedKmh, 0, appLocale)

            rideDao.getAllSessions().collectLatest { sessions ->
                _latestSessionId.value = sessions.firstOrNull()?.id
                var totalDistMeters = 0f
                var totalDurationSec = 0L

                for (session in sessions) {
                    totalDistMeters += session.totalDistanceMeters
                    val end = session.endTime ?: session.startTime
                    totalDurationSec += ((end - session.startTime) / 1000L).coerceAtLeast(0L)
                }

                val totalKm = totalDistMeters / 1000f
                val avgSpeedKmh = if (totalDurationSec > 0) (totalKm / (totalDurationSec / 3600f)) else 0f

                val hours = totalDurationSec / 3600
                val mins = (totalDurationSec % 3600) / 60
                val secs = totalDurationSec % 60
                val timeStr = RvDateFormat.formatDurationHms(hours, mins, secs, appLocale)

                _uiState.value = _uiState.value.copy(
                    totalDistance = RvDateFormat.formatDecimal(totalKm, 1, appLocale),
                    totalTime = timeStr,
                    avgSpeed = RvDateFormat.formatDecimal(avgSpeedKmh, 0, appLocale),
                    topSpeed = topSpeedStr,
                    totalRidesCount = sessions.size,
                    sessions = sessions,
                    speedDataPoints = emptyList()
                )
            }
        }

        syncRides()
    }

    private fun syncRides() {
        viewModelScope.launch {
            try {
                val unsynced = rideDao.getUnsyncedSessions()
                for (session in unsynced) {
                    if (session.endTime == null) continue
                    val startIso = java.time.Instant.ofEpochMilli(session.startTime).toString()
                    val endIso = java.time.Instant.ofEpochMilli(session.endTime).toString()
                    val syncReq = com.ridervoice.models.SyncRideRequest(
                        roomName = session.roomName,
                        startTime = startIso,
                        endTime = endIso,
                        distanceKm = session.totalDistanceMeters / 1000f,
                        privacyState = session.privacyState,
                        clientRideId = session.id
                    )
                    val syncRes = apiService.syncRide(syncReq)
                    if (syncRes.isSuccessful) {
                        rideDao.updateSession(session.copy(isSynced = true))
                    }
                }
            } catch (_: Exception) {
            }

            try {
                val response = apiService.getRideHistory()
                if (response.isSuccessful) {
                    val rides = response.body() ?: emptyList()

                    for (rideResponse in rides) {
                        try {
                            val startMs = RvDateFormat.parseIsoInstantEpochMillis(rideResponse.startTime) ?: continue
                            val endMs = rideResponse.endTime?.let { RvDateFormat.parseIsoInstantEpochMillis(it) }

                            val canonicalLocalId = rideResponse.clientRideId?.takeIf { it.isNotBlank() } ?: rideResponse.id
                            val existing = rideDao.getSessionById(canonicalLocalId)
                                ?: rideDao.getSessionById(rideResponse.id)
                            val remoteName = rideResponse.roomName?.trim()?.takeIf {
                                it.isNotBlank() && !com.ridervoice.services.RideRecorder.isUuidLike(it)
                            }
                            val localName = existing?.roomName?.trim()?.takeIf {
                                it.isNotBlank() && !com.ridervoice.services.RideRecorder.isUuidLike(it)
                            }
                            val resolvedRoomName = remoteName
                                ?: localName
                                ?: "Recorded Ride"

                            val entity = com.ridervoice.data.local.entities.RideSessionEntity(
                                id = existing?.id ?: canonicalLocalId,
                                roomName = resolvedRoomName,
                                startTime = startMs,
                                endTime = endMs,
                                totalDistanceMeters = rideResponse.distanceKm * 1000f,
                                isSynced = true,
                                notes = existing?.notes,
                                privacyState = rideResponse.privacyState.takeIf { it.isNotBlank() }
                                    ?: existing?.privacyState
                                    ?: "PRIVATE"
                            )
                            rideDao.insertSession(entity)
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
}
