package com.ridervoice.services

import com.google.android.gms.location.Priority
import com.ridervoice.models.RiderLocation
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class ThermalLevel { NORMAL, WARM, HOT, CRITICAL }

object LocationPolicy {
    fun intervalMs(
        speedKmh: Float,
        stationarySec: Int,
        thermal: ThermalLevel,
        batteryPct: Int,
        charging: Boolean
    ): Long {
        val speedTier = when {
            speedKmh < 3 && stationarySec > 60 -> 30_000L
            speedKmh < 15 -> 10_000L
            speedKmh < 60 -> 5_000L
            else -> 3_000L
        }
        val thermalTier = when (thermal) {
            ThermalLevel.NORMAL -> 0L
            ThermalLevel.WARM -> 10_000L
            ThermalLevel.HOT -> 20_000L
            ThermalLevel.CRITICAL -> 30_000L
        }
        val batteryTier = if (!charging && batteryPct < 15) 15_000L else 0L
        return maxOf(speedTier, thermalTier, batteryTier)
    }

    fun acceptsFix(ageMs: Long, accuracy: Float, elapsedMs: Long?, distance: Float, previousAccuracy: Float): Boolean {
        if (ageMs !in 0..30_000L || accuracy !in 0f..50f) return false
        if (elapsedMs == null) return true
        // Allow uncertainty on both readings and reacquisition after a signal gap.
        return elapsedMs > 0 && (elapsedMs >= 30_000 ||
            distance <= previousAccuracy + accuracy + elapsedMs * 0.1f)
    }

    fun acceptsRemote(fix: RiderLocation, previous: RiderLocation?, now: Long, maxAgeMs: Long): Boolean {
        if (fix.timestamp <= 0 || fix.timestamp !in (now - maxAgeMs)..(now + 5_000L) ||
            fix.lat !in -90.0..90.0 || fix.lng !in -180.0..180.0 ||
            fix.speed?.isFinite() == false || fix.heading?.isFinite() == false) return false
        if (previous == null || previous.timestamp !in (now - maxAgeMs)..(now + 5_000L)) return true
        val elapsed = fix.timestamp - previous.timestamp
        if (elapsed <= 0) return false
        // Chord length handles the date line. Allow GPS uncertainty and second-resolution mesh clocks.
        val dy = sin(Math.toRadians(fix.lat - previous.lat) / 2)
        val dx = sin(Math.toRadians(fix.lng - previous.lng) / 2)
        val chord = 12_742_000 * sqrt(dy * dy + cos(Math.toRadians(fix.lat)) *
            cos(Math.toRadians(previous.lat)) * dx * dx)
        return chord <= 60.0 + elapsed * 0.09
    }

    fun priority(speedKmh: Float, thermal: ThermalLevel, conservePower: Boolean = false): Int {
        return if (thermal >= ThermalLevel.HOT || (conservePower && speedKmh < 15f)) {
            Priority.PRIORITY_BALANCED_POWER_ACCURACY
        } else {
            Priority.PRIORITY_HIGH_ACCURACY
        }
    }
}
