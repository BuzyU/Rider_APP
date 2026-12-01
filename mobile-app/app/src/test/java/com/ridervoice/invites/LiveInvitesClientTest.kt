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
import kotlinx.coroutines.launch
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

        // Allowed lobby routes including RFC-2396 chars emitted by Uri.encode() (R2-H2)
        DeepLinkHolder.setNavRoute("lobby/DawnRide?name=DawnRide")
        assertEquals("lobby/DawnRide?name=DawnRide", DeepLinkHolder.consumeNavRoute())
        assertEquals("invites_inbox", DeepLinkHolder.sanitizeNavRoute("  invites_inbox  "))
        assertTrue(DeepLinkHolder.isAllowedNavRoute("lobby/Umer's%20Sunday%20Ride"))
        assertTrue(DeepLinkHolder.isAllowedNavRoute("lobby/Lonavala%20(Morning)!"))
        assertTrue(DeepLinkHolder.isAllowedNavRoute("lobby/Dawn%20Ride..."))

        // Untrusted internal routes and encoded traversal must be rejected (F-03, R2-M1)
        DeepLinkHolder.setNavRoute("sos/GLOBAL")
        assertNull("Untrusted SOS route must be rejected", DeepLinkHolder.pendingNavRoute.value)
        DeepLinkHolder.setNavRoute("active_ride_hud/room/rider")
        assertNull("Untrusted active_ride_hud route must be rejected", DeepLinkHolder.pendingNavRoute.value)
        DeepLinkHolder.setNavRoute("lobby/../settings")
        assertNull("Path traversal route must be rejected", DeepLinkHolder.pendingNavRoute.value)
        assertFalse("Percent-encoded dot traversal must be rejected", DeepLinkHolder.isAllowedNavRoute("lobby/%2e%2e"))
        assertFalse("Percent-encoded slash traversal must be rejected", DeepLinkHolder.isAllowedNavRoute("lobby/%2e%2e%2fsettings"))
        assertFalse("Bare dot segment must be rejected", DeepLinkHolder.isAllowedNavRoute("lobby/."))
    }

    @Test
    fun inviteStreamClient_streamsLiveWithBodyLoggingInterceptor_andIsolatesAuthTransitions() {
        val bus = InviteEventBus()
        val received = java.util.concurrent.CopyOnWriteArrayList<InviteLiveEvent>()
        val collectJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            bus.events.collect { received.add(it) }
        }

        val lastSeenHeaderIds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val activeSockets = java.util.concurrent.CopyOnWriteArrayList<java.net.Socket>()
        val serverSocket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val pool = java.util.concurrent.Executors.newCachedThreadPool()
        val acceptThread = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets.add(socket)
                pool.execute {
                    try {
                        val reader = java.io.BufferedReader(java.io.InputStreamReader(socket.getInputStream()))
                        var lastEventIdHeader = "NONE"
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Last-Event-ID:", ignoreCase = true)) {
                                lastEventIdHeader = line.substringAfter(":").trim()
                            }
                        }
                        lastSeenHeaderIds.add(lastEventIdHeader)
                        val out = socket.getOutputStream()
                        val headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream; charset=utf-8\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(headers.toByteArray(Charsets.UTF_8))
                        out.write(": connected\n\n".toByteArray(Charsets.UTF_8))
                        out.write("id: 42\nevent: INVITE_CREATED\ndata: {\"inviteId\":\"inv-live\",\"roomId\":\"r-live\",\"roomName\":\"Live Ride\",\"inviterHandle\":\"umer\"}\n\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                        // Keep stream open longer than the assertion wait (proves Level.BODY logging was stripped!)
                        val deadline = System.currentTimeMillis() + 5_000L
                        while (System.currentTimeMillis() < deadline && !socket.isClosed && !serverSocket.isClosed) {
                            try {
                                Thread.sleep(25)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                    } catch (_: Exception) {
                        // Client closed or test finished
                    } finally {
                        runCatching { socket.close() }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            // Attach HttpLoggingInterceptor(Level.BODY) just like AppModule in DEBUG builds (F-01)
            val debugClient = okhttp3.OkHttpClient.Builder()
                .addInterceptor(okhttp3.logging.HttpLoggingInterceptor().apply {
                    level = okhttp3.logging.HttpLoggingInterceptor.Level.BODY
                })
                .build()

            var currentUid: String? = null
            val streamClient = InviteStreamClient(debugClient, bus).apply {
                baseUrlProvider = { "http://127.0.0.1:${serverSocket.localPort}" }
                currentUserIdProvider = { currentUid }
            }

            // 1. App starts foregrounded while signed out -> does NOT connect
            streamClient.startForeground()
            assertFalse(streamClient.isStreamConnected.value)

            // 2. Fresh login while foregrounded -> connects immediately without background/resume (F-02)
            currentUid = "user-A"
            streamClient.onAuthStateChanged("user-A")

            val waitDeadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < waitDeadline &&
                received.none { it is InviteLiveEvent.InviteCreated && it.inviteId == "inv-live" }
            ) {
                Thread.sleep(20)
            }
            assertTrue(
                "SSE event must arrive live even when base OkHttpClient has Level.BODY logging",
                received.any { it is InviteLiveEvent.InviteCreated && it.inviteId == "inv-live" }
            )

            // 3. Sign-out immediately cancels stream and clears lastEventId (F-02)
            currentUid = null
            streamClient.onAuthStateChanged(null)
            assertFalse(streamClient.isStreamConnected.value)

            // 4. New account User B signs in -> must NOT inherit User A's Last-Event-ID ("42")
            currentUid = "user-B"
            streamClient.onAuthStateChanged("user-B")
            val waitB = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < waitB && (!streamClient.isStreamConnected.value || lastSeenHeaderIds.size < 2)) {
                Thread.sleep(20)
            }
            assertTrue("Expected second connection for user-B", lastSeenHeaderIds.size >= 2)
            assertEquals("New user must NOT send previous user's Last-Event-ID", "NONE", lastSeenHeaderIds[1])
            assertTrue("Stream must report connected for user-B", streamClient.isStreamConnected.value)

            // 5. Direct account switch user-B -> user-C (R2-H1): stale user-B teardown must NOT clobber user-C's live state
            currentUid = "user-C"
            streamClient.onAuthStateChanged("user-C")
            val waitC = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < waitC && (!streamClient.isStreamConnected.value || lastSeenHeaderIds.size < 3)) {
                Thread.sleep(20)
            }
            Thread.sleep(100)
            assertTrue("Expected third connection for user-C", lastSeenHeaderIds.size >= 3)
            assertEquals("Direct switch user-C must NOT inherit user-B's Last-Event-ID", "NONE", lastSeenHeaderIds[2])
            assertTrue("Stale user-B finally must NOT clobber user-C isStreamConnected", streamClient.isStreamConnected.value)

            streamClient.stopForeground()
            assertFalse("stopForeground must cancel user-C's live call cleanly", streamClient.isStreamConnected.value)
        } finally {
            collectJob.cancel()
            activeSockets.forEach { runCatching { it.close() } }
            runCatching { serverSocket.close() }
            pool.shutdownNow()
            acceptThread.interrupt()
        }
    }
}
