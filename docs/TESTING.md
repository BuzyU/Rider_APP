# RiderVoice Testing Strategy, Simulation Results & Real-Device Checklist

> Verified against commit `f2a169e` (2026-12-02).

---

## 1. Automated Test Layers & Current Verified Counts

| Layer | Location | Command | Current Count | Notes |
|---|---|---|---|---|
| **Android JVM Unit & Robolectric Tests** | `mobile-app/app/src/test/java/com/ridervoice/` (`255` test classes) | `cd mobile-app && ./gradlew :app:testDebugUnitTest` | **`1175 / 1175` PASS** | Enforced `>= .github/test-census-floor` (`1175`) and 37 mapped tests in `.github/plan-test-matrix.md`. |
| **Android Lint** | `mobile-app/app/` | `./gradlew :app:lintDebug` | **0 errors** | Checks resource parity, API safety, unused/broken manifests. |
| **Release Build & DEX Flag Gate** | `mobile-app/app/` | `ALLOW_INSECURE_RELEASE_BUILD=true ./gradlew :app:assembleRelease :app:verifyReleaseOfflineMeshFlags` | **PASS** (`31.91 MB`) | Proves R8 minification passes and release DEX keeps offline mesh enabled. |
| **Backend Unit & Flow Tests** | `backend/test/` | `cd backend && npm run lint && npm test` | **`188 / 188` PASS** | Covers lobby, invites, SSE stream (including 5-connection cap & history sweep), data-only FCM, cache ms TTLs, rate limits, schema drift. |
| **CI Contract & Invariant Scripts** | `.github/scripts/` | `bash .github/scripts/mesh-commit-guard.sh && bash .github/scripts/mesh-commit-guard.test.sh && bash .github/scripts/mesh-invariants.sh` | **PASS** (`6/6` guard tests) | Enforces frozen paths, locked plan bit-identity (`4c6aa85`), test floor, doc/code invariants. |
| **Physical Multi-Device / RF / Helmet Tests** | Real Android phones (see Section 4) | Manual field run | **`RUNTIME VERIFICATION REQUIRED`** | Never claimed passed by JVM tests. |

### How the Census Floor & Plan Matrix Work
- `.github/test-census-floor` holds the minimum passing Android unit test count (`1175`). It can only go **up**; dropping below it fails CI unless an explicit `TEST-REMOVAL:` rationale is authorized.
- `.github/plan-test-matrix.md` maps `37` `Class#method` offline-mesh requirements to unit tests. `.github/workflows/build.yml` parses the JUnit XML output and fails if any of the 37 tests did not execute and pass.

---

## 2. In-JVM Simulation Harnesses & Acceptance Metrics

| Harness / Suite | What It Simulates | Verified Results |
|---|---|---|
| `OfflineVoiceQualitySimulationTest` + `OfflineAudioResilienceTest` | Real Concentus Opus `20 ms / 20 kbps / c=4 / DTX=OFF / FEC=ON` + jitter buffer across 0–20% loss, 2-frame burst loss, explicit onset-frame drop FEC recovery, VOX pre-roll, 24-bit wrap, 6-node linear chain, 50 start/stop thread cycles, BLE priority queue, API 34 FGS permission matrix | **0% loss:** onset/body/tail `100.0% / 100.0% / 100.0%`; **explicit onset drop:** FEC recovers `>= 75%` onset energy with `0` overflow drops; **10% loss:** `97.6% / 91.9% / 99.9%`; **20% loss:** `100.0% / 97.2% / 86.4%`; **10% 2-frame burst:** `100.0% / 95.0% / 84.2%`; **0% loss VOX & PTT:** `0` overflow drops, `0` mid-talkspurt un-primes; **24-bit wrap (`0xFFFFFF → 0x000000`):** `0` drops; **6-node chain:** `30/30` frames across 5 hops; **50 lifecycle cycles:** `0` leaked threads; **VBR silence payload:** zero avg `8.8 B`, ambient avg `49.7 B`. |
| `VoxSpectralVadCorpusTest` & `VoxFeedbackAndWatchdogTest` | Synthetic engine rumble (`<250 Hz`), broadband wind (`>4 kHz`), 5 dB SNR helmet speech, 48 kHz boxcar decimation, sustained tonal howling (`>= 600 ms`), independent remote-speaker vs local-cue playback echo boost, ADM 0-fps fallback | Speech passes, synthetic wind/rumble rejected when enabled; howling triggers auto-mute + `2 s` cooldown (flag OFF by default); playback guard boosts threshold (`2.4×` speaker / `1.35×` headset + `150 ms` tail); ADM watchdog uses 3 s grace before fallback. |
| `RouteLegStateMachineTest` | Full Leg 1→Leg 2 approach, GPS accuracy jitter, `NaN` accuracy guard, highway overshoot, late-joiner skip-start, off-route (`>120 m` for `8 s`) + `20 s` throttled reroute, GPS loss, offline approximate Leg 1 + cached Leg 2, Google Directions & OSRM multi-step JSON parsing | `11 / 11` tests passing. |
| `VoiceAnnouncementManagerTest` | `en`/`hi`/`mr` phrase resolution from `SecurePreferences.getAppLanguage()`, `RiderNamePronouncer`, cooldowns, `CuePriorityQueue` P0 SOS head preemption & max-bound eviction, local own-battery low/critical thresholds, `FeedbackMuted` | `7 / 7` tests passing. |
| `LiveInvitesClientTest` & `backend/test/invite_stream.test.js` | Real OkHttp streaming with `HttpLoggingInterceptor(Level.BODY)` stripped, fresh-login start & sign-out/account-switch `Last-Event-ID` reset, `NAV_ROUTE` allowlist validation, per-user SSE isolation & 5-connection cap, 50-event `Last-Event-ID` replay, data-only high-priority FCM, SSE disconnect polling fallback, `cacheService` ms TTLs | All mobile (`6`) & backend (`4`) invite stream tests passing. |
| `ProtocolConstantsDocSyncTest` & `ProtocolSpecVectorTest` | Byte-level Packet v4 vectors, HKDF/GCM/PBKDF2 `120,000` iterations, `AntiFlappingConfig` timers, doc-to-code truth | All passing. |

---

## 3. Consolidated Real-Device Verification Checklist (`RUNTIME VERIFICATION REQUIRED`)

### A. 3-Phone Fleet Capability Matrix (Record Before Testing)

| Phone Slot | Model & Android Ver | Wi-Fi Aware (`NAN`) | BLE L2CAP CoC | BT Headset Paired | Offline TTS Packs (`en`/`hi`/`mr`) |
|---|---|---|---|---|---|
| **Phone A** (Oldest — CPU target) | Android 10 / 11 | Yes / No | Yes / No | Yes / No | `en` / `hi` / `mr` |
| **Phone B** (Mid-tier) | Android 12 / 13 | Yes / No | Yes / No | Yes / No | `en` / `hi` / `mr` |
| **Phone C** (API 34 — FGS target) | Android 14 | Yes / No | Yes / No | Yes / No | `en` / `hi` / `mr` |

### B. All 7 `"Flip After Testing"` Flags (`FeatureFlags.kt`)

Flip each flag from `false` → `true` ONLY after its corresponding hardware test passes:

| Flag | Hardware Test | Pass Criterion |
|---|---|---|
| `OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED` | 3-phone 10-min continuous speech, screen locked | Zero choppy bursts or AudioTrack underruns on Phone A |
| `OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED` | Walk Phone B out of Wi-Fi Aware range while speaking | Seamless BLE failover; zero duplicate audio on healthy Aware |
| `OFFLINE_BLE_PRIORITY_QUEUE_ENABLED` | Force BLE-only 3-phone convoy with continuous PTT | `HELLO` / peer list stays green; zero false peer timeouts |
| `OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED` | Phone C (API 34) across all 4 mic/BT permission combos | Zero `SecurityException` on FGS start/restart |
| `VOX_SPECTRAL_VAD_ENABLED` | Calibrate against the 4 real helmet/wind WAV clips below | ≥95% speech open at 60 km/h; <5% false open on wind/engine |
| `VOX_HOWLING_AUTO_MUTE_ENABLED` | 2 phones side-by-side on loudspeaker + real horns/speech | Auto-mutes real feedback with `FeedbackMuted` cue; 0 false mutes on horns/speech |
| `OFFLINE_PTT_HANGOVER_ENABLED` | Rapid short-word PTT bursts ("Umer", "Stop") on 2 phones | Zero trailing syllable clipping; clean release within `200 ms` |

### C. Scenario-by-Scenario Field Checklist
1. **Offline Voice & CPU (Iter 1):**
   - Check Logcat `originateVoiceUsEma` and `onIncomingFrameUsEma` on **Phone A (oldest)** — target **`< 4,000 µs` (`4 ms`) per 20 ms frame**.
   - **"Say a name ('Umer'), nothing drops"** across 2 and 3 phones (VOX and PTT, plus mixed convoy with a `v0.0.3.34` APK).
   - Walk apart until link drops → return & verify auto-reconnect; swap overtake order; run 10-minute screen-locked Doze test.
2. **VOX & Feedback Prevention (Iter 2A):**
   - Place 2 phones 30 cm apart on loudspeaker → verify playback echo guard prevents loop; when testing `VOX_HOWLING_AUTO_MUTE_ENABLED = true` (ships `false` by default), verify deliberate feedback triggers howling auto-mute (`~600 ms` → `2 s` cooldown) with the `FeedbackMuted` cue.
3. **Multi-Leg Map & Offline Route (Iter 2B):**
   - Start convoy away from Start Point → verify Leg 1 dashed amber polyline → ride into Start (`150 m` / `5 s`) → verify auto-transition to Leg 2 → test highway overshoot & off-route reroute → toggle Airplane Mode and verify cached Leg 2 polyline + `"Approximate"` straight-line Leg 1 bearing/distance.
4. **On-Device Voice Announcements (Iter 3):**
   - Switch app language across English, Hindi, Marathi in Settings → verify spoken language follows app setting offline (airplane mode), over BT SCO, with screen locked, without triggering VOX re-transmission, and verify P0 SOS preempts active audio.
5. **Live Invites (Iter 4 — 2 Phones):**
   - Phone A invites Phone B while B is **foregrounded** (target `< 2 s` via SSE + Home badge updates), **backgrounded** (`< 5 s` via data-only FCM), and **force-killed** (`< 5 s` via data-only FCM); tap notification while app is open (`onNewIntent` `NAV_ROUTE`); verify decline/error clears spinner cleanly.

---

## 4. Helmet & Wind WAV Recording Guide (for `VOX_SPECTRAL_VAD_ENABLED` Calibration)

Record 4 mono **16 kHz, 16-bit PCM WAV** clips through the actual helmet Bluetooth / wired microphone you ride with:

| Clip | Conditions | Duration | Purpose |
|---|---|---|---|
| **Clip 1** | Quiet helmet speech (engine off) | `20–30 s` | Baseline speech formant & pitch energy |
| **Clip 2** | 60 km/h riding wind + normal helmet speech ("Umer, turning left at next exit") | `30 s` | Verify ≥95% speech onset & hold retention |
| **Clip 3** | 60 km/h riding wind, rider completely silent | `30 s` | Verify <5% false-trigger rate on broadband wind |
| **Clip 4** | Motorcycle idling + revving to 6,000 RPM, rider silent | `30 s` | Verify <5% false-trigger rate on low-frequency engine rumble |

Feed these 4 WAVs into `VoxSpectralVadCorpusTest` (replacing the synthetic generators) to tune `SpectralVoiceClassifier` thresholds before flipping `VOX_SPECTRAL_VAD_ENABLED = true`.
