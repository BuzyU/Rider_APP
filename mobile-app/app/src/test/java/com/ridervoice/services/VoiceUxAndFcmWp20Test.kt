package com.ridervoice.services

import android.content.Intent
import com.ridervoice.announcements.AnnouncementChime
import com.ridervoice.announcements.AnnouncementCueSink
import com.ridervoice.announcements.AnnouncementEvent
import com.ridervoice.announcements.VoiceAnnouncementManager
import com.ridervoice.engine.OfflineRoomEnginePort
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.EnableAudioResult
import com.ridervoice.mesh.transport.MeshCadence
import com.ridervoice.mesh.transport.MeshControl
import com.ridervoice.mesh.transport.MicState
import com.ridervoice.mesh.transport.PeerTransportKind
import com.ridervoice.mesh.transport.UnifiedVoicePeer
import com.ridervoice.mesh.transport.VoiceSession
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransport
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.network.LiveKitManager
import com.ridervoice.security.SecurePreferences
import com.ridervoice.state.ActiveRideRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceUxAndFcmWp20Test {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeAnnouncementCueSink : AnnouncementCueSink {
        val played = mutableListOf<Triple<Int, AnnouncementChime, String>>()
        override fun playAnnouncement(
            priority: Int,
            chime: AnnouncementChime,
            spokenText: String,
            fallbackEnglishText: String,
            isDeafened: Boolean
        ) {
            played.add(Triple(priority, chime, spokenText))
        }
    }

    private class FakeTransport : VoiceTransport {
        val _state = MutableStateFlow(VoiceTransportState.CONNECTED)
        override val state: StateFlow<VoiceTransportState> = _state
        override val participants: StateFlow<List<UnifiedVoicePeer>> = MutableStateFlow(emptyList())
        override val activeSpeakers: StateFlow<Set<String>> = MutableStateFlow(emptySet())
        override val micState: StateFlow<MicState> = MutableStateFlow(MicState.OFF)
        override val audioOwner: StateFlow<com.ridervoice.mesh.transport.AudioOwner> =
            MutableStateFlow(com.ridervoice.mesh.transport.AudioOwner.LIVEKIT)
        override suspend fun start(session: VoiceSession) { _state.value = VoiceTransportState.CONNECTED }
        override suspend fun stop() { _state.value = VoiceTransportState.STOPPED }
        override suspend fun pause() { _state.value = VoiceTransportState.STOPPED }
        override suspend fun resume() { _state.value = VoiceTransportState.CONNECTED }
        override suspend fun setMicrophoneEnabled(enabled: Boolean) {}
        override suspend fun setDeafened(deafened: Boolean) {}
        override suspend fun setAudioRoute(route: com.ridervoice.mesh.transport.AudioRoute) {}
    }

    private class FakeMeshTransport : VoiceTransport, MeshControl {
        val _state = MutableStateFlow(VoiceTransportState.CONNECTED)
        override val state: StateFlow<VoiceTransportState> = _state
        override val participants: StateFlow<List<UnifiedVoicePeer>> = MutableStateFlow(emptyList())
        override val activeSpeakers: StateFlow<Set<String>> = MutableStateFlow(emptySet())
        override val micState: StateFlow<MicState> = MutableStateFlow(MicState.OFF)
        override val audioOwner: StateFlow<com.ridervoice.mesh.transport.AudioOwner> =
            MutableStateFlow(com.ridervoice.mesh.transport.AudioOwner.OFFLINE_MESH)
        override val hasValidRoute: StateFlow<Boolean> = MutableStateFlow(true)
        override val isLinkAlive: StateFlow<Boolean> = MutableStateFlow(true)
        override val micController: com.ridervoice.mesh.audio.MicController? = null
        override suspend fun start(session: VoiceSession) {}
        override suspend fun stop() { _state.value = VoiceTransportState.STOPPED }
        override suspend fun pause() {}
        override suspend fun resume() {}
        override suspend fun setMicrophoneEnabled(enabled: Boolean) {}
        override suspend fun setDeafened(deafened: Boolean) {}
        override suspend fun setAudioRoute(route: com.ridervoice.mesh.transport.AudioRoute) {}
        override suspend fun startDiscoveryOnly(session: com.ridervoice.mesh.session.OfflineSession) {}
        override suspend fun enableAudio(): EnableAudioResult = EnableAudioResult.Success
        override suspend fun disableAudio() {}
        override suspend fun pauseCaptureOnly() {}
        override suspend fun resumeCaptureOnly() {}
        override fun setCadence(cadence: MeshCadence) {}
    }

    @Test
    fun spokenCues_switchedToOfflineOnline_riderLeft_andRideEnded_eachFireOnce() = runTest(testDispatcher) {
        val sink = FakeAnnouncementCueSink()
        val prefs = mockk<SecurePreferences>(relaxed = true) {
            every { getBoolean(any(), any()) } returns true
            every { getAppLanguage() } returns "en"
            every { isAnnouncementsEnabled() } returns true
            every { isAnnouncementCategoryEnabled(any()) } returns true
        }
        var now = 100_000L
        val mgr = VoiceAnnouncementManager(sink, prefs, clock = { now })

        val lk = FakeTransport()
        val mesh = FakeMeshTransport()
        val arbiter = AudioOwnershipArbiter().apply { claimLiveKit() }
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = lk,
            meshTransport = mesh,
            audioOwnershipArbiter = arbiter,
            clock = { now },
            dispatcher = testDispatcher,
            onAnnouncement = { event, deafened -> mgr.announce(event, isDeafened = deafened) }
        )

        assertTrue(coordinator.fallbackToMesh(requireValidRoute = true))
        now += 10_000L
        lk._state.value = VoiceTransportState.CONNECTED
        assertTrue(coordinator.recoverToLiveKit())

        mgr.announce(AnnouncementEvent.RiderDisconnected("Alex"), isDeafened = false)
        mgr.announce(AnnouncementEvent.RideEnded, isDeafened = false)

        val chimes = sink.played.map { it.second }
        assertEquals(1, chimes.count { it == AnnouncementChime.SWITCH_OFFLINE })
        assertEquals(1, chimes.count { it == AnnouncementChime.SWITCH_ONLINE })
        assertEquals(1, sink.played.count { it.third.contains("Alex") })
        assertEquals(1, sink.played.count { it.third.contains("ended", ignoreCase = true) })
    }

    @Test
    fun fcmService_onDestroy_cancelsCoroutineScope() {
        val svc = FcmService()
        assertTrue("FcmService scope should be active before onDestroy", svc.scope.isActive)
        svc.onDestroy()
        assertFalse("FcmService scope must be cancelled in onDestroy", svc.scope.isActive)
    }

    @Test
    fun voiceForegroundService_actionMute_controlsOfflineEngineWhenOfflineActive() {
        val svc = object : VoiceForegroundService() {
            override fun updateForegroundServiceTypeIfRunning() {}
        }
        val mockLk = mockk<LiveKitManager>(relaxed = true) {
            every { isUserMuted } returns MutableStateFlow(false)
        }
        val offlineMuted = MutableStateFlow(false)
        val mockOfflinePort = mockk<OfflineRoomEnginePort>(relaxed = true) {
            every { isOfflineEngineActive } returns MutableStateFlow(true)
            every { userMuted } returns offlineMuted
        }
        svc.liveKitManager = mockLk
        svc.offlineRoomEnginePort = dagger.Lazy { mockOfflinePort }

        // Invoke ACTION_MUTE logic via intent; suppress NotificationManager call safely
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns "ACTION_MUTE"
        }
        runCatching { svc.onStartCommand(intent, 0, 1) }

        verify(exactly = 1) { mockOfflinePort.setUserMuted(true) }
        verify(exactly = 0) { mockLk.setUserMuted(any()) }
    }

    @Test
    fun voiceForegroundService_nullIntentRecovery_callsLiveKitConnectOnLiveRide() = runTest(testDispatcher) {
        val svc = object : VoiceForegroundService() {
            override fun updateForegroundServiceTypeIfRunning() {}
        }
        val liveRide = ActiveRideRepository.ActiveRide(
            roomId = "room-recovery-20",
            displayName = "Recovery Convoy",
            isHost = false,
            phase = ActiveRideRepository.Phase.LIVE,
            livekitUrl = "wss://livekit.example.test",
            lkRoomName = "lk-room-20"
        )
        val mockRepo = mockk<ActiveRideRepository>(relaxed = true) {
            every { state } returns MutableStateFlow(liveRide)
            coEvery { ensureFreshToken() } returns Result.success("fresh-jwt-token")
        }
        val mockLk = mockk<LiveKitManager>(relaxed = true)
        svc.activeRideRepository = mockRepo
        svc.liveKitManager = mockLk

        svc.onStartCommand(null, 0, 1)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            mockLk.connect(
                url = "wss://livekit.example.test",
                roomId = "room-recovery-20",
                tokenProvider = any(),
                expectedLkRoomName = "lk-room-20"
            )
        }
    }
}
