package com.ridervoice.mesh.topology

import com.ridervoice.mesh.MeshConfig
import com.ridervoice.mesh.convoy.ConvoyHash
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Computes an orientation-independent linear Bus/Chain ("daisy-hop") topology plan
 * over `n <= MAX_DEVICES` riders using local tangent-plane projection and an exact
 * minimum-length Hamiltonian path search (`n! <= 720`).
 */
object TopologyEngine {

    fun computePlan(
        meshParticipants: List<String>,
        positions: Map<String, PositionFix>,
        dualP2pCapableIds: Set<String> = emptySet(),
        currentHostId: String? = null,
        electionEpoch: Int = 0,
        starRangeThresholdM: Double = 50.0,
        preferChainMode: Boolean = true
    ): TopologyPlan {
        if (meshParticipants.isEmpty()) {
            return TopologyPlan(
                isChainMode = false,
                orderedChain = emptyList(),
                roles = emptyMap(),
                segments = emptyList(),
                starGoId = null,
                electionEpoch = electionEpoch
            )
        }

        if (meshParticipants.size == 1) {
            val singleId = meshParticipants.first()
            return TopologyPlan(
                isChainMode = false,
                orderedChain = listOf(singleId),
                roles = mapOf(singleId to TopologyRole.CHAIN_LEAF),
                segments = emptyList(),
                starGoId = null,
                electionEpoch = electionEpoch
            )
        }

        val validPositioned = meshParticipants.filter { positions[it]?.isAccurate() == true }
        val orientedPositioned: List<String> = if (validPositioned.size >= 2) {
            val lat0 = validPositioned.map { positions[it]!!.latDeg }.average()
            val lon0 = validPositioned.map { positions[it]!!.lonDeg }.average()
            val cosLat0 = cos(Math.toRadians(lat0))
            val projected = validPositioned.associateWith { id ->
                val fix = positions[id]!!
                val xM = (fix.lonDeg - lon0) * 111_320.0 * cosLat0
                val yM = (fix.latDeg - lat0) * 111_132.0
                xM to yM
            }
            val bestPath = findMinLengthHamiltonianPath(validPositioned, projected)
            if (compareIds(bestPath.first(), bestPath.last()) > 0) {
                bestPath.reversed()
            } else {
                bestPath
            }
        } else {
            emptyList()
        }

        val unpositioned = meshParticipants
            .filter { it !in orientedPositioned }
            .sortedWith { a, b -> compareIds(a, b) }
        val oriented = orientedPositioned + unpositioned

        val roles = LinkedHashMap<String, TopologyRole>(oriented.size)
        for ((idx, memberId) in oriented.withIndex()) {
            roles[memberId] = if (idx == 0 || idx == oriented.lastIndex) {
                TopologyRole.CHAIN_LEAF
            } else {
                TopologyRole.CHAIN_BRIDGE
            }
        }

        val rosterIndexById = meshParticipants.withIndex().associate { it.value to it.index }
        val segments = ArrayList<ChainSegment>(oriented.size - 1)
        for (i in 0 until oriented.size - 1) {
            val leftId = oriented[i]
            val rightId = oriented[i + 1]
            segments.add(
                ChainSegment(
                    goMemberId = leftId,
                    clientMemberId = rightId,
                    goRosterIdx = rosterIndexById[leftId] ?: i,
                    clientRosterIdx = rosterIndexById[rightId] ?: (i + 1)
                )
            )
        }

        return TopologyPlan(
            isChainMode = true,
            orderedChain = oriented,
            roles = roles,
            segments = segments,
            starGoId = null,
            electionEpoch = electionEpoch
        )
    }

    private fun compareIds(a: String, b: String): Int =
        ConvoyHash.compareUtf8Bytes(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private fun findMinLengthHamiltonianPath(
        nodes: List<String>,
        projected: Map<String, Pair<Double, Double>>
    ): List<String> {
        val n = nodes.size
        val used = BooleanArray(n)
        val current = ArrayList<String>(n)
        var bestLength = Double.POSITIVE_INFINITY
        var bestPath: List<String> = nodes

        fun totalPathLength(path: List<String>): Double {
            var sum = 0.0
            for (i in 0 until path.size - 1) {
                val (x1, y1) = projected[path[i]]!!
                val (x2, y2) = projected[path[i + 1]]!!
                sum += hypot(x2 - x1, y2 - y1)
            }
            return sum
        }

        fun comparePaths(a: List<String>, b: List<String>): Int {
            for (i in a.indices) {
                val c = compareIds(a[i], b[i])
                if (c != 0) return c
            }
            return 0
        }

        fun search(depth: Int, accumLength: Double) {
            if (accumLength > bestLength + 1e-6) return
            if (depth == n) {
                val len = totalPathLength(current)
                val normalized = if (compareIds(current.first(), current.last()) > 0) {
                    current.reversed()
                } else {
                    current.toList()
                }
                if (len < bestLength - 1e-6 ||
                    (kotlin.math.abs(len - bestLength) <= 1e-6 && comparePaths(normalized, bestPath) < 0)
                ) {
                    bestLength = len
                    bestPath = current.toList()
                }
                return
            }
            for (i in 0 until n) {
                if (used[i]) continue
                used[i] = true
                val nextId = nodes[i]
                val stepLen = if (current.isEmpty()) {
                    0.0
                } else {
                    val (x1, y1) = projected[current.last()]!!
                    val (x2, y2) = projected[nextId]!!
                    hypot(x2 - x1, y2 - y1)
                }
                current.add(nextId)
                search(depth + 1, accumLength + stepLen)
                current.removeAt(current.size - 1)
                used[i] = false
            }
        }

        search(0, 0.0)
        return bestPath
    }
}
