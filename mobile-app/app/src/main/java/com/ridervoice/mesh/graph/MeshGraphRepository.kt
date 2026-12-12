package com.ridervoice.mesh.graph

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.link.MeshEndpoint
import com.ridervoice.mesh.protocol.AudioFormatId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Device = vertex, direct wireless connection = edge. No ordered list of devices is ever stored. */
data class MeshEdge(
    val from: String,
    val to: String,
    /** Only known for edges incident to this device; remote edges have no usable endpoint. */
    val endpoint: MeshEndpoint?,
    val lastSeenAt: Long,
    val expiresAt: Long,
    val bidirectional: Boolean
)

data class MeshNodeInfo(
    val deviceId: String,
    val displayName: String,
    val onlineIdTag: String? = null,
    val supportedFormats: Int? = null,
    val firstSeenAt: Long = 0L,
    val isAdjacencyStub: Boolean = false
)

/** Immutable view of the graph as known by one device. */
data class MeshGraphSnapshot(
    val selfId: String,
    val nodes: Map<String, MeshNodeInfo>,
    val edges: List<MeshEdge>,
    val version: Long
) {
    fun neighborsOf(id: String): List<String> =
        edges.filter { it.from == id || it.to == id }
            .map { if (it.from == id) it.to else it.from }
            .distinct().sorted()
}

data class DirectNeighbor(
    val deviceId: String,
    val name: String,
    val endpoint: MeshEndpoint,
    val lastSeen: Long,
    val endpoints: List<MeshEndpoint> = listOf(endpoint)
)

data class ForwardingView(
    val version: Long,
    val neighbors: List<DirectNeighbor>,
    val edges: List<MeshEdge> = emptyList(),
    val coveredBy: java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Set<String>> = java.util.concurrent.ConcurrentHashMap()
) {
    fun coveredBy(sourceId: String, previousHopId: String, now: Long): Set<String> {
        return coveredBy.computeIfAbsent(sourceId to previousHopId) {
            val set = HashSet<String>()
            for (e in edges) {
                if (!e.bidirectional || e.expiresAt <= now) continue
                if (e.from == sourceId || e.from == previousHopId) set.add(e.to)
                if (e.to == sourceId || e.to == previousHopId) set.add(e.from)
            }
            set
        }
    }
}

internal fun isStaleReport(prevEpoch: Int, prevSeq: Int, epoch: Int, seq: Int): Boolean =
    prevSeq != 0 && seq != 0 && prevEpoch == epoch && (seq - prevSeq) < 0

class MeshGraphRepository(
    private val selfId: String,
    private val selfName: String,
    private val clock: () -> Long,
    private val monotonicClock: () -> Long,
    private val neighborTimeoutMsProvider: () -> Long = { MeshConfig.ACTIVE_NEIGHBOR_TIMEOUT_MS },
    private val remoteReportTimeoutMsProvider: () -> Long = { MeshConfig.ACTIVE_REMOTE_REPORT_TIMEOUT_MS }
) {
    constructor(
        selfId: String,
        selfName: String,
        clock: () -> Long
    ) : this(
        selfId = selfId,
        selfName = selfName,
        clock = clock,
        monotonicClock = clock
    )
    var selfOnlineTagProvider: () -> String? = { null }
    var selfSupportedFormatsProvider: () -> Int = { AudioFormatId.BITMASK_ALL }

    companion object {
        const val MAX_ENDPOINTS_PER_NEIGHBOR = 2

        private fun endpointFamily(host: String): String? {
            if (host.startsWith("ble-")) return "ble"
            if (host.contains(':')) return "ipv6"
            val parts = host.split('.')
            if (parts.size != 4) return null
            return "${parts[0]}.${parts[1]}.${parts[2]}"
        }
    }

    private class Neighbor(
        var name: String,
        var endpoint: MeshEndpoint,
        var lastSeen: Long,
        var onlineIdTag: String? = null,
        var supportedFormats: Int? = null,
        val firstSeen: Long = lastSeen,
        val endpoints: LinkedHashMap<MeshEndpoint, Long> = linkedMapOf(endpoint to lastSeen)
    ) {
        fun recordEndpoint(ep: MeshEndpoint, seenAt: Long): Boolean {
            val family = endpointFamily(ep.host)
            var removedStaleSameFamily = false
            if (family != null) {
                val iter = endpoints.entries.iterator()
                while (iter.hasNext()) {
                    val existing = iter.next().key
                    if (existing != ep && endpointFamily(existing.host) == family) {
                        iter.remove()
                        removedStaleSameFamily = true
                    }
                }
            }
            val wasPresent = endpoints.remove(ep) != null
            endpoints[ep] = seenAt
            while (endpoints.size > MAX_ENDPOINTS_PER_NEIGHBOR) {
                val oldest = endpoints.keys.firstOrNull() ?: break
                endpoints.remove(oldest)
            }
            val preferred = endpoints.keys.maxByOrNull { transportPriority(it.host) } ?: ep
            val primaryChanged = endpoint != preferred
            endpoint = preferred
            return !wasPresent || removedStaleSameFamily || primaryChanged
        }

        private fun transportPriority(host: String): Int = when {
            host.contains(':') -> 3 // Wi-Fi Aware IPv6 high-bandwidth UDP
            host.startsWith("ble-") -> 1 // BLE L2CAP bridge
            else -> 2 // Local IPv4 LAN/P2P
        }
    }
    private class Report(
        var name: String,
        var neighbors: Set<String>,
        var lastSeen: Long,
        var sequence: Int = 0,
        var epoch: Int = 0,
        var onlineIdTag: String? = null,
        var supportedFormats: Int? = null,
        val firstSeen: Long = lastSeen
    )

    private val neighbors = LinkedHashMap<String, Neighbor>()
    private val reports = HashMap<String, Report>()
    private var version = 0L

    val graphRebuildCount = java.util.concurrent.atomic.AtomicLong(0L)
    private val _snapshots = MutableStateFlow(buildSnapshot())
    val snapshots: StateFlow<MeshGraphSnapshot> = _snapshots.asStateFlow()
    private var currentForwardingView: ForwardingView = buildForwardingView(_snapshots.value)

    @Synchronized
    fun forwardingView(): ForwardingView = currentForwardingView

    /**
     * @param hopCount 0 when received directly from [sourceId]; the sender is then a direct neighbor.
     * @param endpoint where the frame came from (only meaningful when hopCount == 0).
     * @return true if the graph structure or a neighbor endpoint changed.
     */
    @Synchronized
    fun onHello(
        sourceId: String,
        name: String,
        hopCount: Int,
        endpoint: MeshEndpoint,
        neighborIds: Collection<String>,
        sequence: Int = 0,
        epoch: Int = 0,
        onlineIdTag: String? = null,
        supportedFormats: Int? = AudioFormatId.BITMASK_PCM
    ): Boolean {
        if (sourceId == selfId) return false
        val now = monotonicClock()
        var changed = false
        if (hopCount == 0) {
            val n = neighbors[sourceId]
            if (n == null) {
                neighbors[sourceId] = Neighbor(name, endpoint, now, onlineIdTag, supportedFormats, now); changed = true
            } else {
                val epChanged = n.recordEndpoint(endpoint, now)
                if (epChanged || n.name != name || n.onlineIdTag != onlineIdTag || (supportedFormats != null && n.supportedFormats != supportedFormats)) changed = true
                n.name = name; n.lastSeen = now; n.onlineIdTag = onlineIdTag
                if (supportedFormats != null) n.supportedFormats = supportedFormats
            }
        }
        val set = neighborIds.filter { it != sourceId }.toSet()
        val r = reports[sourceId]
        if (r == null) {
            reports[sourceId] = Report(name, set, now, sequence, epoch, onlineIdTag, supportedFormats, now)
            changed = true
        } else {
            val isStale = isStaleReport(r.epoch, r.sequence, epoch, sequence)
            if (!isStale) {
                if (r.neighbors != set || r.name != name || r.epoch != epoch || r.onlineIdTag != onlineIdTag || (supportedFormats != null && r.supportedFormats != supportedFormats)) changed = true
                r.neighbors = set
                r.name = name
                r.lastSeen = now
                r.epoch = epoch
                r.onlineIdTag = onlineIdTag
                if (sequence != 0) r.sequence = sequence
                if (supportedFormats != null) r.supportedFormats = supportedFormats
            }
        }
        if (changed) {
            publish()
        } else {
            // Update lastSeen in forwardingView and snapshots in place without full snapshot rebuild
            val cur = currentForwardingView
            val snap = _snapshots.value
            val updated = cur.neighbors.map { n ->
                val live = neighbors[n.deviceId]
                if (live != null && live.lastSeen != n.lastSeen) {
                    DirectNeighbor(n.deviceId, n.name, n.endpoint, live.lastSeen, live.endpoints.keys.toList())
                } else n
            }
            val updatedEdges = snap.edges.map { edge ->
                if (edge.from == sourceId || edge.to == sourceId) {
                    val other = if (edge.from == sourceId) edge.to else edge.from
                    val directTimeoutMs = neighborTimeoutMsProvider()
                    val remoteTimeoutMs = remoteReportTimeoutMsProvider()
                    val directClaim = if (sourceId == selfId || other == selfId) {
                        val peerId = if (sourceId == selfId) other else sourceId
                        neighbors[peerId]?.let { it.lastSeen to (it.lastSeen + directTimeoutMs) }
                    } else null
                    val reportClaim = reports[sourceId]?.let { it.lastSeen to (it.lastSeen + remoteTimeoutMs) }
                    val reportOtherClaim = reports[other]?.let { it.lastSeen to (it.lastSeen + remoteTimeoutMs) }
                    val newLastSeen = maxOf(edge.lastSeenAt, directClaim?.first ?: 0L, reportClaim?.first ?: 0L, reportOtherClaim?.first ?: 0L)
                    val newExpiresAt = maxOf(edge.expiresAt, directClaim?.second ?: 0L, reportClaim?.second ?: 0L, reportOtherClaim?.second ?: 0L)
                    edge.copy(lastSeenAt = newLastSeen, expiresAt = newExpiresAt)
                } else edge
            }
            _snapshots.value = snap.copy(
                edges = updatedEdges
            )
            currentForwardingView = ForwardingView(
                version = cur.version,
                neighbors = updated,
                edges = updatedEdges,
                coveredBy = java.util.concurrent.ConcurrentHashMap()
            )
        }
        return changed
    }

    @Synchronized
    fun onBye(sourceId: String): Boolean {
        val a = neighbors.remove(sourceId) != null
        val b = reports.remove(sourceId) != null
        if (a || b) publish()
        return a || b
    }

    /** Drops timed-out neighbors and reports. Returns true if anything changed. */
    @Synchronized
    fun expire(): Boolean {
        val now = monotonicClock()
        var changed = false
        val directTimeoutMs = neighborTimeoutMsProvider()
        val remoteTimeoutMs = remoteReportTimeoutMsProvider()
        val dead = neighbors.filter { now - it.value.lastSeen > directTimeoutMs }.keys.toList()
        for (id in dead) {
            neighbors.remove(id)
            reports.remove(id)
            changed = true
        }
        for ((_, n) in neighbors) {
            val epIter = n.endpoints.entries.iterator()
            var prunedEp = false
            while (epIter.hasNext()) {
                val entry = epIter.next()
                if (now - entry.value > directTimeoutMs && n.endpoints.size > 1) {
                    epIter.remove()
                    prunedEp = true
                }
            }
            if (prunedEp) {
                val latestEp = n.endpoints.keys.lastOrNull()
                if (latestEp != null) {
                    n.endpoint = latestEp
                }
                changed = true
            }
        }
        val staleReports = reports.filter { now - it.value.lastSeen > remoteTimeoutMs }.keys.toList()
        for (id in staleReports) { reports.remove(id); changed = true }
        if (changed) publish()
        return changed
    }

    @Synchronized
    fun directNeighbors(): List<DirectNeighbor> =
        neighbors.entries.sortedBy { it.key }.map { DirectNeighbor(it.key, it.value.name, it.value.endpoint, it.value.lastSeen, it.value.endpoints.keys.toList()) }

    @Synchronized
    fun directNeighborIds(): List<String> = neighbors.keys.sorted()

    @Synchronized
    fun neighbor(id: String): DirectNeighbor? =
        neighbors[id]?.let { DirectNeighbor(id, it.name, it.endpoint, it.lastSeen, it.endpoints.keys.toList()) }

    @Synchronized
    fun reset() {
        neighbors.clear(); reports.clear(); publish()
    }

    @Synchronized
    fun currentSnapshot(): MeshGraphSnapshot = buildSnapshot()

    private fun publish() {
        version++
        val snap = buildSnapshot()
        _snapshots.value = snap
        currentForwardingView = buildForwardingView(snap)
    }

    private fun buildForwardingView(snap: MeshGraphSnapshot = buildSnapshot()): ForwardingView {
        val sorted = neighbors.entries.sortedBy { it.key }.map {
            DirectNeighbor(it.key, it.value.name, it.value.endpoint, it.value.lastSeen, it.value.endpoints.keys.toList())
        }
        return ForwardingView(
            version = version,
            neighbors = sorted,
            edges = snap.edges
        )
    }

    private fun buildSnapshot(): MeshGraphSnapshot {
        graphRebuildCount.incrementAndGet()
        val nodes = LinkedHashMap<String, MeshNodeInfo>()
        nodes[selfId] = MeshNodeInfo(selfId, selfName, selfOnlineTagProvider(), selfSupportedFormatsProvider(), 0L)
        neighbors.forEach { (id, n) -> nodes[id] = MeshNodeInfo(id, n.name, n.onlineIdTag, n.supportedFormats, n.firstSeen) }
        reports.forEach { (id, r) ->
            val existing = nodes[id]
            val tag = r.onlineIdTag ?: existing?.onlineIdTag
            val fmts = r.supportedFormats ?: existing?.supportedFormats
            val fs = existing?.firstSeenAt ?: r.firstSeen
            nodes[id] = MeshNodeInfo(id, r.name, tag, fmts, fs)
            r.neighbors.forEach { nid ->
                if (nid != selfId && !nodes.containsKey(nid)) {
                    nodes[nid] = MeshNodeInfo(nid, nid.take(8), null, null, r.lastSeen, isAdjacencyStub = true)
                }
            }
        }

        // reporter -> reported neighbor, with freshness
        class Claim(val lastSeen: Long, val expiresAt: Long, val endpoint: MeshEndpoint?)
        val claims = HashMap<Pair<String, String>, Claim>()
        val directTimeoutMs = neighborTimeoutMsProvider()
        val remoteTimeoutMs = remoteReportTimeoutMsProvider()
        neighbors.forEach { (id, n) ->
            claims[selfId to id] = Claim(n.lastSeen, n.lastSeen + directTimeoutMs, n.endpoint)
        }
        reports.forEach { (rid, r) ->
            r.neighbors.forEach { nid ->
                if (rid != selfId) claims[rid to nid] = Claim(r.lastSeen, r.lastSeen + remoteTimeoutMs, null)
            }
        }

        val seen = HashSet<Pair<String, String>>()
        val edges = ArrayList<MeshEdge>()
        for ((k, c) in claims.entries.sortedWith(compareBy({ it.key.first }, { it.key.second }))) {
            val key = if (k.first <= k.second) k else k.second to k.first
            if (!seen.add(key)) continue
            val reverse = claims[k.second to k.first]
            val ep = c.endpoint ?: reverse?.endpoint
            edges.add(
                MeshEdge(
                    from = key.first, to = key.second, endpoint = ep,
                    lastSeenAt = maxOf(c.lastSeen, reverse?.lastSeen ?: 0L),
                    expiresAt = maxOf(c.expiresAt, reverse?.expiresAt ?: 0L),
                    bidirectional = reverse != null
                )
            )
        }
        return MeshGraphSnapshot(selfId, nodes, edges, version)
    }
}
