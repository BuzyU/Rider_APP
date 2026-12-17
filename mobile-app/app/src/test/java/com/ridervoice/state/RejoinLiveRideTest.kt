package com.ridervoice.state

import com.ridervoice.models.LobbyJoinRequest
import com.ridervoice.models.StartRideResponse
import com.ridervoice.network.ApiService
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import retrofit2.Response

class RejoinLiveRideTest {
    @Test fun waitsForDepartureThenUsesRoomIdWithoutExposingAJoinCode() = runTest {
        val api = mockk<ApiService>()
        val repo = ActiveRideRepository(null, api)
        repo.enterLobby("room-id", "Pune", false)
        repo.goLive()
        repo.clear(ActiveRideRepository.ClearReason.LEFT)
        val leave = CompletableDeferred<Unit>()
        repo.trackDeparture(leave)
        coEvery { api.getLobbyStatus("room-id") } returns Response.error(403, "{}".toResponseBody())
        coEvery { api.joinLobbyUnified(LobbyJoinRequest("REJOIN", "room-id")) } returns
            Response.success(StartRideResponse("signed", "Pune", "room-id", "rv_room-id", "wss://example.invalid"))
        val result = async { repo.prepareRejoinRecentConvoy() }
        yield()
        assertFalse(result.isCompleted)
        leave.complete(Unit)
        assertTrue(result.await().isSuccess)
        assertEquals("signed", repo.state.value?.token)
        assertEquals(ActiveRideRepository.Phase.LIVE, repo.state.value?.phase)
    }

    @Test fun removalCannotBeBypassedByRejoin() = runTest {
        val api = mockk<ApiService>()
        val repo = ActiveRideRepository(null, api)
        repo.enterLobby("room-id", "Pune", false)
        repo.goLive()
        repo.clear(ActiveRideRepository.ClearReason.LEFT)
        coEvery { api.getLobbyStatus("room-id") } returns Response.error(403, "{}".toResponseBody())
        coEvery { api.joinLobbyUnified(any()) } returns Response.error(403, "{}".toResponseBody())
        assertTrue(repo.prepareRejoinRecentConvoy().isFailure)
        assertNull(repo.state.value)
    }
}
