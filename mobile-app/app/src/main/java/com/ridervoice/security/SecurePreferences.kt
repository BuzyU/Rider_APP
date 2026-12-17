package com.ridervoice.security

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.security.KeyStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

open class SecurePreferences internal constructor(
    private val context: Context? = null,
    encryptedPrefsFactory: ((Context) -> SharedPreferences)? = null
) {

    constructor(context: Context? = null) : this(context, null)

    private val memoryStore = mutableMapOf<String, Any?>()
    private val displayPrefs: SharedPreferences? = context?.let {
        runCatching { it.getSharedPreferences(DISPLAY_PREFS_FILE, Context.MODE_PRIVATE) }.getOrNull()
    }
    private val _keystoreRecoveryRequired: Boolean
    private val prefs: SharedPreferences?

    val keystoreRecoveryRequired: Boolean
        get() = _keystoreRecoveryRequired

    init {
        if (context == null) {
            prefs = null
            _keystoreRecoveryRequired = false
        } else {
            val resolved = createSafePreferences(
                context = context,
                factory = encryptedPrefsFactory ?: ::createEncryptedPrefs
            )
            prefs = resolved
            _keystoreRecoveryRequired = (resolved == null)
            // Seed non-sensitive display prefs for fast attachBaseContext() reads on upgrade
            syncDisplayPrefsFromPrimary()
            // Keep EmergencyNumbers cached country in sync with singleton SecurePreferences
            com.ridervoice.utils.EmergencyNumbers.updateCachedCountry(getEmergencyCountry())
        }
    }

    companion object {
        private const val TAG = "SecurePreferences"
        private const val PREFS_FILE = "secure_prefs"
        private const val LEGACY_PLAINTEXT_FALLBACK_FILE = "secure_prefs_unencrypted_fallback"
        const val DISPLAY_PREFS_FILE = "rv_display_prefs"
        const val KEY_DARK_THEME_ENABLED = "dark_theme_enabled"
        const val KEY_NETWORK_DIAGNOSTICS = "network_diagnostics_enabled"
        const val KEY_SHARE_DIAGNOSTICS_HOST_ENABLED = "share_diagnostics_host_enabled"
        const val KEY_DIAGNOSTICS_CONSENT_SHOWN = "diagnostics_consent_shown"
        const val KEY_APP_LANGUAGE = "app_language"
        const val KEY_EMERGENCY_COUNTRY = "emergency_country"
        const val KEY_HAPTIC_FEEDBACK_ENABLED = "haptic_feedback_enabled"
        const val KEY_KEEP_SCREEN_ON_DURING_RIDE = "keep_screen_on_during_ride"
        const val KEY_ANNOUNCEMENTS_ENABLED = "announcements_enabled"
        const val KEY_ANNOUNCEMENTS_VOLUME = "announcements_volume"
        const val KEY_ANNOUNCEMENTS_CAT_CONNECTION = "announcements_cat_connection"
        const val KEY_ANNOUNCEMENTS_CAT_RIDERS = "announcements_cat_riders"
        const val KEY_ANNOUNCEMENTS_CAT_NAVIGATION = "announcements_cat_navigation"
        const val KEY_ANNOUNCEMENTS_CAT_SYSTEM = "announcements_cat_system"

        /**
         * Fast, non-sensitive display preference reads safe to call in Activity.attachBaseContext()
         * and Activity.onCreate() without touching AndroidKeyStore or EncryptedSharedPreferences.
         */
        fun readAppLanguageFast(context: Context): String {
            return runCatching {
                context.getSharedPreferences(DISPLAY_PREFS_FILE, Context.MODE_PRIVATE)
                    .getString(KEY_APP_LANGUAGE, "system") ?: "system"
            }.getOrDefault("system")
        }

        fun readDarkThemeFast(context: Context): Boolean {
            return runCatching {
                context.getSharedPreferences(DISPLAY_PREFS_FILE, Context.MODE_PRIVATE)
                    .getBoolean(KEY_DARK_THEME_ENABLED, false)
            }.getOrDefault(false)
        }

        private fun createSafePreferences(
            context: Context,
            factory: (Context) -> SharedPreferences
        ): SharedPreferences? {
            // Proactively purge any legacy plaintext fallback file created by older app versions.
            purgeLegacyPlaintextFallback(context)
            return try {
                factory(context)
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to initialize EncryptedSharedPreferences. Attempting self-healing recovery: ${e.message}", e)
                try {
                    // Self-healing step 1: Delete corrupted preferences file
                    val parentDir = context.filesDir?.parentFile
                    if (parentDir != null) {
                        val prefsFile = File(parentDir, "shared_prefs/${PREFS_FILE}.xml")
                        if (prefsFile.exists()) {
                            prefsFile.delete()
                        }
                    }

                    // Self-healing step 2: Clear AndroidKeyStore master key entry if accessible
                    try {
                        val keyStore = KeyStore.getInstance("AndroidKeyStore")
                        keyStore.load(null)
                        keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                    } catch (keystoreEx: Throwable) {
                        Log.w(TAG, "Could not delete MasterKey from KeyStore: ${keystoreEx.message}")
                    }

                    factory(context)
                } catch (recoveryEx: Throwable) {
                    // Fail closed: NEVER write tokens/secrets to plaintext SharedPreferences.
                    // Keep session ephemeral in memoryStore and flag re-login/recovery.
                    Log.e(
                        TAG,
                        "EncryptedSharedPreferences recovery failed; failing closed to ephemeral in-memory session (re-login required): ${recoveryEx.message}",
                        recoveryEx
                    )
                    null
                }
            }
        }

        private fun purgeLegacyPlaintextFallback(context: Context) {
            runCatching {
                val parentDir = context.filesDir?.parentFile ?: return
                val legacyFile = File(parentDir, "shared_prefs/${LEGACY_PLAINTEXT_FALLBACK_FILE}.xml")
                if (legacyFile.exists()) {
                    legacyFile.delete()
                }
            }
        }

        private fun createEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            return EncryptedSharedPreferences.create(
                context,
                PREFS_FILE,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }
    }

    private fun syncDisplayPrefsFromPrimary() {
        val dp = displayPrefs ?: return
        runCatching {
            val editor = dp.edit()
            if (!dp.contains(KEY_APP_LANGUAGE)) {
                editor.putString(KEY_APP_LANGUAGE, getAppLanguage())
            }
            if (!dp.contains(KEY_DARK_THEME_ENABLED)) {
                editor.putBoolean(KEY_DARK_THEME_ENABLED, getBoolean(KEY_DARK_THEME_ENABLED, false))
            }
            editor.apply()
        }
    }

    private fun mirrorDisplayPreference(key: String, value: Any?) {
        val dp = displayPrefs ?: return
        when (key) {
            KEY_APP_LANGUAGE -> if (value is String) {
                runCatching { dp.edit().putString(KEY_APP_LANGUAGE, value).apply() }
            }
            KEY_DARK_THEME_ENABLED -> if (value is Boolean) {
                runCatching { dp.edit().putBoolean(KEY_DARK_THEME_ENABLED, value).apply() }
            }
        }
    }

    open fun saveToken(token: String) {
        val p = prefs ?: run { memoryStore["token"] = token; return }
        runCatching { p.edit().putString("token", token).apply() }
    }

    open fun getToken(): String? {
        val p = prefs ?: return memoryStore["token"] as? String
        return runCatching { p.getString("token", null) }.getOrNull()
    }

    open fun saveRoomName(roomName: String) {
        val p = prefs ?: run { memoryStore["last_room"] = roomName; return }
        runCatching { p.edit().putString("last_room", roomName).apply() }
    }

    open fun getLastRoomName(): String? {
        val p = prefs ?: return memoryStore["last_room"] as? String
        return runCatching { p.getString("last_room", null) }.getOrNull()
    }

    open fun clear() {
        val lang = getAppLanguage()
        val darkTheme = getBoolean("dark_theme_enabled", false)
        val deviceConfigured = isDeviceConfigured()
        val deviceName = getDeviceName()
        val emergencyCountry = getEmergencyCountry()
        val hapticEnabled = isHapticFeedbackEnabled()
        val keepScreenOn = isKeepScreenOnDuringRide()
        val annEnabled = isAnnouncementsEnabled()
        val annVolume = getAnnouncementVolume()
        val annCatConn = isAnnouncementCategoryEnabled(KEY_ANNOUNCEMENTS_CAT_CONNECTION)
        val annCatRiders = isAnnouncementCategoryEnabled(KEY_ANNOUNCEMENTS_CAT_RIDERS)
        val annCatNav = isAnnouncementCategoryEnabled(KEY_ANNOUNCEMENTS_CAT_NAVIGATION)
        val annCatSys = isAnnouncementCategoryEnabled(KEY_ANNOUNCEMENTS_CAT_SYSTEM)
        val p = prefs ?: run {
            memoryStore.clear()
            memoryStore[KEY_APP_LANGUAGE] = lang
            memoryStore["dark_theme_enabled"] = darkTheme
            memoryStore["device_configured"] = deviceConfigured
            if (deviceName != null) memoryStore["device_name"] = deviceName
            memoryStore[KEY_HAPTIC_FEEDBACK_ENABLED] = hapticEnabled
            memoryStore[KEY_KEEP_SCREEN_ON_DURING_RIDE] = keepScreenOn
            memoryStore[KEY_ANNOUNCEMENTS_ENABLED] = annEnabled
            memoryStore[KEY_ANNOUNCEMENTS_VOLUME] = annVolume
            memoryStore[KEY_ANNOUNCEMENTS_CAT_CONNECTION] = annCatConn
            memoryStore[KEY_ANNOUNCEMENTS_CAT_RIDERS] = annCatRiders
            memoryStore[KEY_ANNOUNCEMENTS_CAT_NAVIGATION] = annCatNav
            memoryStore[KEY_ANNOUNCEMENTS_CAT_SYSTEM] = annCatSys
            if (emergencyCountry != null) memoryStore[KEY_EMERGENCY_COUNTRY] = emergencyCountry
            _networkDiagnosticsEnabled.value = isNetworkDiagnosticsEnabled()
            _shareDiagnosticsWhenHostEnabled.value = isShareDiagnosticsWhenHostEnabled()
            _appLanguage.value = getAppLanguage()
            com.ridervoice.utils.EmergencyNumbers.updateCachedCountry(emergencyCountry)
            mirrorDisplayPreference(KEY_APP_LANGUAGE, lang)
            mirrorDisplayPreference(KEY_DARK_THEME_ENABLED, darkTheme)
            return
        }
        runCatching {
            val editor = p.edit().clear()
                .putString(KEY_APP_LANGUAGE, lang)
                .putBoolean("dark_theme_enabled", darkTheme)
                .putBoolean("device_configured", deviceConfigured)
                .putBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, hapticEnabled)
                .putBoolean(KEY_KEEP_SCREEN_ON_DURING_RIDE, keepScreenOn)
                .putBoolean(KEY_ANNOUNCEMENTS_ENABLED, annEnabled)
                .putFloat(KEY_ANNOUNCEMENTS_VOLUME, annVolume)
                .putBoolean(KEY_ANNOUNCEMENTS_CAT_CONNECTION, annCatConn)
                .putBoolean(KEY_ANNOUNCEMENTS_CAT_RIDERS, annCatRiders)
                .putBoolean(KEY_ANNOUNCEMENTS_CAT_NAVIGATION, annCatNav)
                .putBoolean(KEY_ANNOUNCEMENTS_CAT_SYSTEM, annCatSys)
            if (deviceName != null) editor.putString("device_name", deviceName)
            if (emergencyCountry != null) editor.putString(KEY_EMERGENCY_COUNTRY, emergencyCountry)
            editor.apply()
        }
        _networkDiagnosticsEnabled.value = isNetworkDiagnosticsEnabled()
        _shareDiagnosticsWhenHostEnabled.value = isShareDiagnosticsWhenHostEnabled()
        _appLanguage.value = getAppLanguage()
        com.ridervoice.utils.EmergencyNumbers.updateCachedCountry(emergencyCountry)
        mirrorDisplayPreference(KEY_APP_LANGUAGE, lang)
        mirrorDisplayPreference(KEY_DARK_THEME_ENABLED, darkTheme)
    }

    open fun saveEmergencyCountry(countryIso: String?) {
        val sanitized = countryIso?.takeIf { it.isNotBlank() }?.trim()?.uppercase()
        com.ridervoice.utils.EmergencyNumbers.updateCachedCountry(sanitized)
        val p = prefs ?: run {
            if (sanitized == null) memoryStore.remove(KEY_EMERGENCY_COUNTRY)
            else memoryStore[KEY_EMERGENCY_COUNTRY] = sanitized
            return
        }
        runCatching {
            if (sanitized == null) {
                p.edit().remove(KEY_EMERGENCY_COUNTRY).apply()
            } else {
                p.edit().putString(KEY_EMERGENCY_COUNTRY, sanitized).apply()
            }
        }
    }

    open fun getEmergencyCountry(): String? {
        val p = prefs ?: return memoryStore[KEY_EMERGENCY_COUNTRY] as? String
        return runCatching { p.getString(KEY_EMERGENCY_COUNTRY, null) }.getOrNull()
    }

    open fun saveAppLanguage(lang: String) {
        val sanitized = when (lang.lowercase()) {
            "en", "hi", "mr" -> lang.lowercase()
            else -> "system"
        }
        saveString(KEY_APP_LANGUAGE, sanitized)
        _appLanguage.value = sanitized
    }

    open fun getAppLanguage(): String {
        return getString(KEY_APP_LANGUAGE, "system")
    }

    open fun saveDeviceConfigured(configured: Boolean) {
        saveBoolean("device_configured", configured)
    }

    open fun isDeviceConfigured(): Boolean {
        return getBoolean("device_configured", false)
    }

    open fun saveDeviceName(name: String) {
        saveString("device_name", name)
    }

    open fun getDeviceName(): String? {
        val p = prefs ?: return memoryStore["device_name"] as? String
        return runCatching { p.getString("device_name", null) }.getOrNull()
    }

    open fun saveString(key: String, value: String) {
        mirrorDisplayPreference(key, value)
        val p = prefs ?: run { memoryStore[key] = value; return }
        runCatching { p.edit().putString(key, value).apply() }
    }

    open fun getString(key: String, defaultValue: String): String {
        val p = prefs ?: return (memoryStore[key] as? String) ?: defaultValue
        return runCatching { p.getString(key, defaultValue) ?: defaultValue }.getOrDefault(defaultValue)
    }

    open fun saveBoolean(key: String, value: Boolean) {
        mirrorDisplayPreference(key, value)
        val p = prefs ?: run { memoryStore[key] = value; return }
        runCatching { p.edit().putBoolean(key, value).apply() }
    }

    open fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        val p = prefs ?: return (memoryStore[key] as? Boolean) ?: defaultValue
        return runCatching { p.getBoolean(key, defaultValue) }.getOrDefault(defaultValue)
    }

    open fun saveFloat(key: String, value: Float) {
        val p = prefs ?: run { memoryStore[key] = value; return }
        runCatching { p.edit().putFloat(key, value).apply() }
    }

    open fun getFloat(key: String, defaultValue: Float): Float {
        val p = prefs ?: return (memoryStore[key] as? Float) ?: defaultValue
        return runCatching { p.getFloat(key, defaultValue) }.getOrDefault(defaultValue)
    }

    open fun saveActiveRide(roomName: String, isHost: Boolean, lkRoomName: String? = null) {
        saveString("active_ride_room", roomName)
        saveBoolean("active_ride_is_host", isHost)
        if (lkRoomName != null) {
            saveString("active_ride_lk_room", lkRoomName)
        } else {
            val p = prefs ?: run { memoryStore.remove("active_ride_lk_room"); return }
            runCatching { p.edit().remove("active_ride_lk_room").apply() }
        }
    }

    open fun getActiveRideRoom(): String? {
        val p = prefs ?: return memoryStore["active_ride_room"] as? String
        return runCatching { p.getString("active_ride_room", null) }.getOrNull()
    }

    open fun getActiveRideLkRoom(): String? {
        val p = prefs ?: return memoryStore["active_ride_lk_room"] as? String
        return runCatching { p.getString("active_ride_lk_room", null) }.getOrNull()
    }

    open fun isActiveRideHost(): Boolean {
        return getBoolean("active_ride_is_host", false)
    }

    open fun clearActiveRide() {
        val keys = listOf(
            "active_ride_room",
            "active_ride_display_name",
            "active_ride_is_host",
            "active_ride_lk_room",
            "active_ride_phase",
            "active_ride_host_user_id",
            "active_ride_mesh_present",
            "active_ride_mesh_enabled",
            "active_ride_mesh_auto",
            "active_ride_mesh_warm",
            "active_ride_mesh_opt_out",
            "active_ride_mesh_completed",
            "active_ride_mesh_status",
            "active_ride_mesh_link_level",
            "active_ride_mesh_wifi_aware",
            "active_ride_mesh_ble_chain"
        )
        val p = prefs ?: run {
            keys.forEach { memoryStore.remove(it) }
            return
        }
        runCatching {
            val editor = p.edit()
            keys.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    private val _networkDiagnosticsEnabled = MutableStateFlow(isNetworkDiagnosticsEnabled())
    val networkDiagnosticsEnabled: StateFlow<Boolean> = _networkDiagnosticsEnabled.asStateFlow()

    private val _shareDiagnosticsWhenHostEnabled = MutableStateFlow(isShareDiagnosticsWhenHostEnabled())
    val shareDiagnosticsWhenHostEnabled: StateFlow<Boolean> = _shareDiagnosticsWhenHostEnabled.asStateFlow()

    private val _appLanguage = MutableStateFlow(getAppLanguage())
    val appLanguage: StateFlow<String> = _appLanguage.asStateFlow()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_NETWORK_DIAGNOSTICS) {
            _networkDiagnosticsEnabled.value = isNetworkDiagnosticsEnabled()
        }
        if (key == KEY_SHARE_DIAGNOSTICS_HOST_ENABLED) {
            _shareDiagnosticsWhenHostEnabled.value = isShareDiagnosticsWhenHostEnabled()
        }
        if (key == KEY_APP_LANGUAGE) {
            _appLanguage.value = getAppLanguage()
        }
    }

    init {
        try {
            prefs?.registerOnSharedPreferenceChangeListener(prefListener)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register OnSharedPreferenceChangeListener: ${e.message}")
        }
    }

    fun isNetworkDiagnosticsEnabled(): Boolean {
        return getBoolean(KEY_NETWORK_DIAGNOSTICS, false)
    }

    fun setNetworkDiagnosticsEnabled(enabled: Boolean) {
        saveBoolean(KEY_NETWORK_DIAGNOSTICS, enabled)
        _networkDiagnosticsEnabled.value = enabled
    }

    fun isShareDiagnosticsWhenHostEnabled(): Boolean {
        return getBoolean(KEY_SHARE_DIAGNOSTICS_HOST_ENABLED, true)
    }

    fun setShareDiagnosticsWhenHostEnabled(enabled: Boolean) {
        saveBoolean(KEY_SHARE_DIAGNOSTICS_HOST_ENABLED, enabled)
        _shareDiagnosticsWhenHostEnabled.value = enabled
    }

    fun isDiagnosticsConsentShown(): Boolean {
        return getBoolean(KEY_DIAGNOSTICS_CONSENT_SHOWN, false)
    }

    fun setDiagnosticsConsentShown(shown: Boolean) {
        saveBoolean(KEY_DIAGNOSTICS_CONSENT_SHOWN, shown)
    }

    fun isHapticFeedbackEnabled(): Boolean {
        return prefs?.getBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, true)
            ?: displayPrefs?.getBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, true)
            ?: getBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, true)
    }

    fun setHapticFeedbackEnabled(enabled: Boolean) {
        saveBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, enabled)
        runCatching { displayPrefs?.edit()?.putBoolean(KEY_HAPTIC_FEEDBACK_ENABLED, enabled)?.apply() }
    }

    fun isKeepScreenOnDuringRide(): Boolean {
        return prefs?.getBoolean(KEY_KEEP_SCREEN_ON_DURING_RIDE, true)
            ?: displayPrefs?.getBoolean(KEY_KEEP_SCREEN_ON_DURING_RIDE, true)
            ?: getBoolean(KEY_KEEP_SCREEN_ON_DURING_RIDE, true)
    }

    fun setKeepScreenOnDuringRide(enabled: Boolean) {
        saveBoolean(KEY_KEEP_SCREEN_ON_DURING_RIDE, enabled)
        runCatching { displayPrefs?.edit()?.putBoolean(KEY_KEEP_SCREEN_ON_DURING_RIDE, enabled)?.apply() }
    }

    open fun isAnnouncementsEnabled(): Boolean =
        getBoolean(KEY_ANNOUNCEMENTS_ENABLED, true)

    open fun setAnnouncementsEnabled(enabled: Boolean) {
        saveBoolean(KEY_ANNOUNCEMENTS_ENABLED, enabled)
    }

    open fun getAnnouncementVolume(): Float =
        getFloat(KEY_ANNOUNCEMENTS_VOLUME, 0.85f).coerceIn(0.2f, 1.0f)

    open fun setAnnouncementVolume(volume: Float) {
        saveFloat(KEY_ANNOUNCEMENTS_VOLUME, volume.coerceIn(0.2f, 1.0f))
    }

    open fun isAnnouncementCategoryEnabled(categoryKey: String): Boolean =
        getBoolean(categoryKey, true)

    open fun setAnnouncementCategoryEnabled(categoryKey: String, enabled: Boolean) {
        saveBoolean(categoryKey, enabled)
    }

    open fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs?.registerOnSharedPreferenceChangeListener(listener)
    }

    open fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs?.unregisterOnSharedPreferenceChangeListener(listener)
    }
}
