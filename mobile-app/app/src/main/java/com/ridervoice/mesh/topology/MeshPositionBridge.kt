package com.ridervoice.mesh.topology

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import com.ridervoice.mesh.MeshConfig
import com.ridervoice.models.RiderLocation
import com.ridervoice.services.LocationPolicy
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

interface PositionSource {
    fun latestPosition(memberId: String): PositionFix?
}

object NoOpPositionSource : PositionSource {
    override fun latestPosition(memberId: String): PositionFix? = null
}

class AndroidPositionSource(
    context: Context,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxAgeMs: Long = 30_000L
) : PositionSource {
    private val appContext = context.applicationContext ?: context

    @SuppressLint("MissingPermission")
    override fun latestPosition(memberId: String): PositionFix? {
        val hasFine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val now = clock()
        val candidates = ArrayList<Location>(2)
        runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            ?.takeIf { it.time <= 0L || (now - it.time) in 0L..maxAgeMs }
            ?.let(candidates::add)
        runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
            ?.takeIf { it.time <= 0L || (now - it.time) in 0L..maxAgeMs }
            ?.let(candidates::add)
        val best = candidates.minByOrNull { if (it.hasAccuracy()) it.accuracy else Float.MAX_VALUE } ?: return null

        val accDeci = if (best.hasAccuracy()) {
            (best.accuracy * 10f).roundToInt().coerceIn(0, PositionFix.UNKNOWN_ACCURACY_DECIMETERS - 1)
        } else {
            PositionFix.UNKNOWN_ACCURACY_DECIMETERS
        }
        val speedCms = if (best.hasSpeed()) (best.speed * 100f).roundToInt().coerceIn(0, 0xFFFF) else 0
        val headingDeci = if (best.hasBearing()) {
            (((best.bearing % 360f) + 360f) % 360f * 10f).roundToInt().coerceIn(0, 3600)
        } else 0
        return PositionFix(
            memberId = memberId,
            timestampSec = (best.time / 1000L).toInt(),
            latE6 = (best.latitude * 1_000_000.0).roundToInt(),
            lonE6 = (best.longitude * 1_000_000.0).roundToInt(),
            accuracyDecimeters = accDeci,
            speedCms = speedCms,
            headingDeciDeg = headingDeci
        )
    }
}

/**
 * Coordinates throttled `0x81` / `0x84` GNSS position sharing and fresher peer position snapshots
 * for [TopologyEngine], [com.ridervoice.state.RoomViewModel],
 * and [com.ridervoice.ui.screens.map.ConvoyMapViewModel].
 */
class MeshPositionBridge(
    private val source: PositionSource = NoOpPositionSource,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val maxAgeMs: Long = 30_000L
) {
    private val remotePositions = ConcurrentHashMap<String, Pair<PositionFix, Long>>()
    private val _remoteLocations = MutableStateFlow<Map<String, RiderLocation>>(emptyMap())
    val remoteLocations: StateFlow<Map<String, RiderLocation>> = _remoteLocations.asStateFlow()

    @Volatile private var lastBroadcastMs: Long = 0L
    @Volatile private var pushedLocalFix: Pair<PositionFix, Long>? = null

    fun updateLocalLocation(location: Location) {
        val now = clock()
        if (location.time !in (now - maxAgeMs)..(now + 5_000L) ||
            location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
        val accDeci = if (location.hasAccuracy()) {
            (location.accuracy * 10f).roundToInt().coerceIn(0, PositionFix.UNKNOWN_ACCURACY_DECIMETERS - 1)
        } else {
            // Emulator / simulated geo fix sometimes omits accuracy; treat as valid local fix
            50
        }
        val speedCms = if (location.hasSpeed()) (location.speed * 100f).roundToInt().coerceIn(0, 0xFFFF) else 0
        val headingDeci = if (location.hasBearing()) {
            (((location.bearing % 360f) + 360f) % 360f * 10f).roundToInt().coerceIn(0, 3600)
        } else 0
        val fixTimeMs = location.time
        val tsSec = (fixTimeMs / 1000L).toInt()
        val fix = PositionFix(
            memberId = "",
            timestampSec = tsSec,
            latE6 = (location.latitude * 1_000_000.0).roundToInt(),
            lonE6 = (location.longitude * 1_000_000.0).roundToInt(),
            accuracyDecimeters = accDeci,
            speedCms = speedCms,
            headingDeciDeg = headingDeci
        )
        pushedLocalFix = fix to fixTimeMs
    }

    @Synchronized
    fun seedOnlineRemoteLocations(locations: Map<String, RiderLocation>) {
        if (locations.isEmpty()) return
        val now = clock()
        var updated = false
        for ((riderId, loc) in locations) {
            if (riderId.isBlank()) continue
            if (!LocationPolicy.acceptsRemote(loc, _remoteLocations.value[riderId], now, maxAgeMs)) continue
            val fix = PositionFix(
                memberId = riderId,
                timestampSec = (loc.timestamp / 1000L).toInt(),
                latE6 = (loc.lat * 1_000_000.0).roundToInt(),
                lonE6 = (loc.lng * 1_000_000.0).roundToInt(),
                accuracyDecimeters = 50,
                speedCms = ((loc.speed ?: 0f) * 100f).roundToInt().coerceIn(0, 0xFFFF),
                headingDeciDeg = ((((loc.heading ?: 0f) % 360f) + 360f) % 360f * 10f).roundToInt().coerceIn(0, 3600)
            )
            remotePositions[riderId] = fix to loc.timestamp
            updated = true
        }
        if (updated) publishRemoteLocations(now)
    }

    private fun latestLocalFix(localMemberId: String): PositionFix? {
        val now = clock()
        val pushed = pushedLocalFix?.takeIf { now - it.second <= maxAgeMs }?.first
        val resolved = if (pushed != null) pushed.copy(memberId = localMemberId) else source.latestPosition(localMemberId)
        return resolved?.takeIf { it.isAccurate() }
    }

    private fun publishRemoteLocations(now: Long) {
        remotePositions.entries.removeIf { now - it.value.second > maxAgeMs }
        val map = LinkedHashMap<String, RiderLocation>(remotePositions.size)
        remotePositions.forEach { (id, pair) ->
            val fix = pair.first
            map[id] = RiderLocation(
                riderId = id,
                lat = fix.latDeg,
                lng = fix.lonDeg,
                speed = fix.speedMps,
                heading = fix.headingDeg,
                timestamp = pair.second
            )
        }
        _remoteLocations.value = map
    }

    @Synchronized
    fun recordRemotePosition(fix: PositionFix) {
        if (fix.memberId.isBlank()) return
        val now = clock()
        if (fix.accuracyDecimeters < 0 || !fix.isAccurate()) return
        val sample = RiderLocation(fix.memberId, fix.latDeg, fix.lonDeg, fix.speedMps,
            fix.headingDeg, fix.timestampSec.toLong() * 1000L)
        if (!LocationPolicy.acceptsRemote(sample, _remoteLocations.value[fix.memberId], now, maxAgeMs)) return
        remotePositions[fix.memberId] = fix to sample.timestamp
        publishRemoteLocations(now)
    }

    fun maybeBuildPositionBroadcast(localMemberId: String): ByteArray? {
        val now = clock()
        if (now - lastBroadcastMs < MeshConfig.POSITION_BROADCAST_INTERVAL_MS) return null
        val fix = latestLocalFix(localMemberId) ?: return null
        lastBroadcastMs = now
        return MeshControlExtension.encodePosition(fix)
    }

    fun maybeBuildRichPositionBroadcast(localMemberId: String): ByteArray? {
        val now = clock()
        if (now - lastBroadcastMs < MeshConfig.POSITION_BROADCAST_INTERVAL_MS) return null
        val fix = latestLocalFix(localMemberId) ?: return null
        lastBroadcastMs = now
        return MeshControlExtension.encodeRichPosition(fix)
    }

    @Synchronized
    fun snapshotPositions(localMemberId: String?): Map<String, PositionFix> {
        val now = clock()
        publishRemoteLocations(now)
        val result = HashMap<String, PositionFix>(remotePositions.size + 1)
        remotePositions.forEach { (id, pair) ->
            result[id] = pair.first
        }
        if (!localMemberId.isNullOrBlank()) {
            latestLocalFix(localMemberId)?.let { localFix ->
                result[localMemberId] = localFix
            }
        }
        return result
    }

    @Synchronized
    fun clear() {
        remotePositions.clear()
        pushedLocalFix = null
        lastBroadcastMs = 0L
        _remoteLocations.value = emptyMap()
    }
}
