# RiderVoice Navigation & Maps Reference

> Verified against commit `81d4bf0` (2026-12-02).

RiderVoice uses **Google Maps Compose + Google Places and Directions REST** exclusively (`maps-compose:2.15.0`, `play-services-maps:18.2.0`, `play-services-location:21.1.0`). Legacy Mapbox and `RoutePlannerScreen` have been completely removed (`ce2c18a`, `2a13e75`).

---

## 1. Architecture & Components

| File | Responsibility |
|---|---|
| `mobile-app/app/src/main/java/com/ridervoice/navigation/RouteLegStateMachine.kt` | Pure-Kotlin (zero Android dependency) two-leg progression, arrival, overshoot, off-route, GPS-loss, and offline approximate bearing/distance engine. |
| `mobile-app/app/src/main/java/com/ridervoice/navigation/GooglePlacesRouteService.kt` | Place autocomplete, geocoding, and multi-step `RouteStep` parsing for Google Directions REST with Geocoder / Nominatim / OSRM fallbacks. |
| `mobile-app/app/src/main/java/com/ridervoice/ui/screens/map/ConvoyMapViewModel.kt` | Holds shared convoy route, live rider markers, drives `RouteLegStateMachine` from GPS updates and a 3 s monotonic GPS-loss ticker, requests throttled reroutes when online, and triggers navigation & GPS voice announcements. |
| `mobile-app/app/src/main/java/com/ridervoice/ui/screens/map/ConvoyLiveMapOverlay.kt` | Renders Google Maps Compose UI: Leg 1 dashed amber polyline, Leg 2 convoy polyline, rider markers, and localized (`en`/`hi`/`mr`) leg & GPS-lost badges. |

---

## 2. Multi-Leg State Machine (`RouteLegStateMachine.kt`)

```mermaid
stateDiagram-v2
    [*] --> NO_ROUTE
    NO_ROUTE --> TO_START : setRoute(start != null)
    NO_ROUTE --> TO_DEST : setRoute(start == null)
    TO_START --> AT_START : 3 fixes or 5 s dwell inside effective radius
    TO_START --> TO_DEST : already at/past start OR speed overshoot past start
    AT_START --> TO_DEST : depart start heading toward destination
    TO_START --> OFF_ROUTE : > 120 m off Leg 1 for >= 8 s
    TO_DEST --> OFF_ROUTE : > 120 m off Leg 2 for >= 8 s
    OFF_ROUTE --> TO_START : reroute / return to Leg 1
    OFF_ROUTE --> TO_DEST : reroute / return to Leg 2
    TO_DEST --> ARRIVED : 3 fixes or 5 s dwell at destination
```

### Verified Constants (`RouteLegStateMachine.kt`)

| Constant | Value | Meaning |
|---|---|---|
| `DEFAULT_ARRIVAL_RADIUS_M` | `150.0 m` | Base arrival radius; effective radius = `max(150 m, 2 * min(accuracy, 150 m))` |
| `MAX_ACCURACY_INFLUENCE_M` | `150.0 m` | Caps GPS accuracy expansion (`MAX` effective arrival radius = `300 m`) |
| `DEFAULT_ARRIVAL_FIXES` | `3` | Consecutive fixes inside effective radius confirming arrival |
| `DEFAULT_ARRIVAL_DWELL_MS` | `5_000L` (`5 s`) | Alternate arrival confirmation via dwell time inside radius |
| `DEFAULT_OFF_ROUTE_THRESHOLD_M` | `120.0 m` | Lateral distance from active leg polyline considered off-route |
| `DEFAULT_OFF_ROUTE_DURATION_MS` | `8_000L` (`8 s`) | Sustained off-route time required before entering `OFF_ROUTE` |
| `DEFAULT_REROUTE_COOLDOWN_MS` | `20_000L` (`20 s`) | Minimum interval between online reroute API requests |
| `DEFAULT_GPS_LOSS_TIMEOUT_MS` | `15_000L` (`15 s`) | Time without fix before setting `gpsLost = true` (retains active leg state without flickering) |
| `STEP_ADVANCE_RADIUS_M` | `60.0 m` | Proximity to current `RouteStep` end point that advances to next turn instruction |

- **Overshoot & Skip-Start Rules:** If a rider opens the ride already at/past Start toward Destination, or blasts through Start at highway speed (single fix inside radius followed by moving away toward Destination), the machine advances directly to `TO_DEST` without getting stuck on Leg 1.

---

## 3. Shared Convoy State vs. Per-Rider State

| Scope | What Is Shared / Local |
|---|---|
| **Shared across Convoy** | Convoy Start/Meetup point, Destination, and Leg 2 route polyline (created by Host in `HostSetupScreen` / persisted in `active_ride_route_json`). |
| **Per-Rider (Local Only)** | Each rider's own Leg 1 (`current GPS → Start`), `RouteLegState` (`TO_START`/`AT_START`/`TO_DEST`/`ARRIVED`/`OFF_ROUTE`), active step index, off-route counter, and GPS-loss flag. |

---

## 4. Offline Behavior

When cellular data is unavailable (Directions API unreachable):
1. **Leg 2:** Uses the cached Leg 2 polyline downloaded at ride start (`active_ride_route_json`).
2. **Arrival & Step Progression:** Runs 100% on local GPS coordinates — works offline with zero network calls.
3. **Leg 1 Without Directions:** Falls back to straight-line Haversine distance and cardinal bearing to the Start Point, setting `isApproximateLeg1 = true` and formatting the instruction explicitly with **`"Approximate"`** (e.g., `"Approximate: Head N ..."`).
4. **Off-Route While Offline:** Still detects `OFF_ROUTE` against the cached polyline and recovers automatically when back on corridor, while suppressing network reroute requests (`shouldReroute = false`).

---

## 5. Google Maps API Key Setup, Restrictions & Cost Notes

- **Configuration:** `mobile-app/app/build.gradle` reads `MAPS_API_KEY` from `mobile-app/local.properties` or the `MAPS_API_KEY` environment variable and injects it into `AndroidManifest.xml` (`com.google.android.geo.API_KEY`). No fallback key is committed in git (removed in commit `494d04e`).
- **Required Restrictions (Google Cloud Console):** Restrict the Android key by **package name** (`com.ridervoice`) + **debug/release SHA-1 fingerprints**, and restrict APIs to **Maps SDK for Android**, **Directions API**, and **Places API**. See the key-rotation runbook in [`docs/OPERATIONS.md`](OPERATIONS.md).
- **API Cost Guardrails:** Directions calls are triggered only at route setup and throttled by `DEFAULT_REROUTE_COOLDOWN_MS = 20 s` when off-route online. When `MAPS_API_KEY` is absent or quota-limited, `GooglePlacesRouteService` falls back to Android Geocoder / Nominatim / OSRM (`unverified` under sustained production load; do not rely on public OSRM/Nominatim endpoints for high-volume commercial traffic).
