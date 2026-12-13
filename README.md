# RiderVoice

> Verified against commit `f2a169e` (2026-12-02).

**RiderVoice** is a motorcycle convoy voice, navigation, and safety application built for real riding conditions: wind, engine noise, helmet intercoms, vibration, moving vehicles, and intermittent cellular coverage.

---

## What Exists Today

### Active Features (Enabled by Default)
- **Online Convoy Voice (LiveKit WebRTC):** Full-duplex group voice over LiveKit (`io.livekit:livekit-android:2.25.3`) with Push-to-Talk (PTT), Voice-Activated Transmission (VOX), route-aware `AudioProfile` presets (`PHONE`, `WIRED`, `BT_SCO`, `BT_LE`), playback echo guard, and `VoiceForegroundService` (`microphone|location|connectedDevice`, 4-hour capped `PARTIAL_WAKE_LOCK`).
- **Offline Mesh Intercom (`com.ridervoice.mesh`):** Zero-infrastructure multi-hop voice intercom for up to **6 devices / 5 hops** (`MeshConfig.MAX_DEVICES = 6`, `MeshConfig.DEFAULT_TTL = 5`), enabled in both debug and release builds (`BuildConfig.OFFLINE_MESH_BUILD_ENABLED = true`, overridable via `-PenableOfflineMeshInRelease=false`). Runs over Wi-Fi Aware + BLE L2CAP CoC + shared-Wi-Fi UDP port `45454`, encrypted end-to-end with AES-256-GCM (Protocol v4) and Opus 20 ms / 20 kbps / VBR / in-band FEC ON / DTX OFF / complexity 4.
- **Automatic Online ↔ Offline Switching:** Per-device `AutomaticSwitchStateMachine` (8 states) + convoy-wide `ConvoyCoordinator` (`CONTROL` state frames) with `3 s` failure confirmation, `4 s` recovery stability, `20 s` min dwell, and `3` transitions per `120 s` anti-flapping cap (`AntiFlappingConfig`, `ConvoyProtocolConfig`).
- **Convoy Live Map & Multi-Leg Navigation:** Google Maps Compose + Google Places and Directions REST (`ConvoyLiveMapOverlay`, `ConvoyMapViewModel`, `GooglePlacesRouteService`, `RouteLegStateMachine`) with shared convoy routes, per-rider Leg 1 (`TO_START`) → Leg 2 (`TO_DEST`) auto-advancement, off-route detection, and offline cached Leg 2 + approximate straight-line Leg 1 fallback. **No Mapbox SDK or token is required.**
- **On-Device Voice Announcements (No Cloud APIs):** Unified local-only chime + Android `TextToSpeech` announcements (`VoiceAnnouncementManager` over `AndroidMeshAudioCuePlayer`) in English (`en`), Hindi (`hi`), and Marathi (`mr`), driven by `SecurePreferences.getAppLanguage()`, with P0 SOS preemption and local VOX suppression.
- **Live Ride Invites:** Authenticated per-user Server-Sent Events stream (`GET /api/invites/stream`), data-only high-priority FCM push for background/killed delivery, Home unread badge, and automatic polling fallback only when SSE disconnects.
- **Regional SOS, Ride Recording & In-App OTA Updates:** Local Room GPS recording (`RideRecorder`), regional emergency number resolution (`EmergencyNumbers`), crash-safe network diagnostics batching, and SHA-256 + signing-certificate verified OTA APK updates (`UpdateManager`).

### Shipped Behind Feature Flags (Default `false` in `FeatureFlags.kt`)

All runtime flags below live in [`mobile-app/app/src/main/java/com/ridervoice/mesh/FeatureFlags.kt`](mobile-app/app/src/main/java/com/ridervoice/mesh/FeatureFlags.kt) and stay `false` pending physical multi-device / helmet-wind validation (see [`docs/KNOWN_LIMITATIONS.md`](docs/KNOWN_LIMITATIONS.md) and [`docs/TESTING.md`](docs/TESTING.md)):

| Flag | Default | What It Gates |
|---|---|---|
| `OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED` | `false` | Uses blocking `AudioTrack.write()` as the playout pacing clock on hardware. |
| `OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED` | `false` | Fails over originated offline voice to a secondary neighbor endpoint when primary send returns `false`. |
| `OFFLINE_BLE_PRIORITY_QUEUE_ENABLED` | `false` | Separates BLE `HELLO`/`CONTROL` frames into a priority queue ahead of bounded voice frames. |
| `OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED` | `false` | Dynamically attaches Android 14 (API 34) `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` based on runtime permissions. |
| `VOX_SPECTRAL_VAD_ENABLED` | `false` | Adds pure-Kotlin Goertzel speech-band (300–3400 Hz) + pitch-periodicity gating in `VoxDetector`. |
| `VOX_HOWLING_AUTO_MUTE_ENABLED` | `false` | Detects sustained tonal feedback (`>= 600 ms`) and pauses VOX for `2 s` with a local `FeedbackMuted` cue. |
| `OFFLINE_PTT_HANGOVER_ENABLED` | `false` | Adds a `200 ms` (`OFFLINE_PTT_HANGOVER_MS`) release hangover tail to offline mesh PTT. |
| `OFFLINE_OPUS_DTX_ENABLED` | `false` | Concentus internal DTX (intentionally kept `false` so VOX owns silence suppression without mid-word un-priming). |
| `OFFLINE_DIAGNOSTICS_COUNTERS_ENABLED` | `BuildConfig.DEBUG` | Debug-only extended mesh counters and periodic encode/decode CPU EMA telemetry. |

---

## Tech Stack (Verified from Build Files)

| Layer | Technology & Verified Version | Source |
|---|---|---|
| **Android App** | Kotlin `1.9.24`, AGP `8.5.2`, `compileSdk 34`, `minSdk 26`, `targetSdk 34`, JVM `17` | `mobile-app/build.gradle`, `mobile-app/app/build.gradle` |
| **UI** | Jetpack Compose (Compiler `1.5.14`), Material 3 | `mobile-app/app/build.gradle` |
| **DI & Persistence** | Dagger Hilt `2.48`, Room `2.6.1` (KSP `1.9.24-1.0.20`), WorkManager `2.9.0`, EncryptedSharedPreferences `1.1.0-alpha06` | `mobile-app/app/build.gradle` |
| **Online Voice** | LiveKit Android SDK `2.25.3` (WebRTC) | `mobile-app/app/build.gradle` |
| **Offline Codec** | Concentus Pure-Java Opus `1.0.2` (`20 ms`, `20 kbps` VBR, FEC ON, DTX OFF, `c=4`) | `mobile-app/app/build.gradle`, `MeshConfig.kt` |
| **Maps & Routing** | Google Maps Compose `2.15.0`, Play Services Maps `18.2.0`, Location `21.1.0` + Places and Directions REST (Geocoder/Nominatim/OSRM fallback) | `mobile-app/app/build.gradle`, `GooglePlacesRouteService.kt` |
| **Auth & Push** | Firebase BOM `32.7.2` (Auth, FCM, Crashlytics) | `mobile-app/app/build.gradle` |
| **Networking** | Retrofit `2.9.0`, OkHttp `4.11.0` (REST + SSE) | `mobile-app/app/build.gradle` |
| **Backend** | Node.js `>=20.0.0`, Express `^4.18.2`, Prisma `^5.14.0`, PostgreSQL (Supabase), `firebase-admin ^13.10.0`, `livekit-server-sdk ^2.8.0` | `backend/package.json` |
| **Web App & Admin** | Next.js `16.2.1`, React `19.2.3`, TypeScript, Vitest, Supabase Admin + Firebase Admin Auth | `web-app/package.json` |

---

## Repository Layout

```text
Rider_APP/
├── mobile-app/              # Android application (Kotlin, Compose, Hilt, Room, LiveKit, Mesh)
├── backend/                 # Express + Prisma + PostgreSQL REST/SSE API and FCM dispatcher
├── livekit-server/          # DEV-ONLY local LiveKit server config (use LiveKit Cloud / TLS in prod)
├── web-app/                 # Next.js 16 marketing site, tester intake, and /admin operations dashboard
├── docs/                    # Authoritative project documentation (start at docs/README.md)
├── .github/                 # CI workflows, guard scripts, test floor, plan test matrix
├── ARCHITECTURE.md          # Single authoritative system architecture reference
├── CODE_DEPTH_STRUCTURE.md  # Pinned package/file index (points to ARCHITECTURE.md)
├── RELEASE_NOTES.md         # Versioned release changelog (read by .github/workflows/release.yml)
└── render.yaml              # Render.com deployment blueprint for backend/
```

---

## Prerequisites & Local Setup

### Prerequisites
- **JDK 17 (Temurin recommended):** Required by AGP `8.5.2`, Kotlin `jvmTarget = '17'`, and `kapt` JVM `--add-opens` flags in `mobile-app/gradle.properties` (JDK 21+ breaks kapt/Gradle tooling without toolchain pinning).
- **Android SDK 34** (Platform 34 + Build-Tools).
- **Node.js >= 20** and PostgreSQL (or Supabase connection string) for `backend/`.

### Mobile App Setup (`mobile-app/`)
1. Place your Firebase `google-services.json` at `mobile-app/app/google-services.json`.
2. Add your Google Maps API key to `mobile-app/local.properties` (or export `MAPS_API_KEY` in your shell):
   ```properties
   MAPS_API_KEY=your_restricted_android_maps_api_key
   ```
   No Mapbox token is needed anywhere to configure or build.
3. Build and run debug:
   ```bash
   cd mobile-app
   ./gradlew :app:assembleDebug
   ```
   For release builds without a production keystore (CI / local verification only), pass `ALLOW_INSECURE_RELEASE_BUILD=true` (see [`docs/OPERATIONS.md`](docs/OPERATIONS.md)).

### Backend Setup (`backend/`)
1. Install dependencies and generate the Prisma client:
   ```bash
   cd backend
   npm ci
   npx prisma generate
   ```
2. Configure environment variables in `backend/.env` (names only — never commit values; full table in [`docs/BACKEND.md`](docs/BACKEND.md)):
   - **Required core:** `DATABASE_URL`, `DIRECT_URL`, `LIVEKIT_URL`, `LIVEKIT_API_KEY`, `LIVEKIT_API_SECRET`, `FIREBASE_SERVICE_ACCOUNT`, `PORT`, `NODE_ENV`.
   - **Operational/optional:** `APP_BASE_URL`, `APK_DOWNLOAD_URL`, `MIN_APP_VERSION`, `LATEST_APP_VERSION`, `LIVEKIT_WEBHOOK_ENABLED`, `RATE_LIMIT_IP_PER_MIN`, `RATE_LIMIT_USER_PER_MIN`, `SINGLE_INSTANCE`, `DIAG_ADMIN_KEY`, `DIAG_EMAIL_TO`, `SMTP_*`.
3. Run locally:
   ```bash
   npx prisma migrate deploy
   npm start
   ```

### Web App Setup (`web-app/`)
1. Install dependencies:
   ```bash
   cd web-app
   npm ci
   ```
2. Configure environment variables in `web-app/.env.local` (names only — never commit values):
   - **Public / Client:** `NEXT_PUBLIC_SUPABASE_URL`, `NEXT_PUBLIC_SUPABASE_ANON_KEY`, `NEXT_PUBLIC_FIREBASE_*` (optional client Firebase login config).
   - **Server / Admin:** `SUPABASE_SERVICE_ROLE_KEY`, `FIREBASE_SERVICE_ACCOUNT` (or `FIREBASE_PROJECT_ID` / `FIREBASE_CLIENT_EMAIL` / `FIREBASE_PRIVATE_KEY`), `ADMIN_EMAILS`, `ADMIN_BOOTSTRAP_EMAIL`, `SMTP_*` / `RESEND_API_KEY`.
3. Run locally and verify:
   ```bash
   npm run dev
   npm run lint
   npx tsc --noEmit --incremental false
   npm test
   npm run build
   ```

---

## Running Tests & Verification

```bash
# Android unit tests (must stay >= .github/test-census-floor)
cd mobile-app
./gradlew :app:testDebugUnitTest :app:lintDebug :app:compileDebugAndroidTestKotlin :app:verifyReleaseOfflineMeshFlags

# Backend lint and test suite
cd backend
npm run lint
npm test

# Web app lint, typecheck, and Vitest suite
cd web-app
npm run lint
npx tsc --noEmit --incremental false
npm test

# CI contract and invariant guards (from repo root, bash / Git Bash)
bash .github/scripts/mesh-commit-guard.sh a37ef09
bash .github/scripts/mesh-commit-guard.test.sh
bash .github/scripts/mesh-invariants.sh
```

The Android unit test suite covers protocol codecs, cryptography, multi-hop mesh simulation, VOX/feedback guards, multi-leg route logic, voice announcements, SSE/FCM client state, localization parity, and architecture rules. Physical multi-phone radio, Bluetooth helmet, and wind-noise validation require real hardware — see [`docs/TESTING.md`](docs/TESTING.md).

---

## Current Status & Documentation Index

- **App Version Name (default):** `0.0.3.37` (`versionCode 3037`, `mobile-app/app/build.gradle`)
- **Automated Verification:** `1252` Android unit tests passing, `225` backend tests passing, `42` web-app Vitest tests passing, `lintDebug` / `lintVitalRelease` green, `compileDebugAndroidTestKotlin` green, `verifyReleaseOfflineMeshFlags` green.
- **Known Limits & Pending Device Tests:** See [`docs/KNOWN_LIMITATIONS.md`](docs/KNOWN_LIMITATIONS.md).
- **Full Documentation Index:** Start at [`docs/README.md`](docs/README.md).
