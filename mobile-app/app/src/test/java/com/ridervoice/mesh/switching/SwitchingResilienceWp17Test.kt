package com.ridervoice.mesh.switching

import com.ridervoice.audio.AudioDeviceRouter
import com.ridervoice.audio.FakeAudioManagerGateway
import com.ridervoice.audio.VoxEngine
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.convoy.DecisionPhase
import com.ridervoice.mesh.convoy.SingleFlightHandoffExecutor
import com.ridervoice.mesh.convoy.TransportDecision
import com.ridervoice.mesh.convoy.TransportMode
import com.ridervoice.models.RefreshTokenRequest
import com.ridervoice.models.StartRideResponse
import com.ridervoice.network.ApiService
import com.ridervoice.network.LiveKitManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.state.ActiveRideRepository
import com.ridervoice.state.AppEvents
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.util.UUID

class SwitchingResilienceWp17Test {

    @Test
    fun restHealthBlipOver6sWhileLiveKitConnected_producesZeroFallbackOverrides() {
        val healthyLkSignals = LocalHealthSignals(
            isValidatedInternet = true,
            isLiveKitConnected = true,
            isLiveKitReconnecting = false,
            isHealthProbeSuccessful = false, // Backend /health returning 503 for 6+ seconds
            liveKitReconnectAttempts = 0,
            hasValidMeshRoute = true,
            isMeshTransportAlive = true
        )
        val effective = MeshAutoSwitchManager.computeEffectiveSignals(
            signals = healthyLkSignals,
            probeFailedSinceMs = 1_000L,
            probeFailedWithoutLkSinceMs = null,
            nowMs = 8_000L // 7 seconds of REST /health failure
        )
        assertTrue("LiveKit CONNECTED must NOT be overridden by /health blip", effective.isLiveKitConnected)
        assertTrue("Validated internet must NOT be overridden while LiveKit is CONNECTED", effective.isValidatedInternet)

        // When ConnectivityManager loses validated internet AND /health fails >= 1.5s, override DOES engage
        val lostNetSignals = healthyLkSignals.copy(isValidatedInternet = false)
        val overridden = MeshAutoSwitchManager.computeEffectiveSignals(
            signals = lostNetSignals,
            probeFailedSinceMs = 1_000L,
            probeFailedWithoutLkSinceMs = null,
            nowMs = 3_000L
        )
        assertFalse("Stale LiveKit CONNECTED must override once validated internet is lost and /health fails", overridden.isLiveKitConnected)
    }

    @Test
    fun singleFlightExecutor_stopsPollingOnceRetriesExhausted() {
        val executor = SingleFlightHandoffExecutor(
            baseRetryBackoffMs = 100L,
            maxRetryBackoffMs = 400L,
            maxConsecutiveFailures = 2
        )
        val sessionId = UUID.randomUUID()
        val tag = ConvoyHash.computeProposerTag(sessionId, "rider_a")
        val dec = TransportDecision(
            generation = 1L,
            mode = TransportMode.OFFLINE,
            phase = DecisionPhase.ADOPTED,
            proposerTag = tag,
            decisionId = ConvoyHash.computeOfflineDecisionId(sessionId, 1L, tag)
        )
        executor.onDesiredDecision(dec)

        val cmd1 = executor.pollNextCommand(1_000L, canFallbackToMesh = true, canRecoverToLiveKit = false)
        assertNotNull(cmd1)
        executor.onHandoffFinished(dec.decisionId, success = false, nowMs = 1_000L)
        assertFalse(executor.hasExhaustedRetries())

        val cmd2 = executor.pollNextCommand(2_000L, canFallbackToMesh = true, canRecoverToLiveKit = false)
        assertNotNull(cmd2)
        executor.onHandoffFinished(dec.decisionId, success = false, nowMs = 2_000L)
        assertTrue(executor.hasExhaustedRetries())

        // While backoff window is active, pollNextCommand MUST suppress retries;
        // once capped backoff elapses, periodic retry is permitted (never permanently locked out).
        val blockedDuringBackoff = executor.pollNextCommand(2_100L, canFallbackToMesh = true, canRecoverToLiveKit = false)
        assertNull("SingleFlightHandoffExecutor must enforce retry backoff window", blockedDuringBackoff)
        val retryAfterBackoff = executor.pollNextCommand(99_000L, canFallbackToMesh = true, canRecoverToLiveKit = false)
        assertNotNull("SingleFlightHandoffExecutor must allow periodic retry after capped backoff", retryAfterBackoff)
    }

    @Test
    fun transientIoExceptionDuringConnect_preservesActiveRideRepository() = runBlocking {
        val prefs = SecurePreferences(context = null)
        val api = mockk<ApiService>(relaxed = true)
        val activeRideRepo = ActiveRideRepository(prefs, api)
        activeRideRepo.enterLobby(
            roomId = "room-wp17",
            name = "WP17 Convoy",
            isHost = true,
            lkRoomName = "rv_room-wp17"
        )
        activeRideRepo.goLive()

        val router = AudioDeviceRouter(gateway = FakeAudioManagerGateway(), scope = CoroutineScope(Dispatchers.Unconfined))
        val voxEngine = VoxEngine(audioDeviceRouter = router)
        val manager = LiveKitManager(
            context = mockk(relaxed = true),
            audioDeviceRouter = router,
            voxEngine = voxEngine,
            apiService = api,
            activeRideRepository = activeRideRepo,
            appEvents = AppEvents()
        )

        // Simulate transient IOException during token fetch
        manager.connect(
            url = "wss://livekit.example.com",
            roomId = "room-wp17",
            tokenProvider = { throw IOException("Network unreachable") },
            expectedLkRoomName = "rv_room-wp17"
        )

        assertNotNull(
            "Transient IOException during connect() must NOT wipe ActiveRideRepository",
            activeRideRepo.state.value
        )
        assertEquals("room-wp17", activeRideRepo.state.value?.roomId)
        manager.disconnect()
    }

    @Test
    fun roomNotFoundError_invalidatesCached30mTokenAndFetchesFreshToken() = runBlocking {
        val prefs = SecurePreferences(context = null)
        val api = mockk<ApiService>(relaxed = true)
        coEvery { api.refreshToken(any<RefreshTokenRequest>()) } returns Response.success(
            StartRideResponse(
                token = "fresh.jwt.token",
                roomName = "WP17 Convoy",
                roomId = "room-wp17",
                lkRoomName = "rv_room-wp17",
                livekitUrl = "wss://livekit.example.com"
            )
        )
        val activeRideRepo = ActiveRideRepository(prefs, api)
        activeRideRepo.enterLobby(
            roomId = "room-wp17",
            name = "WP17 Convoy",
            isHost = true,
            lkRoomName = "rv_room-wp17"
        )
        activeRideRepo.applyTokenPayload(
            com.ridervoice.models.TokenPayload(
                token = "cached.stale.token",
                livekitUrl = "wss://livekit.example.com",
                roomId = "room-wp17",
                roomName = "WP17 Convoy",
                lkRoomName = "rv_room-wp17",
                expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + 1800L
            )
        )
        activeRideRepo.goLive()

        // Invalidating cached token on LiveKit "room not found" forces refreshToken backend call
        activeRideRepo.invalidateCachedToken("room-wp17")
        val fresh = activeRideRepo.ensureFreshToken()
        assertTrue(fresh.isSuccess)
        assertEquals("fresh.jwt.token", fresh.getOrNull())
        coVerify(exactly = 1) { api.refreshToken(any()) }
    }
}
