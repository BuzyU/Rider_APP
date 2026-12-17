# RiderVoice Architecture & Engineering Decisions Log

> Verified against commit `f2a169e` (2026-12-02).
> **Pinned:** `ProtocolConstantsDocSyncTest.kt` reads this file to verify the `120,000` PBKDF2 iteration decision.

Superseded decisions are marked **Superseded** rather than deleted so the history of trade-offs stays visible.

---

## Core Offline Mesh Decisions (Historical Foundation)

| ID | Decision | Status | Summary & Rationale |
|---|---|---|---|
| **D-01** | **Symmetric Group Key via PBKDF2 (`120,000` iterations) + Per-Source HKDF Subkeys** | **Active** | 16-symbol Crockford Base32 pairing code stretched via PBKDF2WithHmacSHA256 (`120,000` iterations, `SessionKdf.DEFAULT_ITERATIONS`) with per-source HKDF-SHA256 subkeys (`PayloadCrypto.sourceKeyV4`) and AES-256-GCM 96-bit tags. Avoids PKI/signature overhead on 20 ms voice frames. |
| **D-02** | **Protocol v4 Compact 17-Byte Header with Mutable Hop Fields** | **Active** | Replaces earlier verbose headers with a 17-byte header + 12-byte GCM tag (`MeshPacketV4.kt`). `ttlHop` and `prevShort` stay outside AAD so intermediate relays forward without re-encrypting while origin/seq/epoch/ciphertext stay authenticated end-to-end. |
| **D-03** | **6-Device / 5-Hop Cap (`DEFAULT_TTL = 5`, `MAX_HOPS = 5`)** | **Active** | Bounds flood amplification and playout latency for motorcycle convoys (`MeshConfig.MAX_DEVICES = 6`, `DEFAULT_TTL = 5`, `DUP_CACHE_MAX_ENTRIES = 60_000`, `SUPPRESS_REDUNDANT_RELAYS = true`). |
| **D-04** | **Single Mic Owner via `AudioOwnershipArbiter`** | **Active** | Mutex-protected handoff between `LIVEKIT` and `OFFLINE_MESH` prevents dual `AudioRecord` lock contention on Android HALs. |
| **D-05** | **v1 Transport = Shared-Wi-Fi UDP Only** | **Superseded by D-10** | Original plan used UDP port `45454` over a manually shared hotspot. Retained as a fallback link alongside Wi-Fi Aware and BLE L2CAP CoC. |
| **D-06** | **Wi-Fi Direct Transport** | **Superseded by D-10 (Removed)** | Wi-Fi Direct (`WifiP2pManager`) group-owner negotiation proved too fragile and disruptive to concurrent Wi-Fi/cellular state; replaced by Wi-Fi Aware + BLE L2CAP CoC + UDP. |
| **D-07** | **10 s Failure / 8 s Recovery Switching Timers** | **Superseded by D-08** | Original conservative timers left riders silent too long entering/exiting tunnels. |
| **D-08** | **Fast Switching Profile (`3 s` Failure / `4 s` Recovery / `20 s` Dwell / `3 per 120 s`)** | **Active** | Tuned `AntiFlappingConfig` and `ConvoyProtocolConfig` (`failureConfirmationMs = 3_000L`, `recoveryStabilityMs = 4_000L`, `minDwellMs = 20_000L`, `maxTransitionsPerWindow = 3`, `windowMs = 120_000L`) with strict Rule W-DEGRADED (high RTT/loss alone never triggers failover). |
| **D-09** | **Release Build Ships Offline Mesh Enabled by Default** | **Active** | `BuildConfig.OFFLINE_MESH_BUILD_ENABLED = true` and `PER_ROOM_OFFLINE_CONFIG_ENABLED = true` in release builds (overridable via `-PenableOfflineMeshInRelease=false`), enforced by `:app:verifyReleaseOfflineMeshFlags` and CI DEX checks. |
| **D-10** | **Hybrid Offline Transport: Wi-Fi Aware + BLE L2CAP CoC + UDP** | **Active** | Combines Wi-Fi Aware (high-bandwidth primary), BLE L2CAP CoC (cross-OEM fallback chain when Aware is unavailable), and UDP `:45454` (shared hotspot/LAN). |

---

## Overhaul Decisions (Iterations 1–5 & Mapbox Removal)

### D-11: Offline Voice Codec — Option A (`20 ms`, `20 kbps` VBR, FEC ON, DTX OFF, `c=4`) — **Active**
- **Context:** Concentus `c=6 + DTX ON` caused mid-utterance DTX un-priming (62.3% word onset retention) and high encode CPU.
- **Options Considered:** (A) `20 ms / 20 kbps / VBR / FEC=ON / DTX=OFF / c=4` (zero wire change); (B) `16 kbps` bitrate; (C) wire-breaking frame format.
- **Choice:** **Option A** (`MeshConfig.OPUS_BITRATE_BPS = 20_000`, `OPUS_COMPLEXITY = 4`, `FeatureFlags.OFFLINE_OPUS_DTX_ENABLED = false`).
- **Consequences:** 100% wire-compatible with `v0.0.3.34` mixed convoys; onset retention rose to `100.0%` at 0–5% loss in JVM simulation; ~2.57× lower JVM encode CPU. Bitrate stays behind `FeatureFlags.OFFLINE_OPUS_BITRATE_BPS` for a one-line fallback to `16_000` if BLE links saturate on real hardware.

### D-12: L4 Format-Switch Handling — Keep 4.5 s Wait, Remove Global Jitter Reset — **Active**
- **Context:** Global `jManager.resetAll()` on codec format change wiped audio buffers for unaffected speakers.
- **Options Considered:** (A) Keep existing 4.5 s legacy peer wait and preserve other speakers' buffers per-source; (B) shorten legacy wait.
- **Choice:** **Option A** (`FeatureFlags.OFFLINE_FORMAT_SWITCH_PRESERVE_OTHER_SOURCES = true`, plus `nullFormatBlackoutMs` counter). Preserves `CodecNegotiationTest` compatibility while preventing multi-speaker audio blackouts.

### D-13: Pure-Kotlin Spectral/Pitch VAD + Howling & Playback Echo Guards — **Active**
- **Context:** Motorcycle wind and engine rumble false-trigger energy-only VOX; loudspeaker playout causes echo/howling loops.
- **Options Considered:** (1) Pure-Kotlin Goertzel speech-band (300–3400 Hz) + decimated pitch autocorrelation + howling/echo guards (`0 KB` APK); (2) Bundled Silero/ONNX neural VAD (`>5 MB`).
- **Choice:** **Option 1.** Playback echo guard (`VOX_PLAYBACK_FEEDBACK_GUARD_ENABLED = true`) and 1 s ADM 0-fps watchdog ship **ON**. Howling auto-mute (`VOX_HOWLING_AUTO_MUTE_ENABLED = false`), `VOX_SPECTRAL_VAD_ENABLED`, and `OFFLINE_PTT_HANGOVER_ENABLED` ship **OFF** pending real helmet/wind/loudspeaker calibration. Option 2 is parked.

### D-14: Multi-Leg Convoy Navigation via Pure-Kotlin `RouteLegStateMachine` — **Active**
- **Context:** Riders start rides from different locations before meeting at the convoy Start Point, and lose connectivity mid-ride.
- **Options Considered:** (1) Shared convoy route (Start + Destination + cached Leg 2 polyline) with per-rider `RouteLegStateMachine` (`TO_START → AT_START → TO_DEST → ARRIVED` + offline approximate straight-line Leg 1); (2) online-only single-leg routing.
- **Choice:** **Option 1** (`RouteLegStateMachine.kt` + `GooglePlacesRouteService.kt` multi-step Google Directions & OSRM parsing). Arrival detection runs 100% on local GPS.

### D-15: Unified On-Device Voice Announcements over `AndroidMeshAudioCuePlayer` — **Active**
- **Context:** `Voice messages/` held 30 unintegrated MP3 files (`1.22 MB`, hardcoded names for 3 team members); existing cue player used `Locale.getDefault()` instead of app language.
- **Options Considered:** (1) Extend `AndroidMeshAudioCuePlayer` via DIP port `AnnouncementCueSink` (`0 KB` APK, dynamic rider names, `en`/`hi`/`mr`); (2) Bundled neural TTS (`15–60 MB`/lang); (3) Hybrid MP3 clips + TTS.
- **Choice:** **Option 1** (`VoiceAnnouncementManager.kt` + `AnnouncementCueSink`). Preserves `com.ridervoice.mesh.*` import isolation, adds P0 SOS preemption and local VOX suppression, fixes `SecurePreferences.getAppLanguage()` locale resolution. Deleted `Voice messages/` in commit `8bdfb0d`. Option 2 is parked.

### D-16: Live Invites via Per-User SSE + Data-Only High-Priority FCM — **Active**
- **Context:** Invite inbox required manual refresh and notification-block FCM did not wake client state reliably when backgrounded/killed.
- **Options Considered:** (1) Authenticated `GET /api/invites/stream` (in-process SSE hub, 25 s heartbeats, 50-event `Last-Event-ID` ring buffer) + data-only high-priority FCM + polling fallback only while SSE disconnected; (2) WebSockets; (3) Redis/Supabase Realtime fan-out.
- **Choice:** **Option 1** (`inviteEventHub.js`, `notificationService.js`, `InviteStreamClient.kt`, `InviteEventBus.kt`). Minimal footprint for single-instance Render deployment; Option 3 is parked until multi-instance scaling.

### D-17: Removal of Mapbox SDK & `RoutePlannerScreen` — **Active**
- **Context:** Live convoy maps run entirely on Google Maps Compose + Places/Directions REST, while legacy Mapbox 11.2 (`RoutePlannerScreen`) added `19.72 MB` of native `.so` libraries (`36.3%` of the `54.29 MB` release APK).
- **Options Considered:** (1) Remove Mapbox SDK, Maven repo/`MAPBOX_DOWNLOADS_TOKEN`, `RoutePlannerScreen`, `RoutePlannerViewModel`, and exclusive strings; (2) Retain Mapbox alongside Google Maps.
- **Choice:** **Option 1** (commits `ce2c18a`, `2a13e75`). Release APK dropped from **`54.29 MB` → `31.89 MB` (`-22.40 MB` / `-41.3%`)** and debug APK dropped from **`76.92 MB` → `53.46 MB` (`-23.46 MB` / `-30.5%`)**. No Mapbox token is needed to build.
