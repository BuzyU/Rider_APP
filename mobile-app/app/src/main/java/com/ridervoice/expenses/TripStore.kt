package com.ridervoice.expenses

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest

/** Private, account-scoped storage independent of the ride and diagnostics databases. */
internal class TripStore(directory: File, uid: String) {
    private val file: File

    init {
        require(uid.isNotBlank())
        val key = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
            .joinToString("") { "%02x".format(it) }
        file = File(directory, "expenses-v1-$key.json")
    }

    fun read(): List<Trip> = readLedger().trips

    fun readLedger(): Ledger {
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            return Ledger()
        }
        return decodeLedger(bytes.decodeToString())
    }

    fun write(trips: List<Trip>) = writeLedger(readLedger().edit(trips))

    fun writeLedger(ledger: Ledger) {
        val bytes = ledger.encode().toByteArray()
        // Stage in the same directory. An unsuccessful replace must propagate to the UI.
        val pending = File(file.parentFile, file.name + ".pending")
        try {
            pending.outputStream().use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            Files.move(pending.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            pending.delete()
        }
    }
}

internal fun encodeTrips(trips: List<Trip>): String = JSONArray(trips.map { trip ->
    JSONObject().apply {
        require(!trip.sharedWithMe)
        put("id", trip.id)
        if (trip.live) put("memberIds", JSONArray(trip.memberIds))
        trip.rideId?.let { put("rideId", it) }
        put("name", trip.name)
        put("riders", JSONArray(trip.riders))
        put("entries", JSONArray(trip.entries.map { entry ->
            JSONObject().apply {
                put("time", entry.time)
                put("amount", entry.amount)
                when (entry) {
                    is Expense -> {
                        put("type", "bill")
                        put("payer", entry.payer)
                        put("title", entry.title)
                        put("mode", entry.mode.name)
                        put("shares", JSONObject(entry.shares.mapKeys { it.key.toString() }))
                        put("extras", JSONObject(entry.extras.mapKeys { it.key.toString() }))
                    }
                    is Repayment -> {
                        put("type", "payment")
                        put("from", entry.from)
                        put("to", entry.to)
                    }
                }
            }
        }))
    }
}).toString()

internal fun decodeTrips(json: String, shared: Boolean = false): List<Trip> = JSONArray(json).mapObjects { trip ->
    val riders = trip.getJSONArray("riders")
    Trip(
        name = trip.getString("name"),
        id = trip.getString("id"),
        rideId = trip.optString("rideId").takeIf { !shared && it.isNotBlank() },
        viewer = if (shared) trip.getInt("viewer").also { require(it > 0) } else 0,
        sender = if (shared) trip.getString("sender") else null,
        memberIds = trip.optJSONArray("memberIds")?.let { ids -> List(ids.length()) { ids.getString(it) } }.orEmpty(),
        riders = List(riders.length()) { riders.getString(it) },
        entries = trip.getJSONArray("entries").mapObjects { entry ->
            val amount = entry.getLong("amount")
            val time = entry.getLong("time")
            when (entry.getString("type")) {
                "payment" -> Repayment(entry.getInt("from"), entry.getInt("to"), amount, time)
                "bill" -> Expense(
                    entry.getString("title"), entry.getInt("payer"), amount,
                    entry.amountMap("shares"), SplitMode.valueOf(entry.getString("mode")),
                    entry.amountMap("extras"), time
                )
                else -> error("Unknown expense entry")
            }
        }
    )
}

private fun JSONObject.amountMap(key: String): Map<Int, Long> {
    val obj = getJSONObject(key)
    return obj.keys().asSequence().associate { it.toInt() to obj.getLong(it) }
}

private fun <T> JSONArray.mapObjects(transform: (JSONObject) -> T) =
    List(length()) { transform(getJSONObject(it)) }
