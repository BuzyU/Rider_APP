package com.ridervoice.ui.screens

import android.app.Application
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ridervoice.announcements.AnnouncementChime
import com.ridervoice.announcements.AnnouncementCueSink
import com.ridervoice.announcements.AnnouncementEvent
import com.ridervoice.announcements.VoiceAnnouncementManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.ui.theme.RiderVoiceTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp", application = Application::class)
class EmergencyAlertIncomingTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun isIncomingMode_defaultsIncomingWhenSenderOrAlertIdPresent_andHonorsExplicitMode() {
        val incomingExplicit = Intent().putExtra(EmergencyAlertActivity.EXTRA_MODE, EmergencyAlertActivity.MODE_INCOMING)
        assertTrue(EmergencyAlertActivity.isIncomingMode(incomingExplicit))

        val incomingBySender = Intent().putExtra(EmergencyAlertActivity.EXTRA_SENDER_CALLSIGN, "Alex")
        assertTrue(EmergencyAlertActivity.isIncomingMode(incomingBySender))

        val incomingByAlertId = Intent().putExtra(EmergencyAlertActivity.EXTRA_ALERT_ID, "alert-123")
        assertTrue(EmergencyAlertActivity.isIncomingMode(incomingByAlertId))

        val outgoingExplicit = Intent()
            .putExtra(EmergencyAlertActivity.EXTRA_MODE, EmergencyAlertActivity.MODE_OUTGOING)
            .putExtra(EmergencyAlertActivity.EXTRA_SENDER_CALLSIGN, "Self")
        assertFalse(EmergencyAlertActivity.isIncomingMode(outgoingExplicit))

        val empty = Intent()
        assertFalse(EmergencyAlertActivity.isIncomingMode(empty))
    }

    @Test
    fun parseCoordinateExtra_handlesStringAndDoubleAndRejectsInvalid() {
        val stringIntent = Intent()
            .putExtra(EmergencyAlertActivity.EXTRA_LAT, "18.52040")
            .putExtra(EmergencyAlertActivity.EXTRA_LNG, "73.85670")
        assertEquals(18.52040, EmergencyAlertActivity.parseCoordinateExtra(stringIntent, EmergencyAlertActivity.EXTRA_LAT)!!, 0.00001)
        assertEquals(73.85670, EmergencyAlertActivity.parseCoordinateExtra(stringIntent, EmergencyAlertActivity.EXTRA_LNG)!!, 0.00001)

        val doubleIntent = Intent()
            .putExtra(EmergencyAlertActivity.EXTRA_LAT, 18.52)
            .putExtra(EmergencyAlertActivity.EXTRA_LNG, 73.85)
        assertEquals(18.52, EmergencyAlertActivity.parseCoordinateExtra(doubleIntent, EmergencyAlertActivity.EXTRA_LAT)!!, 0.00001)
        assertEquals(73.85, EmergencyAlertActivity.parseCoordinateExtra(doubleIntent, EmergencyAlertActivity.EXTRA_LNG)!!, 0.00001)

        val invalidIntent = Intent().putExtra(EmergencyAlertActivity.EXTRA_LAT, "not-a-number")
        assertEquals(null, EmergencyAlertActivity.parseCoordinateExtra(invalidIntent, EmergencyAlertActivity.EXTRA_LAT))
    }

    @Test
    fun incomingEmergencyAlertContent_rendersSenderAndCoordinates_neverAutoDispatchesAfter20s() {
        composeRule.mainClock.autoAdvance = false
        var navigatedTo: Pair<Double, Double>? = null
        var dismissed = false

        composeRule.setContent {
            RiderVoiceTheme {
                IncomingEmergencyAlertContent(
                    senderCallsign = "Alex",
                    alertType = "EMERGENCY SOS",
                    roomName = "Ghat Run",
                    lat = 18.52,
                    lng = 73.85,
                    emergencyNumber = "112",
                    onNavigateToRider = { lat, lng -> navigatedTo = lat to lng },
                    onCallEmergency = {},
                    onAcknowledgeDismiss = { dismissed = true }
                )
            }
        }
        composeRule.waitForIdle()

        // Sender callsign and GPS coordinates are displayed
        composeRule.onNodeWithText("Alex needs help!").assertIsDisplayed()
        composeRule.onNodeWithText("18.52000", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("73.85000", substring = true).assertIsDisplayed()

        // No outgoing auto-dispatch countdown exists
        composeRule.onNodeWithText("AUTO-DISPATCH", substring = true, ignoreCase = true).assertDoesNotExist()

        // Advance virtual clock by 20 seconds — remains read-only viewer
        repeat(20) {
            composeRule.mainClock.advanceTimeBy(1_000L)
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("Alex needs help!").assertIsDisplayed()

        // Navigate button triggers map navigation with exact coordinates
        composeRule.onNodeWithText("NAVIGATE TO ALEX", ignoreCase = true).performClick()
        composeRule.waitForIdle()
        assertEquals(18.52 to 73.85, navigatedTo)

        // Acknowledge/Dismiss button dismisses alert
        composeRule.onNodeWithText("Acknowledge / Dismiss", ignoreCase = true).performClick()
        composeRule.waitForIdle()
        assertTrue(dismissed)
    }

    @Test
    fun voiceAnnouncementManager_p0SosBypassesDeafened_whileNonSosIsSuppressed() {
        val prefs = SecurePreferences(context = null)
        prefs.saveAppLanguage("en")
        val played = mutableListOf<Pair<Int, String>>()
        val fakeSink = object : AnnouncementCueSink {
            override fun playAnnouncement(
                priority: Int,
                chime: AnnouncementChime,
                spokenText: String,
                fallbackEnglishText: String,
                isDeafened: Boolean
            ) {
                played.add(priority to spokenText)
            }
        }
        val mgr = VoiceAnnouncementManager(fakeSink, prefs, clock = { 10_000L })

        assertFalse(mgr.announce(AnnouncementEvent.ConnectionLost, isDeafened = true))
        assertEquals(0, played.size)

        assertTrue(mgr.announce(AnnouncementEvent.SosReceived("Alex"), isDeafened = true))
        assertEquals(1, played.size)
        assertEquals(0, played[0].first)
        assertTrue(played[0].second.contains("Alex"))
    }
}
