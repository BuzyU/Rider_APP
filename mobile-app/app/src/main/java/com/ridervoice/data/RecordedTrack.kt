package com.ridervoice.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.ridervoice.data.local.entities.RawWaypointEntity

/** The phone keeps its full recording. Bound uploads and preserve both ends of long routes. */
internal object RecordedTrack {
    const val LIMIT = 12_000

    fun encode(points: List<RawWaypointEntity>): JsonObject {
        require(points.isNotEmpty())
        val count = minOf(points.size, LIMIT)
        val track = JsonArray()
        repeat(count) { i ->
            val point = points[(i.toLong() * points.lastIndex / (count - 1).coerceAtLeast(1)).toInt()]
            track.add(JsonArray().apply {
                add(point.timestamp)
                add(point.lat)
                add(point.lng)
                add(point.speedMps)
                add(point.heading)
            })
        }
        return JsonObject().apply { add("points", track) }
    }

    fun decode(id: String, body: JsonObject): List<RawWaypointEntity> {
        val points = body.getAsJsonArray("points")
        require(points.size() in 1..LIMIT)
        var previous = 0L
        return points.map {
            val p = it.asJsonArray
            require(p.size() == 5)
            val time = p[0].asLong
            val lat = p[1].asDouble
            val lng = p[2].asDouble
            val speed = p[3].asFloat
            val heading = p[4].asFloat
            require(time > 0 && time >= previous && lat in -90.0..90.0 && lng in -180.0..180.0 &&
                speed in 0f..500f && heading in -360f..360f)
            previous = time
            RawWaypointEntity(sessionId = id, timestamp = time, lat = lat, lng = lng,
                speedMps = speed, heading = heading)
        }
    }
}
