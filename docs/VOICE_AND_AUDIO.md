# RiderVoice Voice, Audio, VOX & Announcements Reference

> Verified against commit `f2a169e` (2026-12-02).

## End-to-End Voice & Announcement Flow (Plain-English Overview)

```mermaid
flowchart LR
    Mic["Helmet / Phone Mic"] --> HP["130 Hz High-Pass Filter\n(cuts engine rumble)"]
    HP --> Vox["VOX Gate (VoxDetector)\n• Adaptive noise floor\n• Playback echo guard (1.75x / 1.35x)\n• Howling auto-mute (600 ms → 2 s, flag)\n• Optional Spectral/Pitch VAD (flag)"]
    Vox -->|"Online"| LK["LiveKit WebRTC SFU\n(Route AudioProfile)"]
    Vox -->|"Offline"| Opus["Concentus Opus\n20 ms · 20 kbps VBR\nFEC ON · DTX OFF · c=4"]
    Opus --> Pkt["MeshPacketV4\nAES-256-GCM (<= 150 B)"]
    Pkt --> Link["Wi-Fi Aware / BLE L2CAP / UDP :45454"]
    Link --> JB["Per-Source Jitter Buffer\n24-bit wrap · Pre-roll safe · FEC/PLC"]
    JB --> Mix["PCM16 Mixer → AudioTrack\n(Dedicated URGENT_AUDIO thread)"]

    Events["Ride / SOS / Route Events"] --> Ann["VoiceAnnouncementManager\n(en / hi / mr from app_language)"]
    Ann -->|"P0 SOS preempts active audio"| Cue["AndroidMeshAudioCuePlayer\nLocal chime + On-device TTS\n(suppresses local VOX)"]
```

---

## 1. Online Audio Profiles per Route (`AudioProfile.kt`)

Source: `mobile-app/app/src/main/java/com/ridervoice/audio/AudioProfile.kt`.
`NoiseFilterLevel` adjusts `voxOpenRatio` by `-0.4f` (`LOW`), `0.0f` (`MEDIUM`), or `+0.6f` (`HIGH`), clamped to `[2.0f, 5.0f]`.

| `RouteType` | Noise Suppression | Echo Cancellation | Auto Gain | High-Pass (Hz) | Bitrate (bps) | WebRTC DTX | Base `voxOpenRatio` |
|---|---|---|---|---|---|---|---|
| `BT_SCO` | `true` | `false` | `true` | `130 Hz` | `24,000` | `false` | `3.2` |
| `BT_LE` | `true` | `false` | `true` | `130 Hz` | `32,000` | `false` | `3.0` |
| `WIRED` | `true` | `true` | `false` | `100 Hz` | `24,000` | `true` | `2.8` |
| `PHONE` | `true` | `true` | `true` | `100 Hz` | `24,000` | `true` | `3.0` |

---

## 2. Offline Mesh Audio Pipeline & Jitter Buffer

Source: `MeshConfig.kt`, `FeatureFlags.kt`, `JitterBuffer.kt`, `VoiceCodec.kt`, `OfflineMeshVoiceTransport.kt`.

- **Capture & Format:** `16,000 Hz` mono 16-bit PCM, `20 ms` frames (`320` samples, `640 B`). Platform AEC and NS are attached on `VOICE_COMMUNICATION` when `MeshConfig.USE_PLATFORM_EFFECTS_ON_VOICE_COMM_SOURCE = true` (platform AGC is intentionally disabled so quiet ambient noise is not boosted into VOX).
- **Codec (Concentus 1.0.2):** `20 ms`, **`20,000 bps` VBR**, in-band FEC **ON**, DTX **OFF** (`FeatureFlags.OFFLINE_OPUS_DTX_ENABLED = false`), complexity **`4`** (`MeshConfig.OPUS_COMPLEXITY = 4`). Wire-compatible with `v0.0.3.34`.
- **Dedicated Threads:** Single-thread `Process.THREAD_PRIORITY_URGENT_AUDIO` capture and playout executors (`OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED = true`), shut down cleanly on `stop()`.
- **Per-Source Jitter Buffer (`SourceJitterBuffer`, `JitterBuffer.kt`):**
  - Default target depth: `3` frames (`60 ms`); max queue depth: `8` frames (`160 ms`); adapts dynamically without standing delay buildup.
  - **24-Bit Wrap (`OFFLINE_JITTER_24BIT_WRAP_ENABLED = true`):** Circular modular sequence comparison (`seqBits = 24`) across `0xFFFFFF → 0x000000`.
  - **Pre-Roll Burst Resilience (`OFFLINE_JITTER_PREROLL_RESILIENCE_ENABLED = true`):** Prevents VOX pre-roll bursts from overflowing or inflating jitter estimates and preserves word onsets after gaps.
  - **FEC & PLC:** Missing frames use Opus in-band FEC from the next arrived packet when available, otherwise Opus PLC / attenuated concealment (`PlayoutFrame.Concealed`).
  - **Format-Switch Preservation (`OFFLINE_FORMAT_SWITCH_PRESERVE_OTHER_SOURCES = true`):** Switches decoders per source instead of resetting all speakers' jitter buffers.
- **Diagnostic Counters (`OFFLINE_DIAGNOSTICS_COUNTERS_ENABLED = BuildConfig.DEBUG`):** Tracks `originateVoiceUsEma` (target `< 4,000 µs` on oldest phone), `onIncomingFrameUsEma`, `nullFormatBlackoutMs`, jitter overflow drops, late drops, and concealment counts.

---

## 3. VOX, Spectral/Pitch VAD & Feedback Prevention

Source: `VoxDetector.kt`, `VoxEngine.kt`, `FeatureFlags.kt`, `MicController.kt`.

### Energy & Adaptive Noise Floor (`VoxConfig`, `VoxDetector.kt:3-25`)
- `analysisMs = 20`, `attackMs = 60`, `holdMs = 900`, `openRatio = 3.0f`, `closeRatio = 1.8f`, `hpCutoffHz = 130f` (2nd-order Butterworth `BiquadHighPass`, `Q = 0.707`).
- `NoiseFloorTracker`: 5-second rolling window (`floorWindowMs = 5000`), `20th` percentile (`floorPercentile = 0.2f`), `minFloor = 120f`, `maxFloor = 4000f`, `initialFloor = 800f`, `floorUpTauMs = 2500`, `floorDownTauMs = 500`, digital-mute guard (`rms < 1f` skipped). Stuck-open safety cap: `maxOpenWithoutSpeechMs = 8000`. Note: `VoxEngine` constructs `VoxDetector` with runtime overrides `initialFloor = 260f`, `lpCutoffHz = 3400f`, `minOpenThreshold = 760f`.

### Guards & Watchdogs
1. **Spectral/Pitch VAD (`SpectralVoiceClassifier`, `VOX_SPECTRAL_VAD_ENABLED = false`):** Pure-Kotlin Goertzel speech-band energy (`300–3400 Hz`) vs low-frequency engine rumble (`<250 Hz`) and high-frequency wind (`>4 kHz`) plus decimated pitch autocorrelation (`85–350 Hz`) and zero-crossing rate. Ships **OFF** until tuned on real helmet/wind WAV clips.
2. **Playback Feedback / Echo Guard (`VOX_PLAYBACK_FEEDBACK_GUARD_ENABLED = true`):** Wired into both `LiveKitManager` and `OfflineMeshVoiceTransport`. Elevates VOX open threshold by `1.75×` (`playbackGuardSpeakerMultiplier`) on speakerphone or `1.35×` (`playbackGuardHeadsetMultiplier`) on headset, plus a `150 ms` echo tail (`playbackGuardEchoTailMs`).
3. **Howling Auto-Mute (`HowlingDetector`, `VOX_HOWLING_AUTO_MUTE_ENABLED = false`):** Detects sustained (`>= 600 ms`) narrowband tonal oscillation (`500–4000 Hz`, autocorrelation `>= 0.86`, sinusoidal crest factor `1.15..1.85`), auto-mutes with a `2,000 ms` cooldown (`howlingCooldownMs`), and triggers `AnnouncementEvent.FeedbackMuted`. Ships **OFF** until validated on real helmets/loudspeakers so horns, chimes, or sustained vowels cannot silently mute a rider.
4. **ADM 0-fps Watchdog (`VoxEngine.kt`):** If WebRTC `JavaAudioDeviceModule.setSamplesReadyCallback` delivers 0 frames for `3` consecutive seconds (`ADM_ZERO_FPS_GRACE_SECONDS = 3`), automatically falls back to direct `AudioRecord` capture under synchronized lifecycle locking.
5. **Offline PTT Hangover (`OFFLINE_PTT_HANGOVER_ENABLED = false`):** Optional `200 ms` (`OFFLINE_PTT_HANGOVER_MS`) tail on offline PTT release; ships OFF to preserve immediate cutoff contract until field tested.

---

## 4. On-Device Voice Announcements (Zero Cloud APIs)

Source: `VoiceAnnouncementManager.kt`, `MeshAudioAlertPlayer.kt` (`AndroidMeshAudioCuePlayer`), `SecurePreferences.kt`.

- **Architecture:** `VoiceAnnouncementManager` renders localized phrases and delegates through DIP port `AnnouncementCueSink` to `AndroidMeshAudioCuePlayer` (synthesized PCM chime + Android `TextToSpeech`). Online code never imports `com.ridervoice.mesh.*`.
- **Local-Only Guarantee & VOX Suppression:** Announcements play strictly on the local speaker/headset (`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` / voice stream with volume scaling `0.2f..1.0f`, default `0.85f`) and invoke `onPlaybackActiveChanged` so VOX does not re-transmit spoken cues back into the convoy.
- **Language Resolution:** Reads `SecurePreferences.getAppLanguage()` (`en`, `hi`, `mr`, or `system`). `RiderNamePronouncer` strips URLs, emojis, punctuation, numeric tags (`#1234`), and splits camelCase/snake_case (fallback `"A rider"` / `"एक राइडर"` / `"एक रायडर"`).
- **Preemption & Deafened Mode:** `P0_SOS` immediately interrupts active chimes/TTS and queues at the front. If the user is deafened or master `announcements_enabled = false`, playback is suppressed.

### Event Catalogue (`AnnouncementEvent` in `VoiceAnnouncementManager.kt`)

| Priority | Event | Category | Cooldown | English Phrase (`hi` & `mr` also built in) |
|---|---|---|---|---|
| `P0_SOS` | `SosReceived(name)` | `SAFETY_SOS` (always on) | `3 s` | `"Emergency SOS! <name> needs help"` |
| `P0_SOS` | `SosSent` | `SAFETY_SOS` | `3 s` | `"SOS alert sent to convoy"` |
| `P1_CRITICAL` | `ConnectionLost` / `ConnectionRestored` | `CONNECTION` | `12 s` / `10 s` | `"Connection lost"` / `"Connection restored"` |
| `P1_CRITICAL` | `SwitchedToOffline` / `SwitchedToOnline` | `CONNECTION` | `8 s` / `8 s` | `"Switched to offline intercom"` / `"Back on online voice"` |
| `P1_CRITICAL` | `GpsLost` / `GpsRestored` | `CONNECTION` | `30 s` / `15 s` | `"GPS signal lost"` / `"GPS signal restored"` |
| `P1_CRITICAL` | `OwnBatteryCritical(%)` / `OwnBatteryLow(%)` | `SYSTEM` | `180 s` / `300 s` | `"Battery critical, <%> percent"` / `"Battery low, <%> percent"` *(local device only; peer battery is not transmitted on wire)* |
| `P2_IMPORTANT` | `RiderJoined` / `Left` / `Connected` / `Disconnected` | `RIDERS` | `8 s` | `"<name> joined/left/connected/disconnected"` |
| `P2_IMPORTANT` | `BluetoothChanged` / `MicStateChanged` | `SYSTEM` | `5 s` / `2.5 s` | `"Bluetooth connected/disconnected"`, `"Mic muted/unmuted"` |
| `P2_IMPORTANT` | `FeedbackMuted` | `SYSTEM` | `5 s` | `"Audio feedback detected, mic paused"` *(when `VOX_HOWLING_AUTO_MUTE_ENABLED` triggers)* |
| `P2_IMPORTANT` | `RouteAtStart` / `RouteLeg2Started` / `RouteOffRoute` / `RouteArrived` | `NAVIGATION` | `15–30 s` | Start point reached, heading to destination, off-route, arrived |
| `P3_INFO` | `RideStarted` / `RideEnded` / `InviteReceived` | `SYSTEM` / `RIDERS` | `15 s` / `10 s` | Ride lifecycle and incoming ride invite |

---

## 5. Audio Feature Flags (`FeatureFlags.kt`)

| Flag | Default | Gates | Gate to Flip `true` |
|---|---|---|---|
| `OFFLINE_OPUS_DTX_ENABLED` | `false` | Concentus internal DTX | Keep `false` (VOX owns gating) |
| `OFFLINE_JITTER_PREROLL_RESILIENCE_ENABLED` | `true` | Jitter pre-roll burst protection | Already ON |
| `OFFLINE_JITTER_24BIT_WRAP_ENABLED` | `true` | 24-bit modular sequence wrap | Already ON |
| `OFFLINE_FORMAT_SWITCH_PRESERVE_OTHER_SOURCES` | `true` | Per-source decoder switch | Already ON |
| `OFFLINE_DEDICATED_AUDIO_THREADS_ENABLED` | `true` | Dedicated `URGENT_AUDIO` threads | Already ON |
| `VOX_PLAYBACK_FEEDBACK_GUARD_ENABLED` | `true` | Playback echo threshold boost | Already ON |
| `VOX_HOWLING_AUTO_MUTE_ENABLED` | `false` | Narrowband howling auto-mute + alert | Loudspeaker & horn false-positive test |
| `OFFLINE_BLOCKING_AUDIOTRACK_PACING_ENABLED` | `false` | Blocking `AudioTrack.write()` clock | 3-phone 10-min hardware test |
| `VOX_SPECTRAL_VAD_ENABLED` | `false` | Goertzel + pitch VAD gating | 4-clip helmet/wind WAV calibration |
| `OFFLINE_PTT_HANGOVER_ENABLED` | `false` | `200 ms` offline PTT release tail | 2-phone short-word PTT test |
