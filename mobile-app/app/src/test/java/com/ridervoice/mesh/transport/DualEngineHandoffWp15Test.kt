package com.ridervoice.mesh.transport

import com.ridervoice.mesh.audio.MicController
import com.ridervoice.mesh.audio.MicControllerImpl
import com.ridervoice.mesh.session.OfflineSecretProvider
import com.ridervoice.mesh.session.OfflineSession
import com.ridervoice.models.Participant
import com.ridervoice.network.ConnectionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DualEngineHandoffWp15Test {

    private class FakeLkPort : LiveKitPort {
        override val isVoxRunning: Boolean get() = voxRunning
        var voxRunning = false
        override val connectionState = MutableStateFlow(ConnectionState.CONNECTED)
        override val activeSpeaker = MutableStateFlow<String?>(null)
        override val participants = MutableStateFlow<List<Participant>>(emptyList())
        override val isUserMuted = MutableStateFlow(false)
        override val deafened = MutableStateFlow(false)

        override suspend fun connect(url: String, roomId: String, tokenProvider: suspend () -> String, expectedLkRoomName: String?) {
            connectionState.value = ConnectionState.CONNECTED
        }
        override fun disconnect() { connectionState.value = ConnectionState.DISCONNECTED }
        override fun setUserMuted(muted: Boolean) { isUserMuted.value = muted }
        override fun setDeafened(deafened: Boolean) { this.deafened.value = deafened }
        override fun onVoiceGate(open: Boolean) {}
        override fun onNetworkRestored() {}
        override fun stopVox() { voxRunning = false }
        override fun restartVoxIfPreviouslyRunning() { voxRunning = true }
        override fun setSilentProbeMode(enabled: Boolean) {}
        override fun promoteFromSilentProbeToAudio() {}
    }

    private class FakeMeshTransport(scope: CoroutineScope) : VoiceTransport, MeshControl {
        override val state = MutableStateFlow(VoiceTransportState.CONNECTED)
        override val participants = MutableStateFlow<List<UnifiedVoicePeer>>(emptyList())
        override val activeSpeakers = MutableStateFlow<Set<String>>(emptySet())
        override val audioOwner = MutableStateFlow(AudioOwner.NONE)
        override val micState = MutableStateFlow(MicState.OFF)
        override val hasValidRoute = MutableStateFlow(true)
        override val isLinkAlive = MutableStateFlow(true)
        override val cadence = MutableStateFlow(MeshCadence.STANDBY)
        override val micController: MicController = MicControllerImpl(
            audioEnabled = { true },
            applyCapture = {},
            scope = scope,
            initialVoxEnabled = false
        )
        var lastDeafened: Boolean? = null

        override suspend fun start(session: VoiceSession) { state.value = VoiceTransportState.CONNECTED }
        override suspend fun stop() { state.value = VoiceTransportState.STOPPED }
        override suspend fun pause() {}
        override suspend fun resume() {}
        override suspend fun setMicrophoneEnabled(enabled: Boolean) { micState.value = if (enabled) MicState.ON else MicState.OFF }
        override suspend fun setDeafened(deafened: Boolean) { lastDeafened = deafened }
        override suspend fun setAudioRoute(route: AudioRoute) {}
        override suspend fun startDiscoveryOnly(session: OfflineSession) { state.value = VoiceTransportState.CONNECTED }
        override suspend fun enableAudio(): EnableAudioResult = EnableAudioResult.Success
        override suspend fun disableAudio() {}
        override suspend fun pauseCaptureOnly() {}
        override suspend fun resumeCaptureOnly() {}
        override fun setHelloIntervalMs(intervalMs: Long) {}
        override fun setCadence(cadence: MeshCadence) { this.cadence.value = cadence }
    }

    @Test
    fun handoffUsesCurrentVoxPreferenceAndIdlePttNeverOpensTheMic() = runBlocking {
        var enabled = true
        val port = FakeLkPort()
        val transport = LiveKitVoiceTransport(port, AudioOwnershipArbiter(),
            dispatcher = Dispatchers.Unconfined, openMicPreferred = { enabled })
        try {
            port.setUserMuted(true)
            port.disconnect()
            assertTrue(transport.hadVoxActiveBeforeLoss())
            port.setUserMuted(false)
            enabled = false
            assertFalse(transport.hadVoxActiveBeforeLoss())
            assertFalse(transport.hadMicWantedBeforeLoss())
        } finally {
            transport.close()
        }
    }

    @Test
    fun secondFallbackWhilePaused_preservesUserDeafenedFalse() = runBlocking {
        val arbiter = AudioOwnershipArbiter()
        val lkPort = FakeLkPort()
        lkPort.setDeafened(false)
        val lkTransport = LiveKitVoiceTransport(
            liveKitPort = lkPort,
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            settingsFlow = null,
            dispatcher = Dispatchers.Unconfined
        )
        val meshScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val meshTransport = FakeMeshTransport(meshScope)
        val secretProvider = object : OfflineSecretProvider {
            override val backupSession: StateFlow<OfflineSession?> = MutableStateFlow(null)
        }
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = lkTransport,
            meshTransport = meshTransport,
            audioOwnershipArbiter = arbiter,
            secretProvider = secretProvider,
            verifyLiveKitQuietTimeoutMs = 1_500L
        )
        try {
            // First pause internally sets liveKitPort.deafened = true
            lkTransport.pause()
            assertTrue("Internal pause deafens underlying LiveKit port", lkPort.deafened.value)
            assertFalse("hadUserDeafenedBeforeLoss must remain false despite internal pause deafen", lkTransport.hadUserDeafenedBeforeLoss())

            // Fallback while already paused must NOT leak internal deafen=true into meshTransport
            val ok = coordinator.fallbackToMesh(requireValidRoute = true)
            assertTrue("Fallback should succeed", ok)
            assertEquals("Mesh transport must receive user deafened=false, not internal pause deafen=true", false, meshTransport.lastDeafened)
        } finally {
            lkTransport.close()
            meshScope.cancel()
        }
    }

    @Test
    fun pttOnlyRecovery_keepsUserUnmutedSoPttTransmitsImmediately() = runBlocking {
        val arbiter = AudioOwnershipArbiter()
        val lkPort = FakeLkPort()
        val lkTransport = LiveKitVoiceTransport(
            liveKitPort = lkPort,
            audioOwnershipArbiter = arbiter,
            gateAllowed = { true },
            settingsFlow = null,
            dispatcher = Dispatchers.Unconfined
        )
        val meshScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val meshTransport = FakeMeshTransport(meshScope)
        val secretProvider = object : OfflineSecretProvider {
            override val backupSession: StateFlow<OfflineSession?> = MutableStateFlow(null)
        }
        val coordinator = VoiceSessionCoordinator(
            liveKitTransport = lkTransport,
            meshTransport = meshTransport,
            audioOwnershipArbiter = arbiter,
            secretProvider = secretProvider,
            verifyLiveKitQuietTimeoutMs = 1_500L
        )
        try {
            // PTT-only rider: VOX disabled, micToggle off, PTT not currently held, userMuted = false
            meshTransport.micController.setVoxEnabled(false)
            meshTransport.micController.setMicToggled(false)
            meshTransport.micController.setUserMuted(false)

            assertTrue(coordinator.fallbackToMesh(requireValidRoute = true))
            // Re-ensure PTT-only idle state in mesh
            meshTransport.micController.setVoxEnabled(false)
            meshTransport.micController.setMicToggled(false)
            meshTransport.micController.setUserMuted(false)

            assertTrue("Recovery to LiveKit should succeed", coordinator.recoverToLiveKit())
            assertFalse("PTT-only rider must NOT be userMuted after returning online", lkPort.isUserMuted.value)
        } finally {
            lkTransport.close()
            meshScope.cancel()
        }
    }

    @Test
    fun audioOwnershipArbiter_releaseSyncDuringLockedHandoff_doesNotRaceOwner() = runBlocking {
        val arbiter = AudioOwnershipArbiter()
        assertTrue(arbiter.tryClaimOfflineMesh())
        assertEquals(AudioOwner.OFFLINE_MESH, arbiter.owner.value)

        val insideCallback = CompletableDeferred<Unit>()
        val proceedCallback = CompletableDeferred<Unit>()

        val claimJob = async(Dispatchers.Default) {
            arbiter.claimLiveKit(onStopOfflineFirst = {
                insideCallback.complete(Unit)
                proceedCallback.await()
            })
        }

        insideCallback.await()
        // Invoke releaseSync(OFFLINE_MESH) while claimLiveKit holds mutex!
        // Must NOT race _owner lock-free, and must NOT clobber LIVEKIT once claimLiveKit completes.
        arbiter.releaseSync(AudioOwner.OFFLINE_MESH)
        assertEquals("Owner must not be mutated lock-free mid-handoff", AudioOwner.OFFLINE_MESH, arbiter.owner.value)

        proceedCallback.complete(Unit)
        assertTrue(claimJob.await())
        assertEquals("Final owner must cleanly be LIVEKIT", AudioOwner.LIVEKIT, arbiter.owner.value)

        // Now verify releaseSync(LIVEKIT) while locked during another op for LIVEKIT applies cleanly on unlock
        val insideSecond = CompletableDeferred<Unit>()
        val proceedSecond = CompletableDeferred<Unit>()
        val secondJob = async(Dispatchers.Default) {
            arbiter.handoffOfflineMeshToLiveKit(
                onStopOfflineCapture = {},
                onResumeLiveKitCapture = {
                    insideSecond.complete(Unit)
                    proceedSecond.await()
                }
            )
        }
        insideSecond.await()
        arbiter.releaseSync(AudioOwner.LIVEKIT)
        proceedSecond.complete(Unit)
        val res = secondJob.await()
        assertFalse("Pending release for LIVEKIT applied under lock must leave owner NONE", res)
        assertEquals(AudioOwner.NONE, arbiter.owner.value)
    }
}
