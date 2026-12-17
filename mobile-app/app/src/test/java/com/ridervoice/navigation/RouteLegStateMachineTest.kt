package com.ridervoice.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Iteration 2B verification suite for pure-Kotlin [RouteLegStateMachine] and multi-step
 * Google Directions / OSRM parsing in [GooglePlacesRouteService].
 */
class RouteLegStateMachineTest {

    // Pune corridor synthetic points (~1 deg lat ~= 111.32 km, ~0.001 deg ~= 111 m)
    private val riderHome = GeoPoint(18.5000, 73.8500)
    private val convoyStart = GeoPoint(18.5200, 73.8500)      // ~2.22 km north of home
    private val convoyDest = GeoPoint(18.5600, 73.8500)       // ~4.45 km north of start

    private val leg1Poly = listOf(riderHome, GeoPoint(18.5100, 73.8500), convoyStart)
    private val leg2Poly = listOf(convoyStart, GeoPoint(18.5400, 73.8500), convoyDest)

    @Test
    fun cleanApproach_transitionsToStart_AtStart_ToDest_Arrived() {
        val sm = RouteLegStateMachine()
        val init = sm.setRoute(
            start = convoyStart,
            destination = convoyDest,
            leg1Poly = leg1Poly,
            leg2Poly = leg2Poly
        )
        assertEquals(RouteLegState.TO_START, init.state)

        // Start 2 km away -> still TO_START
        var snap = sm.onLocationUpdate(riderHome.lat, riderHome.lng, 10f, 1_000L)
        assertEquals(RouteLegState.TO_START, snap.state)
        assertNotNull(snap.distanceToActiveTargetMeters)
        assertTrue(snap.distanceToActiveTargetMeters!! > 2000)

        // Enter start radius (3 consecutive fixes -> AT_START)
        snap = sm.onLocationUpdate(18.5195, 73.8500, 10f, 10_000L) // ~55 m from start (fix 1)
        assertEquals(RouteLegState.TO_START, snap.state)
        snap = sm.onLocationUpdate(18.5197, 73.8500, 10f, 11_000L) // fix 2
        assertEquals(RouteLegState.TO_START, snap.state)
        snap = sm.onLocationUpdate(18.5199, 73.8500, 10f, 12_000L) // fix 3 -> confirmed AT_START
        assertEquals(RouteLegState.AT_START, snap.state)

        // Depart start heading north -> TO_DEST (Leg 2)
        snap = sm.onLocationUpdate(18.5225, 73.8500, 10f, 20_000L) // ~278 m past start
        assertEquals(RouteLegState.TO_DEST, snap.state)

        // Arrive at destination (5 s dwell inside radius with 2 fixes)
        snap = sm.onLocationUpdate(18.5595, 73.8500, 10f, 100_000L)
        assertEquals(RouteLegState.TO_DEST, snap.state)
        snap = sm.onLocationUpdate(18.5598, 73.8500, 10f, 105_500L) // 5.5 s dwell -> ARRIVED
        assertEquals(RouteLegState.ARRIVED, snap.state)
    }

    @Test
    fun boundaryGpsJitter_doesNotFalseArrive_andRespectsAccuracyExpansion() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)

        // Seed far first fix so skip rule does not trigger
        sm.onLocationUpdate(riderHome.lat, riderHome.lng, 10f, 1_000L)

        // Jitter in for 2 fixes then bounce outside -> must NOT confirm AT_START
        assertEquals(RouteLegState.TO_START, sm.onLocationUpdate(18.5195, 73.8500, 10f, 5_000L).state)
        assertEquals(RouteLegState.TO_START, sm.onLocationUpdate(18.5196, 73.8500, 10f, 6_000L).state)
        // Bounce outside (220 m away, accuracy 10 m -> effectiveRadius 150 m)
        assertEquals(RouteLegState.TO_START, sm.onLocationUpdate(18.5180, 73.8500, 10f, 7_000L).state)

        // With poor GPS accuracy = 100 m -> effectiveRadius = max(150, 2*100) = 200 m.
        // At 180 m away (18.5184), 3 consecutive fixes confirm arrival.
        assertEquals(RouteLegState.TO_START, sm.onLocationUpdate(18.5184, 73.8500, 100f, 10_000L).state)
        assertEquals(RouteLegState.TO_START, sm.onLocationUpdate(18.5184, 73.8500, 100f, 11_000L).state)
        assertEquals(RouteLegState.AT_START, sm.onLocationUpdate(18.5184, 73.8500, 100f, 12_000L).state)
    }

    @Test
    fun overshootAtSpeed_advancesDirectlyToLeg2() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)

        sm.onLocationUpdate(riderHome.lat, riderHome.lng, 10f, 1_000L)
        // Rider blasts past start: only 1 fix inside 150 m radius (80 m away)
        val pass = sm.onLocationUpdate(18.5207, 73.8500, 10f, 10_000L)
        assertEquals(RouteLegState.TO_START, pass.state)

        // Next fix is 250 m north of start (moving away > 60 m past closest approach) -> overshoot advances to TO_DEST
        val afterPass = sm.onLocationUpdate(18.5223, 73.8500, 10f, 12_000L)
        assertEquals("Overshooting start point at speed must advance to Leg 2", RouteLegState.TO_DEST, afterPass.state)
    }

    @Test
    fun skipStart_whenAlreadyAtStartOrPastStart_goesDirectlyToLeg2() {
        // Case A: Rider opens ride already standing at Start
        val smAtStart = RouteLegStateMachine()
        smAtStart.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)
        val snapA = smAtStart.onLocationUpdate(18.5202, 73.8500, 10f, 1_000L)
        assertEquals("Rider already at start should skip directly to Leg 2", RouteLegState.TO_DEST, snapA.state)

        // Case B: Rider joins late and is already 1 km past Start heading toward Destination
        val smPastStart = RouteLegStateMachine()
        smPastStart.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)
        val snapB = smPastStart.onLocationUpdate(18.5300, 73.8500, 10f, 1_000L)
        assertEquals("Rider already past start should skip directly to Leg 2", RouteLegState.TO_DEST, snapB.state)
    }

    @Test
    fun offRouteDetection_triggersThrottledReroute_andRecoversOnNewPolyline() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)
        // Start directly on Leg 2
        assertEquals(RouteLegState.TO_DEST, sm.onLocationUpdate(convoyStart.lat, convoyStart.lng, 10f, 1_000L).state)

        // Stray ~300 m east of the north-south Leg 2 polyline (0.003 deg lng ~= 316 m)
        val strayLng = 73.8530
        val t1 = sm.onLocationUpdate(18.5300, strayLng, 10f, 10_000L)
        assertEquals("Must not flag OFF_ROUTE before 8 s sustain", RouteLegState.TO_DEST, t1.state)
        assertFalse(t1.shouldReroute)

        // Sustained 8.5 s off-route -> enters OFF_ROUTE and triggers reroute
        val t2 = sm.onLocationUpdate(18.5320, strayLng, 10f, 18_500L)
        assertEquals(RouteLegState.OFF_ROUTE, t2.state)
        assertEquals(RouteLegState.TO_DEST, t2.preOffRouteState)
        assertTrue("First OFF_ROUTE must request reroute when online", t2.shouldReroute)
        assertEquals(1, t2.offRouteCount)

        // 5 s later (within 20 s cooldown) -> stays OFF_ROUTE but throttles reroute
        val t3 = sm.onLocationUpdate(18.5330, strayLng, 10f, 23_500L)
        assertEquals(RouteLegState.OFF_ROUTE, t3.state)
        assertFalse("Reroute must be throttled during cooldown", t3.shouldReroute)

        // New rerouted Leg 2 polyline arrives -> recovers cleanly back to TO_DEST
        val reroutedPoly = listOf(GeoPoint(18.5330, strayLng), convoyDest)
        val recovered = sm.updateLeg2Directions(reroutedPoly, listOf(RouteStep("Turn left onto NH48", 500, convoyDest.lat, convoyDest.lng)))
        assertEquals(RouteLegState.TO_DEST, recovered.state)
        assertEquals("Turn left onto NH48", recovered.currentInstruction)
    }

    @Test
    fun gpsLoss_retainsLegStateWithoutFlickering_andClearsOnFreshFix() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)
        val leg2 = sm.onLocationUpdate(convoyStart.lat, convoyStart.lng, 10f, 10_000L)
        assertEquals(RouteLegState.TO_DEST, leg2.state)
        assertFalse(leg2.gpsLost)

        // 20 s without GPS fix -> gpsLost=true while state remains TO_DEST
        val lost = sm.onTick(30_000L)
        assertTrue(lost.gpsLost)
        assertEquals("GPS dropout must retain active leg state", RouteLegState.TO_DEST, lost.state)

        // Fresh fix arrives -> gpsLost clears cleanly
        val restored = sm.onLocationUpdate(18.5350, 73.8500, 12f, 32_000L)
        assertFalse(restored.gpsLost)
        assertEquals(RouteLegState.TO_DEST, restored.state)
    }

    @Test
    fun offlineMode_usesCachedLeg2Polyline_andApproximateLeg1BearingDistance() {
        val sm = RouteLegStateMachine()
        // Offline ride start: Leg 2 polyline was cached from lobby, but Leg 1 has no Directions API polyline
        sm.setRoute(
            start = convoyStart,
            destination = convoyDest,
            leg1Poly = emptyList(),
            leg2Poly = leg2Poly,
            offline = true
        )

        val snap = sm.onLocationUpdate(riderHome.lat, riderHome.lng, 10f, 1_000L)
        assertEquals(RouteLegState.TO_START, snap.state)
        assertTrue("Offline Leg 1 without polyline must be marked approximate", snap.isApproximateLeg1)
        assertNotNull(snap.currentInstruction)
        assertTrue(
            "Offline Leg 1 instruction must clearly say Approximate and cardinal heading, was: ${snap.currentInstruction}",
            snap.currentInstruction!!.contains("Approximate", ignoreCase = true) &&
                snap.currentInstruction!!.contains("Head N")
        )
        assertNotNull(snap.bearingToActiveTargetDeg)
        assertTrue(snap.bearingToActiveTargetDeg!! in 0..10 || snap.bearingToActiveTargetDeg!! >= 350)

        // Arrival at start still works 100% offline on local GPS only
        sm.onLocationUpdate(18.5198, 73.8500, 10f, 10_000L)
        sm.onLocationUpdate(18.5199, 73.8500, 10f, 11_000L)
        val atStart = sm.onLocationUpdate(18.5200, 73.8500, 10f, 12_000L)
        assertEquals(RouteLegState.AT_START, atStart.state)

        // Depart into cached Leg 2 -> no longer approximate, and off-route does NOT attempt network reroute while offline
        val leg2 = sm.onLocationUpdate(18.5230, 73.8500, 10f, 20_000L)
        assertEquals(RouteLegState.TO_DEST, leg2.state)
        assertFalse(leg2.isApproximateLeg1)
    }

    @Test
    fun stepProgression_andMultiStepDirectionsParsing_GoogleAndOsrm() {
        val googleJson = """
            {
              "status": "OK",
              "routes": [{
                "overview_polyline": { "points": "_p~iF~ps|U_ulLnnqC" },
                "legs": [{
                  "distance": { "value": 4400 },
                  "duration": { "value": 420 },
                  "steps": [
                    {
                      "html_instructions": "Head <b>north</b> on FC Road",
                      "distance": { "value": 1500 },
                      "end_location": { "lat": 18.5350, "lng": 73.8500 }
                    },
                    {
                      "html_instructions": "Turn <b>right</b> onto University Rd",
                      "distance": { "value": 2900 },
                      "end_location": { "lat": 18.5600, "lng": 73.8500 }
                    }
                  ]
                }]
              }]
            }
        """.trimIndent()
        val googleDirs = GooglePlacesRouteService.parseDirectionsResponse(googleJson)
        assertNotNull(googleDirs)
        assertEquals(2, googleDirs!!.steps.size)
        assertEquals("Head north on FC Road", googleDirs.steps[0].instruction)
        assertEquals("Turn right onto University Rd", googleDirs.steps[1].instruction)

        val osrmJson = """
            {
              "code": "Ok",
              "routes": [{
                "geometry": "_p~iF~ps|U_ulLnnqC",
                "distance": 4400.0,
                "duration": 420.0,
                "legs": [{
                  "steps": [
                    { "name": "FC Road", "distance": 1500.0, "maneuver": { "type": "depart", "modifier": "north", "location": [73.8500, 18.5350] } },
                    { "name": "University Rd", "distance": 2900.0, "maneuver": { "type": "turn", "modifier": "right", "location": [73.8500, 18.5600] } },
                    { "name": "", "distance": 0.0, "maneuver": { "type": "arrive", "location": [73.8500, 18.5600] } }
                  ]
                }]
              }]
            }
        """.trimIndent()
        val osrmDirs = GooglePlacesRouteService.parseOsrmDirectionsResponse(osrmJson)
        assertNotNull(osrmDirs)
        assertEquals(2, osrmDirs!!.steps.size)
        assertEquals("Head north on FC Road", osrmDirs.steps[0].instruction)
        assertEquals("Turn right on University Rd", osrmDirs.steps[1].instruction)

        // Feed parsed steps into RouteLegStateMachine and verify live step progression
        val sm = RouteLegStateMachine()
        sm.setRoute(
            start = null,
            destination = convoyDest,
            leg2Poly = leg2Poly,
            leg2Steps = googleDirs.steps
        )
        val s0 = sm.onLocationUpdate(18.5220, 73.8500, 10f, 1_000L)
        assertEquals(0, s0.activeStepIndex)
        assertEquals("Head north on FC Road", s0.currentInstruction)

        // Reach end of step 0 (18.5350, 73.8500) -> advances automatically to step 1!
        val s1 = sm.onLocationUpdate(18.5348, 73.8500, 10f, 30_000L)
        assertEquals(1, s1.activeStepIndex)
        assertEquals("Turn right onto University Rd", s1.currentInstruction)
    }

    @Test
    fun offlineOffRoute_flagsOffRouteWithoutRequestingNetworkReroute_andRecoversWhenBackOnTrack() {
        val sm = RouteLegStateMachine()
        sm.setRoute(
            start = convoyStart,
            destination = convoyDest,
            leg1Poly = emptyList(),
            leg2Poly = leg2Poly,
            offline = true
        )
        assertEquals(RouteLegState.TO_DEST, sm.onLocationUpdate(convoyStart.lat, convoyStart.lng, 10f, 1_000L).state)

        // Stray ~300 m east for >= 8 s while offline
        sm.onLocationUpdate(18.5300, 73.8530, 10f, 10_000L)
        val off = sm.onLocationUpdate(18.5320, 73.8530, 10f, 19_000L)
        assertEquals(RouteLegState.OFF_ROUTE, off.state)
        assertFalse("Offline off-route must NOT trigger network reroute", off.shouldReroute)

        // Return onto the cached Leg 2 corridor -> automatically recovers to TO_DEST
        val back = sm.onLocationUpdate(18.5350, 73.8500, 10f, 25_000L)
        assertEquals(RouteLegState.TO_DEST, back.state)
    }

    @Test
    fun setRoute_withSameEndpointsPreservesLegProgress_andRejectsMalformedDirections() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)
        assertEquals(RouteLegState.TO_DEST, sm.onLocationUpdate(convoyStart.lat, convoyStart.lng, 10f, 1_000L).state)

        // Updating route with identical endpoints preserves TO_DEST instead of resetting to TO_START
        val preserved = sm.setRoute(
            start = convoyStart,
            destination = convoyDest,
            leg1Poly = leg1Poly,
            leg2Poly = leg2Poly,
            preserveProgressIfSameEndpoints = true
        )
        assertEquals(RouteLegState.TO_DEST, preserved.state)

        // Non-OK Google Directions & empty OSRM payloads safely return null
        assertEquals(null, GooglePlacesRouteService.parseDirectionsResponse("""{"status":"ZERO_RESULTS","routes":[]}"""))
        assertEquals(null, GooglePlacesRouteService.parseOsrmDirectionsResponse("""{"code":"NoRoute","routes":[]}"""))
    }

    @Test
    fun nanGpsAccuracy_doesNotBypassOffRouteDetection() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)
        assertEquals(RouteLegState.TO_DEST, sm.onLocationUpdate(convoyStart.lat, convoyStart.lng, 10f, 1_000L).state)

        // Stray ~300 m east with NaN accuracy (F-05 regression check)
        sm.onLocationUpdate(18.5300, 73.8530, Float.NaN, 10_000L)
        val off = sm.onLocationUpdate(18.5320, 73.8530, Float.NaN, 19_000L)
        assertEquals("NaN accuracy must fall back to 0m expansion and still detect OFF_ROUTE", RouteLegState.OFF_ROUTE, off.state)
        assertTrue(off.shouldReroute)
    }
}
