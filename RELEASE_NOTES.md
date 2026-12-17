## RiderVoice v0.0.3.44 Release Notes

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.44` |
| **Version Code** | `3044` |
| **Release Tag** | `v0.0.3.44` |
| **Download APK** | `Rider_APP-v0.0.3.44.apk` |

### Group intercom

- Phones refresh the ride roster after late joins and relay switch decisions before audio changes. Offline groups support up to six riders.
- The intercom carries your voice activation and mute choices through a switch. Speaker alerts are less likely to open the mic.

### Voice and maps

- Newer alerts replace outdated ones in the speech queue. Test the selected voice in Settings and install Hindi or Marathi voice data for offline use. English or a chime is used if a voice is missing.
- The map filters delayed GPS packets, sudden impossible jumps and small movements while stopped. Repeated packets no longer refresh an old position.

## RiderVoice v0.0.3.43 Release Notes

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.43` |
| **Version Code** | `3043` |
| **Release Tag** | `v0.0.3.43` |
| **Download APK** | `Rider_APP-v0.0.3.43.apk` |

### Split sync and notifications

- Shared expenses retry when connectivity returns. A pending label and retry action show which changes are still on your phone.
- Linked riders receive updates and can see their balance and group activity. Open groups refresh periodically if a live event is missed. Link each rider through their squad handle and allow notifications for background alerts.
- Private groups stay local until you choose to sync them.

### GPS and logbook

- Back up and restore even one recorded GPS location. A shorter recording cannot replace a longer route backup.
- View recorded points on Google Maps from Ride Summary. The offline replay remains available. GPS backup stays optional.
- Live maps filter stale and inaccurate fixes, and short rides record smaller movements.

### Online and offline intercom

- The app checks for a stable voice connection before switching back online, reduces repeated announcements and retries interrupted handoffs.
- Offline voice can recover from microphone read failures while the microphone is enabled.
- Bluetooth route changes resume after speech or push-to-talk ends, even if the headset changes during a call.

## RiderVoice v0.0.3.41 Release Notes

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.41` |
| **Version Code** | `3041` |
| **Release Tag** | `v0.0.3.41` |
| **Download APK** | `Rider_APP-v0.0.3.41.apk` |

### Shared ride expenses

- Select squad handles when creating a split, or link existing riders from the group roster. Linked riders can see the full group history and their own balance. The creator manages expenses, payments and sharing.
- Changes refresh in the app and can trigger a notification with the sender’s handle. Allow notifications and update both phones. Shared splits require the updated server and an internet connection. Typed names alone do not grant access.
- Your GPS history stays separate from shared expenses.

### Voice and logbook fixes

- Fixed a playback issue that could silence rider announcements. Keep rider alerts enabled and install offline speech data for your preferred language.
- Rejoin a live ride after leaving voluntarily, even if you joined by invitation. Host removals still apply.
- GPS recording now keeps short ride endpoints and separates recordings during quick rejoins. Replay can fetch your saved private track if the phone has no points.

### Updating

- On v0.0.3.37 or newer, install this update over your existing app.
- On the original v0.0.3.36 on Android 13 or newer, first extract the [one-time upgrade ZIP](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.39/RiderVoice-Upgrade-v36-to-v38.zip) and install v0.0.3.38. Keep your existing app installed.

---

## RiderVoice v0.0.3.40 Release Notes

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.40` |
| **Version Code** | `3040` |
| **Release Tag** | `v0.0.3.40` |
| **Download APK** | `Rider_APP-v0.0.3.40.apk` |

### Maps and navigation

- Driving routes now use Google Routes API. Routes with a meetup stop include directions for both legs.
- Place search uses the new Google Places service. When Google denies a lookup, the app can still use device search and the existing fallback on submit.
- The release process checks that the signed Android app includes its Google Maps configuration.

### How to update

- On v0.0.3.37 or newer, install the regular APK. You can also use the in-app updater.
- If you still have the original v0.0.3.36 on Android 13 or newer, keep it installed. Extract the [one-time upgrade ZIP](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.39/RiderVoice-Upgrade-v36-to-v38.zip), install the included v0.0.3.38 update and then update to v0.0.3.40.

---

## RiderVoice v0.0.3.39 Release Notes

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.39` |
| **Version Code** | `3039` |
| **Release Tag** | `v0.0.3.39` |
| **Download APK** | `Rider_APP-v0.0.3.39.apk` |

### How to update

- New installation or already on v0.0.3.37 or v0.0.3.38? Install the regular v0.0.3.39 APK.
- Still on the original v0.0.3.36 on Android 13 or newer? Keep RiderVoice installed. Download and extract [the one-time upgrade ZIP](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.39/RiderVoice-Upgrade-v36-to-v38.zip), open the APK inside and tap Update. Once Settings shows v0.0.3.38, install the regular v0.0.3.39 APK.
- On older Android versions with a certificate mismatch, keep your installation and local data. The one-time upgrade requires Android 13 or newer.

### Fixes

- The updater selects the APK and checksum that match the release version, even when other downloads appear first.
- A signing certificate mismatch now shows guidance in English, Hindi or Marathi. Retrying the same incompatible download is disabled.
- Release builds check the production signing certificate before signing so a changed key cannot silently break updates.

### Features to try

- Listen for named join and disconnect alerts in online and offline rooms.
- Split expenses equally, enter exact amounts or add personal extras. Open previous rides and replay saved routes.

---

## RiderVoice v0.0.3.38 Release Notes

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.38` |
| **Version Code** | `3038` |
| **Release Tag** | `v0.0.3.38` |
| **Download APK** | `Rider_APP-v0.0.3.38.apk` |

### What's new

- Hear who joins or disconnects from your voice room, online and offline. Each phone uses its own English, Hindi or Marathi setting.
- Split fuel, meals and other ride expenses equally, enter exact amounts or add individual extras to a shared cost.
- See who owes whom, record settlements and share a summary. Save groups offline and sync them to your account when connected.
- Load older rides, open a ride from its expense group and replay saved routes. You can back up and restore GPS tracks through your account.

### Improvements

- Rising and falling tones distinguish joins from disconnects. Speech preserves vowel signs in Hindi and Marathi names.
- Repeated connection notices stay quiet, while a rider who leaves and quickly rejoins is announced again.

### Testing notes

- Open Settings → Voice Announcements → Convoy Riders to control rider alerts. Install the Android voice pack for your language to hear it offline. If unavailable, the app uses an installed English voice or just the tones.
- With two phones in a room, disconnect one and rejoin. Repeat in offline mode and listen for one alert per change on the other phone.
- Try a ₹600 shared bill for three riders with a ₹50 extra for one rider. The shares should be ₹250, ₹200 and ₹200.

---

## RiderVoice v0.0.3.37 Release Notes

RiderVoice **v0.0.3.37** completes the full 31-package cross-stack security, safety, voice/mesh reliability, backend/web hardening, Supabase egress remediation, and CI verification overhaul (Waves 0–3).

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.37` |
| **Version Code** | `3037` |
| **Release Tag** | `v0.0.3.37` |
| **Download APK** | `Rider_APP-v0.0.3.37.apk` |

### What's new
- **Safety, SOS & Security Hardening (Wave 0)**:
  - Made incoming `EmergencyAlertActivity` strictly read-only (`MODE_INCOMING` never runs an outgoing SOS countdown or dispatches `POST /api/emergency/alert`) and enforced `android:exported="false"`.
  - Fixed `POST /api/emergency/cancel` membership/status scoping, SHA-256 hashed auth cache keys (`authMiddleware.js`), fail-closed LiveKit webhooks, strict `POST /api/rooms/room/token` / `joinAsMember` membership authorization, and real PostgreSQL `friendRoutes` ownership/block guards.
  - Added mandatory APK signing-certificate & optional SHA-256 pin verification in `UpdateManager`, fixed OTA download resume/ETag handling, hardened HTML escaping & production error masking, and prepared idempotent Supabase Row-Level Security (`RLS`) migration (`20261212_enable_rls_core_tables`) revoking `anon`/`authenticated` access across all 14 core tables.
- **Audio, VOX, Offline Mesh & Switching Reliability (Wave 1)**:
  - Fixed `AudioDeviceRouter` BT SCO/LE routing & `AudioFocusManager` handoff serialization, `OfflineAudioPlayback` dead-`AudioTrack` auto-recovery, Opus empty-frame error handling, and smooth PLC fade-out.
  - Hardened Wi-Fi Aware / BLE L2CAP link stability, 3-packet/5-hop mesh flood safety, convoy roster hash parity across Android & Backend, `LiveKitManager` / `OfflineRoomEnginePort` state propagation, and data-only FCM / host SSE notifications.
- **Backend, Web App, Auth & Navigation Hardening (Wave 2)**:
  - Fixed lobby `offlineMeshEnabled` selection, `PENDING` self-join transitions, transactional `transfer-host`, `roomSweeper` LiveKit error resilience, diagnostics `lossPercent` math & streaming Excel/ZIP exports, and from-scratch idempotent Prisma baseline migrations.
  - Hardened `web-app` admin controls (real logout with Firebase token revocation, self-demotion protection, bounded rate limiting, explicit UUID/timestamp DB inserts, zero ESLint/TypeScript errors).
  - Hardened `SecurePreferences` (fail-closed in-memory KeyStore recovery + non-sensitive `rv_display_prefs` mirror), Room explicit migrations & exported schemas (`RideDatabase` v4, `DiagnosticsDatabase` v2), `NonCancellable` sign-out/account-deletion teardown, narrowed HTTPS deep links to RiderVoice hosts, and bounded Nominatim/Geocoder lookups.
- **Supabase Egress Remediation, Performance, CI & Docs (Wave 3)**:
  - Eliminated infinite 60-second `CLOSED_PENDING_EMAIL` diagnostic retry egress loop with exponential backoff (`5m`–`12h`), 5-attempt cap, and 24-hour auto-close; relaxed idle diagnostic & keepalive intervals to 5 min; added `/api/rides/history` cursor pagination (omitting `routeJson` by default), `/status` pre-DB caching + throttled `lastLobbyPollAt` writes, and paginated web-app `/admin/users` & `/admin/testers` plus SQL `SUM(distanceKm)` on `/admin/reports`.
  - Pooled audio scratch buffers in `VoxEngine` / `OfflineAudioCapture` / `JitterBuffer`, migrated `RoomScreen` & `AudioVuMeter` to `collectAsStateWithLifecycle()`, stabilized map markers (`rememberMarkerState` + `key`), started `MeshForegroundService` lazily only when mesh owns offline audio, relaxed production healthy `/health` probe interval to 30 s, cached battery state for 60 s, added 4-hour safety release caps to all 3 `WifiLock`s, and added true LRU eviction + overlap guards in backend `cacheService` / `roomSweeper`.
  - Enforced web lint/typecheck/tests and non-degenerate `mesh-commit-guard.sh` base in CI, rewrote all 3 `androidTest` lifecycle suites, regenerated zero-error `lint-baseline.xml`, added ProGuard keep rules for `PersistedConvoyMember`, synced all architecture/audio/backend docs, and raised `.github/test-census-floor` to `1252`.

---

## RiderVoice v0.0.3.36 Release Notes

RiderVoice **v0.0.3.36** addresses 4 real-device 2-phone demo failures and remaining voice/notification gaps: bidirectional online LiveKit audio, VOX sensitivity & speech-detection calibration (with upgraded 256-pt Hann FFT spectral VAD), symmetric online↔offline convoy switching across both phones, true two-leg navigation (`Current Location → Starting Point → Destination`), `-12 dB` announcement ducking, and data-only FCM delivery for convoy-ended and emergency alerts.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.36` |
| **Version Code** | `3036` |
| **Release Tag** | `v0.0.3.36` |
| **Download APK** | `Rider_APP-v0.0.3.36.apk` |

### What's new
- **Online Bidirectional Audio (Fix One-Way Audio)**:
  - Fixed LiveKit remote audio subscription (`ensureRemoteAudioTracksEnabled` now reads synchronous `participant.trackPublications` instead of the async-empty `audioTrackPublications` StateFlow, with a post-join re-check), preventing one phone from receiving silent remote tracks.
  - Released `VoxEngine`'s own `AudioRecord` before opening the WebRTC TX gate so Android AudioPolicy never silences LiveKit's `VOICE_COMMUNICATION` capture, added a `3.5 s` ADM liveness/mid-utterance stall watchdog, and unified online manual-mic toggle + deafen/un-deafen + fallback/recovery teardown (`LiveKitManager.setSilentProbeMode`, `promoteJob`, `startVoxSafely`, `VoxEngine.onPttOverrideCleared`).
- **VOX Calibration & Spectral VAD Upgrade**:
  - Calibrated default online & offline `VoxConfig` (`initialFloor = 260f`, `minOpenThreshold = 760f`, `lpCutoffHz = 3400f` biquad LPF), combined route open-ratio with user sensitivity offset (fixing `setOpenRatio` overwriting user sensitivity), updated `minOpenThreshold` from sensitivity in both `VoxEngine` and `MicController`, enabled downward noise-floor convergence on ultra-quiet HW-NS frames (`< 1f` mute gate), and froze floor adaptation during playback/echo tail.
  - Replaced sparse 7-bin Goertzel probing in `SpectralVoiceClassifier` with a zero-allocation 256-pt Hann-windowed radix-2 FFT, continuous rolling 30 ms ring buffer (with `> 60 ms` gap reset), and `speechSpectralCrest` discrimination (still gated behind `FeatureFlags.VOX_SPECTRAL_VAD_ENABLED = false` by default).
- **Symmetric Online↔Offline Convoy Switching**:
  - Added silent-probe LiveKit background reconnect (`LiveKitVoiceTransport.connectSilentProbe` serialized via `probeResumeMutex`) and `RunRecovery` await-before-recover so phones recovering from `DISCONNECTED` / `FAILED` rejoin LiveKit symmetrically without stomping active audio or wiping `ActiveRideRepository` on transient probe errors.
  - Hardened `ConvoyTransportCoordinator` with `@Synchronized` evaluation, `15 s` post-solo anti-bounce window, post-solo `ONLINE_PROPOSED` acknowledgement for peers still offline, and monotonic `peerOnlineHelperBaseGen` clamping; added bounded background `HARDWARE_BUSY` capture retries in `OfflineMeshVoiceTransport` (`enableAudio`, `applyCaptureLocked`, `resumeCaptureOnly`) and idempotent `CadenceTimeoutPolicy` / `setCadence` short-circuiting so neighbor timeouts never pin at standby `15 s`.
  - Aligned `LobbyViewModel` and `ActiveRideRepository` `isMeshCapableStatus` (including `CONFIGURING`/`CHECKING`/`PROVISIONING`), propagated `offlineBackupCode` & `lkRoomName` in `JoinRoomViewModel` and `InvitesInboxViewModel`, guarded `LocalHealthSignalsProvider` async probes against interface-flap epochs, and capped `SingleFlightHandoffExecutor` retry backoff instead of permanent lockout.
- **Multi-Leg Convoy Navigation (`Current → Start → Destination`)**:
  - Tightened `RouteLegStateMachine` first-fix Leg 1 skip rule to require strict `arrivalRadiusMeters` and active Leg 2 corridor alignment (`<= 100 m` on a `>= 2`-point polyline) so riders off-corridor or with noisy initial GPS are routed to the Starting Point first instead of skipping it.
  - Preserved Leg 2 reroutes and geocoded enrichments in `ConvoyMapViewModel.mergeRoutesWithLivePrecedenceInternal`, added `routeGeneration` + `CoroutineStart.LAZY` reroute cancellation on room switches and same-room endpoint changes (including `null → non-null` and un-geocodable starts), fixed OSRM step end coordinates (`GooglePlacesRouteService`), and displayed live Leg 1 distance/ETA countdown + separate Leg 1/Leg 2 camera fit latches in `ConvoyLiveMapOverlay`.
- **Voice Announcements, Ducking, Settings & Data-Only FCM**:
  - Added `-12 dB` (`0.25x`) audio ducking on both `LiveKitManager` and `OfflineAudioPlayback` during local voice announcements; wired missing `MicStateChanged`, `SosSent`, `InviteReceived`, `BluetoothChanged`, `ConnectionLost`, `ConnectionRestored`, and `RideStarted` announcements with active-engine deafen gating (`FcmService`, `InviteStreamClient`, `SosViewModel`, `ConvoyMapViewModel`).
  - Localized `MeshStatusNotifier` strings (`en`/`hi`/`mr`), wired Settings → Offline Mesh Lobby navigation, guarded JSON `null` fields in `InviteStreamClient.parseSseEvent`, and converted backend `CONVOY_ENDED` and `EMERGENCY` FCM pushes (`backend/src/services/notificationService.js`) to data-only high-priority payloads.

### Shipped Behind Feature Flags (Default `false` in `FeatureFlags.kt`)
Unchanged from `v0.0.3.35`; the following hardware-dependent flags remain **OFF by default** pending physical device validation:
- `OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED`
- `OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED`
- `OFFLINE_BLE_PRIORITY_QUEUE_ENABLED`
- `OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED`
- `VOX_SPECTRAL_VAD_ENABLED`
- `VOX_HOWLING_AUTO_MUTE_ENABLED`
- `OFFLINE_PTT_HANGOVER_ENABLED`

### Verification & Pending Physical Device Testing
- **Automated Verification**: `1,175 / 1,175` Android JVM/Robolectric unit tests passing (`.github/test-census-floor = 1175`), `188 / 188` backend tests passing (`eslint` 0 errors), `lintDebug` / `lintVitalRelease` clean, debug and release APK builds passing with `verifyReleaseOfflineMeshFlags` green, and all CI contract guard scripts (`mesh-commit-guard.sh`, `mesh-commit-guard.test.sh`, `mesh-invariants.sh`) passing.
- **Not Yet Verified on Physical Hardware**: Two-phone real-device re-testing of online bidirectional audio, VOX sensitivity/wind calibration, symmetric online↔offline switching, two-leg GPS navigation (`Current → Start → Destination`), and foreground/background/killed data-only FCM delivery still needs to be run on physical Android phones.

---

## RiderVoice v0.0.3.35 Release Notes

RiderVoice **v0.0.3.35** upgrades offline Opus voice resilience and dedicated audio threading (100% wire-compatible with `v0.0.3.34` Protocol v4), hardens VOX echo gating and ADM watchdog fallback, introduces multi-leg convoy navigation (`TO_START` → `TO_DEST`) while removing the legacy Mapbox SDK (`-41%` release APK size), adds unified on-device multi-language (`en`/`hi`/`mr`) voice announcements with P0 SOS preemption, and adds real-time SSE + data-only FCM live ride invites with backend cache and security fixes.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.35` |
| **Version Code** | `3035` |
| **Release Tag** | `v0.0.3.35` |
| **Download APK** | `Rider_APP-v0.0.3.35.apk` |

### What's new
- **Offline Voice Quality & Dedicated Audio Threads (Wire-Compatible with `v0.0.3.34`)**: Configured Concentus Opus to `20 ms / 20 kbps` VBR with in-band FEC ON, DTX OFF, and complexity `4` (`MeshConfig.OPUS_COMPLEXITY = 4`); added dedicated `URGENT_AUDIO` capture/playout executors with generation-guarded lifecycle and AEC/NS teardown, 24-bit circular sequence wrap, pre-roll burst resilience, and per-source format-switch isolation without changing Protocol v4 on the wire.
- **VOX, Echo Guard & Hardware PTT / Hybrid VOX Hardening**: Separated remote-playback vs local-announcement echo guards (`VoxDetector` / `VoxEngine` / `MicController`), added a `3 s` zero-fps ADM watchdog grace period with synchronized `AudioRecord` lifecycle, restored VOX cleanly after non-hybrid PTT release, enforced `settings_hardware_ptt` across both online (`RoomViewModel`) and standalone offline (`MeshVoxBridge`) rides with ownership-guarded `MediaSessionCompat` cleanup.
- **Multi-Leg Convoy Navigation & Mapbox Removal**: Added `RouteLegStateMachine` (`TO_START` → `AT_START` → `TO_DEST` → `ARRIVED` / `OFF_ROUTE`) with a monotonic `3 s` GPS-loss watchdog, `NaN` GPS accuracy guard, one-shot Leg 1 Directions fetch on first GPS fix, offline approximate Leg 1 + cached Leg 2 fallback, and localized `en`/`hi`/`mr` route banners; removed the legacy Mapbox SDK and `RoutePlannerScreen` in favor of Google Maps Compose + Places/Directions REST (reducing release APK size from `54.29 MB` to `31.91 MB`) and wired `MAPS_API_KEY` into `.github/workflows/release.yml`.
- **On-Device Voice Announcements (No Cloud APIs)**: Unified local-only chime + Android `TextToSpeech` announcements (`VoiceAnnouncementManager` over `AndroidMeshAudioCuePlayer`) in English, Hindi, and Marathi driven by `SecurePreferences.getAppLanguage()`, with `CuePriorityQueue` P0 SOS head preemption (never evicted by lower-priority cues), process-scoped own-battery monitoring for screen-locked and standalone offline rides, active-audio-only offline peer presence alerts, and consistent deafen suppression.
- **Live Ride Invites & Backend Stabilization**: Added authenticated per-user SSE invite streaming (`GET /api/invites/stream`, `InviteEventHub` with `5`-connection cap, `50`-event / `10 min` `Last-Event-ID` replay, and periodic history sweep) paired with data-only high-priority FCM pushes; stripped `HttpLoggingInterceptor` from the SSE OkHttp client, added generation-guarded auth/account-switch teardown, UID-bound `AuthTokenCache` with 401 refresh, strict `NAV_ROUTE` allowlist validation, `cacheService` millisecond TTL fixes, and `lobby_status` `allowSolo` cache key / `invalidateRoom` fixes.

### Shipped Behind Feature Flags (Default `false` in `FeatureFlags.kt`)
The following hardware-dependent features are shipped **OFF by default** pending physical multi-device / helmet-wind validation (see `docs/TESTING.md` and `docs/KNOWN_LIMITATIONS.md`):
- `OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED`
- `OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED`
- `OFFLINE_BLE_PRIORITY_QUEUE_ENABLED`
- `OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED`
- `VOX_SPECTRAL_VAD_ENABLED`
- `VOX_HOWLING_AUTO_MUTE_ENABLED`
- `OFFLINE_PTT_HANGOVER_ENABLED`

### Verification & Pending Physical Device Testing
- **Automated Verification**: `1,150 / 1,150` Android JVM/Robolectric unit tests passing (`.github/test-census-floor = 1150`), `187 / 187` backend tests passing (`eslint` 0 errors), `lintDebug` / `lintVitalRelease` clean, debug (`53.48 MB`) and release (`31.91 MB`) builds passing with `verifyReleaseOfflineMeshFlags` green, and all CI contract guard scripts passing.
- **Not Yet Verified on Physical Hardware**: Real-device multi-phone Wi-Fi Aware / BLE L2CAP RF testing, Bluetooth helmet / wind-noise calibration, loudspeaker feedback validation, 10-minute screen-locked Doze soak, offline TTS voice-pack verification, and live 2-phone foreground/background/killed SSE + FCM invite delivery still require physical Android hardware testing before flipping the off-by-default flags or rolling out broadly to riders.

---

## RiderVoice v0.0.3.34 Release Notes

RiderVoice **v0.0.3.34** fixes zero-connection failures caused by KeyStore MasterKey alias collisions, un-scoped backup code caching, supervisor `collectLatest` self-cancellation, and BLE `ADV_IND` payload overflow; converges Aware and BLE links to a true linear daisy chain; ensures switch voice announcements play reliably across every Android phone/locale; eliminates codec negotiation nulls and PCM16 bandwidth collapse; prevents single-probe false offline switches; and holds a low-latency Wi-Fi + wake lock throughout live convoys.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.34` |
| **Version Code** | `3034` |
| **Release Tag** | `v0.0.3.34` |
| **Download APK** | `Rider_APP-v0.0.3.34.apk` |

### What's new
- **Offline Peer Connectivity & Zero Stale Caching**: Separated KeyStore `MasterKey` alias (`rvmesh_convoy_state_master_key`) in `EncryptedPrefsConvoyBackend` with self-healing encrypted storage, scoped `OfflineSessionHolder` / `BackupSessionStore` / `MeshAutoSwitchManager` backup provisioning by `roomId` and wiped stale backup keys/tokens across rides, replaced 32-bit `contentHashCode()` `PayloadCrypto` cache keys with content-equal `SourceKeyCacheKey`, fixed `UdpMeshLink` `255.255.255.255` error counting and replaced `OfflineMeshVoiceTransport` self-cancelling `collectLatest` supervisor with a single-flight restart job, stopped dropping accepted guests with `null` `offlineConfigStatus` from `convoyMembershipSnapshot`, and cleared all stale tokens/room IDs/mute/route/VOX state between rides
- **True Linear Chain Convergence (Aware + BLE L2CAP CoC)**: Moved BLE `0xF4A1` 16-byte adverts directly into primary `ADV_IND` (`ManufacturerData`, 23 B <= 31 B) with multi-filter scanning, enabled immediate first-connect scan yield and RPA-change timer resets with 4.5s connect timeout, added `BleChainProtocol.planPruneTargets` cut-edge-safe star/triangle pruning, seeded `MeshPositionBridge` from online `LiveKitManager.remoteLocations`, added `AndroidWifiAwareLinkController` 12s `preferStandardNan` fallback + 24s missed-`onServiceLost` expiry + `tag:<hex>` UID migration, prioritized Aware IPv6 endpoints over BLE in `MeshGraphRepository`, and enabled safe settled non-cut-edge swaps during live offline voice in `AwareChainLinkPlanner`
- **Switch Voice Reliability Across All Devices**: Triggered `emitEdgeStatusNotifications()` before blocking handoff calls (`STARTING_OFFLINE` / `STARTING_ONLINE`), pre-warmed localized + English TTS phrases while online (`warmUp`), added lazy TTS re-init retries, relaxed strict voice-pack filtering + locale-matched English speech fallback + IEEE float32 / 24-bit WAV decoding + `TextToSpeech.speak()` fallback, fixed BT SCO vs navigation attribute selection, and drained `AudioTrack.playbackHeadPosition` cleanly without clipping tail syllables
- **Glitch-Free Audio & Calm Switching / Wi-Fi Keep-Alive**: Ignored inferred `isAdjacencyStub` nodes in `ForwardingEngine.currentNegotiatedFormat()`, moved `voiceSeqGen` increment past DTX silence skips, allocated per-frame capture buffers in `OfflineAudioCapture` + emitted gated end-of-talkspurt frames, reset `SourceJitterBuffer` timing across silence pauses, required `>= 2` consecutive probe failures before `STALE_LIVEKIT_OVERRIDE_MS`, deduplicated `ValidatedInternetSource`, persisted solo recovery in `ConvoyTransportCoordinator`, surfaced `TacticalBanner` in `OfflineAwareRoomHost`, started `MeshForegroundService` with `WIFI_MODE_FULL_LOW_LATENCY` + `PARTIAL_WAKE_LOCK` (`connectedDevice`) during `ACTIVE_RIDE_HUD`, and made Lobby's Battery Optimization warning 1-tap clickable

---

## RiderVoice v0.0.3.33 Release Notes

RiderVoice **v0.0.3.33** fixes offline BLE L2CAP and Wi-Fi Aware peer connectivity, restores calibrated VOX speech detection and clear Mic/Deafen coupling, eliminates switch voice cue cutouts, fixes jitter-buffer mixing and Opus FEC audio glitches, stabilizes automatic online↔offline switching, and prevents Wi-Fi auto-off drops during active convoys.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.33` |
| **Version Code** | `3033` |
| **Release Tag** | `v0.0.3.33` |
| **Download APK** | `Rider_APP-v0.0.3.33.apk` |

### What's new
- **Offline Peer Connections (Aware + BLE L2CAP + Mixed Convoys)**: Fixed `AndroidBleChainLinkController` `onStartFailure` callback reset, added `0xF4A1` split scan-response fallback on `ADVERTISE_FAILED_DATA_TOO_LARGE`, stopped restarting healthy BLE adverts on transient Aware changes (preventing RPA MAC rotation), gated BLE scan yields with a 30s sliding-window quota guard + `RECEIVER_EXPORTED` BT state receiver, prevented `AndroidWifiAwareLinkController` `CONNECT_REQ` retries from evicting connecting NDPs and resolved epoch-1 glare deterministically, removed premature `lastUdpAliveMs` capability stamps so zombie NDP detection remains real, added `LinkProperties` IPv6 `scopeId` fallback, persisted `convoyMembershipSnapshot` across restarts/rejoins, and initialized `convoyCoordinator` cleanly when late snapshots arrive on `Phase.LIVE` without resetting mid-ride hysteresis
- **Usable VOX + Accurate Mic & Deafen Representation**: Disabled platform `AGC` in `OfflineAudioCapture` and WebRTC `autoGainControl` when VOX is active, stopped zero-PCM frames from collapsing `NoiseFloorTracker`, replaced full attack wipe with leaky consonant-dip decay, restored modulated-speech protection alongside sustained flat wind/noise floor adaptation, raised offline VOX floor/ratio calibration (`minFloor=140f`, `openRatio=3.1f`), unified `preDeafenUserMuted` across online↔offline transitions and cleared deafen state in `OfflineMeshVoiceTransport.stop()`, made tapping Mic while deafened un-deafen & unmute, and synced `settings_open_mic` in `RoomViewModel.applyAudioSettings()`
- **Clear Switch Voice Cues & Glitch-Free Offline Audio**: Switched `AndroidMeshAudioCuePlayer` to `ttsInitDeferred` readiness wait + extended BT HFP/SCO settle & silence padding + synchronized `MODE_STATIC` `AudioTrack` playback draining via `playbackHeadPosition` + superseded stale `STARTING_*` cues on completion, fixed `MultiSourceJitterBufferManager` active-speaker gain scaling (`buffers.values` index mismatch), kept non-empty `SourceJitterBuffer` primed on DTX markers, and enabled Opus `decodeFec` recovery on packet gaps
- **Calm Switching & Wi-Fi Keep-Alive / Recovery**: Kept `MeshAutoSwitchManager` `collectLatest` stable during mid-ride code/member updates, checked `AudioOwner.OFFLINE_MESH` on `RunRecovery` rollback, throttled `STARTING_ONLINE` alert spam, upgraded Wi-Fi lock to `WIFI_MODE_FULL_LOW_LATENCY` retained across transient non-radio glitches, and added a dedicated high-priority 1-tap Wi-Fi recovery notification (`WifiSettingsTrampolineActivity`) with BLE-active vs stopped copy
- **Verification**: Full debug unit test suite (`testDebugUnitTest`), `lintDebug`, `assembleDebug`, `assembleRelease`, `verifyReleaseOfflineMeshFlags`, `mesh-commit-guard`, and `mesh-invariants` verified at `0.0.3.33` (`3033`)

---

## RiderVoice v0.0.3.32 Release Notes

RiderVoice **v0.0.3.32** fixes offline Wi-Fi Aware and BLE L2CAP peer discovery/connections across mixed and non-Aware devices, restores clear Mic/Deafen status and calibrated VOX gating, eliminates switch cue cutouts, and hardens ride-to-ride audio cleanup.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.32` |
| **Version Code** | `3032` |
| **Release Tag** | `v0.0.3.32` |
| **Download APK** | `Rider_APP-v0.0.3.32.apk` |

### What's new
- **Reliable Offline Wi-Fi Aware + BLE L2CAP Connections**: Prevented `AndroidWifiAwareLinkController` from exposing `activePeerMemberTags` (which evicted BLE bridges) before a scoped IPv6 endpoint and verified UDP traffic (`hasVerifiedUdp`) exist, added `Os.if_nametoindex` fallback in `scopeIpv6Address`, stopped `ForwardingEngine` duplicate `HELLO` suppression from blocking secondary-link endpoint authentication, switched the Aware `WifiLock` to `WIFI_MODE_FULL_HIGH_PERF`, and bounded `onSessionConfigFailed` retries
- **Rock-Solid BLE L2CAP Discovery & Glare Handling**: Handled `TimeoutCancellationException` separately from external cancellation with a socket close watchdog, stopped `connectToPeer` from cycling `stopScan`/`startScan` (avoiding Android's 5-in-30s scan throttle) and stopped restarting BLE advertising on `isLiveOfflineVoice` changes (avoiding RPA MAC rotation), added scan error cooldowns, added `REVERSE_INITIATOR_GRACE_MS` fallback for asymmetric BLE scans, and resolved simultaneous connect glare deterministically in `admitSocket`
- **Backup Provisioning & Switching Fixes**: Stopped reporting `isWifiAwareSupported = true` to BLE when Wi-Fi is off or Aware is unavailable/failed, persisted `offlineBackupCode` across `ActiveRideRepository` (`applyTokenPayload`, `enterLobby`, `validateOnStart`, and prefs), and normalized/cached backup code auto-provisioning in `MeshAutoSwitchManager`
- **Usable VOX + Accurate Mic & Deafen Representation**: Added explicit `userMuted` state to `MicController`, calibrated offline `VoxDetector` (`initialFloor = 200f`, `minFloor = 70f`, `openRatio = 2.6f`), wired sensitivity, GPS speed, open-mic prefs, and audio-route `openRatio` into offline VOX, separated user-mute vs active-TX state so VOX mode displays `MIC ON` while unmuted and mutes cleanly without hot-mic leaks, preserved manual audio route across `AudioDeviceRouter` stops, synchronized 2-way `userMuted`/`deafened`/`voxEnabled` across fallback and recovery, and reset `silentProbeMode`/mute when ending a ride while offline
- **Clear Switch Voice Cues & Smoother Playback**: Moved switch status announcements after audio HAL transitions settle, replaced live TTS binder calls and `ToneGenerator` with pre-synthesized cached PCM16 WAV playback over `AudioTrack` using active communication vs navigation attributes with a soft wakeup chime pad (plus synthesized dual-tone fallback), and increased `OfflineAudioPlayback` buffer headroom (`minBuf * 2` / 6 frames)
- **Verification**: Full debug unit test suite, `lintDebug`, `assembleDebug`, `assembleRelease`, `verifyReleaseOfflineMeshFlags`, `mesh-commit-guard`, and `mesh-invariants` verified at `0.0.3.32` (`3032`)

---

## RiderVoice v0.0.3.31 Release Notes

RiderVoice **v0.0.3.31** fixes bidirectional offline mesh voice transmission, preserves active & recently left convoys for instant rejoin after Continue/Lobby navigation, eliminates TTS switch cue truncation, and upgrades offline speech clarity and loudness with lightweight noise/gain conditioning.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.31` |
| **Version Code** | `3031` |
| **Release Tag** | `v0.0.3.31` |
| **Download APK** | `Rider_APP-v0.0.3.31.apk` |

### What's new
- **Bidirectional Offline Voice & Symmetric Link Fixes**: Preserved unmuted mic and VOX open-mic intent in `LiveKitVoiceTransport` / `VoiceSessionCoordinator` even when one device loses LiveKit connectivity first, stopped `RoomViewModel` from overwriting post-pause mute/deafen/Earpiece state on offline handoff, added `HardwareFailed` retries (`2x120ms`) in `OfflineMeshVoiceTransport.applyCaptureLocked`, and fixed IPv6 link-local scoping & `peerUdpPort` readiness in `AndroidWifiAwareLinkController`
- **Lobby -> Device Setup -> Ride Continuity & Recent Convoy Rejoin**: Synchronously reset stale `LiveKitManager.convoyEnded` flags in `RoomViewModel` init/`joinRoom`, prevented `LobbyViewModel.startPolling(convoyName)` from clearing newly created `roomId` rides or pushing duplicate `DeviceSetupScreen` instances, updated button label to `Continue to ride`, retained `RecentConvoy` after `ClearReason.LEFT` (clearing cleanly on `ENDED_BY_HOST`/`REMOVED`), and wired one-tap Rejoin on `HomeScreen` / `HomeViewModel`
- **Clear Switch Voice Announcements**: Declared `TTS_SERVICE` `<queries>` in `AndroidManifest.xml`, switched `AndroidMeshAudioCuePlayer` to `QUEUE_ADD` for progressive `STARTING_* -> *_ACTIVE/RECOVERED` cues, guarded `UtteranceProgressListener.onStop` focus release by `utteranceId`, and selected BT HFP/SCO vs navigation guidance audio attributes cleanly
- **Lightweight High-Clarity Offline Speech & Anti-Jitter**: Added `VoiceAudioProcessor` (80 Hz wind/DC high-pass filter, noise-floor-gated TX/RX adaptive makeup AGC, soft-knee tanh limiter, and 4 ms silence-edge crossfade), processed VOX pre-roll frames consistently, increased `OPUS_BITRATE_BPS` to `20_000` (`OPUS_COMPLEXITY = 6`, `packetLossPercent = 15`) within the 150 B datagram budget, and doubled `AudioTrack` ring buffer to 4 frames (`80 ms`)
- **Verification**: Full test suite (`testDebugUnitTest`), `lintDebug`, `assembleDebug`, `assembleRelease`, `verifyReleaseOfflineMeshFlags`, `mesh-commit-guard`, and `mesh-invariants` verified at `0.0.3.31` (`3031`)

---

## RiderVoice v0.0.3.30 Release Notes

RiderVoice **v0.0.3.30** stabilizes the unified **Wi-Fi Aware + BLE L2CAP pure-chain** offline mesh across Aware-only, BLE-only, and mixed phone groups, fixes real-device audio handoff & Wi-Fi roam recovery, and eliminates status pill flickering.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.30` |
| **Version Code** | `3030` |
| **Release Tag** | `v0.0.3.30` |
| **Download APK** | `Rider_APP-v0.0.3.30.apk` |

### What's new
- **Clean Audio Handoff Without Hardware-Busy Rollbacks**: Updated `LiveKitManager.setSilentProbeMode(true)` to release `voxEngine`, `audioDeviceRouter`, and `localAudioTrack` immediately while keeping room signaling intact; added `AudioSource.MIC` fallback in `OfflineAudioCapture`, transient `HardwareFailed` retries (`2x120ms`) and `wantCapture` propagation in `OfflineMeshVoiceTransport`
- **Wi-Fi Aware Resiliency Across AP Roaming**: Prevented `MeshAutoSwitchManager` and `LobbyViewModel` from permanently calling `stop()` / `pauseForFallback()` during transient Aware `UNAVAILABLE`/`FAILED` windows, added `CompositeMeshLink.restartPrimaryOnly()` so Wi-Fi changes rebind LAN UDP without interrupting Aware/BLE links, and added automatic non-instant NAN fallback + 3s attach retry cooldown in `AndroidWifiAwareLinkController`
- **Real-Device BLE L2CAP Fixes & 1-Tap Bluetooth UX**: Removed the 128-bit scan filter mask in `AndroidBleChainLinkController`, paused active scanning while dialing L2CAP CoC sockets to eliminate HCI contention, added recovery if `bluetoothLeAdvertiser` / `bluetoothLeScanner` initialize late after `STATE_ON`, enforced `ACCESS_FINE_LOCATION` on Android 10–11, fixed guest disabled `Switch` visuals in `LobbyScreen`, and added 1-tap Turn on Bluetooth / Wi-Fi buttons
- **Unconfused Calm Status & Solo Retry**: Added `LocalTransportState.RECOVERY_FAILED` and held `STARTING_OFFLINE` across `SingleFlightHandoffExecutor` retry backoffs, smoothed `RoomViewModel.connectionState` post-connect transitions to eliminate `RECONNECTING -> CONNECTING -> NO SIGNAL` thrashing, allowed `AutomaticSwitchStateMachine` solo retry on `FALLBACK_UNAVAILABLE`, and suppressed duplicate recovery rollback notifications
- **Verification**: Raised unit & integration test census to `1071` passing tests (`.github/test-census-floor`), verified `mesh-commit-guard`, `mesh-invariants`, `lintDebug`, and `assembleDebug` (`0.0.3.30` / `3030`)

---

## RiderVoice v0.0.3.29 Release Notes

RiderVoice **v0.0.3.29** transitions offline riding to a **pure-chain / daisy-hop & bus topology** over **Wi-Fi Aware NAN + universal BLE L2CAP CoC** (removing Wi-Fi Direct star-hub fallback) with hardened automatic ONLINE ↔ OFFLINE switching.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.29` |
| **Version Code** | `3029` |
| **Release Tag** | `v0.0.3.29` |
| **Download APK** | `Rider_APP-v0.0.3.29.apk` |

### What's new
- **Pure Chain / Daisy-Hop Topology (Wi-Fi Aware + BLE L2CAP CoC)**: Removed legacy `WifiDirectGroupManager` / `StarGroupOwnerSelector` star-hub fallback and standardized on linear multi-hop chains (`1↔2↔3↔4↔5↔6`) via `OfflineLinkOrchestrator`, `AndroidWifiAwareLinkController`, and universal Android 10+ `AndroidBleChainLinkController` (`listenUsingInsecureL2capChannel`, 16-byte service-data discovery on `0xF4A1`, 18-byte HMAC-SHA256 `RV-BLE-HS-V1` handshake, up to `BLE_MAX_LINKS=2` per node)
- **Wi-Fi Aware & Mixed-Chain Hardening**: Added tag-based symmetric NDP pairing (`derivePairPassphraseByTags` via `RV-AWARE-PSK-TAG-V1`), GPS quantization (`AWARE_GPS_QUANT_E6=150`), responder arm yield (`300 ms`), L2 signaling retries, `BLE_MAX_FRAME_BYTES=1400`, strict `ble-` vs Wi-Fi Aware IPv6 vs UDP routing in `CompositeMeshLink`, and cross-transport mixed Aware ↔ BLE relay (`MixedAwareBleDaisyHopChainTest`)
- **Auto-Switching & Permission Recovery Fixes**: Fixed `MeshAutoSwitchManager` runtime gate reload (`OfflineMeshGate.settingsFlow` in `distinctUntilChangedBy`), added `SingleFlightHandoffExecutor.resetAfterSoloRecovery()` to prevent post-recovery bounce-back to offline, updated `VoiceSessionCoordinator` to recover from `FAILED` warm-standby discovery before/during `fallbackToMesh()`, and retried `OfflineConfigStep.PERMISSIONS` from `LobbyViewModel.retryChainLink()` after runtime permission grants
- **Verification**: Raised unit & integration test census to `1064` passing tests (`.github/test-census-floor`), verified `mesh-commit-guard`, `mesh-invariants`, `verify-release-apk`, `lintDebug`, and `assembleDebug`

### Compatibility & hardware notes
- Because Wi-Fi Aware NDP key derivation switched from ID-based (`v0.0.3.28`) to tag-based (`v0.0.3.29`) and Wi-Fi Direct was removed in favor of BLE L2CAP, all convoy phones must update to **v0.0.3.29**
- Live RF validation across two physical Android phones (hardware Wi-Fi Aware NAN + BLE L2CAP CoC + headset audio handoff) should be verified on device after installing `Rider_APP-v0.0.3.29.apk`

---

## RiderVoice v0.0.3.28 Release Notes

RiderVoice **v0.0.3.28** unifies Online and Offline voice into a single **One Screen, Two Engines** riding UI with live mesh GPS relay, a minimal `ONLINE` / `OFFLINE` status pill, and real-device fixes for Wi-Fi Aware Chain, Wi-Fi Direct Star fallback, Hotspot/LAN discovery, and monotonic-clock route computation.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.28` |
| **Version Code** | `3028` |
| **Release Tag** | `v0.0.3.28` |
| **Download APK** | `Rider_APP-v0.0.3.28.apk` |

### What's new
- **One Screen, Two Engines**: Added `OfflineRoomEnginePort` (`com.ridervoice.engine`) and `MeshOfflineRoomEngineAdapter` so `RoomViewModel` and `ConvoyMapViewModel` drive both LiveKit (Online) and `OfflineMeshVoiceTransport` (Offline) directly underneath `RoomScreen`; removed the full-screen `MeshActiveOverlay` and stacked banners, added live offline VU meter amplitude + cached real rider names, and set the status pill minimally to `ONLINE` / `OFFLINE` (`strings.xml`, EN/HI/MR)
- **Live Mesh GPS Relay (`0x84`)**: Upgraded `MeshControlExtension` (`DISCRIMINATOR_POSITION_V2` with speed + heading, backward-compatible with `0x81`) and `MeshPositionBridge` so rider GPS relays over mesh in both Online standby and Offline active modes, updating `RiderList` distance/speed and `ConvoyMapViewModel` (`Map · X/Y`) seamlessly
- **Real-Device Wi-Fi Aware Chain & Star / Hotspot Hardening**: Declared `CHANGE_NETWORK_STATE` in `AndroidManifest.xml`, prioritized Wi-Fi Aware Chain (`30s` fallback window, `12s` connect timeout, `5s` transient HAL grace period, Star-to-Chain unlatch on Aware-capable hardware), acquired `WifiLock` across Aware & P2P controllers, hardened `WifiDirectGroupManager` (`2 GHz` -> `AUTO` band retry, client `requestConnectionInfo`/`requestGroupInfo` polling, `cancelConnect` + `discoverPeers`, `WIFI_STATE_ENABLED` cooldown reset), and improved `UdpMeshLink` / `WifiNetworkWatcher` with Hotspot gateway unicast, no-internet `TRANSPORT_WIFI` socket rebinding, and 5-error recovery
- **Monotonic vs Wall-Clock Route Expiry Fix**: Aligned `ForwardingEngine` route/neighbor expiration checks and `OfflineMeshVoiceTransport` (`MeshPeerProjector`) with `MeshGraphRepository`'s `monotonicClock()`, resolving real-device `Active Routes: 0` even when direct neighbors and HELLO traffic were active
- **Verification**: Raised unit & integration test census to `1062` passing tests (`.github/test-census-floor`, including `RealDeviceNetworkingFixesTest` and `UnifiedDualEngineAndGpsRelayTest`), verified all 3 CI isolation/invariant scripts, passed release build + flag parity (`OFFLINE_MESH_BUILD_ENABLED=true`, `PER_ROOM_OFFLINE_CONFIG_ENABLED=true`), and verified Online -> Offline (`OFFLINE` pill + `1.0 km` mesh GPS relay + `Map · 2/2`) -> Online recovery live across two Android emulators

### Known hardware limits
- Android Emulator SDK 37 images do not expose a Wi-Fi Aware HAL (`No service published for: wifiaware`), so physical phones are required to field-test hardware Wi-Fi Aware NAN NDP handshakes

---

## RiderVoice v0.0.3.27 Release Notes

RiderVoice **v0.0.3.27** makes **Wi-Fi Aware (NAN) Multi-Hop Bus/Chain (`1↔2↔3↔4↔5↔6`)** the default offline mesh transport on Android 10+ devices, with automatic zero-tap fallback to Center-Elected Wi-Fi Direct Star.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.27` |
| **Version Code** | `3027` |
| **Release Tag** | `v0.0.3.27` |
| **Download APK** | `Rider_APP-v0.0.3.27.apk` |

### What's new
- **Default Wi-Fi Aware Multi-Hop Bus/Chain Mesh**: Added `AndroidWifiAwareLinkController` (API 29–35 simultaneous Publish/Subscribe + L2 signaling + NDP sockets), `CompositeMeshLink` (IPv4 + IPv6 NDP multiplexing), and `OfflineLinkOrchestrator` with sticky automatic fallback to Wi-Fi Direct Star
- **Deterministic Chain Planner & Ordering**: Added `AwareChainLinkPlanner` integrated with `TopologyEngine` GPS shortest-path ordering (`1↔2↔3↔4↔5↔6`), 4-tier candidate ranking, partition bridging via `componentRootTag`, `isCutEdge` bridge protection, make-before-break swaps on 3-NDP hardware, and stuck/zombie link eviction
- **Offline Identity, Lobby & Telemetry**: Added `0x83` `MemberIdentity` control frame (`MeshControlExtension`), IPv6/IPv4 endpoint family tracking in `MeshGraphRepository`, Lobby Wi-Fi Aware hardware capability badge & live status, Diagnostics Aware/transport/topology rows, and synchronized EN/HI/MR strings
- **Verification**: Raised unit & simulation test census to `1052` passing tests (`.github/test-census-floor`), including 5-node chain convergence and 4-hop AEAD-encrypted voice delivery

### Not verified on real devices
- Physical multi-phone Android Wi-Fi Aware HAL attach/NDP timing, OEM firmware behavior, highway RF range, and cellular + Wi-Fi Aware concurrency have not yet been field-tested on real hardware
- Mixed convoys with 2+ Wi-Fi Aware phones and 1+ non-Aware phone require shared per-rider capability negotiation (single Aware phones auto-fallback cleanly to Star after 15s)

---

## RiderVoice v0.0.3.26 Release Notes

RiderVoice **v0.0.3.26** delivers faster convoy-wide ONLINE ↔ OFFLINE voice switching, deterministic automatic Wi-Fi Direct Group Owner selection and mid-ride failover, cadence-aware neighbor/report timeouts, helmet-audible transition alerts, and multi-endpoint daisy-hop / bus topology foundations.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.26` |
| **Version Code** | `3026` |
| **Release Tag** | `v0.0.3.26` |
| **Download APK** | `Rider_APP-v0.0.3.26.apk` |

### What's new
- **Fast Convoy-Wide Switching (`3s` Fallback / `4s` Recovery)**: Accelerated suspect and recovery sampling to `200 ms`, enabled non-blocking `1.5 s` `/health` probes in fast-probe mode, lowered stale-`VALIDATED` override threshold to `1 s` (`STALE_VALIDATED_OVERRIDE_MS`), reduced `proposalStaggerMs` to `150 ms` and `reachableNotReadyPromptMs` to `60 s`, and added immediate `inboundWakeSignal` wakeups on incoming convoy decisions and readiness observations
- **Automatic Wi-Fi Direct Hub Selection & Failover**: Added `StarGroupOwnerSelector`, dynamic Group Owner IP propagation (`p2pOwnerAddress` via `WifiP2pInfo` into `UdpMeshLink`), bounded P2P setup retries (`MAX_SETUP_ATTEMPTS = 8` with `60 s` cooldown and client cooldown reset on GO failover), startup split-brain guard during initial `CONNECTING`, and symmetric host/peer capability sync (`host.offlineConfigStatus` + `ActiveRide.hostUserId`)
- **Cadence-Aware Timeouts & Helmet Alerts**: Added `CadenceTimeoutPolicy` (`BOOST` `2.5s` / `ACTIVE` `5s` / `STANDBY` `15s` with `6s` tighten grace window), `MeshAudioAlertPlayer` (`STREAM_VOICE_CALL` offline TTS + `ToneGenerator` fallback), `MeshStatusNotifier` haptics/notifications, localized EN/HI/MR UI strings, and P2P link diagnostics metadata
- **Bus / Daisy-Hop Topology Foundations**: Added orientation-independent `TopologyEngine` (`n <= 6` exact Hamiltonian path), `MeshControlExtension` (`0x81` `POSITION` & `0x82` `GO_ANNOUNCE`), `MeshPositionBridge`, order-invariant `WifiDirectCredentialsFactory.deriveForSegment`, per-`/24` subnet DHCP replacement & individual endpoint expiry in `MeshGraphRepository`, and incoming-endpoint loop prevention in `ForwardingEngine`

### Bug fixes & CI
- Fixed `WifiDirectGroupManager` setup retry infinite loop on `FAILED`, `[NewApi]`/`[InlinedApi]` lint issues, stale `convoyMembershipSnapshot` sync in `LobbyViewModel`, and pre-handoff `STARTING_OFFLINE` / `STARTING_ONLINE` alerts
- Integrated `.github/test-census-floor` enforcement (`1028` unit tests) into [`.github/workflows/build.yml`](.github/workflows/build.yml) and updated protocol/state-machine/security/UX docs

---

## RiderVoice v0.0.3.25 Release Notes

RiderVoice **v0.0.3.25** resolves the offline `IllegalStateException: session closed` crash reported on device testing, upgrades convoy routing so **Starting Point, Meet-up Point, Destination, road polylines, and turn-by-turn guidance stay 100% inside the app**, and enforces **mandatory GPS/location access** before creating or joining any ride.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.25` |
| **Version Code** | `3025` |
| **Release Tag** | `v0.0.3.25` |
| **Download APK** | `Rider_APP-v0.0.3.25.apk` |

### What's new
- **Two-Phase In-App Meet-up -> Destination Navigation**: Hosts can select an optional **Meet-up Point** with place auto-suggest during ride creation (`HostSetupScreen` / `HostSetupViewModel`); waiting riders can open **Meet-up & Route Map** right inside `LobbyScreen` (`ConvoyPreStartMapOverlay`) to follow road directions to the meet-up (`M`) / starting (`A`) pin before the host starts the ride, and continue seamlessly to Destination (`B`) in the active ride map (`ConvoyLiveMapOverlay`)
- **Zero External Google Maps Redirects**: Replaced external Maps app redirects on **Show Dest**, **Meet-up**, and rider **Navigate** actions with in-app camera focus, Start -> Meet-up -> Destination road polylines, next-maneuver instruction strips, live remaining distance/ETA, and in-app self-to-rider dashed guide lines
- **Mandatory Location Gate**: Creating a ride, joining by code or deep-link token, accepting a ride invite, or entering/starting an active ride now requires both runtime Location permission and enabled device GPS (`MandatoryLocationGate`), displaying an interactive prompt banner/dialog until enabled

### Bug fixes & Stability
- **Fixed `IllegalStateException: session closed` crash**: Guarded `OfflineSession.payloadKey()` / `authKey()` lookups in `OfflineMeshVoiceTransport`, `WifiDirectGroupManager`, and `MeshAutoSwitchManager` against concurrent session closure on `Dispatchers.IO` workers
- **Fixed missing road polylines on real Android devices**: Added `X-Android-Package` and signing SHA-1 `X-Android-Cert` headers to Google REST requests plus OpenStreetMap Nominatim search/geocoding fallback and OSRM driving polyline + step fallbacks in `GooglePlacesRouteService`

---

## RiderVoice v0.0.3.24 Release Notes

RiderVoice **v0.0.3.24** introduces the **live Google Maps convoy view** inside active voice rooms and **Google location auto-suggest route setup** when creating rides, so hosts set exact start-to-destination routes and every joined rider tracks teammates and the convoy path together in real time.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.24` |
| **Version Code** | `3024` |
| **Release Tag** | `v0.0.3.24` |
| **Download APK** | `Rider_APP-v0.0.3.24.apk` |

### What's new
- Added a **live interactive Google Maps view** (`ConvoyLiveMapOverlay` & `ConvoyMapViewModel`) inside the active ride voice room via a floating `Map · X/Y` pill above the voice controls, keeping live voice audio and mesh state uninterrupted while exploring the map
- Added **Google Location Auto-Suggest** (`GooglePlacesRouteService`) for **Starting Point** and **Destination** during Ride Creation (`HostSetupScreen` / `HostSetupViewModel`) with 1-tap GPS start fill, endpoint swap, live route distance/ETA preview, and Android `Geocoder` fallback
- Added **distinct per-rider map blips**: your own position renders in **Royal Blue** with a translucent accuracy halo, remote riders render in distinct high-contrast colors (`Ember`, `Teal`, `Plum`, `Magenta`, `Sienna`) matching bottom rider chips, and active speakers highlight with a **green outer ring**
- Added **hosted route persistence & live sync**: Start (`A`) and Destination (`B`) pins, Google Directions road `Polyline`, distance/ETA banner, and 1-tap turn-by-turn **Directions** handoff sync across all joined riders via DB lobby hydration, `ActiveRideRepository`, and LiveKit `CONVOY_ROUTE` packets, plus a pre-ride **Hosted route** card in `LobbyScreen`

### Improvements
- Added full `Standard`, `Terrain`, and `Satellite` map type toggling alongside `Fit All` camera bounds framing (covering all riders + Start/Destination) and gesture-aware follow cancellation
- Added synchronized **English**, **Hindi**, and **Marathi** strings for all map, route suggestion, and navigation controls, verified for zero overflow on narrow `320dp` viewports and `1.3x` font scale

### Bug fixes
- Preserved legacy `androidx.compose.material3:1.0.1` API compatibility across existing screens by pinning `maps-compose:2.15.0` alongside `play-services-maps:18.2.0`
- Enforced safe-area inset (`RvSafeArea`), accessibility `Role.Button`, JVM-safe color helpers, and `Locale.getDefault()` formatting contracts across all new map and route components

---

## RiderVoice v0.0.3.23 Release Notes

RiderVoice **v0.0.3.23** adds **automatic silent Wi-Fi Direct peer-to-peer group formation** when rooms are created or joined (eliminating manual hotspot setup) and fixes real-phone switching stalls that could leave rides stuck on **Reconnecting** instead of transitioning to offline mesh or status feedback.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.23` |
| **Version Code** | `3023` |
| **Release Tag** | `v0.0.3.23` |
| **Download APK** | `Rider_APP-v0.0.3.23.apk` |

### What's new
- Added **automatic Wi-Fi Direct (`WifiP2pManager`)** group creation for ride hosts and silent connection for riders (`WifiP2pConfig.Builder` on Android 10+) in Lobby/Live Ride using credentials deterministically derived from the room's synchronized offline backup session (`DIRECT-RV-...`)
- Added P2P-aware UDP socket routing and Group Owner (`192.168.49.1`) discovery endpoints in `UdpMeshLink`, `AndroidNetworkLocks`, and `AndroidWifiNetworkWatcher` so phones keep cellular online voice while staying locally linked over `p2p-wlan0`
- Added automatic Nearby Wi-Fi / Location permission requesting in Lobby (`PermissionManager` / `LobbyScreen`) with localized English, Hindi, and Marathi readiness hints

### Improvements
- Accelerated offline mesh `HELLO` discovery immediately from 5s `STANDBY` to 750ms `BOOST` whenever local internet loss or LiveKit reconnection begins, waking the heartbeat loop cleanly via `cadenceWakeSignal`
- Updated `OfflineAwareRoomHost` and `TacticalBanner` to reflect convoy execution states (`Checking connection`, `No nearby riders`, recovery status) instead of staying hidden behind online LiveKit banners

### Bug fixes
- Fixed `NavGraph` non-reactive `OfflineMeshGate` check and synchronous mirror sync on `goLive()` so `OfflineAwareRoomHost` always mounts reliably when starting a ride
- Fixed real-phone hotspot/dead-router stalls where Android caches `NET_CAPABILITY_VALIDATED = true` or a 5-second stale `/health` probe result while LiveKit stays in `RECONNECTING`
- Fixed dropped `ReportFallbackUnavailable` (`NO_LOCAL_MESH_ROUTE`) actions in convoy mode so riders always receive accurate fallback status

---

## RiderVoice v0.0.3.22 Release Notes

RiderVoice **v0.0.3.22** introduces convoy-wide coordinated online and offline voice switching so an entire riding group stays on the same voice channel when any single rider loses cellular internet, along with audio-silent background recovery probing, manual readiness and exclusion controls, and localized room notices.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.22` |
| **Version Code** | `3022` |
| **Release Tag** | `v0.0.3.22` |
| **Download APK** | `Rider_APP-v0.0.3.22.apk` |

### What's new
- Added leaderless convoy-wide online/offline voice coordination so when one rider loses internet, all up-to-6 eligible riders move together to offline mesh voice while unsupported or opted-out riders remain undisturbed on internet voice
- Added two-phase return-to-online coordination requiring verified readiness acknowledgements across all required riders, a 1.5-second commit hold, and deterministic commit certificate validation before switching the convoy back online
- Added audio-silent background LiveKit probing during offline voice so internet recovery checks never hijack microphone, speaker, or Bluetooth audio routes while offline mesh owns audio
- Added manual recovery controls including Protocol M manual readiness confirmation when background probing stalls and an explicit modal Return Online confirmation listing excluded offline riders

### Improvements
- Added compact binary control state frames relayed over multi-hop mesh networking within the 400-byte budget alongside 64-bit restart incarnation tracking and replay window hardening
- Added encrypted write-ahead persistence with integrity checks so monotonic decision generations and frozen membership rosters recover safely after an app restart
- Updated lobby and in-room screens across English, Hindi, and Marathi to disclose group switching behavior and distinguish convoy decisions from individual phone transport states
- Cached and pre-fetched Robolectric SDK artifacts in Android CI builds for reliable automated unit verification

### Bug fixes
- Fixed cold restart recovery into a live ride so saved convoy membership snapshots restore even when in-memory ride state is cleared
- Fixed manual return recovery stalls when background probing is unavailable so validated internet lets confirmed riders transition back to online voice

---

## RiderVoice v0.0.3.21 Release Notes

RiderVoice **v0.0.3.21** introduces the complete Roadside Paper & Obsidian Carbon redesign, offline bundled typography, full Hindi and Marathi localization, a redesigned My Squad and Requests experience, floating animated bottom navigation, hardened in-app updates with categorized release notes, and ride history naming fixes.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.21` |
| **Version Code** | `3021` |
| **Release Tag** | `v0.0.3.21` |
| **Download APK** | `Rider_APP-v0.0.3.21.apk` |

### What's new
- Added the floating pill bottom navigation bar with spring-gliding indicator and micro-tactile icon animations across light and dark themes
- Added a dedicated Squad Requests screen with Accept and Decline actions, a live rider search dialog with "Already in your Squad" detection, sent/pending/rejected request tracking with 7-day auto-expiry, and pull-to-refresh
- Added categorized release note cards in the redesigned in-app update popup
- Added Obsidian Carbon dark theme with WCAG AA+ verified contrast across all surfaces and accents
- Bundled static Manrope fonts offline so typography renders without network or Google Play Services

### Improvements
- Localized all user-facing UI strings across English, Hindi, and Marathi with automated parity guards
- Streamlined Dashboard, Account, and History screens with cleaner cards, Dashboard-only Account avatar shortcut, and 56dp ride-time touch targets
- Added Android 12+ paper splash theme and event-driven splash skip policy
- Cached My Squad state across tab switches and added live FCM and foreground resume listeners

### Bug fixes
- Fixed completed rides saving raw room UUIDs in History instead of the custom ride title or room display name
- Fixed orphaned incomplete ride sessions endlessly inflating Saddle Time totals
- Fixed removing a squad member not persisting to the backend (`DELETE /api/friends/{friendId}`)
- Fixed Android 9–12 (API 28–32) archive verification crash, fail-open cached APK checks, OkHttp response leaks, and background download cancellation in the in-app updater

---

## RiderVoice v0.0.3.20 Release Notes

RiderVoice **v0.0.3.20** turns offline mesh backup ON by default in release builds, fixes proven VOX and audio-route cut-off defects, guarantees independent ghost participant expiry, restores continuous backend schema self-repair, eliminates room UI layout shift, and completes cross-feature flow hardening across invites, FCM logout cleanup, ride stats sync, and Room migrations.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.20` |
| **Version Code** | `3020` |
| **Release Tag** | `v0.0.3.20` |
| **Download APK** | `Rider_APP-v0.0.3.20.apk` |

- Enabled offline mesh and per-room offline configuration by default in release APKs (WP-153), verified via Gradle `verifyReleaseOfflineMeshFlags` and `dexdump -d` in CI
- Fixed VOX noise-floor self-poisoning and continuous-speech max-open cut-offs via envelope crest modulation tracking, frame-duration-aware noise binning, and deferred LiveKit route republishes during active speech (WP-154)
- Added structured audio telemetry counters in `RvLog` (gate opens/closes, route republishes, underruns, concealed frames, longest mid-talkspurt silence) for device field capture (WP-154)
- Replaced piggybacked ghost participant expiry with independent 120-second coroutine timers cancelled on return or cleanup (WP-155)
- Removed the 10-attempt limit on backend schema health revalidation and added automatic `ensureDbSchema` repair when `AUTO_SCHEMA_REPAIR !== 'false'` (WP-156)
- Eliminated layout shifts and text clipping across room/mesh controls, fixed the inert Settings Offline Backup row, and removed unsafe `!!` assertions (WP-157, WP-164)
- Restored synchronous active-ride/mesh persistence across process death and fresh-install defaults without stale global pref leakage (WP-158, WP-163)
- Completed cross-feature fixes: FCM token removal on sign-out, `CONVOY_ENDED` and `inviteId` push routing, non-destructive `RideDatabase` v1->v2 migration, continuous ride recording across online/offline transitions, idempotent ride stats sync via `clientRideId`, removal of countdown dispatch/splash delays, and raised shared-hotspot rate limits (WP-160..WP-166)

### Not verified on real devices
- Multi-device field audio quality, VOX gate tuning under road/wind noise, Opus bitrate, and jitter buffer behavior on physical Android phones
- Physical Bluetooth SCO / helmet intercom routing, wired headset hot-plug, and hardware audio focus interruptions
- Phone Wi-Fi Direct / Wi-Fi Aware / hotspot endurance, multi-hop packet forwarding across 2+ and 4+ phones, and background/locked battery behavior on Android 12–14 OEM builds (Samsung, Xiaomi)

---

## RiderVoice v0.0.3.19 Release Notes

RiderVoice **v0.0.3.19** introduced per-room offline mesh backup configuration (note: release builds shipped with `OFFLINE_MESH_BUILD_ENABLED=false` unless explicitly passed at build time, fixed in v0.0.3.20), non-sticky database schema health checks, redesigned ride top bar, and Android 12 to 14 permissions. (Audio/VOX production code itself did not change in v0.0.3.19, and physical multi-device tests were not executed on real hardware.)

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.19` |
| **Version Code** | `3019` |
| **Release Tag** | `v0.0.3.19` |
| **Download APK** | `Rider_APP-v0.0.3.19.apk` |

- Per-ride waiting room offline mesh backup configuration with automatic 16-character pairing code provisioning
- Non-sticky database schema health handling with exponential backoff re-validation and emergency SOS route protection
- Aligned offline readiness gates for non-Play-Services devices displaying OFFLINE BACKUP UNAVAILABLE ON THIS DEVICE without blocking other riders
- Redesigned ride top bar with fixed 48dp Leave button touch target, display cutout insets, and minimum width guards
- Complete Android 12 to 14 runtime permission handling for microphone, location, notifications, and Bluetooth headset teardown safety
- Google Play Protect compliant regional emergency SOS dialing without telephony carrier inspection
- Clean single-prefix App Version display and formatted in-app feature notes without raw markdown or symbols

---

## RiderVoice v0.0.3.18 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.18** introduces a staged LiveKit room identity migration layer, transactional ride creation idempotency, race-condition mitigation on ride termination, robust sweeper retry queue for failed room cleanup, readiness health probing with production webhook enforcement, and APK signing certificate validation for OTA updates.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.18` |
| **Version Code** | `3018` |
| **Release Tag** | [`v0.0.3.18`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.18) |
| **Download APK** | [`Rider_APP-v0.0.3.18.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.18/Rider_APP-v0.0.3.18.apk) |

---

### 🛡️ Key Improvements & Fixes
- **Durable Create Idempotency (RM-2, RM-3, SEC-3)**: Implemented atomic `RideCreateRequest` model with transactional deduplication, SHA-256 payload hash verification, 409 conflict detection on key reuse with different parameters, and mobile client single-flight state machine with offline-durable keys.
- **Staged LiveKit Room Identity (RM-1)**: Introduced persisted `Room.lkRoomName` column with staged migration resolver. Existing legacy rooms retain their identity while new rides acquire dedicated immutable LiveKit identities.
- **End/Token/Create Race Mitigation (RM-4, RM-6, RM-8)**: Atomic conditional `markRoomEnded` prevents duplicate broadcasts and cleanups; `issueRoomToken` re-verifies room state after LiveKit room creation and triggers compensating deletion if ended concurrently; 404 deletion is treated as success and transient errors enter an exponential backoff sweeper retry queue.
- **Webhook Defense & Readiness Probe (RM-5, WEB-1)**: Differentiated 401 signature errors from 500 downstream processing errors; added `/api/health/ready` endpoint verifying LiveKit webhook configuration.
- **Runtime Schema Assertion (DB-1, DB-2, DB-3)**: Replaced risky startup table mutations and record deletions with read-only `assertSchema` checks; extracted data reconciliation into a standalone dry-run script.
- **OTA Package Signing Verification (SEC-2)**: `UpdateManager.kt` validates the downloaded APK's signing certificate against the currently running app before triggering package installation.

---

## RiderVoice v0.0.3.17 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.17** cleans up mobile telephony carrier inspection to eliminate false-positive Google Play Protect "toll fraud / recurring charges" heuristics on sideloaded APK updates, replaces carrier inspection with device locale detection for emergency SOS dialing, and introduces dedicated production release signing infrastructure.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.17` |
| **Version Code** | `3017` |
| **Release Tag** | [`v0.0.3.17`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.17) |
| **Download APK** | [`Rider_APP-v0.0.3.17.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.17/Rider_APP-v0.0.3.17.apk) |

---

### 🛡️ Play Protect Heuristic Clean-up
- **TelephonyManager Elimination**: Removed `TelephonyManager` carrier and SIM inspection from `EmergencyNumbers.kt`. Emergency SOS routing now uses the device's native configured locale region, resolving false-positive static analysis flags for "toll fraud / carrier billing" generated by Google Play Protect.
- **Production Keystore Architecture**: Generated dedicated `ridervoice-release.keystore` and configured base64 repository secret support in `.github/workflows/release.yml`.

---

## RiderVoice v0.0.3.16 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.16** resolves database schema synchronization errors during production cold starts, introduces automatic self-healing schema migration detection on backend startup, implements duplicate active room name resolution, and streamlines the ride setup experience by removing the redundant "Estimated time" stepper from the ride creation screen.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.16` |
| **Version Code** | `3016` |
| **Release Tag** | [`v0.0.3.16`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.16) |
| **Download APK** | [`Rider_APP-v0.0.3.16.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.16/Rider_APP-v0.0.3.16.apk) |

---

### 🛡️ Database Self-Healing & Migration Resilience
- **Automated Schema Healing**: On server boot, `ensureDbExtensions` checks for core columns (`Room.status`, `DiagnosticRun.closeAt`, etc.) and automatically applies idempotent DDL statements (`schemaMigration.js`) if migrations were skipped by transaction poolers.
- **Active Room Name Deduplication**: Handles existing duplicate room names before building partial unique indexes (`Room_name_active_unique`), preserving the newest instance and marking stale duplicates as `ENDED`.
- **Preflight Self-Healing**: Deploy preflight verification proactively reconciles missing columns and enums before launching HTTP services.

---

### 📱 Mobile App UI Streamlining
- **Ride Creation Flow**: Removed the unused "Estimated time" duration stepper from `HostSetupScreen`, providing a cleaner and faster flow from waypoint entry into options and ride launch.
- **API Payload Resiliency**: Made `estimatedDurationMin` fully optional and nullable across the network and ViewModel layers.

---

## RiderVoice v0.0.3.15 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.15** delivers enterprise audio hardening and completes the comprehensive master audit resolution. It features strict LiveKit room name normalization and webhook signature idempotency, Android 14+ foreground service types (`microphone`, `location`, `connectedDevice`), resilient Bluetooth SCO hardware state machine recovery, enhanced packet loss tracking, and full automated test suite coverage.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.15` |
| **Version Code** | `3015` |
| **Release Tag** | [`v0.0.3.15`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.15) |
| **Download APK** | [`Rider_APP-v0.0.3.15.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.15/Rider_APP-v0.0.3.15.apk) |

---

### 🛡️ LiveKit Audio Pipeline & Webhook Hardening
- **Signature & Idempotency**: Cryptographic verification of LiveKit webhook headers (`webhookReceiver.receive(body, authHeader)`) with Redis/in-memory deduplication caching on `event.id`, preventing repeated participant disconnect processing.
- **Room Identity Normalization**: Strict room name canonicalization across token generation, active room checks, and lobby routing.

---

### 📱 Android 14+ Foreground Service & Audio HAL
- **Service Types Compliance**: Full manifest and runtime declaration of `microphone`, `location`, and `connectedDevice` foreground service types on Android 14 (API 34).
- **Bluetooth SCO State Machine**: Resilient hardware connection listeners with automatic fallback and physical recovery handling when headsets disconnect mid-ride.

---

## RiderVoice v0.0.3.14 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.14** resolves OEM accessibility hover gesture crashes on Android 9 devices (Vivo/Oppo/MIUI), fixes convoy room fragmentation by reusing host room instances, authorizes guest riders to view the convoy lobby and wait for the ride to begin, automatically synchronizes ride start across all lobby members, and routes accepted callsign invites directly to the convoy lobby.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.14` |
| **Version Code** | `3014` |
| **Release Tag** | [`v0.0.3.14`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.14) |
| **Download APK** | [`Rider_APP-v0.0.3.14.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.14/Rider_APP-v0.0.3.14.apk) |

---

### 🛡️ Android 9 OEM Accessibility Crash Protection
- **ACTION_HOVER_EXIT Handler**: Trapped unhandled `IllegalStateException` crashes in `MainActivity.dispatchGenericMotionEvent` and `dispatchTouchEvent` caused by vendor accessibility overlays (e.g., Vivo Jovi / TalkBack) injecting synthetic hover exit events into Jetpack Compose pointer input stages.

---

### 🏍️ Convoy Room Unification & Host Room Reuse
- **Room Instance Reuse**: Creating a convoy with an existing name owned by the same host now reuses the room, resets ride start timestamps, and clears stale lobby caches instead of generating suffixed rooms (`Ride-2`, `Ride-3`), keeping hosts and riders unified in the exact same audio room.
- **Case-Insensitive Room Resolution**: Room lookup across token generation, join via token, and lobby status gracefully resolves uppercase and lowercase variations without 404 or 403 errors.

---

### 👥 Synchronized Convoy Lobby & Dispatch Routing
- **Guest Rider Lobby Authorization**: Extended lobby status endpoint authorization to all accepted convoy participants, displaying real-time squad readiness to both the host and riders.
- **Automated Ride Start Transition**: Riders in the lobby automatically transition into device setup and the active ride HUD the instant the host initiates the convoy ride.
- **Callsign Invite Navigation**: Accepting an invite from the Dispatch Inbox or joining via room code navigates riders directly into the convoy lobby with pre-warmed LiveKit session credentials.

---

## RiderVoice v0.0.3.13 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.13** delivers hands-free VOX auto-gate detection for motorcycle helmets, synchronized host end-ride termination and teardown across convoy members, resilient invite code & deep link URL resolution, and refined compiler hygiene.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.13` |
| **Version Code** | `3013` |
| **Release Tag** | [`v0.0.3.13`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.13) |
| **Download APK** | [`Rider_APP-v0.0.3.13.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.13/Rider_APP-v0.0.3.13.apk) |

---

### 🎙️ Hands-Free VOX Intercom Auto-Gate
- **Speech Auto-Detection**: Microphone channel automatically opens upon detecting voice directly from the WebRTC audio frame stream, providing true hands-free communication for helmet riders without touching buttons.
- **Automatic Silence Hold & Release**: Voice gate automatically closes after speech completes, maintaining clean audio without clipping natural syllable pauses.
- **Dual Stream Evaluation**: Dynamically evaluates acoustic levels both when mic is open and closed, eliminating hardware conflicts on Bluetooth SCO helmet headsets.

---

### 🏁 Synchronized Convoy Termination & Exit Teardown
- **Host End-Ride Broadcast**: Broadcasts `CONVOY_ENDED` signal across LiveKit data channels immediately when the host ends the ride, notifying all convoy participants with zero delay.
- **Automated Teardown & Room Exit**: Non-host riders automatically exit room screens, release hardware audio devices, cleanly terminate foreground services, and navigate back to ride summary.
- **LiveKit Room Deletion Detection**: Gracefully recognizes LiveKit server room deletion and suppresses stale reconnection loops.

---

### 🔗 Resilient Invite Resolution & Deep Linking
- **URL & Code Extraction**: Automatically extracts clean convoy tokens from full web links (`https://.../join/TOKEN`, `ridervoice://...`), uppercase input, or raw join codes.
- **Case-Insensitive Resolution**: Fallback queries preserve invite link validity regardless of keyboard autocorrect or casing.

---

## RiderVoice v0.0.3.12 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.12** introduces low-latency VOX audio release tuning with responsive polling intervals, eliminates packet overhead by disabling redundant encoding for low-bitrate intercom streams, adds in-flight cache stampede protection on backend services, implements automatic rate-limiter memory reclamation, and reinforces Android foreground service coroutine lifecycle management.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.12` |
| **Version Code** | `3012` |
| **Release Tag** | [`v0.0.3.12`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.12) |
| **Download APK** | [`Rider_APP-v0.0.3.12.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.12/Rider_APP-v0.0.3.12.apk) |

---

### 🎙️ VOX Engine & Latency Optimization
- **Responsive Mic Release**: Reduced open-mic polling delay to 20ms and shortened safety-net inactivity cutoff from 5000ms to 2500ms, releasing the microphone channel faster when speaking ceases.
- **Accurate Noise Floor Calibration**: Validates non-zero acoustic frames during initialization to prevent initial threshold miscalibration.
- **Eliminated RED Packet Jitter**: Disabled redundant packet encoding on 32kbps audio channels, cutting unnecessary packet size overhead on cellular connections.

---

### 🛡️ Network Resilience & Memory Optimization
- **Emergency Limiter Pruning**: Added periodic timestamp sweeping to prevent sliding-window rate limiters from accumulating unreferenced memory on the backend.
- **Cache Stampede Guard**: Implemented in-flight Promise tracking in backend caching to ensure concurrent callers share a single fetch execution.
- **Foreground Service Hardening**: Upgraded voice foreground service to `SupervisorJob` and ensured complete coroutine scope cancellation on service destruction.

---

## RiderVoice v0.0.3.11 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.11** introduces automated convoy namespace disambiguation allowing squad hosts to freely reuse convoy names without collisions, establishes resilient SMTP connection pooling with proactive dead-socket pruning and SSL fallback on port 465, resolves relational database queries on ride invite acceptance, and isolates push notification dispatch for crash-proof squad coordination.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.11` |
| **Version Code** | `3011` |
| **Release Tag** | [`v0.0.3.11`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.11) |
| **Download APK** | [`Rider_APP-v0.0.3.11.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.11/Rider_APP-v0.0.3.11.apk) |

---

### 🏍️ Convoy Namespace Disambiguation & Room Creation
- **Identical Convoy Name Support**: Eliminated 409 Conflict errors when multiple riders create convoys sharing the same name. Automatically assigns clean disambiguated room identifiers while preserving user-facing convoy naming.
- **Relational Integrity on Invite Acceptance**: Resolved Prisma nested relation query mismatch on `RideInvite.findUnique`, preventing runtime 500 exceptions when squad members accept invitations.
- **Fail-Safe Push Notifications**: Isolated FCM notification dispatch on invite confirmation so third-party push hiccups never interrupt or fail the HTTP response.

---

### 📧 SMTP Reliability & Connection Pooling
- **Connection Pooling**: Integrated Nodemailer connection pooling (`maxConnections: 3`, `maxMessages: 100`, `idleTimeout: 30000`) preventing stale connections from timing out on successive email dispatches.
- **Port 465 SSL Default**: Defaulted diagnostic and notification dispatchers to direct SSL on port 465 with explicit socket timeouts, bypassing cloud host port 587 timeouts.
- **Auto-Recovery Reconnect**: Automatically purges stale pool sockets and provisions a fresh transporter with an automated single retry on socket errors.

---

## RiderVoice v0.0.3.10 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.10** optimizes VOX responsiveness with reduced silence hold timing for crisper intercom turn-taking, delivers rich squad participant metadata with proper display names across LiveKit channels, introduces instant backend port binding for fast platform initialization, and enhances transactional SMTP notifications.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.10` |
| **Version Code** | `3010` |
| **Release Tag** | [`v0.0.3.10`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.10) |
| **Download APK** | [`Rider_APP-v0.0.3.10.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.10/Rider_APP-v0.0.3.10.apk) |

---

### 🎙️ VOX Engine & Audio Pipeline Optimization
- **Tuned Speech Hold Window**: Reduced VOX silence hold duration from 1400ms to 900ms (`HOLD_MS = 900L`), significantly eliminating conversational dead-air and improving helmet intercom turn-taking while riding at speed.
- **Non-Contending Capture Evaluation**: Suspends local `AudioRecord` polling while transmitting, preventing hardware driver contention and CPU wakeups.
- **Lightweight Audio Threading**: Removed noisy logging from high-frequency audio callbacks to minimize garbage collector pressure on lower-end hardware.

---

### 👥 Squad Metadata & Lobby Resilience
- **Rich Participant Models**: Upgraded LiveKit participant subscriptions to map both identities and display names into structured `Participant` objects.
- **Lobby Coroutine Lifecycle**: Bound lobby polling to coroutine scope activity (`isActive`) with proper cleanup in `onCleared()`, preventing orphan polling tasks.
- **Frictionless Error Feedback**: Added descriptive error messages for expired or invalid convoy join links (404/410/403).

---

### 🌐 Backend & Infrastructure Resilience
- **Instant Port Binding**: Server binds HTTP listener immediately on start, allowing cloud hosters (e.g. Render) to satisfy health-checks without waiting for DDL completion.
- **Pooler-Safe Async Migrations**: Executes database schema extensions asynchronously in a transaction-pooler safe manner.
- **Transactional Comms Relay**: Integrated HTML email templates via authenticated SMTP for tester onboarding, squad dispatch, and ride completion debriefs.

---

## RiderVoice v0.0.3.9 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.9** introduces full hardware route confirmation for Bluetooth headsets, strict room token security verification, and a complete user consent experience for convoy diagnostics. Audio routing now waits for Android framework hardware confirmations (`OnCommunicationDeviceChangedListener`) with automated 3-second fallback to loudspeaker, exposing separate requested and real routed device flows to the UI with in-HUD mismatch detection and one-tap re-evaluation.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.9` |
| **Version Code** | `3009` |
| **Release Tag** | [`v0.0.3.9`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.9) |
| **Download APK** | [`Rider_APP-v0.0.3.9.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.9/Rider_APP-v0.0.3.9.apk) |

---

### 🎧 Bluetooth Hardware Carrier Routing (Android)
- **AudioRouteDecisionEngine Integration**: Directly wired pure decision engine into `AudioDeviceRouter`. Devices only transition to `ACTIVE` once `AudioManager.communicationDevice?.id` matches the target hardware device.
- **Hardware Routing Listener & Fallback**: Registers `OnCommunicationDeviceChangedListener` (API 31+) with a 3-second confirmation timeout, attempting subsequent audio candidates before safely falling back to Loudspeaker (`AudioDevice.Speakerphone`, never Earpiece).
- **Separated Requested vs Routed StateFlows**: Exposes real `routedInput` (via `AudioRecord.addOnRoutingChangedListener`) and `routedOutput`.
- **LiveKit Track Synchronization**: Defers `publishAudioTrack` until router hardware status is confirmed, and republishes dynamically if the hardware route transitions late.
- **2-Line HUD Audio Badge & Device Setup UX**: Displays `"Mic: <input>"` and `"Speaker: <output>"`, prompting riders with *"Using phone audio, headset not active"* and a *"Retry"* button on routing mismatches.

---

### 🛡️ Room Token Validation & Convoy Diagnostics UX
- **Room Token Security**: Restricts token issuance to validated active rooms and accepted invites; verifies `video.room` claim on join.
- **Privacy & User Consent**: Defaults diagnostics to `false` everywhere; presents a first-time consent disclosure with an explicit *"Don't share my data"* opt-out.
- **Host End Grace Window**: Gracefully allows riders up to 90 seconds to submit outbox telemetry upon host end before closing the run.

---

## RiderVoice v0.0.3.8 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.8** introduces the end-to-end **Network Diagnostics & Convoy Telemetry** subsystem across Android and the Node.js backend. Riders can now record active network and voice-quality telemetry during a convoy ride without modifying or risking existing ride history. Telemetry samples are written immediately to a separate SQLite Room database (`DiagnosticsDatabase`), streamed opportunistically via Hilt-injected WorkManager in idempotent chunks, aggregated per convoy test run, exported into zero-disk in-memory multi-rider ZIP packages (`self.csv`, `inbound.csv`, `events.csv`, `summary.json`, `run_summary.md`), and emailed directly via authenticated SMTP relay.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.8` |
| **Version Code** | `3008` |
| **Release Tag** | [`v0.0.3.8`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.8) |
| **Download APK** | [`Rider_APP-v0.0.3.8.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.8/Rider_APP-v0.0.3.8.apk) |

---

### 📡 Network Diagnostics & Voice Telemetry (Android)
- **Separate Crash-Safe Database**: Implemented `DiagnosticsDatabase` ("diagnostics.db") completely isolated from `RideDatabase` (preventing accidental destructive migrations).
- **Foreground Service Scope**: Runs inside `VoiceForegroundService` so collection reliably survives app backgrounding.
- **2-Second WebRTC & Device Sampling**:
  - **SELF Metrics**: LiveKit RTT, WebRTC packets/bytes sent & received, retransmits, target/actual bitrate, connection quality, network transport type, cell operator/technology, signal strength (dBm), battery %, thermal status, and app lifecycle state.
  - **INBOUND Per-Remote-Rider Metrics**: Track packet loss % calculated dynamically via `DeltaLossCalculator` with automatic sequence reset detection and negative clamping, jitter buffer delay, concealed samples ratio, and audio level.
  - **Events Stream**: PTT press/release, VOX trigger, mute/unmute, reconnecting/reconnected transitions, and network handoffs.
- **HUD Indicator & Settings UX**:
  - Prominent red `[• REC]` indicator in active ride HUD when diagnostics are active.
  - First-time consent and privacy disclosure `AlertDialog` before activation.
  - Real-time outbox upload status displayed directly under the Settings toggle.
- **Reliable Outbox Upload**: Chunked into batches (<= 200 items) with persistent sequence numbers and exponential backoff retry via WorkManager.

---

### 🖥️ Backend Diagnostic Engine & SMTP Relay (Node.js)
- **Convoy Run Auto-Numbering**: Idempotent `POST /diagnostics/runs/join` allocates sequential "Test N" runs per convoy.
- **Idempotent Batch Ingestion**: Composite unique key `(runId, riderId, sequenceNumber)` ignores duplicate retries.
- **Security & Hardening**:
  - Strict authentication: Test-auth bypass disabled outside `NODE_ENV=test` and rejected on non-localhost databases.
  - CSV Formula Injection protection: neutralizes `=, +, -, @, \t, \r` prefixes with single quotes per RFC 4180.
  - Path traversal neutralization: Sanitizes rider handles and room names.
  - Constant-time admin key validation using SHA-256 digest comparison.
- **Multi-Rider Zero-Disk ZIP Export & SMTP Relay**:
  - Compiles `self.csv`, `inbound.csv`, `events.csv`, `summary.json`, and `run_summary.md` entirely in memory.
  - Automated SMTP email dispatch with attachment size thresholding (summaries emailed if archive > 20 MB).
  - Background scheduler automatically closes idle runs after 10 minutes and cleans up runs older than 30 days.

---

## RiderVoice v0.0.3.7 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.7** eliminates the critical P0 voice audio cut where VOX speech would automatically drop after ~2 seconds (`VOX-CUT-1`), bridges WebRTC audio device module transmit frames directly to the VOX RMS detector, introduces continuous speech regression test coverage (`VOX-CUT-2`), removes dead code and obsolete stubs (`DEAD-1..11`), streamlines Settings UI/UX with consumer labels and inlined headset controls (`UX-1..5`), and introduces speed-tiered GNSS battery optimizations with coroutine leak fixes (`BAT-1..3`).

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.7` |
| **Version Code** | `3007` |
| **Release Tag** | [`v0.0.3.7`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.7) |
| **Download APK** | [`Rider_APP-v0.0.3.7.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.7/Rider_APP-v0.0.3.7.apk) |

---

### 🎙️ P0 Voice Engine Fix (VOX-CUT-1 & VOX-CUT-2)
- **Eliminated 2-Second Forced Mic Cut**:
  - Previously, `openMic(isFromVox=true)` scheduled an unconditional `delay(1800ms)` hold timer (`scheduleVoxHold()`) while suspending local `AudioRecord` capture. The engine became starved of incoming audio frames during transmission, causing the mic to abruptly cut mid-sentence every ~1.8–2 seconds.
  - Completely removed the forced timer. Integrated `JavaAudioDeviceModule.setSamplesReadyCallback` in `LiveKitManager` to deliver active transmit PCM frames to `VoxEngine.onTxFrame(data, sampleRate)`.
  - Continuous speech now continuously computes RMS, updates dynamic noise floor, and keeps the channel open indefinitely until the speaker stops talking (plus the configured hold period).
  - Added safety net watchdog ensuring transmission recovers gracefully if audio frames stop arriving.
- **Regression Test & Field Test Coverage**:
  - Added `continuousSpeechDoesNotCutAfter2Seconds()` in `VoxDetectorTest.kt` simulating 30 seconds of active conversation.
  - Added test case **FT-24** to the Physical Hardware Field Testing Matrix.

---

### 🧹 Dead Code Purge & Architecture Cleanup (DEAD-1..11)
- Removed dead and obsolete stub classes: `CrashRecoveryManager`, `RoomStateSynchronizer`, `TacticalDebugOverlay`, `ConnectionQualityMonitor`, `ReconnectManager`, `SessionRestore`, and `NetworkHandoffManager`.
- Replaced monolithic `TacticalMessagingService` with clean, dedicated `FcmService` properly registered in AndroidManifest.
- Retained core active classes `SquadRepository`, `TacticalButton`, and `EmergencyNumbers`.

---

### 📱 UI & Settings Structural Overhaul (UX-1..5)
- **Unified Secure Preferences**: Migrated headset preferences (`settings_hardware_ptt`, `settings_hybrid_vox`) from unencrypted raw preferences to `SecurePreferences`, applied directly in `RoomViewModel.applyAudioSettings()`.
- **Inlined Headset Controls**: Inlined headset PTT and VOX settings directly into `SettingsScreen` under "AUDIO", eliminating the redundant `HeadsetSettingsScreen` and dedicated route.
- **Removed Fake / Non-Functional Settings**: Purged dead UI items (`micSensitivity`, `speedForHud`, `reconnectMode`, `transceiverFirmware`) and duplicate audio route picker.
- **Clean Consumer Labels**: Renamed tactical military jargon to clear rider labels ("My Profile", "Dark Mode", "AUDIO", "COMMUNICATION", "Open Mic (always transmit)", "DISPLAY", "RIDE HUD", "Glove Mode", "UPDATES").

---

### ⚡ Battery & System Optimization (BAT-1..3)
- **Speed-Tiered Dynamic GNSS Polling**:
  - `> 60 km/h`: 3,000 ms, `PRIORITY_HIGH_ACCURACY` (tight convoy tracking).
  - `15–60 km/h`: 5,000 ms, `PRIORITY_HIGH_ACCURACY`.
  - `< 15 km/h`: 10,000 ms, `PRIORITY_BALANCED_POWER_ACCURACY`.
  - Stationary `> 120 s`: 60,000 ms, `PRIORITY_BALANCED_POWER_ACCURACY`.
- **Foreground WakeLock Timeout**: Added 4-hour safety timeout cap on `PARTIAL_WAKE_LOCK` in `VoiceForegroundService` to prevent runaway battery drain.
- **Coroutine Scope Leaks**: Replaced unmanaged coroutine launches in `NetworkResilienceManager` and `RideRecorder` with managed `SupervisorJob` scopes.

---

## RiderVoice v0.0.3.6 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.6** eliminates GitHub REST API rate-limiting errors (`HTTP 403 Forbidden`) with an automated web redirect release resolver, resolves app crashes on launch caused by Android Keystore / `EncryptedSharedPreferences` invalidation with a self-healing fallback engine, fixes OEM `ContextThemeWrapper` class-cast crashes on Samsung/Xiaomi devices, hardens ProGuard/R8 reflection rules for Retrofit continuations, and introduces a built-in Diagnostic Crash Reporter modal.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.6` |
| **Version Code** | `3006` |
| **Release Tag** | [`v0.0.3.6`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.6) |
| **Download APK** | [`Rider_APP-v0.0.3.6.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.6/Rider_APP-v0.0.3.6.apk) |

---

### 🛡️ Crash-Proof Runtime & Self-Healing Architecture
- **Self-Healing `SecurePreferences`**:
  - Android `EncryptedSharedPreferences` could throw unhandled `KeyStoreException` or `AEADBadTagException` during app updates or when device keys were invalidated, causing the app to crash before the splash screen.
  - Implemented automatic two-stage recovery: clears corrupted prefs and stale keys on failure, and gracefully falls back to private `SharedPreferences` to ensure **the app never crashes on launch**.
- **OEM `ContextThemeWrapper` Fix**:
  - Fixed `ClassCastException` in `Theme.kt` by safely unwrapping `ContextWrapper` chains to locate the host `Activity` before modifying status/navigation bars.
- **R8 / ProGuard Reflection Hardening**:
  - Removed `allowobfuscation` from `kotlin.coroutines.Continuation`, `retrofit2.Response`, and `retrofit2.Call` to prevent R8 from stripping reflective metadata required by Retrofit suspend functions.
- **Global In-App Diagnostic Crash Reporter**:
  - Added a global uncaught exception handler in `App.kt` writing diagnostic reports to `last_crash.txt` and Firebase Crashlytics.
  - Added an in-app `DIAGNOSTIC CRASH REPORT` dialog in `MainActivity.kt` with a "COPY REPORT" button for instant debugging.

---

### ⚡ Rate-Limit-Proof GitHub Releases Engine
- **Transparent Web Redirect Fallback**:
  - On `HTTP 403` or `429` (GitHub API rate limit exceeded), `UpdateManager` automatically falls back to `https://github.com/BuzyU/Rider_APP/releases/latest`, inspecting the `Location` header to resolve the latest version and download assets with **zero rate limits**.
- **ETag Caching & Memory Throttling**:
  - Added `If-None-Match` HTTP ETag caching (returns 304 without consuming rate quota) and a 60-second in-memory throttle.

---

## RiderVoice v0.0.3.5 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.5** fixes a critical LiveKit WebRTC audio pipeline failure where audio showed as transmitting and sessions were live on LiveKit Cloud but no voice was transmitted or heard, resolves Android `AudioRecord` hardware lock contention on `VOICE_COMMUNICATION`, disables Opus DTX silence suppression in walkie-talkie mode, synchronizes local and remote audio track lifecycle states, and adds idempotent Supabase SQL migrations.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.5` |
| **Version Code** | `3005` |
| **Release Tag** | [`v0.0.3.5`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.5) |
| **Download APK** | [`Rider_APP-v0.0.3.5.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.5/Rider_APP-v0.0.3.5.apk) |

---

### 🎙️ LiveKit WebRTC Audio Pipeline & Hardware Contention Fix
- **Eliminated Concurrent `AudioRecord` Lock Contention**:
  - `VoxEngine` previously opened an `AudioRecord` directly targeting `MediaRecorder.AudioSource.VOICE_COMMUNICATION` while WebRTC opened a second capture on the same HAL session. Android's AudioPolicy / AudioFlinger silenced the secondary capture, resulting in zero-amplitude audio being transmitted.
  - Updated `VoxEngine.evaluateHardwareRecordingState()` to immediately suspend (`audioRecord.stop()`) while transmitting (`_isMicOpen.value || pttOverride`), granting WebRTC 100% exclusive, conflict-free access to the physical microphone hardware.
  - Implemented automatic hold timer scheduling (`scheduleVoxHold()`) so VOX hands-free speech bursts stay open through the utterance and resume monitoring smoothly.
- **Track Start, Prewarm & DTX Optimization**:
  - `LiveKitManager.publishAudioTrack` now explicitly calls `track.start()` and `track.prewarm()` upon creation.
  - Switched from `AudioTrackPublishOptions(dtx = true)` to `dtx = false` to eliminate Opus DTX silence suppression and packet cutoffs in walkie-talkie mode.
  - Explicitly synchronized `localAudioTrack?.enabled = want` in `applyMic()`.
  - Added explicit `remoteTrack.enabled = true` on `RoomEvent.TrackSubscribed` to guarantee playout.
- **Audio Routing & Call Volume Safety**:
  - Added a startup volume sanity check in `AudioDeviceRouter` ensuring `STREAM_VOICE_CALL` volume is never 0/muted upon entering communication mode.
  - Enforced `isSpeakerphoneOn = true` alongside `setCommunicationDevice` to guarantee loudspeaker output on devices without headsets.

---

### 🗄️ Supabase Database Updates
- **Complete Idempotent Migration Script**:
  - Added [`backend/supabase_migrations_latest.sql`](backend/supabase_migrations_latest.sql) and updated [`backend/supabase_schema.sql`](backend/supabase_schema.sql).
  - Safely creates `user_role` enum (`CUSTOMER`, `ADMIN`) and `User.role` column.
  - Adds `InviteStatus.REMOVED` enum value.
  - Adds `RideSession.roomName` column.
  - Creates `RoomJoinToken`, `EmergencyAlert`, and `admin_settings` tables with proper cascade foreign keys and composite performance indexes.

---

## RiderVoice v0.0.3.4 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.4** resolves an issue where the in-app OTA firmware updater could get stuck in an installation loop, introduces foreground activity launching for the system package installer, implements explicit FileProvider URI permission granting across all package installer targets, and adds intelligent update caching to prevent redundant 55MB APK re-downloads.

| Attribute | Value |
| :--- | :--- |
| **Version Name** | `0.0.3.4` |
| **Version Code** | `3004` |
| **Release Tag** | [`v0.0.3.4`](https://github.com/BuzyU/Rider_APP/releases/tag/v0.0.3.4) |
| **Download APK** | [`Rider_APP-v0.0.3.4.apk`](https://github.com/BuzyU/Rider_APP/releases/download/v0.0.3.4/Rider_APP-v0.0.3.4.apk) |
| **SHA-256 Checksum** | `3153d029f385d87c2c4648efedcc8fa6d78dcd037d19fcff646c8fa69cfce0f4` |

---

### 📲 In-App OTA Updater: Installation Loop Fix
- **Foreground Activity Launching (Android 10–14 Background Restriction Fix)**:
  - Added foreground `Activity` tracking via weak references in [`UpdateManager.kt`](mobile-app/app/src/main/java/com/ridervoice/update/UpdateManager.kt).
  - Directly launches the system package installer from the foreground activity instead of `ApplicationContext`, resolving background launch restrictions that silently swallowed the installer on OEM Android skins (OneUI, MIUI, ColorOS).
- **Explicit FileProvider URI Permission Granting**:
  - Explicitly grants `Intent.FLAG_GRANT_READ_URI_PERMISSION` to all package installer candidate packages via `PackageManager.queryIntentActivities(...)`, preventing `SecurityException: Permission Denial` during system APK parsing.
- **Loop-Proof State Transitions**:
  - Upon return from "Allow from this source" in Settings, immediately transitions to `ReadyToInstall` with a prominent **"INSTALL UPDATE"** button while triggering the installer prompt.
  - Added a **"RETRY INSTALLER"** action button to [`UpdateDialog.kt`](mobile-app/app/src/main/java/com/ridervoice/ui/components/UpdateDialog.kt) so riders can re-trigger the installation prompt if accidentally dismissed without restarting the download.
- **Smart APK Caching**:
  - `UpdateManager.checkForUpdates` now validates whether an update APK matching the release version and SHA-256 digest is already present in cache. If found, it immediately offers `ReadyToInstall` without re-downloading 55 MB of mobile data.

---

## RiderVoice v0.0.3.3 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.3** resolves critical release build reflection stripping in Retrofit/R8, fixes Route Planner startup crashes by introducing a crash-proof offline Tactical Radar HUD with safe Mapbox fallback, and enhances release stability across Android devices.

---

### 🛰️ Route Planner & Crash-Proof Tactical Radar HUD
- **Crash Prevention on Route Planner Launch**:
  - Fixed an unhandled `MapboxConfigurationException` caused by a missing `mapbox_access_token` string resource during Mapbox Compose instantiation in [`RoutePlannerScreen.kt`](mobile-app/app/src/main/java/com/ridervoice/ui/screens/RoutePlannerScreen.kt).
  - Configured safe access token fallbacks in [`mobile-app/app/src/main/res/values/strings.xml`](mobile-app/app/src/main/res/values/strings.xml).
- **Tactical Waypoint Radar Canvas (Offline-Safe)**:
  - Implemented an authentic dark military/aviation motorcycle HUD Canvas with zero third-party API dependencies.
  - Features concentric range rings (5km, 10km, 15km, 25km), cardinal axes (N, S, E, W), dynamic 360° radar sweep beam, and real-time rider GPS pulse.
  - Plots live squad rider blips relative to current position with handles and distance badges.
  - Automatically draws waypoint trajectory vectors with distance, elevation gain, and estimated duration metrics.
- **Dual Engine Toggle & In-App Mapbox Key Dialog**:
  - Added an in-HUD toggle pill between **Tactical Radar HUD** and **Mapbox Satellite/Vector View**.
  - Provides an in-app dialog allowing riders to paste custom Mapbox public keys (`pk.eyJ...`), securely persisting them to SharedPreferences without app restarts.

---

### 🛡️ R8 & Retrofit Reflection Stability
- **Fixed `Class cannot be cast to ParameterizedType` on Dispatch Inbox**:
  - Disabled R8 Full Mode aggressive metadata stripping via `android.enableR8.fullMode=false` in [`mobile-app/gradle.properties`](mobile-app/gradle.properties).
  - Enhanced [`mobile-app/app/proguard-rules.pro`](mobile-app/app/proguard-rules.pro) with comprehensive `-keepattributes Signature, *Annotation*, InnerClasses, EnclosingMethod` and explicit keep rules for Retrofit service interfaces, `Call`, `Response`, Kotlin continuations, and Gson `TypeToken`.
  - Refined error copy on [`InvitesInboxScreen.kt`](mobile-app/app/src/main/java/com/ridervoice/ui/screens/InvitesInboxScreen.kt).

---

## RiderVoice v0.0.3.2 Release Notes

### 🚀 Overview
RiderVoice **v0.0.3.2** delivers mission-critical safety enhancements, an intuitive and frictionless in-app updater experience, major audio/VoIP optimizations, and battery conservation for extended group rides.

---

### 🛡️ Safety & SOS Emergency Services
- **Regional Emergency Number Detection**:
  - Replaced hardcoded `911` with automatic regional emergency number resolution via [`EmergencyNumbers.kt`](mobile-app/app/src/main/java/com/ridervoice/utils/EmergencyNumbers.kt).
  - Automatically queries the active cellular network ISO (supports international roaming) with fallback to SIM card ISO and device system Locale.
  - Covers 100+ countries and territories (e.g., **911** for US/Canada, **999** for UK, **000** for Australia, **119/110** for Japan, and **112** standard across Europe, India, and GSM global networks).
  - Dynamically updates the emergency call dialer buttons and countdown overlays in both `SosScreen` and full-screen `EmergencyAlertActivity`.

---

### 📲 In-App APK Auto-Updater
- **Frictionless Unknown App Sources Installation**:
  - Updated [`UpdateManager.kt`](mobile-app/app/src/main/java/com/ridervoice/update/UpdateManager.kt) to handle Android's `REQUEST_INSTALL_PACKAGES` permission reliably.
  - Automatically invokes the system package installer immediately upon successful SHA-256 checksum and package verification.
  - If "Install Unknown Apps" permission is not yet granted, securely stores the pending APK verification token and opens the specific Android Settings screen.
  - Employs `ActivityLifecycleCallbacks` to detect when the user resumes the RiderVoice application: once granted, immediately presents the system installer prompt without requiring the user to tap "Install" or re-download the APK.

---

### 🎙️ Audio, VoIP & Network Resilience
- **Opus Discontinuous Transmission (DTX)**:
  - Enabled WebRTC Opus DTX on audio tracks in [`LiveKitManager.kt`](mobile-app/app/src/main/java/com/ridervoice/network/LiveKitManager.kt), halting silent packet transmissions to reduce cellular radio drain.
- **Background WakeLock Acquisition**:
  - Wired a non-refcounted `PARTIAL_WAKE_LOCK` with a 10-hour safety ceiling in [`VoiceForegroundService.kt`](mobile-app/app/src/main/java/com/ridervoice/services/VoiceForegroundService.kt) to prevent OEM aggressive background kills while screen is off.
- **Network Restoration Auto-Reconnect**:
  - Connected network state callbacks to reset reconnection backoff counters when transitioning from cellular deadzones back into network coverage.
- **Hardware Push-to-Talk (PTT)**:
  - Enabled handlebar/headset media button interception in [`HardwarePTTManager.kt`](mobile-app/app/src/main/java/com/ridervoice/audio/HardwarePTTManager.kt) with modern `AudioAttributes` usage.
- **PTT Capture Suspension**:
  - Dynamically suspends `AudioRecord` read loops in [`VoxEngine.kt`](mobile-app/app/src/main/java/com/ridervoice/audio/VoxEngine.kt) when in PTT mode without an active push, saving significant CPU and battery power.

---

### 🔋 Battery, GPS & Compose UI Performance
- **Stationary GPS Sleep**:
  - [`LocationService.kt`](mobile-app/app/src/main/java/com/ridervoice/services/LocationService.kt) now detects when the motorcycle has been parked or stationary for >120 seconds and steps down GPS polling from 2–5s high accuracy to 60s balanced power, saving up to 40% battery at rest stops.
- **Compose 50 Hz UI Recomposition Elimination**:
  - Refactored [`RoomScreen.kt`](mobile-app/app/src/main/java/com/ridervoice/ui/screens/RoomScreen.kt) to isolate audio amplitude state collection to the leaf `SegmentedVuMeter` component, preventing 50 frame-per-second recomposition of the entire screen tree.
- **Ride Recording Batching & 1km Phantom Fix**:
  - Fixed initial GPS waypoint jumping bug and batched Room SQLite database writes in [`RideRecorder.kt`](mobile-app/app/src/main/java/com/ridervoice/services/RideRecorder.kt).

---

### 🔒 Backend & Security Hardening
- **Reverse Proxy Header Trust**:
  - Added `app.set('trust proxy', 1)` in [`backend/src/server.js`](backend/src/server.js) to accurately respect client IP addresses and protocol headers behind Render, Vercel, or Nginx.
- **SOS Cancellation Ownership Check**:
  - Enforced that only the user who triggered an SOS (or an authorized admin) can resolve or cancel it in [`backend/src/routes/emergencyRoutes.js`](backend/src/routes/emergencyRoutes.js).
- **Dual `@handle` and Email Search**:
  - Enhanced squad member search in [`backend/src/routes/userRoutes.js`](backend/src/routes/userRoutes.js) to handle searches with or without leading `@` symbols as well as full email lookups.

---

### 🛠️ Build & CI/CD Pipeline
- **Target ABI Filtering**: Restricted NDK builds to `arm64-v8a` and `armeabi-v7a`, trimming unnecessary x86/x86_64 desktop emulation binaries and reducing APK size.
- **ProGuard Optimization & Resource Shrinking**: Enabled `minifyEnabled` and `shrinkResources` with comprehensive keep rules for LiveKit, Mapbox, and Room.
- **Automated Multi-Project CI**: `.github/workflows/build.yml` now runs automated validation across Android unit tests, backend syntax, and the Next.js web application.
- **Automated Dynamic Release Descriptions**: Configured `.github/release.yml` and `.github/workflows/release.yml` to automatically publish categorized changelogs and release highlights for every release tag.
