package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.round

internal val flybyId = StravaIds.pattern

internal data class FlybyEntry(
    val id: String, val athleteId: String, val name: String, val meters: Double?,
    val correlation: Double?, val spatial: Double?, val crossing: Boolean,
    val title: String = "", val sport: String = "", val start: Long? = null, val elapsed: Int? = null
) {
    fun workout(avatar: String?, ownerId: String?): Workout {
        val date = start?.let {
            val local = Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault())
            calendarDate(local.toLocalDate()) + " · " + local.format(DateTimeFormatter.ofPattern("HH:mm"))
        }.orEmpty()
        val metrics = buildList {
            if (meters != null) add(Metric(MetricLabel.DISTANCE, String.format(Locale.getDefault(), "%.2f км", meters / 1000)))
            if (elapsed != null) add(Metric(MetricLabel.ELAPSED, duration(elapsed.toDouble())))
        }
        return Workout(id, name, title.ifBlank { "Тренировка" }, sport, date, metrics, 0, 0,
            mine = athleteId == ownerId, avatar = avatar, athleteId = athleteId, elapsedSeconds = elapsed)
    }
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.field(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim()
private fun JsonObject.number(key: String) = field(key)?.toDoubleOrNull()?.takeIf(Double::isFinite)

internal fun parseFlybyMatches(body: String, reference: String): List<FlybyEntry> {
    val root = JsonParser.parseString(body).asJsonObject
    val athletes = root.obj("athletes")
    fun entry(activity: JsonObject, match: JsonObject?): FlybyEntry? {
        val id = activity.field("id")?.takeIf(flybyId::matches) ?: return null
        val athlete = activity.field("athleteId")?.takeIf(flybyId::matches) ?: return null
        val name = athletes?.obj(athlete)?.field("firstName").orEmpty().ifBlank { "Спортсмен" }
        val c = match?.number("correlation")
        val s = match?.number("spatialCorrelation")
        val crossing = c != null && c <= .30 && match.number("closestDistance")?.let { it in 0.0..50.0 } == true
        val type = activity.field("activityType").orEmpty()
        return FlybyEntry(id, athlete, name, activity.number("distance")?.takeIf { it >= 0 },
            if (id == reference) 1.0 else c, if (id == reference) 1.0 else s, id != reference && crossing,
            activity.field("name").orEmpty(), Sport.labels[type] ?: type,
            activity.field("startTime")?.toLongOrNull()?.takeIf { it in 0..253402300799L },
            activity.field("elapsedTime")?.toIntOrNull()?.takeIf { it > 0 })
    }
    val main = requireNotNull(root.obj("activity")?.let { entry(it, null) })
    require(main.id == reference)
    val others = root["matches"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { item ->
        val row = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        row.obj("otherActivity")?.let { entry(it, row.obj("correlation")) }
    }.orEmpty()
    // The reference can also occur in matches. Two activities by the same athlete are distinct.
    return (listOf(main) + others.asReversed()).distinctBy { it.id }
}

// Stream times are absolute seconds for every athlete. Float loses whole minutes at this magnitude.
internal data class FlybyMatch(val reference: Double, val time: Double)

internal class FlybyTrack(val route: Route, val times: List<Double>, val matches: List<FlybyMatch> = emptyList()) {
    val start = times.first()
    val end = times.last()

    fun continuous(from: Double, to: Double): Boolean =
        route.segments.any { from >= times[it.first().index] && to <= times[it.last().index] }

    fun at(time: Double): MapPoint? {
        if (time !in start..end) return null
        val line = route.segments.firstOrNull { time in times[it.first().index]..times[it.last().index] } ?: return null
        val index = line.binarySearchBy(time) { times[it.index] }
        if (index >= 0) return line[index]
        val a = line[-index - 2]
        val b = line[-index - 1]
        val t = (time - times[a.index]) / (times[b.index] - times[a.index])
        return MapPoint(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
    }
}

internal fun parseFlybyTrack(body: String): FlybyTrack {
    val root = JsonParser.parseString(body).asJsonObject
    val stream = root.getAsJsonArray("stream")
    val lines = mutableListOf<List<MapPoint>>()
    val times = mutableListOf<Double>()
    var line = mutableListOf<MapPoint>()
    var lastX: Double? = null
    fun finish() {
        if (line.isNotEmpty()) lines.add(line)
        line = mutableListOf()
    }
    for (sample in stream) {
        val row = sample.takeIf { it.isJsonObject }?.asJsonObject
        val time = row?.number("time")
        val point = row?.obj("point")
        val lat = point?.number("lat")
        val lon = point?.number("lng")
        if (time == null || lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            finish()
            continue
        }
        if (times.isNotEmpty() && time <= times.last()) continue
        val p = geoPoint(lat, lon)
        val x = p.x + (lastX?.let { round(it - p.x) } ?: 0.0)
        line.add(p.copy(x = x, index = times.size))
        times.add(time)
        lastX = x
    }
    finish()
    require(lines.any { it.size > 1 })
    val pairs = root["compare"]?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { item ->
            val row = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            FlybyMatch(row.number("referenceTime") ?: return@mapNotNull null,
                row.number("time") ?: return@mapNotNull null)
        }.orEmpty()
    return FlybyTrack(Route(lines), times, pairs)
}
