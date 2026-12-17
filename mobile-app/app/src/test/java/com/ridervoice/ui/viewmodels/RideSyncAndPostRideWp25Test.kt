package com.ridervoice.ui.viewmodels

import com.ridervoice.data.local.RideDao
import com.ridervoice.data.local.entities.ConvoyEventEntity
import com.ridervoice.data.local.entities.RawWaypointEntity
import com.ridervoice.data.local.entities.RideSessionEntity
import com.ridervoice.models.RideHistoryResponse
import com.ridervoice.network.ApiService
import com.ridervoice.network.privateRecords
import com.ridervoice.network.PrivateRecords
import com.ridervoice.services.LocationService
import com.ridervoice.services.RideRecorder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class RideSyncAndPostRideWp25Test {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class InMemoryRideDao : RideDao {
        val sessions = LinkedHashMap<String, RideSessionEntity>()
        val waypoints = mutableListOf<RawWaypointEntity>()
        val events = mutableListOf<ConvoyEventEntity>()
        val flow = MutableStateFlow<List<RideSessionEntity>>(emptyList())

        private fun publish() {
            flow.value = sessions.values.sortedByDescending { it.startTime }
        }

        override suspend fun insertSession(session: RideSessionEntity) {
            sessions[session.id] = session
            publish()
        }

        override suspend fun updateSession(session: RideSessionEntity) {
            sessions[session.id] = session
            publish()
        }

        override suspend fun insertWaypoint(waypoint: RawWaypointEntity) { waypoints.add(waypoint) }
        override suspend fun insertWaypoints(waypoints: List<RawWaypointEntity>) { this.waypoints.addAll(waypoints) }
        override suspend fun insertEvent(event: ConvoyEventEntity) { events.add(event) }
        override suspend fun getSessionById(sessionId: String): RideSessionEntity? = sessions[sessionId]
        override suspend fun getUnsyncedSessions(): List<RideSessionEntity> = sessions.values.filter { !it.isSynced }
        override suspend fun getWaypointsForSession(sessionId: String): List<RawWaypointEntity> = waypoints.filter { it.sessionId == sessionId }
        override suspend fun getEventsForSession(sessionId: String): List<ConvoyEventEntity> = events.filter { it.sessionId == sessionId }
        override fun getAllSessions(): Flow<List<RideSessionEntity>> = flow
        override suspend fun deleteWaypointsForSession(sessionId: String) { waypoints.removeAll { it.sessionId == sessionId } }
        override suspend fun deleteEventsForSession(sessionId: String) { events.removeAll { it.sessionId == sessionId } }
        override suspend fun getMaxSpeed(sessionId: String): Float? = waypoints.filter { it.sessionId == sessionId }.maxOfOrNull { it.speedMps }
        override suspend fun getAllTimeMaxSpeed(): Float? = waypoints.maxOfOrNull { it.speedMps }
        override suspend fun deleteSession(sessionId: String) {
            sessions.remove(sessionId)
            publish()
        }
        override suspend fun pruneOldSyncedSessions(cutoffTimestamp: Long): Int = 0
    }

    @Test
    fun syncRides_deduplicatesByClientRideId_producingSingleLocalRow() = runTest(testDispatcher) {
        val dao = InMemoryRideDao()
        val localSession = RideSessionEntity(
            id = "local-uuid-1",
            roomName = "Coastal Run",
            startTime = 1_700_000_000_000L,
            endTime = 1_700_003_600_000L,
            totalDistanceMeters = 25_000f,
            isSynced = false,
            notes = "Great ride",
            privacyState = "SQUAD"
        )
        dao.insertSession(localSession)

        val api = mockk<ApiService>(relaxed = true) {
            coEvery { syncRide(any()) } returns Response.success(mockk(relaxed = true))
            coEvery { getRideHistory() } returns Response.success(
                listOf(
                    RideHistoryResponse(
                        id = "server-db-id-999",
                        clientRideId = "local-uuid-1",
                        riderId = "u1",
                        startTime = "2023-11-14T22:13:20Z",
                        endTime = "2023-11-14T23:13:20Z",
                        distanceKm = 25f,
                        privacyState = "SQUAD",
                        routeJson = null,
                        roomName = "Coastal Run"
                    )
                )
            )
        }

        // First ViewModel syncs & pulls history
        RideStatsViewModel(dao, api)
        advanceUntilIdle()
        // Second ViewModel pulls history again
        RideStatsViewModel(dao, api)
        advanceUntilIdle()

        assertEquals("Syncing same ride twice must produce exactly 1 local Room row", 1, dao.sessions.size)
        val stored = dao.sessions["local-uuid-1"]
        assertNotNull(stored)
        assertTrue(stored!!.isSynced)
        assertEquals("Great ride", stored.notes)
        assertEquals("SQUAD", stored.privacyState)
    }

    @Test
    fun loadReplayLatest_resolvesImmediatelyOnFreshVm_andEmitsEmptyErrorOnEmptyDb() = runTest(testDispatcher) {
        val emptyDao = InMemoryRideDao()
        val api = mockk<ApiService>(relaxed = true) {
            coEvery { getRideHistory() } returns Response.success(emptyList())
        }
        val emptyVm = RideStatsViewModel(emptyDao, api)
        emptyVm.loadReplay("latest")
        advanceUntilIdle()
        assertNotNull("Empty DB must emit error state instead of staying null forever", emptyVm.replayData.value)
        assertNotNull(emptyVm.replayData.value?.errorMessage)

        val populatedDao = InMemoryRideDao()
        populatedDao.insertSession(
            RideSessionEntity(id = "ride-newest", roomName = "Dawn Loop", startTime = 2_000L, endTime = 3_000L)
        )
        val freshVm = RideStatsViewModel(populatedDao, api)
        freshVm.loadReplay("latest")
        advanceUntilIdle()
        assertEquals("ride-newest", freshVm.replayData.value?.sessionId)
        assertEquals("Dawn Loop", freshVm.replayData.value?.session?.roomName)
        assertNull(freshVm.replayData.value?.errorMessage)
    }

    @Test
    fun openingSyncedHistoryFetchesMissingRouteWithoutUploadingGps() = runTest(testDispatcher) {
        val dao = InMemoryRideDao()
        dao.insertSession(RideSessionEntity("stored", "Pune", 1000L, 9000L, isSynced = true))
        val api = mockk<ApiService>()
        coEvery { api.getRideHistory() } returns Response.success(emptyList())
        val retrofit = mockk<retrofit2.Retrofit>()
        val records = mockk<PrivateRecords>()
        val track = com.google.gson.JsonParser.parseString(
            """{"points":[[1000,18.55,73.82,1,90],[5000,18.56,73.83,4,90]]}"""
        ).asJsonObject
        coEvery { records.track("stored") } returns Response.success(track)
        io.mockk.mockkStatic("com.ridervoice.network.PrivateRecordsKt")
        try {
            every { retrofit.privateRecords() } returns records
            val vm = RideStatsViewModel(dao, api, retrofit)
            vm.loadReplay("stored")
            advanceUntilIdle()
            vm.replayData.first { it?.trackStatus != TrackStatus.BUSY }
            assertEquals(TrackStatus.RESTORED, vm.replayData.value?.trackStatus)
            assertEquals(2, dao.getWaypointsForSession("stored").size)
            vm.loadReplay("stored")
            advanceUntilIdle()
            assertEquals(2, vm.replayData.value?.waypoints?.size)
            io.mockk.coVerify(exactly = 1) { records.track("stored") }
            io.mockk.coVerify(exactly = 0) { records.backUpTrack(any(), any()) }
        } finally {
            io.mockk.unmockkStatic("com.ridervoice.network.PrivateRecordsKt")
        }
    }

    @Test
    fun rideRecorder_persistsNotesAndPrivacy_andDiscardDeletesConvoyEvents() = runTest(testDispatcher) {
        val dao = InMemoryRideDao()
        val locSvc = mockk<LocationService>(relaxed = true) {
            every { currentLocation } returns MutableStateFlow(null)
        }
        val recorder = RideRecorder(dao, locSvc, testDispatcher)

        // 1. Start -> stop -> save title + notes + privacy
        recorder.startRecording("Hilltop")
        advanceUntilIdle()
        recorder.stopRecording()
        advanceUntilIdle()
        val summary = recorder.lastSummary.value
        assertNotNull(summary)

        recorder.saveSessionTitle(title = "Sunrise Loop", fallbackRoomName = "Hilltop", notes = "Fog near peak", privacyState = "PUBLIC")
        advanceUntilIdle()

        val saved = dao.getSessionById(summary!!.sessionId)
        assertEquals("Sunrise Loop", saved?.roomName)
        assertEquals("Fog near peak", saved?.notes)
        assertEquals("PUBLIC", saved?.privacyState)

        // 2. Discard deletes session, waypoints, AND convoy_events
        recorder.startRecording("DiscardTest")
        advanceUntilIdle()
        val discardSid = dao.sessions.keys.first { it != summary.sessionId }
        dao.insertEvent(ConvoyEventEntity(sessionId = discardSid, eventType = "HIGH_SPEED_ZONE", lat = 18.5, lng = 73.8, timestamp = 1_000L))
        assertEquals(1, dao.getEventsForSession(discardSid).size)

        recorder.stopRecording()
        advanceUntilIdle()
        recorder.discardLastSession()
        advanceUntilIdle()

        assertNull(dao.getSessionById(discardSid))
        assertEquals("discardLastSession must delete convoy_events", 0, dao.getEventsForSession(discardSid).size)
    }
}
