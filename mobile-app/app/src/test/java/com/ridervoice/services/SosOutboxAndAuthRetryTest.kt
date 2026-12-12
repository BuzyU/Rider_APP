package com.ridervoice.services

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.ridervoice.di.AppModule
import com.ridervoice.ui.screens.SosScreen
import com.ridervoice.ui.theme.RiderVoiceTheme
import com.ridervoice.ui.viewmodels.SosState
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w411dp-h891dp", application = Application::class)
class SosOutboxAndAuthRetryTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun sosDeliveryPolicy_retriesOn401And408_dropsNonRetryable4xx() {
        assertEquals(SosOutcome.RETRY, SosDeliveryPolicy.classify(401))
        assertEquals(SosOutcome.RETRY, SosDeliveryPolicy.classify(408))
        assertEquals(SosOutcome.RETRY, SosDeliveryPolicy.classify(429))
        assertEquals(SosOutcome.RETRY, SosDeliveryPolicy.classify(503))
        assertEquals(SosOutcome.RETRY, SosDeliveryPolicy.classify(null))
        assertEquals(SosOutcome.DROP, SosDeliveryPolicy.classify(400))
        assertEquals(SosOutcome.DROP, SosDeliveryPolicy.classify(403))
        assertEquals(SosOutcome.DROP, SosDeliveryPolicy.classify(410))
        assertEquals(SosOutcome.DELIVERED, SosDeliveryPolicy.classify(200, delivered = true))
    }

    @Test
    fun okHttpAuthenticator_refreshesOnceOn401_andStopsOnSecond401() {
        var refreshCalls = 0
        val authenticator = AppModule.createTokenRefreshAuthenticator { _ ->
            refreshCalls++
            "fresh-token-$refreshCalls"
        }

        val originalReq = Request.Builder()
            .url("https://api.example.com/api/emergency/alert")
            .header("Authorization", "Bearer expired-token")
            .build()

        val first401 = Response.Builder()
            .request(originalReq)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .build()

        val retriedReq = authenticator.authenticate(null, first401)
        assertNotNull("First 401 should produce a retried request", retriedReq)
        assertEquals("Bearer fresh-token-1", retriedReq!!.header("Authorization"))
        assertEquals(1, refreshCalls)

        // Second 401 in the same chain (priorResponse != null) must abort to avoid infinite loop
        val second401 = Response.Builder()
            .request(retriedReq)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .priorResponse(first401)
            .build()

        val secondRetry = authenticator.authenticate(null, second401)
        assertNull("Second 401 must return null to stop infinite retry loop", secondRetry)
        assertEquals(1, refreshCalls)
    }

    @Test
    fun sosScreen_sentState_keepsDisarmButtonVisibleAndClickable() {
        var disarmed = false
        composeRule.setContent {
            RiderVoiceTheme {
                SosScreen(
                    state = SosState.Sent(alertId = "alert-1", recipientsCount = 3),
                    onCancelClick = { disarmed = true },
                    onSend = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("I'm safe now", substring = true, ignoreCase = true)
            .assertIsDisplayed()
            .performClick()
        composeRule.waitForIdle()

        assertTrue("Disarm button click must fire callback", disarmed)
    }
}
