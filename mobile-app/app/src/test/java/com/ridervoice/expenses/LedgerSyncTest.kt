package com.ridervoice.expenses

import com.ridervoice.data.RecordedTrack
import com.ridervoice.data.local.entities.RawWaypointEntity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LedgerSyncTest {
    private val trip = Trip("Ride", listOf("Ana", "Max"), rideId = "my-ride")
    private val known = mapOf(trip.id to "first")
    private val saved = Ledger(listOf(trip), known)

    private fun response(versions: Map<String, String>, vararg trips: Trip) =
        JSONObject().put("versions", JSONObject(versions))
            .put("incoming", JSONArray(encodeTrips(trips.toList()))).toString()

    @Test fun automaticSyncIncludesOnlyLinkedGroupsAndRetainsPrivateEdits() {
        val shared = Trip("Pune", listOf("@ana", "@sam"), memberIds = listOf("", "uid-sam"))
        val ledger = decodeLedger(Ledger().edit(listOf(trip, shared)).encode())
        val batch = ledger.liveBatch()
        assertEquals(listOf(shared), batch.trips)
        val body = JSONObject(batch.request(true))
        assertEquals(1, body.getJSONArray("changes").length())
        assertEquals("uid-sam", body.getJSONArray("changes").getJSONObject(0).getJSONArray("memberIds").getString(1))
        assertFalse(body.toString().contains(trip.id))
        val accepted = ledger.acceptBatch(batch.merge(response(mapOf(shared.id to "rev")), "Copy"))
        assertEquals(setOf(trip.id), accepted.dirty)
        assertTrue(accepted.livePending.isEmpty())
        val removed = decodeLedger(accepted.edit(listOf(trip)).encode())
        assertEquals(shared.id, JSONObject(removed.liveBatch().request(true)).getJSONArray("remove").getString(0))
        assertEquals(setOf(shared.id), accepted.edit(listOf(trip, shared.copy(memberIds = emptyList()))).livePending)
    }

    @Test fun importsLocalGroupsThenSendsOnlyChanges() {
        val legacy = decodeLedger(encodeTrips(listOf(trip)))
        assertEquals(setOf(trip.id), legacy.dirty)
        val request = JSONObject(legacy.request())
        assertEquals("my-ride", request.getJSONArray("changes").getJSONObject(0).getString("rideId"))
        val synced = legacy.merge(response(known), "Copy")
        assertEquals(saved, synced)
        assertEquals(saved, decodeLedger(synced.encode()))
        assertEquals(0, JSONObject(synced.request()).getJSONArray("changes").length())
        assertEquals(saved, Ledger().merge(response(known, trip), "Copy"))
    }

    @Test fun offlineDeletionPersistsUntilConfirmedAndRemoteEditsWinOverStaleDeletes() {
        val deleted = decodeLedger(saved.edit(emptyList()).encode())
        assertEquals(trip.id, JSONObject(deleted.request()).getJSONArray("remove").getString(0))
        assertEquals(Ledger(), deleted.merge(response(emptyMap()), "Copy"))
        val next = trip.copy(name = "Updated")
        val restored = deleted.merge(response(mapOf(trip.id to "second"), next), "Copy")
        assertEquals(listOf(next), restored.trips)
        assertEquals(Ledger(), saved.merge(response(emptyMap()), "Copy"))
    }

    @Test fun concurrentEditsRetainLocalCopyButLostAcknowledgementsDoNotDuplicate() {
        val local = saved.edit(listOf(trip.copy(name = "Local")))
        val remote = trip.copy(name = "Remote")
        val versions = mapOf(trip.id to "second")
        val merged = local.merge(response(versions, remote), "Copy")
        assertEquals(listOf("Copy · Local", "Remote"), merged.trips.map { it.name })
        assertEquals(setOf(merged.trips.first().id), merged.dirty)
        val retry = local.merge(response(versions, local.trips.single()), "Copy")
        assertEquals(1, retry.trips.size)
        assertTrue(retry.dirty.isEmpty())
        val deletedElsewhere = local.merge(response(emptyMap()), "Copy")
        assertNotEquals(trip.id, deletedElsewhere.trips.single().id)
        assertTrue(deletedElsewhere.dirty.isNotEmpty())
    }

    @Test fun trackRoundTripPreservesEndpointsAndLimitsLongRecordings() {
        val points = List(RecordedTrack.LIMIT + 201) { index ->
            RawWaypointEntity(sessionId = "test", lat = 19.0 + index * 0.00001, lng = 73.0,
                speedMps = 20f, heading = 120f, timestamp = 1700000000000L + index)
        }
        val single = RecordedTrack.decode("one", RecordedTrack.encode(points.take(1))).single()
        assertEquals(points.first().timestamp, single.timestamp)
        assertEquals(points.first().lat, single.lat, 0.0)
        assertThrows(IllegalArgumentException::class.java) { RecordedTrack.encode(emptyList()) }
        val restored = RecordedTrack.decode("replay", RecordedTrack.encode(points))
        assertEquals(RecordedTrack.LIMIT, restored.size)
        assertEquals(points.first().timestamp, restored.first().timestamp)
        assertEquals(points.last().lat, restored.last().lat, 0.0000001)
        assertTrue(restored.all { it.sessionId == "replay" && it.speedMps == 20f })
        assertThrows(IllegalArgumentException::class.java) {
            RecordedTrack.decode("bad", RecordedTrack.encode(points.take(2).reversed()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RecordedTrack.decode("bad", RecordedTrack.encode(listOf(points[0], points[1].copy(lat = 180.0))))
        }
    }
}
