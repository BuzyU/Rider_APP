package com.ridervoice.audio

import android.app.Application
import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.mesh.transport.AudioOwner
import com.ridervoice.mesh.transport.AudioOwnershipArbiter
import com.ridervoice.mesh.transport.AudioRoute
import com.ridervoice.mesh.session.OfflineSecretProvider
import com.ridervoice.mesh.transport.EnableAudioResult
import com.ridervoice.mesh.transport.MeshCadence
import com.ridervoice.mesh.transport.MeshControl
import com.ridervoice.mesh.transport.MicState
import com.ridervoice.mesh.transport.UnifiedVoicePeer
import com.ridervoice.mesh.transport.VoiceSession
import com.ridervoice.mesh.transport.VoiceSessionCoordinator
import com.ridervoice.mesh.transport.VoiceTransport
import com.ridervoice.mesh.transport.VoiceTransportState
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AudioFocusAndHandoffWp12Test {

    @Test
    fun audioFocusManager_usesAudioFocusGain_andClearsRequestOnLossForReacquisition() {
        val am = mockk<AudioManager>(relaxed = true)
        val reqSlot = slot<AudioFocusRequest>()
        every { am.requestAudioFocus(capture(reqSlot)) } returns AudioManager.AUDIOFOCUS_REQUEST_GRANTED

        val ctx = mockk<Context>(relaxed = true)
        every { ctx.getSystemService(Context.AUDIO_SERVICE) } returns am

        val mgr = AudioFocusManager(ctx)
        mgr.requestFocus()
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, reqSlot.captured.focusGain)
        assertTrue(mgr.hasFocus.value)

        // Simulate permanent focus loss (e.g., phone call / another app taking focus)
        mgr.dispatchFocusChangeForTest(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(mgr.hasFocus.value)

        // Re-requesting focus MUST succeed (not get blocked by stale focusRequest != null)
        mgr.requestFocus()
        assertTrue(mgr.hasFocus.value)
        verify(exactly = 2) { am.requestAudioFocus(any<AudioFocusRequest>()) }
    }

    @Test
    fun voiceSessionCoordinator_recoverToLiveKit_disablesMeshAudioStrictlyBeforeLiveKitResume() = runBlocking {
        val events = mutableListOf<String>()
        val arbiter = AudioOwnershipArbiter()
        arbiter.tryClaimOfflineMesh()

        val fakeLiveKit = object : VoiceTransport {
            override val state: StateFlow<VoiceTransportState> = MutableStateFlow(VoiceTransportState.CONNECTED)
            override val participants: StateFlow<List<UnifiedVoicePeer>> = MutableStateFlow(emptyList())
            override val activeSpeakers: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val audioOwner: StateFlow<AudioOwner> = arbiter.owner
            override val micState: StateFlow<MicState> = MutableStateFlow(MicState.OFF)
            override suspend fun start(session: VoiceSession) {}
            override suspend fun stop() {}
            override suspend fun pause() { events.add("lk.pause") }
            override suspend fun resume() { events.add("lk.resume") }
            override suspend fun setMicrophoneEnabled(enabled: Boolean) {}
            override suspend fun setDeafened(deafened: Boolean) {}
            override suspend fun setAudioRoute(route: AudioRoute) {}
        }

        val fakeMesh = object : VoiceTransport, MeshControl {
            override val state: StateFlow<VoiceTransportState> = MutableStateFlow(VoiceTransportState.CONNECTED)
            override val participants: StateFlow<List<UnifiedVoicePeer>> = MutableStateFlow(emptyList())
            override val activeSpeakers: StateFlow<Set<String>> = MutableStateFlow(emptySet())
            override val audioOwner: StateFlow<AudioOwner> = arbiter.owner
            override val micState: StateFlow<MicState> = MutableStateFlow(MicState.OFF)
            override val hasValidRoute: StateFlow<Boolean> = MutableStateFlow(true)
            override val micController: com.ridervoice.mesh.audio.MicController? = null
            override suspend fun start(session: VoiceSession) {}
            override suspend fun stop() {}
            override suspend fun pause() {}
            override suspend fun resume() {}
            override suspend fun setMicrophoneEnabled(enabled: Boolean) {}
            override suspend fun setDeafened(deafened: Boolean) {}
            override suspend fun setAudioRoute(route: AudioRoute) {}
            override suspend fun startDiscoveryOnly(session: OfflineSession) {}
            override suspend fun enableAudio(): EnableAudioResult = EnableAudioResult.Success
            override suspend fun disableAudio() { events.add("mesh.disableAudio") }
            override suspend fun pauseCaptureOnly() { events.add("mesh.pauseCaptureOnly") }
            override suspend fun resumeCaptureOnly() {}
            override fun setCadence(cadence: MeshCadence) {}
        }

        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = fakeLiveKit,
            meshTransport = fakeMesh,
            audioOwnershipArbiter = arbiter,
            secretProvider = object : OfflineSecretProvider {
                override val backupSession: StateFlow<OfflineSession?> = MutableStateFlow(null)
            }
        )

        val recovered = coordinator.recoverToLiveKit()
        assertTrue("Expected recoverToLiveKit() to succeed", recovered)
        val disableIdx = events.indexOf("mesh.disableAudio")
        val resumeIdx = events.indexOf("lk.resume")
        assertTrue("mesh.disableAudio ($disableIdx) must occur strictly before lk.resume ($resumeIdx); events=$events", disableIdx in 0 until resumeIdx)
    }
}
