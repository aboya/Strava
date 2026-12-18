package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.roundToLong

internal data class MapSegment(
    val route: Route?, val athletes: Int?, val attempts: Int?, val elevations: List<Point>,
    val starred: Boolean?, val leader: SegmentEffort?, val recordLabel: String,
    val meters: Double?, val grade: Double?, val gain: Double?,
    val record: SegmentEffort?, val viewer: String?, val hasPersonalResult: Boolean,
    val sport: String? = null
) {
    companion object {
        private fun JsonObject.text(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        private fun JsonObject.id(name: String) = text(name).takeIf { it.matches(Regex("[1-9][0-9]{0,19}")) }
        private fun JsonObject.obj(name: String) = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
        private fun JsonObject.array(name: String) = get(name)?.takeIf { it.isJsonArray }?.asJsonArray
        private fun JsonObject.number(name: String) = text(name).toDoubleOrNull()?.takeIf(Double::isFinite)

        fun parse(html: String, id: String): MapSegment {
            val p = SegmentOverview.pageProps(html, id)
            val streams = p.obj("streams")
            val route = streams?.array("location")?.let { Route.fromCoordinates(it) }
            val distance = streams?.array("distance")
            val elevation = streams?.array("elevation")
            val points = if (distance == null || elevation == null || distance.size() != elevation.size()) emptyList()
            else (0 until distance.size()).mapNotNull { i ->
                fun value(v: com.google.gson.JsonElement) = v.takeIf { it.isJsonPrimitive }?.asString
                    ?.toDoubleOrNull()?.takeIf(Double::isFinite)
                Point(value(distance[i]) ?: return@mapNotNull null, value(elevation[i]) ?: return@mapNotNull null)
            }
            val metrics = p.obj("measurements")
            val meters = metrics?.number("distance")
            val records = p.array("topSegmentEfforts")?.mapNotNull { it.takeIf { it.isJsonObject }?.asJsonObject }
            fun record(type: String): SegmentEffort? {
                val e = records?.firstOrNull { it.text("leaderboardType").equals(type, true) }
                    ?.obj("leaderboardEffort") ?: return null
                val athlete = e.obj("athlete")
                val person = athlete?.id("id")?.let {
                    val name = listOf(athlete.text("firstName"), athlete.text("lastName")).joinToString(" ").trim()
                    Person(it, name.ifBlank { "Спортсмен" }, athlete.text("profileImageUrl").ifEmpty { null })
                }
                return SegmentEffort(e.id("segmentEffortId") ?: e.id("id") ?: return null,
                    e.obj("timing")?.number("elapsedTime")?.takeIf { it > 0 } ?: return null,
                    e.obj("activity")?.id("id") ?: return null, e.obj("temporality")?.text("startDateLocal").orEmpty(),
                    person = person, rank = 1)
            }
            val kom = record("Kom")
            val initial = p.obj("initialLeaderboard")?.let { board ->
                runCatching { SegmentPage.parse(board.toString(), meters, BoardFilter.ALL, 1) }
                    .getOrNull()
            }
            val leader = kom ?: record("Overall") ?: initial?.rows?.firstOrNull { it.rank == 1 }?.copy(date = "")
            val viewer = p.obj("viewingAthlete")?.id("id")
            val personal = p.personalRecord(meters) ?: initial?.record
                ?: initial?.rows?.firstOrNull { viewer != null && it.person?.id == viewer }
            return MapSegment(route, p.text("totalAthletes").toIntOrNull(), p.text("totalEfforts").toIntOrNull(),
                points, p.text("isStarred").toBooleanStrictOrNull(), leader, if (kom != null) "KOM" else "Лидер",
                meters, metrics?.number("avgGrade"), metrics?.number("elevGain"),
                personal, viewer, personal != null || initial?.personalRank != null ||
                    (p.text("athleteEffortCount").toIntOrNull() ?: 0) > 0,
                p.obj("metadata")?.text("activityType"))
        }
    }
}

// Use the attempt's own locations and sample times, never the segment overview polyline.
internal fun effortTrack(body: String, effort: SegmentEffort): GpxTrack {
    val range = requireNotNull(effort.range)
    val data = JsonParser.parseString(body).asJsonObject
    val times = data.getAsJsonArray("time")
    val coords = data.getAsJsonArray("latlng")
    require(times.size() == coords.size() && range.first >= 0 && range.last < times.size())
    val route = requireNotNull(Route.fromCoordinates(coords, data.getAsJsonArray("privacy"))?.section(range))
    // Reject partial attempts, including privacy gaps and invalid locations.
    require(route.segments.singleOrNull()?.size == range.count())
    fun seconds(i: Int) = times[i].asDouble.also { require(it.isFinite() && it >= 0) }
    val first = seconds(range.first)
    require(abs(seconds(range.last) - first - effort.seconds) < 1)
    val utc = effort.startInstant ?: runCatching { Instant.parse(effort.date) }.getOrNull()
    // Keep a precise local start when given. A date or a rounded activity time is not an effort start.
    val local = if (utc == null) runCatching { LocalDateTime.parse(effort.date) }.getOrNull() else null
    var previous = -1L
    val dates = range.associateWith { i ->
        val elapsed = ((seconds(i) - first) * 1000).roundToLong()
        require(elapsed > previous)
        previous = elapsed
        local?.plusNanos(elapsed * 1_000_000)?.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            ?: (utc ?: Instant.EPOCH).plusMillis(elapsed).toString()
    }
    return GpxTrack(route.segments, dates)
}

// Where the start of a whole-activity GPX comes from. RELATIVE writes times from 1970-01-01T00:00:00Z.
internal enum class GpxClock { PAGE, SEGMENT, FLYBY, RELATIVE }

internal class ActivityGpx(val track: GpxTrack, val clock: GpxClock)

internal fun streamTimes(body: String): List<Double> =
    JsonParser.parseString(body).asJsonObject.getAsJsonArray("time").map { it.asDouble }

// A segment effort with a UTC start fixes the activity start: subtract its first sample time.
internal fun segmentStart(efforts: List<SegmentEffort>, times: List<Double>): Instant? = efforts.firstNotNullOfOrNull { e ->
    val at = e.startInstant ?: return@firstNotNullOfOrNull null
    val seconds = e.range?.first?.let(times::getOrNull)?.takeIf { it.isFinite() && it >= 0 } ?: return@firstNotNullOfOrNull null
    at.minusMillis((seconds * 1000).roundToLong())
}

// The whole activity, like the Analyze Effort export: every visible location with its own sample time.
// Privacy zones and invalid fixes split the track into separate trkseg elements.
internal fun activityTrack(body: String, start: Instant?, clock: GpxClock): ActivityGpx {
    val data = JsonParser.parseString(body).asJsonObject
    val times = data.getAsJsonArray("time")
    val coords = data.getAsJsonArray("latlng")
    require(times.size() == coords.size())
    val route = requireNotNull(Route.fromCoordinates(coords, data.getAsJsonArray("privacy")))
    val origin = start ?: Instant.EPOCH
    var previous = -1L
    val dates = route.segments.flatten().associate { p ->
        val seconds = times[p.index].asDouble
        require(seconds.isFinite() && seconds >= 0)
        val elapsed = (seconds * 1000).roundToLong()
        require(elapsed >= previous)
        previous = elapsed
        p.index to origin.plusMillis(elapsed).toString()
    }
    return ActivityGpx(GpxTrack(route.segments, dates), if (start == null) GpxClock.RELATIVE else clock)
}
