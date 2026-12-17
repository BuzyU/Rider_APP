# RiderVoice Codebase Structure (Pinned Index)

> Verified against commit `f2a169e` (2026-12-02).
> **Note:** This file is pinned at repository root by `.github/scripts/mesh-invariants.sh` and `ProtocolConstantsDocSyncTest.kt`. Authoritative architecture details live in [`ARCHITECTURE.md`](ARCHITECTURE.md) and [`docs/README.md`](docs/README.md).

## Top-Level Modules

| Path | Role |
|---|---|
| `mobile-app/` | Android app (Kotlin `1.9.24`, Compose, Hilt `2.48`, Room `2.6.1`, LiveKit `2.25.3`, Concentus `1.0.2`, Google Maps Compose `2.15.0`). |
| `backend/` | Node.js `>=20`, Express `4`, Prisma `5`, PostgreSQL (Supabase), Firebase Admin FCM, LiveKit server SDK, SSE invite hub. |
| `livekit-server/` | LiveKit server configuration. |
| `web-app/` | Separate Next.js marketing site (out of mobile/backend scope). |
| `docs/` | Consolidated technical documentation — start at [`docs/README.md`](docs/README.md). |
| `.github/` | GitHub Actions (`build.yml`, `release.yml`, `validate-signing.yml`), guard scripts, `test-census-floor`, `plan-test-matrix.md`. |

## Mobile Package Index (`mobile-app/app/src/main/java/com/ridervoice/`)

- **Entry points:** `App.kt`, `MainActivity.kt`
- **Audio & Voice:** `audio/` (Online routing, `AudioProfile`, `VoxDetector`, `VoxEngine`, `HardwarePTTManager`), `announcements/` (`VoiceAnnouncementManager`), `network/LiveKitManager.kt`
- **Offline Mesh (`mesh/`):** `MeshConfig.kt` (`DEFAULT_TTL = 5`, `MAX_HOPS = 5`, `MESH_PORT = 45454`, `OPUS_BITRATE_BPS = 20_000`), `FeatureFlags.kt`, `protocol/` (Packet v4), `audio/` (capture, Concentus Opus, jitter buffer, mixer, playback), `link/` (Wi-Fi Aware, BLE L2CAP, UDP), `discovery/`, `routing/`, `forwarding/`, `switching/`, `convoy/`, `transport/`, `notification/` (`AndroidMeshAudioCuePlayer`), `ui/`
- **Maps & Navigation:** `navigation/` (`Routes.kt`, `NavGraph.kt`, `DeepLinkHolder.kt`, `GooglePlacesRouteService.kt`, `RouteLegStateMachine.kt`), `ui/screens/map/` (`ConvoyLiveMapOverlay.kt`, `ConvoyRoomWithMapHost.kt`), `ui/viewmodels/ConvoyMapViewModel.kt`
- **Invites, Auth & Data:** `invites/` (`InviteEventBus.kt`, `InviteStreamClient.kt`), `security/` (`AuthRepository.kt`, `SecurePreferences.kt`), `data/` (`RideDatabase.kt`, `SquadRepository.kt`), `diagnostics/` (`DiagnosticsDatabase`, `DiagnosticUploadWorker`)
- **Services & OTA:** `services/` (`VoiceForegroundService.kt`, `MeshForegroundService.kt`, `FcmService.kt`, `LocationService.kt`, `RideRecorder.kt`), `update/` (`UpdateManager.kt`), `utils/` (`EmergencyNumbers.kt`, `OEMBatteryWarning.kt`)

## Backend Package Index (`backend/src/`)

- **Server & Middleware:** `server.js`, `middleware/authMiddleware.js`, `middleware/rateLimiter.js`, `middleware/errorMiddleware.js`
- **Routes:** `routes/lobbyRoutes.js`, `routes/inviteRoutes.js`, `routes/roomRoutes.js`, `routes/userRoutes.js`, `routes/friendRoutes.js`, `routes/rideRoutes.js`, `routes/emergencyRoutes.js`, `routes/diagnosticRoutes.js`, `routes/livekitWebhook.js`, `routes/landingRoutes.js`, `routes/healthRoute.js`, `routes/testerRoutes.js`
- **Services:** `services/inviteEventHub.js`, `services/notificationService.js`, `services/cacheService.js`, `services/tokenService.js`, `services/schemaMigration.js`

For full route tables, protocol wire formats, settings keys, and testing checklists, see [`docs/README.md`](docs/README.md).
