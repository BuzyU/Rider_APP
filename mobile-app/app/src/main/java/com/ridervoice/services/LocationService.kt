package com.ridervoice.services

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.os.BatteryManager
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import androidx.core.app.ActivityCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocationService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val thermalManager: ThermalManager
) {
    companion object {
        private const val TAG = "LocationService"
        private const val BATTERY_CACHE_TTL_MS = 60_000L
    }

    @Volatile private var cachedBatteryState: Pair<Int, Boolean> = 50 to false
    @Volatile private var lastBatteryReadMs: Long = 0L

    private val fusedClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(context)

    private val _currentLocation = MutableStateFlow<Location?>(null)
    val currentLocation: StateFlow<Location?> = _currentLocation.asStateFlow()

    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking.asStateFlow()

    @Volatile private var currentIntervalMs = 5_000L
    @Volatile private var currentPriority = Priority.PRIORITY_HIGH_ACCURACY
    @Volatile private var isNetworkDegraded = false

    private var handlerThread: HandlerThread? = null

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            if (!_isTracking.value) return
            val previous = _currentLocation.value
            val now = android.os.SystemClock.elapsedRealtimeNanos()
            val candidate = result.locations.asReversed().firstOrNull { fix ->
                fix.hasAccuracy() && fix.latitude in -90.0..90.0 && fix.longitude in -180.0..180.0 &&
                    LocationPolicy.acceptsFix((now - fix.elapsedRealtimeNanos) / 1_000_000, fix.accuracy,
                        previous?.let { (fix.elapsedRealtimeNanos - it.elapsedRealtimeNanos) / 1_000_000 },
                        previous?.distanceTo(fix) ?: 0f, previous?.accuracy ?: 0f)
            } ?: return
            // Keep the latest fix time and accuracy while suppressing stationary GPS jitter.
            val loc = if (previous != null && previous.hasSpeed() && candidate.hasSpeed() &&
                previous.speed < 0.7f && candidate.speed < 0.7f &&
                previous.distanceTo(candidate) <= minOf(12f, maxOf(previous.accuracy, candidate.accuracy))) {
                Location(candidate).apply {
                    latitude = previous.latitude
                    longitude = previous.longitude
                }
            } else candidate
            com.ridervoice.diagnostics.PowerProbe.recordGpsFix()
            _currentLocation.value = loc
            maybeUpdateInterval(loc)
        }
    }

    @SuppressLint("MissingPermission")
    fun startTracking() {
        if (!hasPermission()) {
            Log.e(TAG, "ACCESS_FINE_LOCATION permission not granted - cannot start tracking")
            return
        }
        if (_isTracking.value) return

        _isTracking.value = true
        stationaryStartTime = 0L

        if (handlerThread == null) {
            handlerThread = HandlerThread("LocationHandlerThread").apply { start() }
        }

        currentIntervalMs = 5_000L
        currentPriority = Priority.PRIORITY_HIGH_ACCURACY
        updateLocationRequest(currentPriority, currentIntervalMs)
        Log.i(TAG, "Location tracking started on dedicated HandlerThread")
    }

    private var stationaryStartTime: Long = 0L

    fun stopTracking() {
        _isTracking.value = false
        _currentLocation.value = null
        stationaryStartTime = 0L
        fusedClient.removeLocationUpdates(locationCallback)
        handlerThread?.quitSafely()
        handlerThread = null
        Log.i(TAG, "Location tracking stopped")
    }

    fun setNetworkDegraded(degraded: Boolean) {
        if (isNetworkDegraded == degraded) return
        isNetworkDegraded = degraded
        _currentLocation.value?.let { maybeUpdateInterval(it) }
    }

    @SuppressLint("MissingPermission")
    fun updatePollingInterval(intervalMs: Long) {
        if (!_isTracking.value || !hasPermission()) return
        if (intervalMs == currentIntervalMs) return

        currentIntervalMs = intervalMs
        updateLocationRequest(currentPriority, currentIntervalMs)
        Log.d(TAG, "Polling interval changed to ${intervalMs}ms")
    }

    @SuppressLint("MissingPermission")
    private fun maybeUpdateInterval(loc: Location) {
        if (!_isTracking.value || !hasPermission()) return
        val now = System.currentTimeMillis()
        val speedMps = loc.speed
        val speedKmh = speedMps * 3.6f

        if (speedMps < 1.0f) {
            if (stationaryStartTime == 0L) stationaryStartTime = now
        } else {
            stationaryStartTime = 0L
        }

        val stationarySec = if (stationaryStartTime > 0L) ((now - stationaryStartTime) / 1000L).toInt() else 0
        val (batteryPct, charging) = readBatteryState()
        val thermal = thermalManager.thermalLevel.value

        var desiredInterval = LocationPolicy.intervalMs(speedKmh, stationarySec, thermal, batteryPct, charging)
        if (isNetworkDegraded && desiredInterval < 10_000L) {
            desiredInterval = 10_000L
        }
        val desiredPriority = LocationPolicy.priority(speedKmh, thermal, !charging && batteryPct < 15)

        if (desiredInterval != currentIntervalMs || desiredPriority != currentPriority) {
            currentIntervalMs = desiredInterval
            currentPriority = desiredPriority
            updateLocationRequest(currentPriority, currentIntervalMs)
            com.ridervoice.utils.RvLog.loc("interval=$currentIntervalMs priority=$currentPriority thermal=$thermal speedKmh=$speedKmh")
        }
    }

    @SuppressLint("MissingPermission")
    private fun updateLocationRequest(priority: Int, intervalMs: Long) {
        fusedClient.removeLocationUpdates(locationCallback)
        val request = LocationRequest.Builder(priority, intervalMs)
            .setMaxUpdateAgeMillis(0)
            .setWaitForAccurateLocation(true)
            .build()
        val looper = handlerThread?.looper ?: Looper.getMainLooper()
        fusedClient.requestLocationUpdates(request, locationCallback, looper)
    }

    private fun readBatteryState(nowMs: Long = System.currentTimeMillis()): Pair<Int, Boolean> {
        if (lastBatteryReadMs > 0L && (nowMs - lastBatteryReadMs) < BATTERY_CACHE_TTL_MS) {
            return cachedBatteryState
        }
        return try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val intent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(null, filter)
            }
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 50
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: 100
            val pct = if (scale > 0) (level * 100) / scale else 50
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            (pct to isCharging).also {
                cachedBatteryState = it
                lastBatteryReadMs = nowMs
            }
        } catch (e: Exception) {
            Log.w(TAG, "readBatteryState failed: ${e.message}")
            cachedBatteryState
        }
    }

    private fun hasPermission(): Boolean =
        ActivityCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
}
