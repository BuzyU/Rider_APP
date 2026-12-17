package com.ridervoice.expenses

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Versions and local edits are committed in the same atomic file as the groups. */
internal data class Ledger(
    val trips: List<Trip> = emptyList(),
    val known: Map<String, String> = emptyMap(),
    val dirty: Set<String> = emptySet()
) {
    fun edit(next: List<Trip>): Ledger {
        val before = trips.associateBy { it.id }
        val changes = next.filter { it.id in dirty || it != before[it.id] }.map { it.id }.toSet()
        return copy(trips = next, dirty = changes)
    }

    fun encode(): String = JSONObject()
        .put("trips", JSONArray(encodeTrips(trips)))
        .put("known", JSONObject(known))
        .put("dirty", JSONArray(dirty)).toString()

    fun request(): String = JSONObject()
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
                val duplicate = trip.copy(id = UUID.randomUUID().toString(),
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
        List(dirty.length()) { dirty.getString(it) }.toSet())
}

private fun JSONObject.stringMap() = keys().asSequence().associateWith { getString(it) }
