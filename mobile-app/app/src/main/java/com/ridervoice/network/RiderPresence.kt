package com.ridervoice.network

/** Reconcile initial connection and reconnect snapshots with the last audible room. */
internal class RiderPresence {
    data class Change(val id: String, val name: String?, val connected: Boolean)
    private val names = mutableMapOf<String, String?>()

    @Synchronized fun reset() = names.clear()

    @Synchronized fun update(remote: Map<String, String?>): List<Change> = buildList {
        for (id in names.keys - remote.keys) add(Change(id, names.remove(id), false))
        for ((id, raw) in remote) {
            val name = raw?.trim()?.takeIf { it.isNotBlank() && it != id } ?: names[id]
            if (id !in names) add(Change(id, name, true))
            names[id] = name
        }
    }
}
