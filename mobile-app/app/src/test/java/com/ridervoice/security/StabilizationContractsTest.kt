package com.ridervoice.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Iteration 5A stabilization & security contract tests:
 * 1. SecurePreferences.clear() preserves dark_theme_enabled, device_configured, device_name,
 *    app_language, ergonomics, emergency country, and announcement preferences per SETTINGS_CONTRACT.md,
 *    while clearing session/auth tokens and active ride state.
 * 2. mobile-app/app/build.gradle must not contain a hardcoded Google Maps API key literal.
 */
class StabilizationContractsTest {

    @Test
    fun securePreferencesClear_preservesContractKeysAndWipesSessionTokens() {
        val prefs = SecurePreferences(context = null)
        prefs.saveToken("secret-jwt-123")
        prefs.saveActiveRide("room-1", isHost = true, lkRoomName = "rv_room-1")
        prefs.saveBoolean("dark_theme_enabled", true)
        prefs.saveDeviceConfigured(true)
        prefs.saveDeviceName("Cardo Packtalk")
        prefs.saveAppLanguage("mr")
        prefs.saveEmergencyCountry("IN")
        prefs.setAnnouncementVolume(0.50f)

        prefs.clear()

        // Session keys must be wiped
        assertNull(prefs.getToken())
        assertNull(prefs.getActiveRideRoom())
        assertNull(prefs.getActiveRideLkRoom())

        // Device/UI preferences must survive logout per SETTINGS_CONTRACT.md
        assertTrue("dark_theme_enabled must survive logout", prefs.getBoolean("dark_theme_enabled", false))
        assertTrue("device_configured must survive logout", prefs.isDeviceConfigured())
        assertEquals("Cardo Packtalk", prefs.getDeviceName())
        assertEquals("mr", prefs.getAppLanguage())
        assertEquals("IN", prefs.getEmergencyCountry())
        assertEquals(0.50f, prefs.getAnnouncementVolume(), 0.001f)
    }

    @Test
    fun buildGradle_containsNoHardcodedGoogleApiKey() {
        val candidates = listOf(
            File("build.gradle"),
            File("app/build.gradle"),
            File("mobile-app/app/build.gradle")
        )
        val gradleFile = candidates.firstOrNull { it.exists() }
        assertTrue("Expected app/build.gradle to exist", gradleFile != null)
        val content = gradleFile!!.readText()
        assertFalse(
            "Hardcoded Google API key literal (AIza...) must never be committed in build.gradle",
            Regex("AIza[0-9A-Za-z_\\-]{20,}").containsMatchIn(content)
        )
    }
}
