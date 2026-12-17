package com.ridervoice.navigation

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Pure-Kotlin coordinate pair (zero Android framework dependency). */
data class GeoPoint(
    val lat: Double,
    val lng: Double
)

/** Single turn-by-turn step parsed from Google Directions or OSRM. */
data class RouteStep(
    val instruction: String,
    val distanceMeters: Int,
    val endLat: Double,
    val endLng: Double
)

/** Per-rider multi-leg progression state over a shared convoy route. */
enum class RouteLegState {
    NO_ROUTE,
    TO_START,
    AT_START,
    TO_DEST,
    ARRIVED,
    OFF_ROUTE
}

/** Immutable snapshot emitted after each GPS update or route update. */
data class RouteLegSnapshot(
    val state: RouteLegState = RouteLegState.NO_ROUTE,
    val preOffRouteState: RouteLegState = RouteLegState.NO_ROUTE,
    val activeStepIndex: Int = 0,
    val currentInstruction: String? = null,
    val distanceToActiveTargetMeters: Int? = null,
    val bearingToActiveTargetDeg: Int? = null,
    val isApproximateLeg1: Boolean = false,
    val gpsLost: Boolean = false,
    val offRouteCount: Int = 0,
    val shouldReroute: Boolean = false
)

/**
 * Pure-Kotlin state machine tracking a rider's local progression through a two-leg convoy route:
 * - Leg 1 (`TO_START`): rider's current position -> convoy start/meetup point
 * - `AT_START`: rider reached the start/meetup point (3 consecutive fixes or 5 s dwell inside effective radius)
 * - Leg 2 (`TO_DEST`): convoy start -> optional stops -> destination
 * - `ARRIVED`: rider reached destination
 * - `OFF_ROUTE`: rider strayed > 120 m off active leg polyline for >= 8 s (triggers throttled re-route)
 *
 * Offline behavior:
 * - Arrival detection runs on local GPS only (works 100% offline).
 * - Leg 2 uses the cached polyline from ride start.
 * - Leg 1 without directions falls back to straight-line distance & bearing clearly marked "approximate".
 */
class RouteLegStateMachine(
    private val arrivalRadiusMeters: Double = DEFAULT_ARRIVAL_RADIUS_M,
    private val requiredArrivalFixes: Int = DEFAULT_ARRIVAL_FIXES,
    private val requiredArrivalDwellMs: Long = DEFAULT_ARRIVAL_DWELL_MS,
    private val offRouteThresholdMeters: Double = DEFAULT_OFF_ROUTE_THRESHOLD_M,
    private val offRouteDurationMs: Long = DEFAULT_OFF_ROUTE_DURATION_MS,
    private val rerouteCooldownMs: Long = DEFAULT_REROUTE_COOLDOWN_MS,
    private val gpsLossTimeoutMs: Long = DEFAULT_GPS_LOSS_TIMEOUT_MS
) {
    private var startPoint: GeoPoint? = null
    private var destPoint: GeoPoint? = null
    private var leg1Polyline: List<GeoPoint> = emptyList()
    private var leg1Steps: List<RouteStep> = emptyList()
    private var leg2Polyline: List<GeoPoint> = emptyList()
    private var leg2Steps: List<RouteStep> = emptyList()
    private var isOffline: Boolean = false

    private var state: RouteLegState = RouteLegState.NO_ROUTE
    private var preOffRouteState: RouteLegState = RouteLegState.NO_ROUTE
    private var hasReceivedFirstFixForRoute: Boolean = false

    // Arrival & overshoot tracking
    private var consecutiveInRadius: Int = 0
    private var inRadiusSinceMs: Long = -1L
    private var closestStartDistanceMeters: Double = Double.POSITIVE_INFINITY
    private var startEffectiveRadiusAtClosest: Double = arrivalRadiusMeters

    // Off-route tracking
    private var offRouteSinceMs: Long = -1L
    private var lastRerouteRequestMs: Long = -1L
    private var offRouteCount: Int = 0

    // GPS loss tracking
    private var lastFixMs: Long = -1L
    private var gpsLost: Boolean = false

    // Step progression tracking
    private var activeStepIndex: Int = 0

    var snapshot: RouteLegSnapshot = RouteLegSnapshot()
        private set

    fun setRoute(
        start: GeoPoint?,
        destination: GeoPoint?,
        leg1Poly: List<GeoPoint> = emptyList(),
        leg1Steps: List<RouteStep> = emptyList(),
        leg2Poly: List<GeoPoint> = emptyList(),
        leg2Steps: List<RouteStep> = emptyList(),
        offline: Boolean = false,
        preserveProgressIfSameEndpoints: Boolean = true
    ): RouteLegSnapshot {
        val sameEndpoints = preserveProgressIfSameEndpoints &&
            pointsNearlyEqual(startPoint, start) &&
            pointsNearlyEqual(destPoint, destination)

        startPoint = start
        destPoint = destination
        if (leg1Poly.isNotEmpty() || !sameEndpoints) leg1Polyline = leg1Poly
        if (leg1Steps.isNotEmpty() || !sameEndpoints) this.leg1Steps = leg1Steps
        if (leg2Poly.isNotEmpty() || !sameEndpoints) leg2Polyline = leg2Poly
        if (leg2Steps.isNotEmpty() || !sameEndpoints) this.leg2Steps = leg2Steps
        isOffline = offline

        if (!sameEndpoints) {
            hasReceivedFirstFixForRoute = false
            consecutiveInRadius = 0
            inRadiusSinceMs = -1L
            closestStartDistanceMeters = Double.POSITIVE_INFINITY
            offRouteSinceMs = -1L
            activeStepIndex = 0
            state = when {
                start != null -> RouteLegState.TO_START
                destination != null -> RouteLegState.TO_DEST
                else -> RouteLegState.NO_ROUTE
            }
            preOffRouteState = state
        } else if (state == RouteLegState.OFF_ROUTE && activePolylineFor(preOffRouteState).size >= 2) {
            // Fresh rerouted polyline arrived while off-route -> resume active leg cleanly
            state = preOffRouteState
            offRouteSinceMs = -1L
            activeStepIndex = 0
        }

        snapshot = buildSnapshot(position = null, shouldReroute = false)
        return snapshot
    }

    fun updateOfflineMode(offline: Boolean): RouteLegSnapshot {
        isOffline = offline
        snapshot = snapshot.copy(
            isApproximateLeg1 = isApproximateLeg1Active()
        )
        return snapshot
    }

    fun updateLeg1Directions(polyline: List<GeoPoint>, steps: List<RouteStep>): RouteLegSnapshot {
        leg1Polyline = polyline
        leg1Steps = steps
        if (state == RouteLegState.OFF_ROUTE && preOffRouteState == RouteLegState.TO_START && polyline.size >= 2) {
            state = RouteLegState.TO_START
            offRouteSinceMs = -1L
            activeStepIndex = 0
        } else if (state == RouteLegState.TO_START) {
            activeStepIndex = 0
        }
        snapshot = buildSnapshot(position = null, shouldReroute = false)
        return snapshot
    }

    fun updateLeg2Directions(polyline: List<GeoPoint>, steps: List<RouteStep>): RouteLegSnapshot {
        leg2Polyline = polyline
        leg2Steps = steps
        if (state == RouteLegState.OFF_ROUTE && preOffRouteState == RouteLegState.TO_DEST && polyline.size >= 2) {
            state = RouteLegState.TO_DEST
            offRouteSinceMs = -1L
            activeStepIndex = 0
        } else if (state == RouteLegState.TO_DEST) {
            activeStepIndex = 0
        }
        snapshot = buildSnapshot(position = null, shouldReroute = false)
        return snapshot
    }

    fun onLocationUpdate(
        lat: Double,
        lng: Double,
        accuracyMeters: Float,
        nowMs: Long
    ): RouteLegSnapshot {
        if (lat.isNaN() || lng.isNaN()) return snapshot
        lastFixMs = nowMs
        gpsLost = false

        if (state == RouteLegState.NO_ROUTE) {
            snapshot = buildSnapshot(GeoPoint(lat, lng), shouldReroute = false)
            return snapshot
        }

        val pos = GeoPoint(lat, lng)
        val effRadius = effectiveArrivalRadius(accuracyMeters)
        val start = startPoint
        val dest = destPoint

        // First-fix skip rule: only skip Leg 1 if rider is already physically at Start (within arrivalRadiusMeters)
        // OR already riding on the Leg 2 road corridor past Start toward Destination (within 100 m of leg2Polyline).
        // A rider located off-corridor on the destination side of Start must still be routed Current -> Start -> Dest.
        if (!hasReceivedFirstFixForRoute) {
            hasReceivedFirstFixForRoute = true
            if (state == RouteLegState.TO_START && start != null) {
                val distStart = haversineMeters(pos.lat, pos.lng, start.lat, start.lng)
                val alreadyAtStart = distStart <= arrivalRadiusMeters
                val pastStartTowardDest = if (dest != null && leg2Polyline.size >= 2) {
                    val startToDest = haversineMeters(start.lat, start.lng, dest.lat, dest.lng)
                    val riderToDest = haversineMeters(pos.lat, pos.lng, dest.lat, dest.lng)
                    val distToLeg2 = distanceToPolylineMeters(pos, leg2Polyline)
                    startToDest > 500.0 &&
                        distStart > arrivalRadiusMeters * 1.5 &&
                        riderToDest < startToDest - 250.0 &&
                        distToLeg2 <= 100.0
                } else {
                    false
                }
                if (alreadyAtStart || pastStartTowardDest) {
                    if (dest != null) {
                        transitionTo(RouteLegState.TO_DEST)
                    } else {
                        transitionTo(RouteLegState.ARRIVED)
                    }
                }
            }
        }

        var shouldReroute = false

        when (state) {
            RouteLegState.TO_START -> {
                if (start != null) {
                    val distToStart = haversineMeters(pos.lat, pos.lng, start.lat, start.lng)
                    if (distToStart < closestStartDistanceMeters) {
                        closestStartDistanceMeters = distToStart
                        startEffectiveRadiusAtClosest = effRadius
                    }

                    if (checkArrivalConfirmed(distToStart, effRadius, nowMs)) {
                        if (dest != null) {
                            transitionTo(RouteLegState.AT_START)
                        } else {
                            transitionTo(RouteLegState.ARRIVED)
                        }
                    } else if (isOvershootPastStart(pos, start, dest, distToStart, effRadius)) {
                        // Overshoot rule: rider passed within arrival radius at speed and continued past start toward destination
                        transitionTo(if (dest != null) RouteLegState.TO_DEST else RouteLegState.ARRIVED)
                    } else {
                        shouldReroute = checkOffRoute(pos, accuracyMeters, nowMs, RouteLegState.TO_START)
                    }
                }
            }

            RouteLegState.AT_START -> {
                if (dest == null) {
                    transitionTo(RouteLegState.ARRIVED)
                } else if (start != null) {
                    val distToStart = haversineMeters(pos.lat, pos.lng, start.lat, start.lng)
                    // Departing start point transitions automatically into Leg 2 (TO_DEST)
                    if (distToStart > effRadius * 1.15) {
                        transitionTo(RouteLegState.TO_DEST)
                    }
                }
            }

            RouteLegState.TO_DEST -> {
                if (dest != null) {
                    val distToDest = haversineMeters(pos.lat, pos.lng, dest.lat, dest.lng)
                    if (checkArrivalConfirmed(distToDest, effRadius, nowMs)) {
                        transitionTo(RouteLegState.ARRIVED)
                    } else {
                        shouldReroute = checkOffRoute(pos, accuracyMeters, nowMs, RouteLegState.TO_DEST)
                    }
                }
            }

            RouteLegState.OFF_ROUTE -> {
                val activePoly = activePolylineFor(preOffRouteState)
                val target = if (preOffRouteState == RouteLegState.TO_START) start else dest
                // Local GPS arrival still works even while off-route (e.g. shortcut straight to target)
                if (target != null) {
                    val distToTarget = haversineMeters(pos.lat, pos.lng, target.lat, target.lng)
                    if (checkArrivalConfirmed(distToTarget, effRadius, nowMs)) {
                        val next = when {
                            preOffRouteState == RouteLegState.TO_START && dest != null -> RouteLegState.AT_START
                            else -> RouteLegState.ARRIVED
                        }
                        transitionTo(next)
                    }
                }
                if (state == RouteLegState.OFF_ROUTE) {
                    if (activePoly.size >= 2) {
                        val distToPoly = distanceToPolylineMeters(pos, activePoly)
                        val recoverThreshold = offRouteThresholdMeters * 0.75
                        if (distToPoly <= recoverThreshold) {
                            state = preOffRouteState
                            offRouteSinceMs = -1L
                        } else if (!isOffline && (lastRerouteRequestMs < 0L || nowMs - lastRerouteRequestMs >= rerouteCooldownMs)) {
                            lastRerouteRequestMs = nowMs
                            shouldReroute = true
                        }
                    } else {
                        state = preOffRouteState
                        offRouteSinceMs = -1L
                    }
                }
            }

            RouteLegState.ARRIVED, RouteLegState.NO_ROUTE -> Unit
        }

        advanceActiveStep(pos)
        snapshot = buildSnapshot(pos, shouldReroute)
        return snapshot
    }

    /** Called periodically to detect stale GPS without altering or flickering the active leg state. */
    fun onTick(nowMs: Long): RouteLegSnapshot {
        if (lastFixMs > 0L && (nowMs - lastFixMs) >= gpsLossTimeoutMs && !gpsLost) {
            gpsLost = true
            snapshot = snapshot.copy(gpsLost = true, shouldReroute = false)
        }
        return snapshot
    }

    private fun transitionTo(next: RouteLegState) {
        state = next
        if (next != RouteLegState.OFF_ROUTE) {
            preOffRouteState = next
        }
        consecutiveInRadius = 0
        inRadiusSinceMs = -1L
        offRouteSinceMs = -1L
        activeStepIndex = 0
    }

    private fun effectiveArrivalRadius(accuracyMeters: Float): Double {
        val cleanAcc = if (accuracyMeters.isFinite() && accuracyMeters > 0f) {
            accuracyMeters.toDouble().coerceAtMost(MAX_ACCURACY_INFLUENCE_M)
        } else {
            0.0
        }
        return max(arrivalRadiusMeters, 2.0 * cleanAcc)
    }

    private fun isOvershootPastStart(
        pos: GeoPoint,
        start: GeoPoint,
        dest: GeoPoint?,
        distToStart: Double,
        effRadius: Double
    ): Boolean {
        if (closestStartDistanceMeters > startEffectiveRadiusAtClosest) return false
        if (distToStart <= max(effRadius, closestStartDistanceMeters + 60.0)) return false
        if (dest != null) {
            val startToDest = haversineMeters(start.lat, start.lng, dest.lat, dest.lng)
            val posToDest = haversineMeters(pos.lat, pos.lng, dest.lat, dest.lng)
            // Must actually be past Start heading toward Destination (rejects approach-side GPS bounce)
            return posToDest < startToDest - 50.0
        }
        return distToStart > max(effRadius + 100.0, closestStartDistanceMeters + 120.0)
    }

    private fun checkArrivalConfirmed(distanceMeters: Double, effectiveRadius: Double, nowMs: Long): Boolean {
        if (distanceMeters <= effectiveRadius) {
            consecutiveInRadius++
            if (inRadiusSinceMs < 0L) inRadiusSinceMs = nowMs
            val dwellMs = (nowMs - inRadiusSinceMs).coerceAtLeast(0L)
            return consecutiveInRadius >= requiredArrivalFixes || dwellMs >= requiredArrivalDwellMs
        } else {
            consecutiveInRadius = 0
            inRadiusSinceMs = -1L
            return false
        }
    }

    private fun checkOffRoute(
        pos: GeoPoint,
        accuracyMeters: Float,
        nowMs: Long,
        currentLegState: RouteLegState
    ): Boolean {
        val poly = activePolylineFor(currentLegState)
        if (poly.size < 2) {
            offRouteSinceMs = -1L
            return false
        }
        val distToPoly = distanceToPolylineMeters(pos, poly)
        val cleanAcc = if (accuracyMeters.isFinite() && accuracyMeters > 0f) {
            accuracyMeters.toDouble().coerceAtMost(50.0)
        } else {
            0.0
        }
        val effectiveThreshold = offRouteThresholdMeters + cleanAcc
        if (distToPoly > effectiveThreshold) {
            if (offRouteSinceMs < 0L) offRouteSinceMs = nowMs
            if (nowMs - offRouteSinceMs >= offRouteDurationMs) {
                preOffRouteState = currentLegState
                state = RouteLegState.OFF_ROUTE
                offRouteCount++
                val canReroute = !isOffline && (lastRerouteRequestMs < 0L || nowMs - lastRerouteRequestMs >= rerouteCooldownMs)
                if (canReroute) {
                    lastRerouteRequestMs = nowMs
                }
                return canReroute
            }
        } else {
            offRouteSinceMs = -1L
        }
        return false
    }

    private fun activePolylineFor(legState: RouteLegState): List<GeoPoint> = when (legState) {
        RouteLegState.TO_START -> leg1Polyline
        RouteLegState.TO_DEST -> leg2Polyline
        else -> emptyList()
    }

    private fun activeStepsFor(legState: RouteLegState): List<RouteStep> = when (legState) {
        RouteLegState.TO_START -> leg1Steps
        RouteLegState.TO_DEST -> leg2Steps
        RouteLegState.OFF_ROUTE -> activeStepsFor(preOffRouteState)
        else -> emptyList()
    }

    private fun advanceActiveStep(pos: GeoPoint) {
        val steps = activeStepsFor(state)
        if (steps.isEmpty()) {
            activeStepIndex = 0
            return
        }
        var idx = activeStepIndex.coerceIn(0, steps.lastIndex)
        while (idx < steps.lastIndex) {
            val distToEnd = haversineMeters(pos.lat, pos.lng, steps[idx].endLat, steps[idx].endLng)
            val distToNextEnd = haversineMeters(pos.lat, pos.lng, steps[idx + 1].endLat, steps[idx + 1].endLng)
            if (distToEnd <= STEP_ADVANCE_RADIUS_M || distToNextEnd + 25.0 < distToEnd) {
                idx++
            } else {
                break
            }
        }
        activeStepIndex = idx
    }

    private fun isApproximateLeg1Active(): Boolean {
        val effective = if (state == RouteLegState.OFF_ROUTE) preOffRouteState else state
        return effective == RouteLegState.TO_START && leg1Polyline.size < 2 && startPoint != null
    }

    private fun buildSnapshot(position: GeoPoint?, shouldReroute: Boolean): RouteLegSnapshot {
        val effectiveLeg = if (state == RouteLegState.OFF_ROUTE) preOffRouteState else state
        val activeTarget = when (effectiveLeg) {
            RouteLegState.TO_START, RouteLegState.AT_START -> startPoint
            RouteLegState.TO_DEST, RouteLegState.ARRIVED -> destPoint
            else -> null
        }
        val distMeters = if (position != null && activeTarget != null) {
            haversineMeters(position.lat, position.lng, activeTarget.lat, activeTarget.lng).roundToInt()
        } else {
            null
        }
        val bearingDeg = if (position != null && activeTarget != null) {
            bearingDegrees(position.lat, position.lng, activeTarget.lat, activeTarget.lng).roundToInt()
        } else {
            null
        }
        val approxLeg1 = isApproximateLeg1Active()
        val steps = activeStepsFor(state)
        val instruction = when {
            state == RouteLegState.ARRIVED -> "Arrived at destination"
            state == RouteLegState.AT_START -> "Arrived at starting point"
            state == RouteLegState.OFF_ROUTE -> if (isOffline) "Off route (offline)" else "Off route · Rerouting…"
            approxLeg1 && distMeters != null && bearingDeg != null -> {
                val distLabel = if (distMeters >= 1000) {
                    String.format(java.util.Locale.US, "%.1f km", distMeters / 1000.0)
                } else {
                    "$distMeters m"
                }
                "Approximate: Head ${cardinalDirection(bearingDeg)} · $distLabel to start"
            }
            approxLeg1 -> "Approximate: Head to starting point"
            steps.isNotEmpty() -> steps[activeStepIndex.coerceIn(0, steps.lastIndex)].instruction
            else -> null
        }

        return RouteLegSnapshot(
            state = state,
            preOffRouteState = preOffRouteState,
            activeStepIndex = activeStepIndex,
            currentInstruction = instruction,
            distanceToActiveTargetMeters = distMeters,
            bearingToActiveTargetDeg = bearingDeg,
            isApproximateLeg1 = approxLeg1,
            gpsLost = gpsLost,
            offRouteCount = offRouteCount,
            shouldReroute = shouldReroute
        )
    }

    private fun pointsNearlyEqual(a: GeoPoint?, b: GeoPoint?): Boolean {
        if (a == null && b == null) return true
        if (a == null || b == null) return false
        return haversineMeters(a.lat, a.lng, b.lat, b.lng) < 25.0
    }

    companion object {
        const val DEFAULT_ARRIVAL_RADIUS_M = 150.0
        const val MAX_ACCURACY_INFLUENCE_M = 150.0
        const val DEFAULT_ARRIVAL_FIXES = 3
        const val DEFAULT_ARRIVAL_DWELL_MS = 5_000L
        const val DEFAULT_OFF_ROUTE_THRESHOLD_M = 120.0
        const val DEFAULT_OFF_ROUTE_DURATION_MS = 8_000L
        const val DEFAULT_REROUTE_COOLDOWN_MS = 20_000L
        const val DEFAULT_GPS_LOSS_TIMEOUT_MS = 15_000L
        const val STEP_ADVANCE_RADIUS_M = 60.0

        private const val EARTH_RADIUS_M = 6_371_000.0

        fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val dLat = Math.toRadians(lat2 - lat1)
            val dLng = Math.toRadians(lng2 - lng1)
            val a = sin(dLat / 2.0).pow(2.0) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2.0).pow(2.0)
            val c = 2.0 * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
            return EARTH_RADIUS_M * c
        }

        fun bearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val dLambda = Math.toRadians(lng2 - lng1)
            val y = sin(dLambda) * cos(phi2)
            val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
            val deg = Math.toDegrees(atan2(y, x))
            return (deg + 360.0) % 360.0
        }

        fun cardinalDirection(bearingDeg: Int): String {
            val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
            val idx = (((bearingDeg % 360) + 360 + 22) / 45) % 8
            return dirs[idx]
        }

        fun distanceToPolylineMeters(point: GeoPoint, polyline: List<GeoPoint>): Double {
            if (polyline.isEmpty()) return Double.POSITIVE_INFINITY
            if (polyline.size == 1) return haversineMeters(point.lat, point.lng, polyline[0].lat, polyline[0].lng)

            val cosLat = cos(Math.toRadians(point.lat))
            val metersPerDegLat = 111_320.0
            val metersPerDegLng = 111_320.0 * cosLat

            var minDist = Double.POSITIVE_INFINITY
            for (i in 0 until polyline.lastIndex) {
                val a = polyline[i]
                val b = polyline[i + 1]
                val ax = (a.lng - point.lng) * metersPerDegLng
                val ay = (a.lat - point.lat) * metersPerDegLat
                val bx = (b.lng - point.lng) * metersPerDegLng
                val by = (b.lat - point.lat) * metersPerDegLat

                val dx = bx - ax
                val dy = by - ay
                val lenSq = dx * dx + dy * dy
                val d = if (lenSq < 1e-6) {
                    sqrt(ax * ax + ay * ay)
                } else {
                    val t = (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
                    val px = ax + t * dx
                    val py = ay + t * dy
                    sqrt(px * px + py * py)
                }
                minDist = min(minDist, d)
            }
            return minDist
        }
    }
}
