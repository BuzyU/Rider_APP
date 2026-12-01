package com.ridervoice.invites

import com.ridervoice.models.InviterDetails
import com.ridervoice.models.RideInvite
import com.ridervoice.models.RoomDetails
import com.ridervoice.navigation.DeepLinkHolder
import com.ridervoice.network.ApiService
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.ui.viewmodels.InviteFriendsViewModel
import com.ridervoice.ui.viewmodels.InvitesInboxViewModel
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class LiveInvitesClientTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun sampleInvite(id: String, roomId: String, roomName: String = "Sunrise Ride") = RideInvite(
        id = id,
        roomId = roomId,
        inviterId = "host-1",
        inviteeId = "me-1",
        status = "PENDING",
        inviter = InviterDetails(handle = "aarav", displayName = "Aarav"),
        room = RoomDetails(name = roomName)
    )

    @Test
    fun sseParser_andBackoffSchedule_parsesAllLifecycleEventsAndCapsBackoff() {
        val created = InviteStreamClient.parseSseEvent(
            "INVITE_CREATED",
            """{"inviteId":"i1","roomId":"r1","roomName":"Ghat Ride","inviterHandle":"umer"}"""
        )
        assertEquals(InviteLiveEvent.InviteCreated("i1", "r1", "Ghat Ride", "umer"), created)

        val accepted = InviteStreamClient.parseSseEvent(
            "INVITE_ACCEPTED",
            """{"inviteId":"i1","roomId":"r1"}"""
        )
        assertEquals(InviteLiveEvent.InviteAccepted("i1", "r1"), accepted)

        val declined = InviteStreamClient.parseSseEvent(
            "INVITE_DECLINED",
            """{"inviteId":"i1","roomId":"r1"}"""
        )
        assertEquals(InviteLiveEvent.InviteDeclined("i1", "r1"), declined)

        val ended = InviteStreamClient.parseSseEvent(
            "ROOM_ENDED",
            """{"roomId":"r1","roomName":"Ghat Ride"}"""
        )
        assertEquals(InviteLiveEvent.RoomEnded("r1", "Ghat Ride"), ended)

        // Backoff doubles 1s -> 2s -> 4s -> 8s -> 16s -> capped at 30s
        assertEquals(1_000L, InviteStreamClient.computeBackoffMs(0, 0L))
        assertEquals(2_000L, InviteStreamClient.computeBackoffMs(1, 0L))
        assertEquals(4_000L, InviteStreamClient.computeBackoffMs(2, 0L))
        assertEquals(16_000L, InviteStreamClient.computeBackoffMs(4, 0L))
        assertEquals(30_000L, InviteStreamClient.computeBackoffMs(10, 0L))
        assertTrue(InviteStreamClient.computeBackoffMs(1, 250L) == 2_250L)
    }

    @Test
    fun inboxViewModel_updatesLiveOnBusEvents_andDeduplicatesInvites() = runTest {
        val api = mockk<ApiService>(relaxed = true)
        val rideRepo = mockk<ActiveRideRepository>(relaxed = true)
        val bus = InviteEventBus()
        val stream = mockk<InviteStreamClient>(relaxed = true)
        io.mockk.every { stream.isStreamConnected } returns kotlinx.coroutines.flow.MutableStateFlow(true)

        val inv1 = sampleInvite("inv-1", "room-1", "Morning Run")
        val inv2 = sampleInvite("inv-2", "room-2", "Evening Run")
        // API returns a duplicate inv-1 to verify client deduplication
        coEvery { api.getPendingInvites("me-1") } returnsMany listOf(
            Response.success(listOf(inv1, inv1)),
            Response.success(listOf(inv1, inv2))
        )

        val vm = InvitesInboxViewModel(api, rideRepo, bus, stream).apply {
            currentUserIdProvider = { "me-1" }
        }
        vm.loadInvites()
        advanceUntilIdle()
        assertEquals(1, vm.invites.value.size)
        assertEquals(1, bus.pendingInviteCount.value)

        // Live InviteCreated event triggers silent refresh -> inv2 appears immediately
        bus.emit(InviteLiveEvent.InviteCreated("inv-2", "room-2", "Evening Run", "kabir"))
        advanceUntilIdle()
        assertEquals(2, vm.invites.value.size)
        assertEquals(2, bus.pendingInviteCount.value)

        // Live RoomEnded event removes stale invite for room-2 immediately
        bus.emit(InviteLiveEvent.RoomEnded("room-2", "Evening Run"))
        advanceUntilIdle()
        assertEquals(listOf("inv-1"), vm.invites.value.map { it.id })
        assertEquals(1, bus.pendingInviteCount.value)
    }

    @Test
    fun inboxViewModel_clearsProcessingInviteId_onDeclineErrorAnd410() = runTest {
        val api = mockk<ApiService>(relaxed = true)
        val rideRepo = mockk<ActiveRideRepository>(relaxed = true)
        val bus = InviteEventBus()
        val stream = mockk<InviteStreamClient>(relaxed = true)
        io.mockk.every { stream.isStreamConnected } returns kotlinx.coroutines.flow.MutableStateFlow(true)

        val inv1 = sampleInvite("inv-1", "room-1")
        val inv2 = sampleInvite("inv-2", "room-2")
        coEvery { api.getPendingInvites("me-1") } returns Response.success(listOf(inv1, inv2))
        // Decline returns 500 error
        coEvery { api.respondToInvite(any()) } returns Response.error(
            500,
            """{"error":"server"}""".toResponseBody("application/json".toMediaType())
        )
        // Accept returns 410 room ended
        coEvery { api.acceptRideInvite("inv-2") } returns Response.error(
            410,
            """{"error":"ended"}""".toResponseBody("application/json".toMediaType())
        )

        val vm = InvitesInboxViewModel(api, rideRepo, bus, stream).apply {
            currentUserIdProvider = { "me-1" }
        }
        vm.loadInvites()
        advanceUntilIdle()

        // Decline fails -> processingInviteId MUST reset to null (not stay stuck!)
        vm.respondToInvite(inv1, accept = false) {}
        advanceUntilIdle()
        assertNull("processingInviteId must clear after decline error", vm.processingInviteId.value)
        assertTrue(vm.error.value?.contains("500") == true)

        // Accept 410 -> clears processingInviteId AND removes dead card
        vm.respondToInvite(inv2, accept = true) {}
        advanceUntilIdle()
        assertNull("processingInviteId must clear after 410", vm.processingInviteId.value)
        assertEquals(listOf("inv-1"), vm.invites.value.map { it.id })
    }

    @Test
    fun inviteFriendsViewModel_marksInvitedOnlyAfterApiSuccess() = runTest {
        val api = mockk<ApiService>(relaxed = true)
        coEvery { api.sendRideInvite(match { it.inviteeId == "friend-fail" }) } returns Response.error(
            500,
            """{"error":"boom"}""".toResponseBody("application/json".toMediaType())
        )
        coEvery { api.sendRideInvite(match { it.inviteeId == "friend-ok" }) } returns Response.success<Any>(
            mapOf("inviteId" to "i9", "status" to "PENDING", "roomId" to "r1")
        )

        val vm = InviteFriendsViewModel(api)
        vm.sendInvite("r1", "friend-fail")
        advanceUntilIdle()
        assertFalse("Failed invite must NOT be optimistically marked invited", vm.invitedIds.value.contains("friend-fail"))
        assertTrue(vm.error.value?.contains("500") == true)

        vm.sendInvite("r1", "friend-ok")
        advanceUntilIdle()
        assertTrue("Confirmed API success must mark friend invited", vm.invitedIds.value.contains("friend-ok"))
    }

    @Test
    fun deepLinkHolder_handlesNavRouteForOnNewIntent() {
        DeepLinkHolder.setNavRoute("invites_inbox")
        assertEquals("invites_inbox", DeepLinkHolder.pendingNavRoute.value)
        assertEquals("invites_inbox", DeepLinkHolder.consumeNavRoute())
        assertNull(DeepLinkHolder.pendingNavRoute.value)
    }
}
