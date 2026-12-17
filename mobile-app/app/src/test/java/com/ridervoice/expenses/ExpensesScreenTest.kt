package com.ridervoice.expenses

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.ridervoice.data.local.entities.RideSessionEntity
import com.ridervoice.ui.screens.expenses.ExpensesContent
import com.ridervoice.ui.screens.expenses.summary
import com.ridervoice.ui.theme.RiderVoiceTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-w411dp-h891dp", application = Application::class)
class ExpensesScreenTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    @Test fun storageIsAccountScopedAndRestoresHistory() {
        val trip = Trip("Rides", listOf("Me", "Lee"), listOf(
            Expense("Fuel", 0, 999, mapOf(0 to 500L, 1 to 499L), SplitMode.EQUAL),
            Repayment(1, 0, 100)
        ))
        val store = TripStore(folder.root, "account-one")
        assertTrue(store.read().isEmpty())
        store.write(listOf(trip))
        assertEquals(listOf(trip), TripStore(folder.root, "account-one").read())
        assertTrue(TripStore(folder.root, "account-two").read().isEmpty())
        val summary = summary(ApplicationProvider.getApplicationContext(), trip)
        assertTrue(summary.contains("Lee → Me"))
        assertTrue(summary.contains(rupees(399)))
        store.write(emptyList())
        assertTrue(store.read().isEmpty())
    }

    private fun click(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    private fun enter(label: String, text: String) {
        compose.onNode(hasSetTextAction() and hasText(label)).performScrollTo().performTextReplacement(text)
    }

    @Test fun sharedGroupShowsMyBalanceAndRefreshesWithoutEditControls() {
        val group = Trip("Coast", listOf("@ana", "@sam"),
            listOf(Expense("Fuel", 0, 20000, mapOf(0 to 10000L, 1 to 10000L), SplitMode.EQUAL)),
            viewer = 1, sender = "@ana")
        var shared by mutableStateOf(listOf(group))
        compose.setContent {
            RiderVoiceTheme {
                ExpensesContent(emptyList(), "@sam", emptyList(), false, {}, shared = shared) { _, _ -> fail() }
            }
        }
        click("Coast")
        compose.onNodeWithText("You owe " + rupees(10000)).assertExists()
        compose.onNodeWithText("Add expense").assertDoesNotExist()
        compose.onNodeWithText("Record payment").assertDoesNotExist()
        compose.runOnIdle { shared = listOf(group.repay(group.transfers.single(), 3000)) }
        compose.onNodeWithText("You owe " + rupees(7000)).assertExists()
        compose.runOnIdle { shared = emptyList() }
        compose.onNodeWithText("New group").assertExists()
    }

    @Test fun selectsAnAccountByHandleWithoutInferringLinksForTypedNames() {
        var saved: Trip? = null
        compose.setContent {
            RiderVoiceTheme {
                ExpensesContent(emptyList(), "@ana", listOf("@sam"), false, {},
                    friends = mapOf("@sam" to "uid-sam")) { trips, _ -> saved = trips.single() }
            }
        }
        click("New group")
        enter(ApplicationProvider.getApplicationContext<Application>().getString(com.ridervoice.R.string.split_group), "Pune")
        click("@sam")
        enter("Rider name", "Dan")
        click("Create group")
        compose.runOnIdle {
            assertEquals(listOf("", "uid-sam", ""), saved?.memberIds)
            assertEquals(listOf("@ana", "@sam", "Dan"), saved?.riders)
        }
    }

    @Test fun previousRidePrefillsGroupAndRetainsLink() {
        val ride = RideSessionEntity(id = "ride-1", roomName = "Coastal Run", startTime = 1L, endTime = 2L)
        var trips by mutableStateOf(emptyList<Trip>())
        var replayId: String? = null
        compose.setContent {
            RiderVoiceTheme {
                ExpensesContent(trips, "Ana", emptyList(), false, { replayId = ride.id }, ride = ride) { next, done ->
                    trips = next
                    done()
                }
            }
        }
        enter("Rider name", "Dan")
        click("Create group")
        compose.runOnIdle {
            assertEquals(ride.roomName, trips.single().name)
            assertEquals(ride.id, trips.single().rideId)
        }
        click("View ride and route")
        compose.runOnIdle { assertEquals(ride.id, replayId) }
    }

    @Test fun createsGroupAddsExtrasEditsCustomSharesAndRecordsPartialPayment() {
        var trips by mutableStateOf(emptyList<Trip>())
        compose.setContent {
            RiderVoiceTheme {
                ExpensesContent(trips, "Ana", emptyList(), false, {}) { next, onSaved ->
                    trips = next
                    onSaved()
                }
            }
        }
        click("New group")
        enter("Group name", "Weekend")
        enter("Rider name", "Dan")
        click("Create group")
        click("Add expense")
        enter("What was it for?", "Lunch")
        click("Extras")
        enter("Shared cost before extras (₹)", "200")
        enter("Extra for Dan (₹)", "20")
        click("Save")
        compose.runOnIdle {
            assertEquals(listOf(12000L, -12000L), trips.single().balances)
            assertEquals(22000L, trips.single().total)
        }
        compose.onNodeWithContentDescription("Edit expense").performScrollTo().performClick()
        click("Custom")
        enter("Share for Dan (₹)", "80")
        compose.onNodeWithText("Save").assertIsNotEnabled()
        enter("Share for Ana (₹)", "140")
        click("Save")
        compose.runOnIdle { assertEquals(listOf(8000L, -8000L), trips.single().balances) }
        click("Record payment")
        enter("Amount paid (₹)", "90")
        compose.onNodeWithText("Record payment").assertIsNotEnabled()
        enter("Amount paid (₹)", "50")
        click("Record payment")
        compose.runOnIdle {
            assertEquals(listOf(3000L, -3000L), trips.single().balances)
            assertEquals(22000L, trips.single().total)
        }
    }
}
