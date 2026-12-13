package com.ridervoice.mesh

import com.ridervoice.mesh.audio.PlayoutFrame
import com.ridervoice.mesh.audio.SourceJitterBuffer
import com.ridervoice.mesh.convoy.LocalTransportState
import com.ridervoice.mesh.switching.AutoSwitchState
import com.ridervoice.mesh.switching.Clock
import com.ridervoice.mesh.switching.LocalHealthSignalsProvider
import com.ridervoice.mesh.transport.VoiceTransportState
import com.ridervoice.mesh.ui.shouldRunMeshForegroundService
import com.ridervoice.mesh.util.runCatchingCancellable
import com.ridervoice.network.ConnectionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PerfHygieneWp29Test {

    @Test
    fun runCatchingCancellable_rethrowsCancellationException_andCatchesNormalException() = runTest {
        try {
            runCatchingCancellable {
                throw CancellationException("cancelled")
            }
            fail("Expected CancellationException to be rethrown")
        } catch (ce: CancellationException) {
            assertEquals("cancelled", ce.message)
        }

        val failed = runCatchingCancellable {
            throw IllegalStateException("recoverable")
        }
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun shouldRunMeshForegroundService_falseDuringOnlineWarmStandby_trueDuringOfflineAudio() {
        // Online warm standby: mesh transport is CONNECTED, but local transport is ONLINE_ACTIVE
        assertFalse(
            shouldRunMeshForegroundService(
                isMeshGateOpen = true,
                transportState = VoiceTransportState.CONNECTED,
                localTransportState = LocalTransportState.ONLINE_ACTIVE,
                autoSwitchState = AutoSwitchState.ONLINE
            )
        )

        // Gate closed must never run MeshFGS
        assertFalse(
            shouldRunMeshForegroundService(
                isMeshGateOpen = false,
                transportState = VoiceTransportState.CONNECTED,
                localTransportState = LocalTransportState.OFFLINE_ACTIVE,
                autoSwitchState = AutoSwitchState.OFFLINE_ACTIVE
            )
        )

        // Starting offline mesh or offline active must run MeshFGS
        assertTrue(
            shouldRunMeshForegroundService(
                isMeshGateOpen = true,
                transportState = VoiceTransportState.CONNECTED,
                localTransportState = LocalTransportState.STARTING_OFFLINE,
                autoSwitchState = AutoSwitchState.STARTING_OFFLINE_MESH
            )
        )
        assertTrue(
            shouldRunMeshForegroundService(
                isMeshGateOpen = true,
                transportState = VoiceTransportState.CONNECTED,
                localTransportState = LocalTransportState.OFFLINE_ACTIVE,
                autoSwitchState = AutoSwitchState.OFFLINE_ACTIVE
            )
        )
    }

    @Test
    fun sourceJitterBuffer_pollFrameWithoutPlcSynthesis_avoids640ByteAllocation() {
        var now = 1_000L
        val buf = SourceJitterBuffer(sourceId = "rider-1", targetDelayFrames = 2, clock = { now })
        val pcm = ByteArray(MeshConfig.BYTES_PER_FRAME) { 0x11 }
        buf.enqueue(1, pcm)
        buf.enqueue(3, pcm) // primes with gap at seq 2

        val f1 = buf.pollFrame(synthesizePlc = false)
        assertTrue(f1 is PlayoutFrame.Audio)

        val f2 = buf.pollFrame(synthesizePlc = false)
        assertTrue("Missing seq 2 must conceal", f2 is PlayoutFrame.Concealed)
        val concealed = f2 as PlayoutFrame.Concealed
        assertSame(SourceJitterBuffer.EMPTY_PLC_BYTES, concealed.pcmBytes)
        assertEquals(0, concealed.pcmBytes.size)
    }

    @Test
    fun localHealthSignalsProvider_respects30sProductionHealthyProbeInterval() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 1_000L
        val fakeClock = object : Clock {
            override fun nowMs(): Long = nowMs
        }
        val lkState = MutableStateFlow(ConnectionState.CONNECTED)
        var probeCount = 0
        val provider = LocalHealthSignalsProvider(
            liveKitConnectionState = lkState,
            healthProbe = {
                probeCount++
                true
            },
            isInternetValidated = { true },
            clock = fakeClock,
            dispatcher = testDispatcher,
            healthyBackgroundProbeIntervalMs = LocalHealthSignalsProvider.PRODUCTION_HEALTHY_PROBE_INTERVAL_MS
        )

        // Initial healthy sample primes state without probing
        provider.sampleSignals()
        testScheduler.advanceUntilIdle()
        assertEquals(0, probeCount)

        // After 10s (well past old 2s interval, under 30s): still no probe
        nowMs += 10_000L
        provider.sampleSignals()
        testScheduler.advanceUntilIdle()
        assertEquals(0, probeCount)

        // After 30s total: exactly 1 background health probe fires
        nowMs += 20_000L
        provider.sampleSignals()
        testScheduler.advanceUntilIdle()
        assertEquals(1, probeCount)

        provider.close()
    }
}
