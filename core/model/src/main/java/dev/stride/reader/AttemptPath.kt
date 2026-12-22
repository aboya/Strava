package dev.stride.reader

import com.google.gson.JsonParser

// One attempt on a segment from its own start: the path with seconds since the start, and distance against time.
// Attempts come from different days, so the replay clock counts from each start.
class AttemptPath(val track: FlybyTrack, private val clock: List<Point>) {
    val meters = clock.last().meters

    // Share of the segment covered this many seconds after the start. Null before the start or after the finish.
    fun fraction(at: Double): Double? {
        if (at < clock.first().value || at > clock.last().value) return null
        val i = clock.indexOfFirst { it.value >= at }
        if (i == 0) return clock[0].meters / meters
        val a = clock[i - 1]
        val b = clock[i]
        return (a.meters + (b.meters - a.meters) * (at - a.value) / (b.value - a.value)) / meters
    }

    // Seconds from the start until this share of the segment.
    fun reached(fraction: Double) = clock.interpolate(meters * fraction.coerceIn(0.0, 1.0))
}

// Streams: time, distance, latlng and privacy of the whole activity. range is the effort's samples.
fun attemptPath(body: String, range: IntRange): AttemptPath {
    val data = JsonParser.parseString(body).asJsonObject
    val time = data.getAsJsonArray("time").map { it.asDouble }
    val distance = data.getAsJsonArray("distance").map { it.asDouble }
    val coords = data.getAsJsonArray("latlng")
    require(time.size == distance.size && time.size == coords.size() && range.first >= 0 && range.last < time.size &&
        range.first < range.last)
    val t0 = time[range.first]
    val d0 = distance[range.first]
    val route = requireNotNull(Route.fromCoordinates(coords, data.getAsJsonArray("privacy"))?.section(range))
    // FlybyTrack looks up times by point index, so number the visible points in order.
    val times = mutableListOf<Double>()
    val lines = route.segments.map { line ->
        line.mapNotNull { p ->
            val t = time[p.index] - t0
            if (times.isNotEmpty() && t <= times.last()) return@mapNotNull null
            times += t
            p.copy(index = times.lastIndex)
        }
    }.filter { it.size > 1 }
    require(lines.isNotEmpty())
    val clock = mutableListOf<Point>()
    for (i in range) {
        val point = Point(distance[i] - d0, time[i] - t0)
        val last = clock.lastOrNull()
        if (last != null && (point.value <= last.value || point.meters < last.meters)) continue
        clock += point
    }
    require(clock.size >= 2 && clock.last().meters > 0)
    return AttemptPath(FlybyTrack(Route(lines), times), clock)
}
