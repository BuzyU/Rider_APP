# RiderVoice System Architecture

> Verified against commit `f2a169e` (2026-12-02).

This document is the single authoritative architectural reference for RiderVoice (`mobile-app/`, `backend/`, and `web-app/`). Detailed subsystem specifications are linked from each section so constants and wire formats live in one place.

---

## 1. System Overview

```mermaid
flowchart TB
    subgraph Riders["Android Clients (mobile-app/)"]
        UI["Jetpack Compose UI + Hilt ViewModels"]
        Online["LiveKitManager (WebRTC SFU)"]
        Mesh["OfflineMeshVoiceTransport (Wi-Fi Aware / BLE L2CAP / UDP :45454)"]
        Coord["VoiceSessionCoordinator + AutomaticSwitchStateMachine + ConvoyCoordinator"]
        Audio["AudioDeviceRouter + AudioFocusManager + VoxEngine + VoiceAnnouncementManager"]
        Maps["ConvoyLiveMapOverlay + ConvoyMapViewModel + RouteLegStateMachine"]
        Invites["InviteStreamClient (SSE) + FcmService + InviteEventBus"]
        LocalDB["Room (RideDatabase, DiagnosticsDatabase) + EncryptedSharedPreferences"]
    end

    subgraph Cloud["Cloud Services"]
        API["Backend API (Node.js / Express / Prisma on Render)"]
        PG[("PostgreSQL (Supabase)")]
        LK["LiveKit Cloud SFU"]
        FCM["Firebase Auth & Cloud Messaging (FCM)"]
        GMaps["Google Maps SDK + Places / Directions REST (+ OSRM/Nominatim fallback)"]
    end

    UI --> Coord
    Coord --> Online
    Coord --> Mesh
    Online --> Audio
    Mesh --> Audio
    UI --> Maps
    UI --> Invites
    UI --> LocalDB

    Online <-->|"WebRTC Opus + DataChannel"| LK
    Mesh <-->|"AES-256-GCM Protocol v4 (Peer-to-Peer)"| Mesh
    UI <-->|"HTTPS REST"| API
    Invites <-->|"GET /api/invites/stream (SSE)"| API
    Maps -->|"Directions / Places"| GMaps
    API --> PG
    API -->|"Mint Room JWT / Webhook"| LK
    API -->|"Data-Only High-Priority Push"| FCM
    FCM --> Invites
```

---

## 2. Mobile Module & Package Map (`mobile-app/app/src/main/java/com/ridervoice/`)

| Package | Files | Role & Key Classes |
|---|---|---|
| *(root)* | `App.kt`, `MainActivity.kt` | Hilt `Application` entry point; single-activity Compose host, `onNewIntent` `NAV_ROUTE` deep-link handling, locale wrapper. |
| `announcements/` | 1 | `VoiceAnnouncementManager`, `AnnouncementCueSink`, `AnnouncementChime`, `RiderNamePronouncer` (on-device `en`/`hi`/`mr` voice cues). |
| `audio/` | 9 | `AudioDeviceRouter`, `AudioRouteDecisionEngine`, `AudioFocusManager`, `AudioProfile`, `AudioSettingsApplier`, `HardwarePTTManager`, `VoxDetector` (+ `SpectralVoiceClassifier`, `HowlingDetector`), `VoxEngine`. |
| `data/` | 4 | Room `RideDatabase` (`RideSessionEntity`, `RawWaypointEntity`), `SquadRepository`, `SquadSyncBus`. |
| `di/` | 2 | `AppModule` (Retrofit, OkHttp, Room, Auth, LiveKit, Preferences), `MeshModule` (offline mesh graph, `AnnouncementCueSink` binding). |
| `diagnostics/` | 18 | `DiagnosticsDatabase` (Room), `DiagSessionDao`/`DiagSampleDao`/`DiagOutboxDao`, `DeltaLossCalculator`, `PowerProbe`, `DiagnosticUploadWorker`, `DiagnosticApiService`. |
| `engine/` | 1 | `OfflineRoomEnginePort` (DIP boundary isolating online UI/state from `com.ridervoice.mesh.*`). |
| `invites/` | 2 | `InviteEventBus` (shared reactive invite event flow), `InviteStreamClient` (foreground OkHttp SSE client with backoff + `Last-Event-ID`). |
| `mesh/` | 94 | Offline intercom subsystem: `MeshConfig`, `FeatureFlags`, `protocol/` (Packet v4, AES-GCM), `audio/` (capture, Concentus Opus, `SourceJitterBuffer`, mixer, playback), `link/` (Wi-Fi Aware, BLE L2CAP, UDP), `discovery/`, `routing/`, `forwarding/`, `switching/`, `convoy/`, `transport/`, `notification/` (`AndroidMeshAudioCuePlayer`), `ui/`. |
| `models/` | 1 | `Models.kt` — REST DTOs for auth, lobby, invites, friends, rooms, rides, SOS. |
| `navigation/` | 5 | `Routes`, `NavGraph`, `DeepLinkHolder`, `GooglePlacesRouteService`, `RouteLegStateMachine`. |
| `network/` | 5 | `ApiService`, `LiveKitManager`, `ConnectionState`, `NetworkObserver`, `NetworkResilienceManager`. |
| `permissions/` | 2 | `PermissionManager`, `MandatoryLocationGate`. |
| `security/` | 2 | `AuthRepository`, `SecurePreferences` (self-healing `EncryptedSharedPreferences`). |
| `services/` | 11 | `VoiceForegroundService`, `MeshForegroundService`, `FcmService`, `FcmTokenManager`, `LocationService`, `LocationPolicy`, `RideRecorder`, `ServiceWatchdog`, `SosDeliveryWorker`, `RideInviteActivity` helpers. |
| `state/` | 4 | `ActiveRideRepository`, `RoomViewModel`, `AppEvents`, `RoomFault`. |
| `ui/` | 72 | Compose screens (`ui/screens/`, `ui/screens/room/`, `ui/screens/map/`), ViewModels (`ui/viewmodels/`), shared components (`ui/components/`), theme/motion (`ui/theme/`). |
| `update/` | 4 | `UpdateManager`, `AppVersion`, `ReleaseNotesParser`, `UpdateModels` (SHA-256 + signing-cert verified OTA updater). |
| `utils/` | 7 | `Constants`, `EmergencyNumbers`, `JwtRoomClaimDecoder`, `LocaleHelper`, `Logger`, `OEMBatteryWarning`, `RvLog`. |

---

## 3. Screen & Navigation Map (`Routes.kt` & `NavGraph.kt`)

Every constant in `Routes.kt` is registered in `NavGraph.kt` (22 routes total; 0 dead/unregistered routes after Mapbox `RoutePlannerScreen` removal):

| Route Constant | Pattern | Screen | Transition Policy (`RvMotion.kt`) |
|---|---|---|---|
| `SPLASH` | `splash` | `SplashScreen` | `TOP_LEVEL_TAB` |
| `LOGIN` | `login` | `LoginScreen` | `TOP_LEVEL_TAB` |
| `REGISTER` | `register` | `RegisterScreen` | `DRILL_DOWN` |
| `HOME` | `home` | `HomeScreen` | `TOP_LEVEL_TAB` |
| `SQUAD` | `squad` | `SquadScreen` | `TOP_LEVEL_TAB` |
| `SQUAD_REQUESTS` | `squad_requests` | `SquadRequestsScreen` | `DRILL_DOWN` |
| `RIDE_STATS` | `ride_stats` | `RideStatsScreen` | `TOP_LEVEL_TAB` |
| `SETTINGS` | `settings` | `SettingsScreen` | `TOP_LEVEL_TAB` |
| `ACCOUNT` | `account` | `AccountScreen` | `TOP_LEVEL_TAB` |
| `HOST_SETUP` | `host_setup` | `HostSetupScreen` | `DRILL_DOWN` |
| `INVITE_FRIENDS` | `invite_friends/{convoyName}` | `InviteFriendsScreen` | `DRILL_DOWN` |
| `LOBBY` | `lobby/{convoyName}?name={name}` | `LobbyScreen` | `DRILL_DOWN` |
| `INVITES_INBOX` | `invites_inbox` | `InvitesInboxScreen` | `DRILL_DOWN` |
| `DEVICE_SETUP` | `device_setup/{convoyName}/{isHost}` | `DeviceSetupScreen` | `DRILL_DOWN` |
| `ACTIVE_RIDE_HUD` | `active_ride_hud/{roomName}/{userName}` | `ConvoyRoomWithMapHost` (`RoomScreen` + `ConvoyLiveMapOverlay`) | `RIDE_CRITICAL` |
| `SOS` | `sos/{roomName}` | `SosScreen` | `RIDE_CRITICAL` |
| `POST_RIDE_SUMMARY` | `post_ride_summary` | `PostRideSummaryScreen` | `DRILL_DOWN` |
| `JOIN_ROOM` | `join_room` | `JoinRoomScreen` | `DRILL_DOWN` |
| `JOIN_VIA_TOKEN` | `join_via_token/{token}` | `JoinViaToken` handler → Lobby/DeviceSetup | `DRILL_DOWN` |
| `RIDE_REPLAY` | `ride_replay/{rideId}` | `RideReplayScreen` | `DRILL_DOWN` |
| `OFFLINE_MESH_LOBBY` | `offline_mesh_lobby` | `OfflineMeshLobbyScreen` | `RIDE_CRITICAL` |
| `OFFLINE_MESH_HUD` | `offline_mesh_hud` | `OfflineRoomScreen` | `RIDE_CRITICAL` |

---

## 4. Online Voice Path End-to-End

1. **Token & Room Entry:** Client requests a room JWT (`POST /api/rooms/room/token` or lobby start/join flow). Server verifies membership (`ACCEPTED`), issues a 30-minute (`30m` / 1800 s) LiveKit `AccessToken` bound to canonical room `rv_<roomId>`.
2. **Audio Routing & Focus:** `AudioDeviceRouter` + `AudioRouteDecisionEngine` select the active route (`BT_LE` / `BT_SCO` / `WIRED` / `PHONE`). `AudioFocusManager` acquires communication audio focus; `AudioProfile.forRoute(route, filterLevel)` configures NS/AEC/AGC, high-pass cutoff, bitrate, DTX, and VOX ratio.
3. **Foreground Lifecycle:** `VoiceForegroundService` holds `FOREGROUND_SERVICE_TYPE_MICROPHONE` (+ `LOCATION` + `CONNECTED_DEVICE` dynamically per runtime permissions) and a `PARTIAL_WAKE_LOCK` capped at `4 hours` (`4 * 60 * 60 * 1000L`, `VoiceForegroundService.kt:281`).
4. **Capture, PTT & VOX:** `LiveKitManager` publishes local Opus audio via WebRTC ADM. In VOX mode, `VoxEngine` consumes live transmit PCM from `JavaAudioDeviceModule.setSamplesReadyCallback` (with a `1 s` 0-fps watchdog falling back to `AudioRecord`) and gates transmission through `VoxDetector` (adaptive floor, optional spectral/pitch VAD, playback echo guard, and howling auto-mute).
5. **Deep Dive:** Exact audio parameters and VOX constants live in [`docs/VOICE_AND_AUDIO.md`](docs/VOICE_AND_AUDIO.md).

---

## 5. Offline Voice Path End-to-End (`com.ridervoice.mesh`)

```text
AudioRecord (16 kHz mono PCM16, 20 ms / 320 samples / 640 B)
  → MicController (PTT / VOX gate + optional 200 ms PTT hangover)
  → Concentus OpusEncoder (20 kbps VBR, in-band FEC ON, DTX OFF, complexity 4, <= 120 B)
  → MeshPacketV4.encode (17 B header + ciphertext + 12 B AES-256-GCM tag, <= 150 B voice cap)
  → ForwardingEngine (TTL=5, hopCount++, 60k dup cache, 120 pkt/s/src budget, relay suppression)
  → Hybrid Transport: Wi-Fi Aware L2/UDP | BLE L2CAP CoC (<= 2 links, 3 MBB) | Shared-Wi-Fi UDP :45454
  → MeshPacketV4.decode + ReplayWindow (128-bit bitmap, 24-bit wrap) + ShortIdDirectory
  → MultiSourceJitterBufferManager (per-source 24-bit wrap, pre-roll burst resilience, Opus FEC/PLC)
  → Saturating PCM16 Mixer → AudioTrack (16 kHz mono, dedicated URGENT_AUDIO thread)
```

- **Key Constants (`MeshConfig.kt`):** `MESH_PORT = 45454`, `MAX_DEVICES = 6`, `DEFAULT_TTL = 5`, `MAX_HOPS = 5`, `SAMPLE_RATE = 16_000`, `FRAME_MS = 20`, `OPUS_BITRATE_BPS = 20_000`, `OPUS_COMPLEXITY = 4`, `MAX_OPUS_PAYLOAD_BYTES = 120`, `MAX_VOICE_DATAGRAM_BYTES = 150`, `DUP_CACHE_MAX_ENTRIES = 60_000`, `FORWARD_BUDGET_PER_SEC = 120`, `SESSION_LIFETIME_MS = 8 hours`.
- **Deep Dive:** Wire layout, crypto, and test vectors live in [`docs/protocol/mesh-v2.md`](docs/protocol/mesh-v2.md); audio/jitter details live in [`docs/VOICE_AND_AUDIO.md`](docs/VOICE_AND_AUDIO.md).

---

## 6. Online ↔ Offline Switching Architecture

Two cooperating state machines govern automatic switching:

1. **Per-Device Switching (`AutomaticSwitchStateMachine` in `mesh/switching/`):**
   - **8 States (`AutoSwitchState`):** `ONLINE`, `ONLINE_SUSPECT`, `STARTING_OFFLINE_MESH`, `OFFLINE_ACTIVE`, `ONLINE_RECOVERING`, `HANDING_BACK_TO_LIVEKIT`, `FALLBACK_UNAVAILABLE`, `SESSION_ENDED`.
   - **Local Health Rule (`LocalHealthSignals.isTotalLoss()`):** Only confirmed total loss triggers failover (`!isValidatedInternet && !isLiveKitConnected && !isHealthProbeSuccessful`). High packet loss or high RTT alone never triggers failover (Rule W-DEGRADED).
   - **Anti-Flapping Timers (`AntiFlappingConfig`, `SwitchingModels.kt:124-133`):**
     - `failureConfirmationMs = 3_000L` (3 s)
     - `recoveryStabilityMs = 4_000L` (4 s)
     - `minDwellMs = 20_000L` (20 s)
     - `maxTransitionsPerWindow = 3` per `windowMs = 120_000L` (120 s)
     - `offlineRetryBaseMs = 10_000L` (10 s)
     - `soloOfflineRecoveryDwellMs = 10_000L` (`MeshConfig.SOLO_OFFLINE_RECOVERY_DWELL_MS`)
2. **Convoy-Wide Coordination (`ConvoyCoordinator` in `mesh/convoy/`):**
   - Synchronizes failover and recovery across up to 6 mesh participants via encrypted `CONTROL` packets (`codeV4 = 3`, [`docs/protocol/convoy-switching-v1.md`](docs/protocol/convoy-switching-v1.md)) using monotonic `generation`, `rosterHash8`, `readinessLeaseMs = 6_000L`, `commitHoldMs = 1_500L`, and `proposalTtlMs = 6_000L` (`ConvoyProtocolConfig`, `ConvoyModels.kt:273-293`).
3. **Audio Ownership Handoff:** `VoiceSessionCoordinator` + `AudioOwnershipArbiter` (mutex-protected) guarantee single active mic owner (`LIVEKIT` vs `OFFLINE_MESH`) with clean stop-before-start teardown.

---

## 7. Maps, Announcements & Live Invites (Architectural Summary)

- **Multi-Leg Navigation:** `ConvoyMapViewModel` feeds GPS fixes into pure-Kotlin `RouteLegStateMachine` (`NO_ROUTE`/`TO_START`/`AT_START`/`TO_DEST`/`ARRIVED`/`OFF_ROUTE`) and renders Google Maps via `ConvoyLiveMapOverlay`. Details: [`docs/NAVIGATION_AND_MAPS.md`](docs/NAVIGATION_AND_MAPS.md).
- **Voice Announcements:** `VoiceAnnouncementManager` formats localized (`en`/`hi`/`mr`) phrases with cooldowns and priority tiers (`P0_SOS`..`P3_INFO`), delegating playback through `AnnouncementCueSink` (implemented by `AndroidMeshAudioCuePlayer`) so online code never imports `com.ridervoice.mesh.*`. Details: [`docs/VOICE_AND_AUDIO.md`](docs/VOICE_AND_AUDIO.md).
- **Live Invites:** `InviteStreamClient` maintains a foreground OkHttp SSE connection to `GET /api/invites/stream` (publishing into `InviteEventBus`); `FcmService` handles data-only high-priority push when backgrounded or killed; `InvitesInboxViewModel` runs polling fallback only while SSE is disconnected (`collectLatest`). Details: [`docs/BACKEND.md`](docs/BACKEND.md).

---

## 8. Threading, Scopes & Foreground Services

| Component | Execution Context | Lifecycle & Leak Prevention |
|---|---|---|
| Offline Audio Capture & Playout | Dedicated single-thread executors (`Process.THREAD_PRIORITY_URGENT_AUDIO`, `OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED = true`) | Shut down cleanly on `stop()`; verified 0 leaked threads across 50 start/stop cycles. |
| Mesh Control & Switching | Coroutine scopes (`SupervisorJob` + `Dispatchers.Default`/`IO`) | Cancelled on session teardown; `MeshAutoSwitchManager` uses `inboundWakeSignal` for `< 5 ms` reaction. |
| `VoiceForegroundService` | Main + service coroutine scope, `PARTIAL_WAKE_LOCK` (4 h cap) | Manifest types `microphone\|location\|connectedDevice`, runtime mask chosen from granted permissions. |
| `MeshForegroundService` | Notification ID `45454` (`CHANNEL_OFFLINE_MESH`), `PARTIAL_WAKE_LOCK` (4 h cap), `WifiManager.MulticastLock` | Manifest types `microphone\|connectedDevice`; API 34 `CONNECTED_DEVICE` type gated by `OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED`. |
| `InviteStreamClient` | Process lifecycle (`ProcessLifecycleOwner` foreground-only) + OkHttp thread pool | Disconnects immediately on background; reconnects with exponential backoff + jitter + `Last-Event-ID`. |

---

## 9. CI Guardrails

| Guardrail | Location | What It Enforces |
|---|---|---|
| Frozen Path & Plan Lock | `.github/scripts/mesh-commit-guard.sh` + `.github/frozen-allowlist` | Prevents unapproved edits to frozen online voice/room/backend paths and enforces `docs/plan/OFFLINE_MESH_PLAN.md` stays bit-identical to commit `4c6aa85`. |
| Code & Doc Invariants | `.github/scripts/mesh-invariants.sh` | Rejects legacy symbols, stale TTL claims, background-location creep, debug receivers in release manifests, and enforces unit test count `>= .github/test-census-floor`. |
| Plan Verification Matrix | `.github/plan-test-matrix.md` + `.github/workflows/build.yml` | Verifies all 37 mapped verification tests execute and pass in `testDebugUnitTest`. |
| Release Flag DEX Check | `:app:verifyReleaseOfflineMeshFlags` + `build.yml`/`release.yml` | Inspects compiled `BuildConfig` and release APK DEX to verify `OFFLINE_MESH_BUILD_ENABLED=true` and `PER_ROOM_OFFLINE_CONFIG_ENABLED=true`. |

---

## 10. Backend Data Model Summary (`backend/prisma/schema.prisma`)

- **Identity & Social:** `User`, `DeviceToken` (FCM tokens), `Friendship` (`FriendStatus`).
- **Convoy & Invites:** `Room` (`RoomStatus`: `LOBBY`/`ACTIVE`/`ENDED`, join codes, offline mesh config), `RoomJoinToken`, `RideInvite` (`InviteStatus`, `InviteSource`), `RideCreateRequest` (idempotency).
- **Ride History & Safety:** `RideSession`, `ConvoyEvent`, `EmergencyAlert`.
- **Diagnostics & Operations:** `DiagnosticRun`, `DiagnosticParticipant`, `DiagnosticBatch`, `Waitlist`, `TesterApplication`, `admin_settings` (`user_role`).

Full API routes, SSE/FCM contracts, cache rules, and deployment details live in [`docs/BACKEND.md`](docs/BACKEND.md).
