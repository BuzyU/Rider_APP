# RiderVoice Operations, Build, Release & Security Runbook

> Verified against commit `f2a169e` (2026-12-02).

This guide explains how RiderVoice is built, signed, verified in CI, released to phones, and kept alive on aggressive Android battery-killing phones.

---

## 1. Build Variants & Flags (`mobile-app/app/build.gradle`)

| Variant | Minification / Shrinking | `OFFLINE_MESH_BUILD_ENABLED` | `PER_ROOM_OFFLINE_CONFIG_ENABLED` | Measured APK Size (`ce2c18a`) |
|---|---|---|---|---|
| `debug` | Off | `true` | `true` | **`53.46 MB`** (`56,055,030 B`) |
| `release` | R8 minify + resource shrink (`android.enableR8.fullMode=false`) | `true` (override with `-PenableOfflineMeshInRelease=false`) | `true` | **`31.89 MB`** (`33,437,444 B`) |

- **Native libraries packaged in release APK:** Only `liblkjingle_peerconnection_so.so` (`18.02 MB`, LiveKit/WebRTC). All Mapbox native libraries (`libmapbox-maps.so`, `libmapbox-common.so`) were removed in commit `ce2c18a` (`-22.40 MB` / `-41.3%`).

---

## 2. Release & Signing Flow (`.github/workflows/release.yml`)

```mermaid
flowchart LR
    Tag["Push git tag v0.0.3.x"] --> Bounds["Validate version buckets\nMajor 0..200, Minor 0..99,\nPatch 0..99, Build 0..999"]
    Bounds --> Code["Compute monotonic versionCode"]
    Code --> Sign["Decode production keystore\n(or debug-fallback.keystore)"]
    Sign --> Build["gradlew assembleRelease\n+ verifyReleaseOfflineMeshFlags"]
    Build --> Dex["Inspect DEX with dexdump\nConfirm offline flags == true"]
    Dex --> Cert["Verify APK SHA-256 &\nsigner certificate fingerprint"]
    Cert --> Notes["Parse section from RELEASE_NOTES.md"]
    Notes --> Pub["Publish GitHub Release +\nRider_APP-vX.apk + .sha256"]
    Pub --> Shred["Shred temporary keystore file"]
```

### Monotonic `versionCode` Formula & Bounds (`release.yml:59-78`, `build.gradle`)
```text
versionCode = (MAJOR * 10_000_000) + (MINOR * 100_000) + (PATCH * 1_000) + BUILD
```
| Component | Allowed Range | Why Bounded |
|---|---|---|
| `MAJOR` | `0 .. 200` | Prevents 32-bit signed Android `versionCode` overflow (`2.1 billion` Play Store ceiling). |
| `MINOR` | `0 .. 99` | Prevents colliding with `MAJOR`. |
| `PATCH` | `0 .. 99` | Prevents colliding with `MINOR`. |
| `BUILD` | `0 .. 999` | Prevents colliding with `PATCH`. |

### Signing Setup (Names & Locations Only — Never Commit Secrets)
- **Production CI Secrets (GitHub Repository Settings → Secrets and variables → Actions):**
  - `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`, `EXPECTED_SIGNER_SHA256`.
- **Fallback for Local / CI Verification:** Export `ALLOW_INSECURE_RELEASE_BUILD=true` to sign with `mobile-app/app/signing/debug-fallback.keystore` (never use for Play Store or public production releases).
- **In-App OTA Updater (`UpdateManager.kt`):** Downloads release APKs from GitHub Releases, caches locally to skip redundant downloads, verifies **SHA-256 digest** and **APK signing certificate** before dispatching Android's package installer via a foreground `Activity` weak reference and explicit `FileProvider` URI grant.

---

## 3. CI Pipelines & Guardrails (`.github/workflows/`)

| Workflow / Job | Trigger | What It Verifies |
|---|---|---|
| `build.yml` → `validate-android` | Push / PR to `main`, `master`, `fix/**` | `mesh-commit-guard.sh`, `mesh-commit-guard.test.sh` (6 isolation tests), `mesh-invariants.sh`, `testDebugUnitTest` + census floor (`>= .github/test-census-floor`) + 37 plan-matrix checks (`.github/plan-test-matrix.md`), `lintDebug`, `assembleDebug`, `assembleRelease`, `verifyReleaseOfflineMeshFlags`, DEX `dexdump` flag check, `verify-release-apk.test.sh`. |
| `build.yml` → `validate-backend` | Push / PR | `npm ci`, `prisma generate`, `node -c src/server.js`, `npm run lint`, `prisma validate`, `npm test`. |
| `build.yml` → `validate-web-app` | Push / PR | `npm ci`, `npm run build` (Next.js site). |
| `release.yml` → `build-and-release` | Tag `v*` / manual dispatch | Full signed release APK + SHA-256 + GitHub Release publication. |
| `validate-signing.yml` | Signing check | Validates release signing scripts/configuration. |

---

## 4. Google Maps key configuration and rotation

Each release uses one Android key. The APK contains this key, so restrict it in Google Cloud. Reserve keys stay in GitHub Actions secrets until an operator explicitly selects a replacement.

1. Open **Google Cloud Console → APIs & Services → Credentials → Create Credentials → API key**.
2. Under **Application restrictions**, select **Android apps**. Use package `com.ridervoice` and production SHA-1 `DB:30:78:C7:B5:3D:38:AE:9F:9E:76:35:03:C1:FD:8E:4D:E9:EF:EC`. Use a separate development key for debug builds.
3. Enable the following services in the project and allow them under **API restrictions**.
   - **Maps SDK for Android**
   - **Routes API**
   - **Places API (New)**
   - **Geocoding API**
4. Set the production value in the GitHub Actions repository secret `MAPS_API_KEY`. The release workflow checks that the signed manifest contains exactly this value. For local builds use the ignored `mobile-app/local.properties` file.
5. Before retiring an old key, verify the new release on a phone. Check map tiles, suggestions, reverse geocoding and a route with a meetup stop. Plan for devices still running older builds.

---

## 5. Mapbox Token Cleanup Checklist

Mapbox SDK dependencies and the Mapbox Maven repository (`api.mapbox.com`) were removed in commit `ce2c18a`. No Mapbox token is needed anywhere to build or run RiderVoice. You can safely delete:
- Any `MAPBOX_DOWNLOADS_TOKEN=...` entry in your personal `~/.gradle/gradle.properties` (Windows: `C:\Users\<you>\.gradle\gradle.properties`).
- Any `MAPBOX_DOWNLOADS_TOKEN` secret in GitHub Actions if one was previously created (current `.github/workflows/*.yml` files already have zero references to it).
- Your old Mapbox secret/public tokens in the Mapbox web dashboard.

---

## 6. OEM Battery-Killer Guidance (Keeping Background Audio Alive)

Android vendor skins (MIUI/HyperOS, One UI, ColorOS, FuntouchOS, OxygenOS, EMUI) aggressively kill background services and drop UDP multicast packets unless exempted.

### In-App Protections (Already Built In)
- Non-dismissible foreground services (`VoiceForegroundService`, `MeshForegroundService`) with `PARTIAL_WAKE_LOCK` capped at `4 hours` (`4 * 60 * 60 * 1000L`).
- `WifiManager.MulticastLock` held during active offline UDP mesh discovery/voice on port `45454`.
- `OEMBatteryWarning` (`OEMBatteryWarning.kt`) detects aggressive OEMs on Home and prompts the standard Android battery-optimization intent (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`).

### Per-Vendor User Steps

| Vendor Skin | Required Settings Path |
|---|---|
| **Xiaomi / Redmi / Poco (MIUI / HyperOS)** | Settings → Apps → Manage Apps → RiderVoice → Battery saver → **No restrictions** + enable **Autostart** + **Lock** in Recent Apps. |
| **Samsung (One UI)** | Settings → Battery → Background usage limits → add RiderVoice to **Never sleeping apps**; App info → Battery → **Unrestricted**. |
| **Oppo / Realme (ColorOS)** | Settings → Battery → App battery management → RiderVoice → **Allow background activity** & **Allow auto-launch** + **Lock** in Recents. |
| **Vivo / iQOO (Funtouch / OriginOS)** | Settings → Battery → Background power consumption → **Allow high background power consumption** + enable **Autostart**. |
| **OnePlus (OxygenOS)** | Settings → Battery → Optimize battery use → RiderVoice → **Don't optimize** + **Lock** in Recents. |
| **Huawei / Honor (EMUI / MagicOS)** | Settings → Battery → App launch → RiderVoice → **Manage manually** (enable Auto-launch, Secondary launch, Run in background). |
