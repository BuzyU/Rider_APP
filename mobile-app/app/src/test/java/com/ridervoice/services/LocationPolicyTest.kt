package com.ridervoice.services

import com.google.android.gms.location.Priority
import org.junit.Assert.assertEquals
import org.junit.Test

class LocationPolicyTest {
    @Test
    fun remotePositionsHandleDateLineAndRejectStaleOrMalformedSamples() {
        val start = com.ridervoice.models.RiderLocation("peer", 0.0, 179.9999, null, null, 100_000L)
        val next = start.copy(lng = -179.9999, timestamp = 101_000L)
        fun valid(fix: com.ridervoice.models.RiderLocation) = LocationPolicy.acceptsRemote(fix, start, 101_000L, 60_000L)
        assertEquals(true, valid(next))
        assertEquals(false, valid(start))
        assertEquals(false, valid(next.copy(lat = Double.NaN)))
        assertEquals(false, valid(next.copy(lng = 0.0)))
        assertEquals(false, valid(next.copy(timestamp = 999_000L)))
    }


    @Test
    fun stationarySpeedProduces30SecondInterval() {
        val interval = LocationPolicy.intervalMs(
            speedKmh = 1.0f,
            stationarySec = 65,
            thermal = ThermalLevel.NORMAL,
            batteryPct = 80,
            charging = true
        )
        assertEquals(30_000L, interval)
    }

    @Test
    fun highSpeedProduces3SecondInterval() {
        val interval = LocationPolicy.intervalMs(
            speedKmh = 80.0f,
            stationarySec = 0,
            thermal = ThermalLevel.NORMAL,
            batteryPct = 80,
            charging = true
        )
        assertEquals(3_000L, interval)
    }

    @Test
    fun thermalHotScalesIntervalUp() {
        val interval = LocationPolicy.intervalMs(
            speedKmh = 80.0f,
            stationarySec = 0,
            thermal = ThermalLevel.HOT,
            batteryPct = 80,
            charging = true
        )
        assertEquals(20_000L, interval)
    }

    @Test
    fun lowBatteryWhenUnpluggedScalesIntervalToAtLeast15Seconds() {
        val interval = LocationPolicy.intervalMs(
            speedKmh = 70.0f,
            stationarySec = 0,
            thermal = ThermalLevel.NORMAL,
            batteryPct = 10,
            charging = false
        )
        assertEquals(15_000L, interval)
    }

    @Test
    fun rejectsStaleCoarseReorderedAndImpossibleFixes() {
        assertEquals(true, LocationPolicy.acceptsFix(200, 6f, 5000, 120f, 8f))
        assertEquals(false, LocationPolicy.acceptsFix(40_000, 5f, null, 0f, 0f))
        assertEquals(false, LocationPolicy.acceptsFix(100, 200f, null, 0f, 0f))
        assertEquals(false, LocationPolicy.acceptsFix(100, 5f, -100, 1f, 5f))
        assertEquals(false, LocationPolicy.acceptsFix(100, 5f, 3000, 1000f, 5f))
    }

    @Test
    fun keepsGpsAtLowSpeedUnlessConservingPowerOrHot() {
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, LocationPolicy.priority(10f, ThermalLevel.NORMAL))
        assertEquals(
            Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            LocationPolicy.priority(speedKmh = 10.0f, thermal = ThermalLevel.NORMAL, conservePower = true)
        )
        assertEquals(
            Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            LocationPolicy.priority(speedKmh = 70.0f, thermal = ThermalLevel.HOT)
        )
        assertEquals(
            Priority.PRIORITY_HIGH_ACCURACY,
            LocationPolicy.priority(speedKmh = 70.0f, thermal = ThermalLevel.NORMAL)
        )
    }
}
