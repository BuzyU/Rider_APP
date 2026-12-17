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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import java.util.Locale
import com.ridervoice.ui.theme.RvDateFormat
import com.ridervoice.data.RecordedTrack
import com.ridervoice.network.privateRecords
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.Retrofit

enum class TrackStatus { BUSY, SAVED, RESTORED, MISSING, LONGER, FAILED }

data class RideStatsState(
    val totalDistance: String = "0.0",
    val totalTime: String = "00:00:00",
    val avgSpeed: String = "0",
    val topSpeed: String = "0",
    val speedDataPoints: List<Float> = listOf(0f, 28f, 45f, 64f, 88f, 76f, 95f, 68f, 42f, 0f),
    val elevationDataPoints: List<Float> = listOf(620f, 680f, 740f, 890f, 1120f, 1340f, 1420f, 1280f, 950f, 650f),
    val totalRidesCount: Int = 0,
    val nextCursor: String? = null,
    val loadingOlder: Boolean = false,
    val olderFailed: Boolean = false,
    val sessions: List<com.ridervoice.data.local.entities.RideSessionEntity> = emptyList()
)

@HiltViewModel
class RideStatsViewModel @Inject constructor(
    private val rideDao: RideDao,
    private val apiService: com.ridervoice.network.ApiService,
    retrofit: Retrofit? = null
) : ViewModel() {
    private val records by lazy { retrofit?.privateRecords() }

    private val _uiState = MutableStateFlow(RideStatsState())
    val uiState: StateFlow<RideStatsState> = _uiState.asStateFlow()

    data class ReplayData(
        val sessionId: String,
        val session: com.ridervoice.data.local.entities.RideSessionEntity? = null,
        val waypoints: List<com.ridervoice.data.local.entities.RawWaypointEntity> = emptyList(),
        val events: List<com.ridervoice.data.local.entities.ConvoyEventEntity> = emptyList(),
        val errorMessage: String? = null,
        val trackStatus: TrackStatus? = null
    )

    private val _replayData = MutableStateFlow<ReplayData?>(null)
    val replayData: StateFlow<ReplayData?> = _replayData.asStateFlow()

    private val _latestSessionId = MutableStateFlow<String?>(null)
    val latestSessionId: StateFlow<String?> = _latestSessionId.asStateFlow()

    private var replayJob: kotlinx.coroutines.Job? = null
    private val restoreLock = kotlinx.coroutines.sync.Mutex()
    fun loadReplay(requestedRideId: String) {
        replayJob?.cancel()
        replayJob = viewModelScope.launch {
            _replayData.value = null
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

            coroutineContext.ensureActive()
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
            // An existing private backup can be downloaded without uploading any local coordinates.
            val session = sessionResult.getOrNull()
            if (firstError == null && session?.isSynced == true && session.endTime != null &&
                wptsResult.getOrNull()?.size == 0) transferTrack()
        }
    }

    // Only the explicit backup action uploads a completed ride. Opening history never uploads GPS points.
    fun transferTrack() {
        val current = _replayData.value ?: return
        if (current.session?.endTime == null || current.trackStatus == TrackStatus.BUSY) return
        val api = records ?: return
        _replayData.value = current.copy(trackStatus = TrackStatus.BUSY)
        viewModelScope.launch {
            val id = current.sessionId
            val result = try {
                if (current.waypoints.isNotEmpty() && current.trackStatus != TrackStatus.LONGER) {
                    val track = withContext(Dispatchers.Default) { RecordedTrack.encode(current.waypoints) }
                    var response = api.backUpTrack(id, track)
                    if (response.code() == 404 && !current.session.isSynced) {
                        // The rider can tap Backup before the logbook has finished syncing the ride.
                        if (syncMetadata(current.session)) response = api.backUpTrack(id, track)
                    }
                    current.copy(trackStatus = when {
                        response.isSuccessful -> TrackStatus.SAVED
                        response.code() == 409 -> TrackStatus.LONGER
                        else -> TrackStatus.FAILED
                    })
                } else {
                    val response = api.track(id)
                    if (response.code() == 404) current.copy(trackStatus = TrackStatus.MISSING)
                    else {
                        val points = withContext(Dispatchers.Default) {
                            RecordedTrack.decode(id, requireNotNull(response.body()))
                        }
                        val restored = restoreLock.withLock {
                            rideDao.restoreLongerTrack(id, points)
                        }
                        current.copy(waypoints = restored, trackStatus = TrackStatus.RESTORED)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                current.copy(trackStatus = TrackStatus.FAILED)
            }
            if (_replayData.value?.sessionId == id) _replayData.value = result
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

    private val metadataLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun syncMetadata(session: com.ridervoice.data.local.entities.RideSessionEntity): Boolean =
        metadataLock.withLock {
            val end = session.endTime ?: return@withLock false
            val latest = rideDao.getSessionById(session.id) ?: return@withLock false
            if (latest.isSynced) return@withLock true
            val request = com.ridervoice.models.SyncRideRequest(
                roomName = session.roomName,
                startTime = java.time.Instant.ofEpochMilli(session.startTime).toString(),
                endTime = java.time.Instant.ofEpochMilli(end).toString(),
                distanceKm = session.totalDistanceMeters / 1000f,
                privacyState = session.privacyState,
                clientRideId = session.id
            )
            if (!apiService.syncRide(request).isSuccessful) return@withLock false
            rideDao.updateSession(latest.copy(isSynced = true))
            true
        }

    private fun syncRides() {
        viewModelScope.launch {
            try {
                val unsynced = rideDao.getUnsyncedSessions()
                for (session in unsynced) {
                    if (session.endTime == null) continue
                    syncMetadata(session)
                }
            } catch (_: Exception) {
            }

            fetchHistory(null)
        }
    }

    fun loadOlder() {
        val cursor = _uiState.value.nextCursor ?: return
        if (_uiState.value.loadingOlder) return
        _uiState.value = _uiState.value.copy(loadingOlder = true, olderFailed = false)
        viewModelScope.launch { fetchHistory(cursor) }
    }

    private suspend fun fetchHistory(cursor: String?) {
        try {
            val response = if (cursor == null) apiService.getRideHistory()
                else requireNotNull(records).olderRides(cursor)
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
                        // REPLACE deletes the prior row and cascades to recorded convoy events.
                        if (existing == null) rideDao.insertSession(entity)
                        else if (existing != entity) rideDao.updateSession(entity)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                }
                val next = response.headers()["X-Next-Cursor"]?.takeIf { it.isNotBlank() && it != cursor }
                _uiState.value = _uiState.value.copy(nextCursor = next, olderFailed = false)
            } else if (cursor != null) {
                _uiState.value = _uiState.value.copy(olderFailed = true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (cursor != null) _uiState.value = _uiState.value.copy(olderFailed = true)
        } finally {
            _uiState.value = _uiState.value.copy(loadingOlder = false)
        }
    }
}
