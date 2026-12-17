package com.ridervoice.expenses

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Versions and local edits are committed in the same atomic file as the groups. */
internal data class Ledger(
    val trips: List<Trip> = emptyList(),
    val known: Map<String, String> = emptyMap(),
    val dirty: Set<String> = emptySet(),
    val livePending: Set<String> = emptySet()
) {
    fun edit(next: List<Trip>): Ledger {
        val before = trips.associateBy { it.id }
        val changes = next.filter { it.id in dirty || it != before[it.id] }.map { it.id }.toSet()
        require(next.none { it.sharedWithMe })
        val live = (trips + next).filter { it.live }.map { it.id }.toSet()
        val pending = (livePending + live).intersect(changes + (known.keys - next.map { it.id }.toSet()))
        return copy(trips = next, dirty = changes, livePending = pending)
    }

    fun encode(): String = JSONObject()
        .put("trips", JSONArray(encodeTrips(trips)))
        .put("known", JSONObject(known))
        .put("livePending", JSONArray(livePending))
        .put("dirty", JSONArray(dirty)).toString()

    // Automatic sync is limited to explicitly shared groups. Other local changes stay private.
    fun liveBatch(): Ledger = Ledger(trips.filter { it.id in livePending },
        known.filterKeys { it in livePending }, dirty.intersect(livePending), livePending)

    fun acceptBatch(batch: Ledger, sent: Set<String> = livePending): Ledger {
        val retained = trips.filterNot { it.id in sent }
        return Ledger(batch.trips + retained, (known - sent) + batch.known,
            (dirty - sent) + batch.dirty, livePending - sent)
    }

    fun request(liveOnly: Boolean = false): String = JSONObject()
        .apply { if (liveOnly) put("liveIds", JSONArray(livePending)) }
        .put("known", JSONObject(known))
        .put("changes", JSONArray(encodeTrips(trips.filter { it.id in dirty })))
        .put("remove", JSONArray(known.keys - trips.map { it.id }.toSet())).toString()

    fun merge(response: String, copyLabel: String): Ledger {
        val data = JSONObject(response)
        val versions = data.getJSONObject("versions").stringMap()
        val incoming = decodeTrips(data.getJSONArray("incoming").toString()).associateBy { it.id }
        val local = trips.associateBy { it.id }
        val merged = mutableListOf<Trip>()
        val pending = mutableSetOf<String>()
        for (trip in trips) {
            val remote = incoming[trip.id]
            // Another device changed or deleted a group while this device was offline.
            // A lost acknowledgement with identical contents is safe to accept as-is.
            if (trip.id in dirty && (remote != null || trip.id !in versions) && remote != trip) {
                val duplicate = trip.copy(id = UUID.randomUUID().toString(), memberIds = emptyList(),
                    name = (copyLabel + " · " + trip.name).take(60))
                pending.add(duplicate.id)
                merged.add(duplicate)
            }
            if (trip.id in versions) merged.add(remote ?: trip)
        }
        merged.addAll(incoming.values.filter { it.id !in local })
        require(merged.map { it.id }.toSet() == versions.keys + pending)
        return Ledger(merged, versions, pending)
    }
}

internal fun decodeLedger(json: String): Ledger {
    // Import the original local-only format without losing unsynced groups.
    if (json.trimStart().startsWith("[")) return Ledger().edit(decodeTrips(json))
    val obj = JSONObject(json)
    val dirty = obj.getJSONArray("dirty")
    return Ledger(decodeTrips(obj.getJSONArray("trips").toString()), obj.getJSONObject("known").stringMap(),
        List(dirty.length()) { dirty.getString(it) }.toSet(),
        obj.optJSONArray("livePending")?.let { ids -> List(ids.length()) { ids.getString(it) }.toSet() }.orEmpty())
}

private fun JSONObject.stringMap() = keys().asSequence().associateWith { getString(it) }
