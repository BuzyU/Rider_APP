# RiderVoice Known Limitations, Off-by-Default Flags & Parked Items

> Verified against commit `81d4bf0` (2026-12-02).

This document is an honest ledger of everything that ships disabled, requires real hardware verification, is intentionally parked, or is bounded by Android/cloud platform constraints.

---

## 1. Feature Flags That Ship `false` (`FeatureFlags.kt`)

| Flag | Why It Ships `false` | What Must Pass Before Flipping `true` |
|---|---|---|
| `OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED` | Blocking `AudioTrack.write()` timing depends on OEM Android audio HALs | 3-phone 10-min screen-locked speech test with zero underruns on oldest phone |
| `OFFLINE_VOICE_ENDPOINT_FAILOVER_ENABLED` | Needs real Wi-Fi Aware → BLE radio transition validation | 2-phone walk-apart test confirming failover with zero duplicate packets on healthy Aware |
| `OFFLINE_BLE_PRIORITY_QUEUE_ENABLED` | Needs real BLE L2CAP CoC saturation testing | 3-phone BLE-only continuous PTT test confirming `HELLO`/`CONTROL` never starve |
| `OFFLINE_FGS_CONNECTED_DEVICE_TYPE_ENABLED` | Android 14 (API 34) throws `SecurityException` if FGS type mismatches runtime permission | Physical Android 14 test across all 4 mic/BT permission combinations |
| `VOX_SPECTRAL_VAD_ENABLED` | Tuned only on synthetic wind/engine/speech signals so far | Calibration against 4 real 16 kHz helmet/wind WAV recordings (`docs/TESTING.md`) |
| `VOX_HOWLING_AUTO_MUTE_ENABLED` | Narrowband tonal detection could false-trigger on horns, chimes, or held vowels on the road | 2-phone loudspeaker feedback + real horn/speech false-positive road test |
| `OFFLINE_PTT_HANGOVER_ENABLED` | Preserves immediate PTT release cutoff contract (`MeshAudioTest`) | 2-phone rapid short-word PTT field test confirming clean `200 ms` release |
| `OFFLINE_OPUS_DTX_ENABLED` | Concentus internal DTX caused mid-utterance un-priming (62.3% onset baseline) | **Keep `false`** — VOX gate handles silence suppression |

---

## 2. `RUNTIME VERIFICATION REQUIRED` (Cannot Be Proven in JVM)

1. **Oldest-phone Opus c=4 CPU budget:** Desktop JVM measured ~2.57× faster encoding vs `c=6+DTX`, but real on-device `originateVoiceUsEma` / `onIncomingFrameUsEma` (`< 4 ms/frame` target) is **unverified** on physical Android 10 hardware.
2. **Real helmet wind & Bluetooth HFP SCO acoustics:** Synthetic VAD corpus passes in JVM; real helmet mic acoustics, wind buffeting, and loudspeaker echo/howling behavior require physical road testing.
3. **Wi-Fi Aware / BLE L2CAP hardware reliability & 10-min Doze:** Radio discovery, chain handoff, and OEM battery killer survival require physical multi-phone testing.
4. **Offline OEM Hindi (`hi-IN`) & Marathi (`mr-IN`) TTS voice packs:** Phrase rendering and locale selection are verified in JVM, but physical phones without pre-downloaded offline Hindi/Marathi TTS packs may fall back to English or require user voice-pack download.
5. **Real 2-phone live invite latency (SSE + data-only FCM):** Verified in unit/integration tests; end-to-end Firebase FCM wake latency from force-killed state on OEM skins requires physical 2-phone testing.
6. **Public Nominatim / OSRM fallback under sustained traffic:** Works as an offline/missing-key fallback in `GooglePlacesRouteService`, but rate-limit resilience under production convoy volume is **unverified**.

---

## 3. Parked Items (with Recommendations)

| Item | Current Status | Recommendation |
|---|---|---|
| **Neural On-Device VAD (Silero / ONNX, `> 5 MB`)** | Parked | Revisit only if pure-Kotlin `SpectralVoiceClassifier` exceeds 5% false-trigger rate after calibration on real helmet/wind WAV recordings. |
| **Bundled Neural TTS (Piper / Sherpa-ONNX, `15–60 MB`/lang)** | Parked | Keep zero-APK-cost Android system `TextToSpeech`; revisit only if target phones lack usable offline `hi-IN`/`mr-IN` packs. |
| **Peer Battery Level Voice Announcements** | Parked (honesty: local own-device low/critical battery only) | Peer battery levels are not transmitted on the current wire protocol; add an optional telemetry field in a future HELLO TLV if riders ask for it. |
| **Multi-Instance SSE Fan-Out (Redis / Supabase Realtime)** | Parked | Current `inviteEventHub.js` is in-process for single-instance Render free tier (`render.yaml`). Migrate to Redis Pub/Sub or Postgres `LISTEN/NOTIFY` before running `> 1` backend replica. |
| **Phone SMS OTP Auth Flow** | Hidden when `onPhoneOtpClick == null` (`494d04e`) | Wire Firebase Phone Auth end-to-end only when SMS quota/budget is approved. |
| **Post-Ride Summary Notes/Privacy Persistence & `friendRoutes.js` `/decline`/`/sent` Parity** | Parked | Schedule in a future UI/API polish pass. |

---

## 4. Platform & Protocol Limits

- **Wi-Fi Aware (`NAN`) Hardware Variance:** Not all Android phones support Wi-Fi Aware (especially budget devices and some OEM builds). Those phones automatically fall back to BLE L2CAP CoC (lower bandwidth, max `2` concurrent links / `3` during make-before-break) or shared-Wi-Fi UDP `:45454`.
- **Offline Mesh Size Cap:** Hard-capped at **`MAX_DEVICES = 6`** riders and **`MAX_HOPS = 5`** (`MeshConfig.kt`) to bound flood latency and airtime. A 7th rider receives `FULL`.
- **Symmetric Group Key Insider Limit:** All offline convoy members share one session key derived from the 16-symbol pairing code (`docs/security/mesh-threat-model.md`); per-packet asymmetric signatures are omitted for 20 ms latency.
- **Render Free-Tier Cold Starts:** On Render free tier (`render.yaml`), the backend sleeps after inactivity; first request after idle incurs cold-start latency while `prisma migrate deploy` and `preflight.js` run.
- **Google Maps API Key Required at Build Time:** After commit `494d04e` removed the hardcoded fallback key, `MAPS_API_KEY` must be provided via `mobile-app/local.properties` or environment variable for live Google Maps tiles and Google Places/Directions REST.
