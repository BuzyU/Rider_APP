package com.ridervoice.navigation

import com.google.android.gms.maps.model.LatLng
import com.ridervoice.ui.screens.map.ConvoyMapViewModel
import com.ridervoice.ui.screens.map.ConvoyRouteUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiLegStartPointRegressionTest {

    // North-south route: Start at (18.5200, 73.8500), Dest 10 km north at (18.6100, 73.8500)
    private val convoyStart = GeoPoint(18.5200, 73.8500)
    private val convoyDest = GeoPoint(18.6100, 73.8500)
    private val leg2Poly = listOf(
        GeoPoint(18.5200, 73.8500),
        GeoPoint(18.5650, 73.8500),
        GeoPoint(18.6100, 73.8500)
    )

    @Test
    fun riderOffLeg2CorridorOnDestSideOfStart_doesNotSkipStartingPoint() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg2Poly = leg2Poly)

        // Rider is at home 2 km north AND 1.5 km east of Start (closer to Dest than Start,
        // but 1.5 km off the Leg 2 corridor!) -> MUST route Current -> Start first (TO_START)!
        val snap = sm.onLocationUpdate(lat = 18.5380, lng = 73.8640, accuracyMeters = 10f, nowMs = 1_000L)
        assertEquals(
            "Rider off Leg 2 corridor must stay on Leg 1 (TO_START) and not leave starting point aside",
            RouteLegState.TO_START,
            snap.state
        )
    }

    @Test
    fun riderWithNoisyInitialGpsOutside150m_doesNotSkipStartingPoint() {
        val sm = RouteLegStateMachine()
        sm.setRoute(start = convoyStart, destination = convoyDest, leg2Poly = leg2Poly)

        // Rider is 250 m south of Start with noisy initial GPS accuracy = 200 m -> MUST stay TO_START
        val snap = sm.onLocationUpdate(lat = 18.5177, lng = 73.8500, accuracyMeters = 200f, nowMs = 1_000L)
        assertEquals(RouteLegState.TO_START, snap.state)
    }

    @Test
    fun fullTwoLegJourney_currentToStartThenStartToDestination() {
        val sm = RouteLegStateMachine()
        val leg1Poly = listOf(GeoPoint(18.5000, 73.8500), convoyStart)
        sm.setRoute(start = convoyStart, destination = convoyDest, leg1Poly = leg1Poly, leg2Poly = leg2Poly)

        // 1. Start 2.2 km south -> TO_START
        assertEquals(RouteLegState.TO_START, sm.onLocationUpdate(18.5000, 73.8500, 10f, 1_000L).state)

        // 2. Arrive at Start (3 fixes within 150 m) -> AT_START
        sm.onLocationUpdate(18.5200, 73.8500, 10f, 5_000L)
        sm.onLocationUpdate(18.5200, 73.8500, 10f, 6_000L)
        assertEquals(RouteLegState.AT_START, sm.onLocationUpdate(18.5200, 73.8500, 10f, 7_000L).state)

        // 3. Depart Start heading north -> TO_DEST
        assertEquals(RouteLegState.TO_DEST, sm.onLocationUpdate(18.5250, 73.8500, 10f, 20_000L).state)

        // 4. Arrive at Destination (3 fixes within 150 m) -> ARRIVED
        sm.onLocationUpdate(18.6100, 73.8500, 10f, 60_000L)
        sm.onLocationUpdate(18.6100, 73.8500, 10f, 61_000L)
        assertEquals(RouteLegState.ARRIVED, sm.onLocationUpdate(18.6100, 73.8500, 10f, 62_000L).state)
    }

    @Test
    fun osrmStepParser_usesNextStepManeuverLocationAsStepEndCoordinates() {
        val osrmJson = """
            {
              "code": "Ok",
              "routes": [
                {
                  "geometry": "_p~iF~ps|U_ulLnnqC_mqNvxq`@",
                  "distance": 1500.0,
                  "duration": 180.0,
                  "legs": [
                    {
                      "steps": [
                        {
                          "name": "FC Road",
                          "distance": 700.0,
                          "maneuver": { "type": "depart", "modifier": "north", "location": [73.8400, 18.5100] }
                        },
                        {
                          "name": "JM Road",
                          "distance": 800.0,
                          "maneuver": { "type": "turn", "modifier": "right", "location": [73.8500, 18.5200] }
                        },
                        {
                          "name": "JM Road",
                          "distance": 0.0,
                          "maneuver": { "type": "arrive", "location": [73.8600, 18.5300] }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = GooglePlacesRouteService.parseOsrmDirectionsResponse(osrmJson)
        assertNotNull(parsed)
        assertEquals(2, parsed!!.steps.size)
        // Step 0 starts at (18.5100, 73.8400) and ENDS at step 1's maneuver (18.5200, 73.8500)
        assertEquals(18.5200, parsed.steps[0].endLat, 1e-4)
        assertEquals(73.8500, parsed.steps[0].endLng, 1e-4)
        // Step 1 starts at (18.5200, 73.8500) and ENDS at arrive maneuver (18.5300, 73.8600)
        assertEquals(18.5300, parsed.steps[1].endLat, 1e-4)
        assertEquals(73.8600, parsed.steps[1].endLng, 1e-4)
    }

    @Test
    fun buildBoundsForRiders_includesLeg1PolylinePoints() {
        val route = ConvoyRouteUiState(
            originLatLng = LatLng(18.5200, 73.8500),
            destinationLatLng = LatLng(18.6100, 73.8500),
            leg1PolylinePoints = listOf(LatLng(18.4500, 73.8000), LatLng(18.5200, 73.8500)),
            polylinePoints = listOf(LatLng(18.5200, 73.8500), LatLng(18.6100, 73.8500))
        )
        val bounds = ConvoyMapViewModel.buildBoundsForRiders(emptyList(), route)
        assertNotNull(bounds)
        assertTrue("Bounds must include Leg 1 starting point", bounds!!.contains(LatLng(18.4500, 73.8000)))
        assertTrue("Bounds must include Destination", bounds.contains(LatLng(18.6100, 73.8500)))

        // During TO_DEST (Leg 2), completed hidden Leg 1 must NOT pollute Fit All camera bounds (F-08)
        val leg2Bounds = ConvoyMapViewModel.buildBoundsForRiders(
            emptyList(),
            route.copy(legState = RouteLegState.TO_DEST)
        )
        assertNotNull(leg2Bounds)
        assertEquals(false, leg2Bounds!!.contains(LatLng(18.4500, 73.8000)))
    }

    @Test
    fun mergeRoutesWithLivePrecedence_preservesLeg2RerouteWhenNamesUnchangedAndYieldsOnNameChange() {
        val live = com.ridervoice.models.ConvoyRoute(
            originName = "Pune Station",
            destinationName = "Lonavala",
            encodedPolyline = "ORIGINAL_POLYLINE",
            distanceMeters = 65_000
        )
        val rerouted = live.copy(
            encodedPolyline = "REROUTED_LEG2_POLYLINE",
            distanceMeters = 52_000
        )
        val mergedSameNames = ConvoyMapViewModel.mergeRoutesWithLivePrecedenceInternal(
            resolved = rerouted,
            rideRoute = live,
            lkRoute = null
        )
        assertEquals("REROUTED_LEG2_POLYLINE", mergedSameNames?.encodedPolyline)
        assertEquals(52_000, mergedSameNames?.distanceMeters)

        val liveNewDest = live.copy(destinationName = "Mahabaleshwar", encodedPolyline = "NEW_DEST_POLY")
        val mergedChangedNames = ConvoyMapViewModel.mergeRoutesWithLivePrecedenceInternal(
            resolved = rerouted,
            rideRoute = liveNewDest,
            lkRoute = null
        )
        assertEquals("Mahabaleshwar", mergedChangedNames?.destinationName)
        assertEquals("NEW_DEST_POLY", mergedChangedNames?.encodedPolyline)
    }
}
