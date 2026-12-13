# RiderVoice Settings & Preferences Contract

> Verified against commit `f2a169e` (2026-12-02).
> **Storage Backend:** `SecurePreferences` (`mobile-app/app/src/main/java/com/ridervoice/security/SecurePreferences.kt`) backed by `EncryptedSharedPreferences` (`AES256_SIV` keys / `AES256_GCM` values, file `secure_prefs`) with fail-closed ephemeral in-memory recovery (setting `keystoreRecoveryRequired = true` instead of downgrading to plaintext disk storage) plus a separate non-sensitive display mirror (`rv_display_prefs`) for early-boot theme/language reads.
> **Decorative Settings Audit:** **0 decorative settings remain.** Dead `autoHudMode` and `gloveMode` toggles were removed in commit `494d04e`; every user-facing setting below is actively read by production code.

---

## 1. User-Configurable Settings (`SecurePreferences`)

| Preference Key | Type | Default | Readers (Source Files) | UI Location | Survives `clear()` (Logout)? |
|---|---|---|---|---|---|
| `app_language` | `String` (`"system"`, `"en"`, `"hi"`, `"mr"`) | `"system"` | `LocaleHelper.kt`, `MainActivity.kt`, `VoiceAnnouncementManager.kt`, `AndroidMeshAudioCuePlayer.kt`, `SettingsViewModel.kt` | Settings → Language | **Yes** |
| `dark_theme_enabled` | `Boolean` | `false` | `MainActivity.kt`, `EmergencyAlertActivity.kt`, `RideInviteActivity.kt`, `SettingsViewModel.kt` | Settings → Appearance | **Yes** |
| `haptic_feedback_enabled` | `Boolean` | `true` | `SettingsViewModel.kt`, Compose haptic controls | Settings → Ride Ergonomics | **Yes** |
| `keep_screen_on_during_ride` | `Boolean` | `true` | `SettingsViewModel.kt`, active ride HUD (`KeepScreenOn`) | Settings → Ride Ergonomics | **Yes** |
| `emergency_country` | `String?` (ISO-2 uppercase) | `null` (locale fallback) | `EmergencyNumbers.kt`, `SosScreen.kt`, `SettingsViewModel.kt` | Settings → Safety / SOS | **Yes** |
| `device_configured` | `Boolean` | `false` | `HomeViewModel.kt`, `DeviceSetupViewModel.kt`, `SecurePreferences.kt` | Device Setup flow | **Yes** |
| `device_name` | `String?` | `null` | `DeviceSetupViewModel.kt`, `HomeViewModel.kt`, `SecurePreferences.kt` | Device Setup flow | **Yes** |
| `announcements_enabled` | `Boolean` | `true` | `VoiceAnnouncementManager.kt`, `SettingsViewModel.kt` | Settings → Voice Announcements | **Yes** |
| `announcements_volume` | `Float` (`0.2f..1.0f`) | `0.85f` | `AndroidMeshAudioCuePlayer.kt`, `SettingsViewModel.kt` | Settings → Voice Announcements | **Yes** |
| `announcements_cat_connection` | `Boolean` | `true` | `VoiceAnnouncementManager.kt`, `SettingsViewModel.kt` | Settings → Voice Announcements | **Yes** |
| `announcements_cat_riders` | `Boolean` | `true` | `VoiceAnnouncementManager.kt`, `SettingsViewModel.kt` | Settings → Voice Announcements | **Yes** |
| `announcements_cat_navigation` | `Boolean` | `true` | `VoiceAnnouncementManager.kt`, `SettingsViewModel.kt` | Settings → Voice Announcements | **Yes** |
| `announcements_cat_system` | `Boolean` | `true` | `VoiceAnnouncementManager.kt`, `SettingsViewModel.kt` | Settings → Voice Announcements | **Yes** |
| `settings_open_mic` | `Boolean` | `true` | `AudioSettingsApplier.kt`, `RoomViewModel.kt`, `MeshModule.kt`, `SettingsViewModel.kt` | Settings → Audio / Room | **No** (cleared on logout) |
| `settings_vox_sensitivity` | `String` (`"Low"`/`"Medium"`/`"High"`) | `"Medium"` | `AudioSettingsApplier.kt`, `RoomViewModel.kt`, `SettingsViewModel.kt` | Settings → Audio | **No** |
| `settings_noise_cancellation` | `Boolean` | `true` | `AudioSettingsApplier.kt`, `RoomViewModel.kt`, `SettingsViewModel.kt` | Settings → Audio | **No** |
| `settings_hardware_ptt` | `Boolean` | `true` | `AudioSettingsApplier.kt`, `RoomViewModel.kt` (gates `HardwarePTTManager`), `SettingsViewModel.kt` | Settings → Audio | **No** |
| `settings_hybrid_vox` | `Boolean` | `true` | `AudioSettingsApplier.kt`, `VoxEngine.kt`, `RoomViewModel.kt`, `SettingsViewModel.kt` | Settings → Audio | **No** |
| `network_diagnostics_enabled` | `Boolean` | `false` | `SettingsViewModel.kt`, `VoiceForegroundService.kt`, `DiagnosticsManager` | Settings → Diagnostics | **No** |
| `share_diagnostics_host_enabled` | `Boolean` | `true` | `SettingsViewModel.kt`, `HostSetupViewModel.kt` | Settings → Diagnostics | **No** |
| `diagnostics_consent_shown` | `Boolean` | `false` | `SettingsViewModel.kt` | Diagnostics consent prompt | **No** |
| `has_seen_diag_disclosure` | `Boolean` | `false` | `SettingsViewModel.kt` | Diagnostics consent dialog | **No** |

---

## 2. Offline Mesh Runtime Settings (`MeshRuntimeSettings.kt`)

| Preference Key | Type | Default | Readers | UI Location | Survives `clear()`? |
|---|---|---|---|---|---|
| `offline_mesh_enabled` | `Boolean` | `true` | `MeshRuntimeSettings.kt`, `MeshSettingsViewModel.kt` | Settings → Offline Intercom | Separate mesh prefs (not cleared by auth `clear()`) |
| `auto_fallback_enabled` | `Boolean` | `true` | `MeshRuntimeSettings.kt`, `MeshSettingsViewModel.kt` | Settings → Offline Intercom | Separate mesh prefs |
| `warm_standby_enabled` | `Boolean` | `true` | `MeshRuntimeSettings.kt`, `MeshSettingsViewModel.kt` | Settings → Offline Intercom | Separate mesh prefs |
| `display_name` | `String` | Fallback `"Rider"` | `MeshModule.kt`, `MeshIdentityRepository.kt` | Offline Mesh Lobby / Profile | Separate mesh prefs |

---

## 3. Session, Auth & Active-Ride Ephemeral Keys (Cleared on Logout / Ride End)

All keys below are internal state in `SecurePreferences` (no direct Settings toggle) and are wiped on `SecurePreferences.clear()` (logout) or `clearActiveRide()` (ride end):
- **Auth & Last Room:** `token`, `last_room`, `installed_version_name`.
- **Active Ride State (`ActiveRideRepository.kt`):** `active_ride_room`, `active_ride_display_name`, `active_ride_is_host`, `active_ride_lk_room`, `active_ride_phase`, `active_ride_host_user_id`, `active_ride_route_json`, `active_ride_convoy_members_json`, `active_ride_offline_backup_code`, `active_ride_mesh_present`, `active_ride_mesh_enabled`, `active_ride_mesh_auto`, `active_ride_mesh_warm`, `active_ride_mesh_opt_out`, `active_ride_mesh_completed`, `active_ride_mesh_status`, `active_ride_mesh_link_level`, `active_ride_mesh_wifi_aware`, `active_ride_mesh_ble_chain`.
- **Recent Convoy Rejoin Metadata:** `recent_convoy_room_id`, `recent_convoy_display_name`, `recent_convoy_join_code`, `recent_convoy_is_host`, `recent_convoy_phase`.

---

## 4. Language Handling (`en` / `hi` / `mr`)

- `SecurePreferences.saveAppLanguage(lang)` accepts `"en"`, `"hi"`, `"mr"`, or `"system"`.
- Both Compose UI (`LocaleHelper.kt`) and on-device spoken announcements (`VoiceAnnouncementManager.kt` + `AndroidMeshAudioCuePlayer.kt`) resolve language strictly from `SecurePreferences.getAppLanguage()` rather than blindly using `Locale.getDefault()`. When `"system"`, `AnnouncementPhrases.normalizeLang()` inspects the OS language (`hi` → Hindi, `mr` → Marathi, otherwise English).
- Logout survival of all device/announcement/UI keys is verified by `StabilizationContractsTest.kt`.
