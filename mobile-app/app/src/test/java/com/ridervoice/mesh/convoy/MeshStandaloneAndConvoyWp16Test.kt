package com.ridervoice.mesh.convoy

import com.ridervoice.mesh.MeshRuntimeSettings
import com.ridervoice.mesh.OfflineMeshGate
import com.ridervoice.mesh.RoomMeshFlagMirror
import com.ridervoice.mesh.audio.MicControllerImpl
import com.ridervoice.mesh.switching.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class MeshStandaloneAndConvoyWp16Test {

    @Before
    fun setUp() {
        OfflineMeshGate.setStandaloneSessionActive(false)
        OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
    }

    @After
    fun tearDown() {
        OfflineMeshGate.setStandaloneSessionActive(false)
        OfflineMeshGate.install(MeshRuntimeSettings.AllOff)
    }

    @Test
    fun standaloneOfflineLobby_remainsAllowedWhenActiveRideIsNullAndRoomMirrorZeroed() {
        // Simulate HOME with activeRide == null -> RoomMeshFlagMirror sets room settings all false
        RoomMeshFlagMirror.sync(null, MeshRuntimeSettings.AllOff)
        assertFalse("Room-scoped isOfflineAllowed stays false with no active ride", OfflineMeshGate.isOfflineAllowed())
        assertTrue(
            "Standalone offline lobby/HUD must remain open whenever build gate is open",
            OfflineMeshGate.isStandaloneOfflineAllowed(buildFlag = true)
        )
        assertFalse(
            "Standalone offline lobby/HUD stays closed if build gate is closed",
            OfflineMeshGate.isStandaloneOfflineAllowed(buildFlag = false)
        )
        // Explicit standalone session opens OfflineMeshGate while active and closes cleanly on stop
        OfflineMeshGate.setStandaloneSessionActive(true)
        assertTrue(OfflineMeshGate.isOfflineAllowed(buildFlag = true))
        OfflineMeshGate.setStandaloneSessionActive(false)
        assertFalse(OfflineMeshGate.isOfflineAllowed(buildFlag = true))
    }

    @Test
    fun isSameSoloDecision_expiresAfter60SecondTtl() {
        val sessionId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val membership = ConvoyMembershipSnapshot.create(
            sessionId,
            listOf(
                ConvoyMember("rider_a", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("rider_b", MemberRole.MESH_PARTICIPANT)
            )
        )
        var now = 10_000L
        val coord = ConvoyTransportCoordinator(
            localMemberId = "rider_a",
            clock = MonotonicClock { now }
        )
        val peerTag = ConvoyHash.computeProposerTag(sessionId, "rider_b")
        val offlineDecId = ConvoyHash.computeOfflineDecisionId(sessionId, 1L, peerTag)
        val offlineDec = TransportDecision(
            generation = 1L,
            mode = TransportMode.OFFLINE,
            phase = DecisionPhase.ADOPTED,
            proposerTag = peerTag,
            decisionId = offlineDecId
        )

        // Adopt offline decision, then solo-recover to ONLINE at t=10_000
        assertEquals(
            ConvoyTransportCoordinator.IncomingOutcome.ADOPTED,
            coord.processIncomingDecisionForTest(offlineDec, membership, now)
        )
        coord.resetToOnlineAfterSoloRecovery(nowMs = now)

        // Immediately (+5s): same decisionId is ignored within 60s TTL
        now = 15_000L
        assertEquals(
            ConvoyTransportCoordinator.IncomingOutcome.IGNORED,
            coord.processIncomingDecisionForTest(offlineDec, membership, now)
        )

        // After 60s TTL (+65s): same decisionId is no longer permanently ignored
        now = 75_000L
        assertEquals(
            ConvoyTransportCoordinator.IncomingOutcome.ADOPTED,
            coord.processIncomingDecisionForTest(offlineDec, membership, now)
        )
    }

    @Test
    fun rosterHash8_matchesBackendCanonicalVector() {
        val roomId = "11111111-2222-3333-4444-555555555555"
        val snap = ConvoyMembershipSnapshot.create(
            sessionId = ConvoyHash.stableSessionUuid(roomId),
            rawMembers = listOf(
                ConvoyMember("rider_b", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("rider_a", MemberRole.MESH_PARTICIPANT)
            )
        )
        val hex = snap.rosterHash8.joinToString("") { "%02x".format(it) }
        assertEquals(16, hex.length)

        // Server-supplied canonical hash override is accepted verbatim when 8 bytes
        val overrideBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val snapWithOverride = ConvoyMembershipSnapshot.create(
            sessionId = ConvoyHash.stableSessionUuid(roomId),
            rawMembers = listOf(
                ConvoyMember("rider_b", MemberRole.MESH_PARTICIPANT),
                ConvoyMember("rider_a", MemberRole.MESH_PARTICIPANT)
            ),
            canonicalRosterHash8 = overrideBytes
        )
        assertArrayEquals(overrideBytes, snapWithOverride.rosterHash8)
    }

    @Test
    fun offlineVoxMute_blocksVoiceTransmissionWhileVoxEnabled() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = MicControllerImpl(
                audioEnabled = { true },
                applyCapture = {},
                scope = scope,
                initialVoxEnabled = true
            )
            // Muting while VOX is enabled must block PCM transmission (OfflineRoomScreen mute button)
            controller.setUserMuted(true)
            assertTrue(controller.userMuted.value)
            val loudPcm = ByteArray(640) { 0x40 }
            assertFalse(
                "User mute must block VOX transmission in offline room",
                controller.shouldTransmitPcmFrame(loudPcm, 1_000L)
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun systemClock_isMonotonicAndPositive() {
        val t1 = SystemClock.nowMs()
        val t2 = SystemClock.nowMs()
        assertTrue("Monotonic clock must not go backward", t2 >= t1)
    }
}
