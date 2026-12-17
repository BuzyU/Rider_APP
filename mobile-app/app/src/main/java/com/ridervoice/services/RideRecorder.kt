package com.ridervoice.services

import android.util.Log
import com.ridervoice.data.local.RideDao
import com.ridervoice.data.local.entities.ConvoyEventEntity
import com.ridervoice.data.local.entities.RawWaypointEntity
import com.ridervoice.data.local.entities.RideSessionEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class RideSummary(
    val sessionId: String,
    val durationMinutes: Int,
    val distanceKm: Float,
    val topSpeedKmh: Float,
    val roomName: String = ""
)

@Singleton
class RideRecorder internal constructor(
    private val rideDao: RideDao,
    private val locationService: LocationService,
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val activeRideRepository: com.ridervoice.state.ActiveRideRepository? = null
) {
    @Inject
    constructor(
        rideDao: RideDao,
        locationService: LocationService,
        activeRideRepository: com.ridervoice.state.ActiveRideRepository
    ) : this(rideDao, locationService, Dispatchers.IO, activeRideRepository)

    companion object {
        private const val TAG = "RideRecorder"
        private const val MIN_DISTANCE_METERS = 6.0
        private const val HIGH_SPEED_MPS = 36.1f
        private val UUID_REGEX = Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
        )

        internal fun isUuidLike(value: String): Boolean = UUID_REGEX.matches(value.trim())
    }

    private val recorderScope = CoroutineScope(ioDispatcher + SupervisorJob())

    // Each recording owns its GPS state until the final write, even during a fast rejoin.
    private class Recording(val session: RideSessionEntity, val roomKey: String) {
        @Volatile var name = session.roomName
        var last: RawWaypointEntity? = null
        var pending: RawWaypointEntity? = null
        var pendingThreshold = 3.0
        var distance = 0f
        lateinit var job: Job
    }
    private var active: Recording? = null
    private var finalizer: Job? = null

    private val _lastSummary = MutableStateFlow<RideSummary?>(null)
    val lastSummary: StateFlow<RideSummary?> = _lastSummary

    private val _isFinalizing = MutableStateFlow(false)
    val isFinalizing: StateFlow<Boolean> = _isFinalizing

    private fun resolveDisplayRoomName(rawRoomKey: String): String {
        val trimmedRaw = rawRoomKey.trim()
        val active = activeRideRepository?.state?.value
        if (active != null && (active.roomId == trimmedRaw || trimmedRaw.isBlank())) {
            val activeName = active.displayName.trim()
            if (activeName.isNotBlank() && !isUuidLike(activeName)) {
                return activeName
            }
        }
        val ended = activeRideRepository?.lastEnded?.value
        if (ended != null) {
            val endedName = ended.convoyName.trim()
            if (endedName.isNotBlank() && !isUuidLike(endedName)) {
                return endedName
            }
        }
        return trimmedRaw.ifBlank { "Ride" }
    }

    @Synchronized
    fun startRecording(roomName: String) {
        val resolvedName = resolveDisplayRoomName(roomName)
        active?.let { existing ->
            if (existing.roomKey == roomName) {
                if (!isUuidLike(resolvedName)) existing.name = resolvedName
                return
            }
            stopRecording()
        }
        val session = RideSessionEntity(
            id = UUID.randomUUID().toString(), roomName = resolvedName, startTime = System.currentTimeMillis()
        )
        _lastSummary.value = null
        val recording = Recording(session, roomName)
        active = recording
        recording.job = recorderScope.launch {
            withContext(NonCancellable) { rideDao.insertSession(session) }
            locationService.currentLocation.collect { loc ->
                if (loc == null || loc.latitude !in -90.0..90.0 || loc.longitude !in -180.0..180.0) return@collect
                val now = System.currentTimeMillis()
                val time = loc.time.takeIf { it in (now - 30_000)..now } ?: now
                if (time < (recording.last?.timestamp ?: 0L)) return@collect
                val point = RawWaypointEntity(sessionId = session.id, lat = loc.latitude, lng = loc.longitude,
                    speedMps = loc.speed.coerceAtLeast(0f), heading = loc.bearing, timestamp = time)
                val previous = recording.last
                val distance = previous?.let { haversineMeters(it.lat, it.lng, point.lat, point.lng) } ?: 0.0
                val uncertainty = loc.accuracy.toDouble() * if (point.speedMps < 1f) 1.5 else 0.75
                if (previous != null && distance < maxOf(MIN_DISTANCE_METERS, uncertainty)) {
                    recording.pendingThreshold = maxOf(3.0, uncertainty)
                    recording.pending = point
                    return@collect
                }
                // Persist the first fix immediately and never cancel a Room write halfway through.
                withContext(NonCancellable) {
                    recordPoint(recording, point, distance)
                    if (point.speedMps > HIGH_SPEED_MPS) {
                        rideDao.insertEvent(ConvoyEventEntity(sessionId = session.id, eventType = "HIGH_SPEED_ZONE",
                            lat = point.lat, lng = point.lng, timestamp = point.timestamp))
                    }
                }
            }
        }
    }

    private suspend fun recordPoint(recording: Recording, point: RawWaypointEntity, meters: Double) {
        rideDao.insertWaypoint(point)
        recording.distance += meters.toFloat().coerceAtMost(1_000f)
        recording.last = point
        recording.pending = null
    }

    @Synchronized
    fun stopRecording() {
        val recording = active ?: return
        active = null
        val endTime = System.currentTimeMillis()
        recording.job.cancel()
        val previous = finalizer
        _isFinalizing.value = true
        finalizer = recorderScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                previous?.join()
                recording.job.join()
                val sid = recording.session.id
                val saved = rideDao.getSessionById(sid)
                val existing = saved ?: recording.session
                val last = recording.last
                val pending = recording.pending
                if (last != null && pending != null) {
                    val distance = haversineMeters(last.lat, last.lng, pending.lat, pending.lng)
                    if (distance >= recording.pendingThreshold) recordPoint(recording, pending, distance)
                }
                val updated = existing.copy(roomName = recording.name, endTime = endTime,
                    totalDistanceMeters = recording.distance, isSynced = false)
                if (saved == null) rideDao.insertSession(updated)
                else rideDao.updateSession(updated)
                val speed = rideDao.getMaxSpeed(sid) ?: 0f
                synchronized(this@RideRecorder) {
                    if (finalizer === coroutineContext[Job] && active == null) {
                        _lastSummary.value = RideSummary(sid,
                            ((endTime - existing.startTime) / 60000L).toInt().coerceAtLeast(0),
                            recording.distance / 1000f, speed * 3.6f, updated.roomName)
                    }
                }
            } finally {
                synchronized(this@RideRecorder) {
                    if (finalizer === coroutineContext[Job]) {
                        finalizer = null
                        _isFinalizing.value = false
                    }
                }
            }
        }
        finalizer?.start()
    }

    fun saveSessionTitle(
        title: String?,
        fallbackRoomName: String? = null,
        notes: String? = null,
        privacyState: String? = null
    ) {
        val summary = _lastSummary.value
        val sessionId = summary?.sessionId
        if (sessionId == null) {
            _lastSummary.value = null
            return
        }
        val trimmedTitle = title?.trim().orEmpty()
        val trimmedFallback = fallbackRoomName?.trim().orEmpty()
        val trimmedNotes = notes?.trim()?.takeIf { it.isNotBlank() }
        val normalizedPrivacy = privacyState?.trim()?.takeIf { it.isNotBlank() }
        recorderScope.launch {
            try {
                val existing = rideDao.getSessionById(sessionId)
                if (existing != null) {
                    val resolvedName = when {
                        trimmedTitle.isNotBlank() -> trimmedTitle
                        trimmedFallback.isNotBlank() && !isUuidLike(trimmedFallback) -> trimmedFallback
                        existing.roomName.isNotBlank() && !isUuidLike(existing.roomName) -> existing.roomName
                        trimmedFallback.isNotBlank() -> trimmedFallback
                        else -> existing.roomName
                    }
                    val targetName = resolvedName.ifBlank { existing.roomName }
                    val targetPrivacy = normalizedPrivacy ?: existing.privacyState
                    val targetNotes = trimmedNotes ?: existing.notes
                    if (targetName != existing.roomName ||
                        targetPrivacy != existing.privacyState ||
                        targetNotes != existing.notes
                    ) {
                        rideDao.updateSession(
                            existing.copy(
                                roomName = targetName,
                                notes = targetNotes,
                                privacyState = targetPrivacy,
                                isSynced = false
                            )
                        )
                        Log.i(TAG, "Saved ride session metadata for $sessionId: $targetName (privacy=$targetPrivacy)")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update ride session title: ${e.message}")
            } finally {
                _lastSummary.compareAndSet(summary, null)
            }
        }
    }

    fun discardLastSession() {
        val summary = _lastSummary.value ?: return
        _lastSummary.value = null
        recorderScope.launch {
            rideDao.deleteWaypointsForSession(summary.sessionId)
            rideDao.deleteEventsForSession(summary.sessionId)
            rideDao.deleteSession(summary.sessionId)
            Log.i(TAG, "Discarded ride session: ${summary.sessionId}")
        }
    }

    fun clearSummary() {
        _lastSummary.value = null
    }

    private fun haversineMeters(
        lat1: Double, lon1: Double,
        lat2: Double, lon2: Double
    ): Double {
        val R = 6_371_000.0
        val p = Math.PI / 180
        val a = 0.5 - Math.cos((lat2 - lat1) * p) / 2 +
                Math.cos(lat1 * p) * Math.cos(lat2 * p) *
                (1 - Math.cos((lon2 - lon1) * p)) / 2
        return 2 * R * Math.asin(Math.sqrt(a))
    }
}
