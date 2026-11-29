package com.ridervoice.mesh.link.aware

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.convoy.ConvoyHash
import com.ridervoice.mesh.session.OfflineSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiAwareRealDeviceFixesTest {

    @Test
    fun tagBasedPassphraseAndInitiator_areSymmetricWithoutRosterSync() {
        val now = 1_000_000L
        val session = OfflineSession.create(now)
        val uuid = ConvoyHash.stableSessionUuid(session.sessionId)
        val tagA = ConvoyHash.computeProposerTag(uuid, "rider-alpha")
        val tagB = ConvoyHash.computeProposerTag(uuid, "rider-beta")

        val pskFromA = WifiAwareCredentials.derivePairPassphraseByTags(session, tagA, tagB)
        val pskFromB = WifiAwareCredentials.derivePairPassphraseByTags(session, tagB, tagA)
        assertNotNull(pskFromA)
        assertEquals(16, pskFromA!!.length)
        assertEquals(pskFromA, pskFromB)

        val aInit = WifiAwareCredentials.isInitiatorByTags(tagA, tagB)
        val bInit = WifiAwareCredentials.isInitiatorByTags(tagB, tagA)
        assertTrue(aInit != bInit)
    }

    @Test
    fun quantizeCoordE6_suppressesMicroGpsJitterWhilePreservingMovement() {
        val q1 = WifiAwareCredentials.quantizeCoordE6(18_520_010, stepE6 = 150)
        val q2 = WifiAwareCredentials.quantizeCoordE6(18_520_045, stepE6 = 150)
        assertEquals("Sub-15m GPS jitter must quantize identically", q1, q2)

        val qMoved = WifiAwareCredentials.quantizeCoordE6(18_520_300, stepE6 = 150)
        assertTrue(qMoved != q1)
    }

    @Test
    fun edgeTriggeredPresence_keepsDiscoveredPeerPast12sBeaconWindowUntilOnServiceLost() {
        val uuid = ConvoyHash.stableSessionUuid("room-edge")
        val peer = AwareChainLinkPlanner.DiscoveredAwarePeer(
            memberId = "rider-2",
            rosterIdx = 1,
            componentRootTag = ConvoyHash.computeProposerTag(uuid, "rider-2"),
            activeNdpCount = 0,
            maxNdpSessions = 2,
            distanceM = 10.0,
            discoveredAtMs = 1_000L,
            lastBeaconMs = 1_000L,
            isLost = false
        )
        val chain = listOf("rider-1", "rider-2")
        val decisionAfter60s = AwareChainLinkPlanner.planLinks(
            AwareChainLinkPlanner.PlannerInput(
                localMemberId = "rider-1",
                localRosterIdx = 0,
                localComponentRootTag = ConvoyHash.computeProposerTag(uuid, "rider-1"),
                maxNdpSessions = 2,
                plannedChain = chain,
                discoveredPeers = mapOf("rider-2" to peer),
                activeLinks = emptyMap(),
                graphAdjacency = emptyMap(),
                reachableMemberIds = setOf("rider-1"),
                nowMs = 60_000L,
                useEdgeTriggeredPresence = true
            )
        )
        assertEquals(listOf("rider-2"), decisionAfter60s.peersToInitiate)

        val decisionAfterLost = AwareChainLinkPlanner.planLinks(
            AwareChainLinkPlanner.PlannerInput(
                localMemberId = "rider-1",
                localRosterIdx = 0,
                localComponentRootTag = ConvoyHash.computeProposerTag(uuid, "rider-1"),
                maxNdpSessions = 2,
                plannedChain = chain,
                discoveredPeers = mapOf("rider-2" to peer.copy(isLost = true)),
                activeLinks = emptyMap(),
                graphAdjacency = emptyMap(),
                reachableMemberIds = setOf("rider-1"),
                nowMs = 60_000L,
                useEdgeTriggeredPresence = true
            )
        )
        assertEquals(emptyList<String>(), decisionAfterLost.peersToInitiate)
    }

    @Test
    fun monotonicZombieGrace_respectsStandbyTimeoutBeforeEvictingHealthyLink() {
        val uuid = ConvoyHash.stableSessionUuid("room-zombie")
        val link = AwareChainLinkPlanner.ActiveAwareLink(
            peerId = "rider-2",
            state = AwareChainLinkPlanner.AwareLinkState.ACTIVE,
            establishedAtMs = 1_000L,
            lastUdpAliveMs = 1_000L,
            isInitiator = true
        )
        // Standby timeout = 15s -> zombieGraceMs = 30s; at t=20s healthy idle link must NOT be evicted
        val d20s = AwareChainLinkPlanner.planLinks(
            AwareChainLinkPlanner.PlannerInput(
                localMemberId = "rider-1",
                localRosterIdx = 0,
                localComponentRootTag = ConvoyHash.computeProposerTag(uuid, "rider-1"),
                maxNdpSessions = 2,
                plannedChain = listOf("rider-1", "rider-2"),
                discoveredPeers = emptyMap(),
                activeLinks = mapOf("rider-2" to link),
                graphAdjacency = mapOf("rider-1" to setOf("rider-2")),
                reachableMemberIds = setOf("rider-1", "rider-2"),
                nowMs = 20_000L,
                directTimeoutMs = MeshConfig.STANDBY_NEIGHBOR_TIMEOUT_MS,
                expectUdpTraffic = true
            )
        )
        assertFalse(d20s.peersToEvict.contains("rider-2"))
    }
}
