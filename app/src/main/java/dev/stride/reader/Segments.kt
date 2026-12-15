package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val numberId = Regex("[1-9][0-9]{0,19}")
private fun JsonObject.value(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
private fun JsonObject.id(key: String) = value(key).takeIf(numberId::matches)
private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.plain(key: String) = value(key).let { if ('<' in it || '&' in it) Jsoup.parseBodyFragment(it).text() else it }
private fun JsonObject.number(key: String) = plain(key).substringBefore(' ').replace(',', '.')
    .toDoubleOrNull()?.takeIf(Double::isFinite)

private val dateFormats = listOf("MMM d, yyyy", "MMMM d, yyyy", "M/d/yyyy", "yyyy-MM-dd", "d MMM yyyy",
    "d MMMM yyyy", "MMM d, yy", "M/d/yy").map { DateTimeFormatter.ofPattern(it, Locale.US) }
private val activityTime = DateTimeFormatter.ofPattern("h:mm a 'on' EEEE, MMMM d, yyyy", Locale.US)
private val shortDate = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.forLanguageTag("ru"))

internal fun segmentDate(value: String): LocalDateTime? {
    if (value.isBlank()) return null
    runCatching { return LocalDateTime.parse(value.take(19).replace(' ', 'T')) }
    runCatching { return LocalDateTime.parse(value, activityTime) }
    for (format in dateFormats) {
        runCatching { return LocalDate.parse(value, format).atStartOfDay() }
    }
    return null
}

internal fun JsonObject.effortPulse() =
    (number("avg_hr_raw") ?: number("avg_heart_rate") ?: number("avg_hr") ?: number("average_heartrate"))
        ?.takeIf { it > 0 }?.roundToInt()

internal fun JsonObject.effortWatts() =
    (number("avg_watts_raw") ?: number("avg_watts") ?: number("average_watts"))
        ?.takeIf { it >= 0 && value("has_watts") != "false" }?.roundToInt()

internal data class SegmentEffort(
    val id: String, val seconds: Double, val activityId: String? = null,
    val date: String = "", val pace: String = "", val pulse: Int? = null, val watts: Int? = null,
    val person: Person? = null, val rank: Int? = null, val range: IntRange? = null,
    val startInstant: java.time.Instant? = null
) {
    val start = segmentDate(date)
    val day get() = start?.format(shortDate) ?: date
    val time get() = duration(seconds)
    fun stats() = listOfNotNull(pace.ifBlank { null }, pulse?.let { "$it bpm" }, watts?.let { "$it W" })
        .joinToString(", ")

    fun workout(activity: String, sport: String, mine: Boolean) =
        Workout(activity, person?.name ?: if (mine) "Вы" else "", "", sport, day, emptyList(), 0, 0,
            mine = mine, avatar = person?.avatar, athleteId = person?.id)

    companion object {
        fun parse(row: JsonObject, meters: Double?, fallbackDate: String = ""): SegmentEffort? {
            val e = row.get("segment_effort")?.takeIf { it.isJsonObject }?.asJsonObject ?: row
            val id = e.id("id") ?: e.id("segment_effort_id") ?: return null
            val elapsed = e.plain("elapsed_time")
            val seconds = (e.number("elapsed_time_raw") ?: clockSeconds(elapsed)?.toDouble()
                ?: elapsed.toDoubleOrNull())?.takeIf { it in 0.01..Int.MAX_VALUE.toDouble() } ?: return null
            val pace = e.plain("avg_speed").takeIf { ':' in it }
                ?: meters?.takeIf { it > 0 }?.let { duration(seconds * 1000 / it) + " /km" }
                ?: e.plain("avg_speed")
            val athlete = e.get("athlete")?.takeIf { it.isJsonObject }?.asJsonObject
            val person = (e.id("athlete_id_str") ?: e.id("athlete_id") ?: athlete?.id("id"))?.let {
                val name = e.plain("display_name_raw").ifBlank { e.plain("display_name") }.ifBlank { e.plain("athlete_name") }
                    .ifBlank { athlete?.plain("name").orEmpty() }.ifBlank { "Спортсмен" }
                val image = listOf(e.value("photo"), e.value("avatar_url"), e.value("athlete_avatar"), e.value("athlete_profile"),
                    e.value("athlete_profile_medium"), athlete?.value("avatar_url"), athlete?.value("profile_medium"))
                    .firstOrNull { it?.startsWith("https://") == true }
                Person(it, name, image)
            }
            val first = e.value("start_index").toIntOrNull()
            val last = e.value("end_index").toIntOrNull()
            val range = if (first != null && first >= 0 && last != null && last > first) first..last else null
            val rawDate = e.value("start_date_local_raw").takeIf { segmentDate(it) != null }
            return SegmentEffort(id, seconds, e.id("activity_id_str") ?: e.id("activity_id"),
                rawDate ?: e.plain("start_date_local").ifBlank { e.plain("start_date") }.ifBlank { fallbackDate }, pace,
                e.effortPulse(), e.effortWatts(),
                person, (e.value("rank").toIntOrNull() ?: row.value("rank").toIntOrNull())?.takeIf { it > 0 }, range)
        }
    }
}

internal data class Segment(val id: String, val name: String, val distance: String, val meters: Double?,
                            val gain: String, val grade: String, val map: String?, val effort: SegmentEffort) {
    companion object {
        fun parse(e: JsonObject, name: String, award: JsonObject?, activityDate: String): Segment? {
            val id = e.id("segment_id") ?: return null
            val distance = e.plain("distance")
            val meters = award?.number("distance") ?: e.number("distance")?.let {
                when {
                    "km" in distance || "км" in distance -> it * 1000
                    "mi" in distance -> it * 1609.344
                    else -> it
                }
            }
            val result = SegmentEffort.parse(e, meters, award?.value("start_date_local")
                ?.takeIf { it.isNotBlank() } ?: activityDate) ?: return null
            val instant = award?.value("start_date")?.let { runCatching { java.time.Instant.parse(it) }.getOrNull() }
            return Segment(id, name, distance, meters, e.plain("elev_gain"), e.plain("avg_grade"),
                e.value("static_map_url").ifBlank { null }, result.copy(startInstant = instant))
        }
    }
}

private fun JsonObject.personalAttempt(meters: Double?): SegmentEffort? {
    val id = id("id") ?: id("segmentEffortId") ?: return null
    val seconds = obj("timing")?.number("elapsedTime")?.takeIf { it > 0 } ?: return null
    return SegmentEffort(id, seconds, obj("activity")?.id("id"),
        obj("temporality")?.value("startDateLocal").orEmpty(),
        meters?.takeIf { it > 0 }?.let { duration(seconds * 1000 / it) + " /km" }.orEmpty())
}

internal fun JsonObject.personalRecord(meters: Double?): SegmentEffort? {
    obj("athletePrEffort")?.personalAttempt(meters)?.let { return it }
    val count = value("athleteEffortCount").toIntOrNull()?.takeIf { it > 0 } ?: return null
    val recent = recentAttempts(meters)
    return recent.takeIf { it.size == count }?.minByOrNull { it.seconds }
}

private fun JsonObject.recentAttempts(meters: Double?) = get("recentEfforts")?.takeIf { it.isJsonArray }
    ?.asJsonArray?.mapNotNull { if (it.isJsonObject) it.asJsonObject.personalAttempt(meters) else null }.orEmpty()

internal data class SegmentOverview(
    val segment: Segment, val route: Route?, val record: SegmentEffort?, val recent: List<SegmentEffort>,
    val count: Int?, val stars: Int?, val viewer: String?, val subscriber: Boolean?, val starred: Boolean? = null
) {
    companion object {
        fun pageProps(html: String, id: String): JsonObject {
            val text = requireNotNull(Jsoup.parse(html).selectFirst("script#__NEXT_DATA__")).data()
            val props = requireNotNull(JsonParser.parseString(text).asJsonObject.obj("props")?.obj("pageProps"))
            require(props.value("segmentId") == id)
            return props
        }

        fun parse(html: String, segment: Segment): SegmentOverview {
            val props = pageProps(html, segment.id)
            val metrics = props.obj("measurements")
            val meters = metrics?.number("distance")?.takeIf { it > 0 } ?: segment.meters
            val details = segment.copy(meters = meters,
                distance = meters?.let { String.format(Locale.ROOT, "%.2f km", it / 1000) } ?: segment.distance,
                gain = metrics?.number("elevGain")?.let { "${it.roundToInt()} m" } ?: segment.gain,
                grade = metrics?.number("avgGrade")?.let { String.format(Locale.ROOT, "%.1f%%", it) } ?: segment.grade)
            val recent = props.recentAttempts(meters)
            val locations = props.obj("streams")?.get("location")?.takeIf { it.isJsonArray }?.asJsonArray
            return SegmentOverview(details, locations?.let { Route.fromCoordinates(it) },
                props.personalRecord(meters), recent, props.value("athleteEffortCount").toIntOrNull(),
                props.value("starCount").toIntOrNull(), props.obj("viewingAthlete")?.id("id"),
                props.value("isSubscriber").toBooleanStrictOrNull(), props.value("isStarred").toBooleanStrictOrNull())
        }
    }
}

internal enum class BoardFilter(val label: String, val gender: String) {
    ALL("Все", "overall"), MEN("Мужчины", "male"), WOMEN("Женщины", "female"), MINE("Your Results", "overall");

    val type get() = if (this == MINE) "my_results" else "all"

    fun url(segmentId: String, page: Int): String {
        require(segmentId.matches(numberId) && page > 0)
        return "$ORIGIN/frontend/segments/$segmentId/leaderboard?filter_type=$type&gender=$gender&page=$page"
    }
}

internal data class SegmentPage(val rows: List<SegmentEffort>, val more: Boolean, val total: Int? = null,
                                val personalRank: Int? = null, val record: SegmentEffort? = null) {
    companion object {
        private fun modern(e: JsonObject, meters: Double?): SegmentEffort? {
            val id = e.id("effortIdStr") ?: e.id("effortId") ?: return null
            val seconds = e.number("elapsedTime")?.takeIf { it > 0 } ?: return null
            val athlete = (e.id("athleteIdStr") ?: e.id("athleteId"))?.let {
                Person(it, e.plain("displayName").ifBlank { "Спортсмен" }, e.value("avatar").ifBlank { null })
            }
            val speed = e.number("avgSpeed")?.takeIf { it > 0 }
            val pace = speed?.let { 1000 / it } ?: meters?.takeIf { it > 0 }?.let { seconds * 1000 / it }
            return SegmentEffort(id, seconds, e.id("activityIdStr") ?: e.id("activityId"), e.value("startDateLocal"),
                pace?.let { duration(it) + " /km" }.orEmpty(), e.number("avgHr")?.takeIf { it > 0 }?.roundToInt(),
                e.number("avgWatts")?.takeIf { it >= 0 }?.roundToInt(), athlete, e.value("rank").toIntOrNull())
        }

        fun parse(body: String, meters: Double?, filter: BoardFilter, page: Int): SegmentPage {
            val root = JsonParser.parseString(body).asJsonObject
            if (root.has("leaderboard")) {
                val type = root.getAsJsonObject("filter")?.value("filterType")
                require(type.isNullOrEmpty() || type == filter.type)
                require(root.value("genderFilter").let { it.isEmpty() || it == filter.gender })
                val data = root.getAsJsonArray("leaderboard")
                val rows = data.mapNotNull { if (it.isJsonObject) modern(it.asJsonObject, meters) else null }
                require(data.size() == 0 || rows.isNotEmpty())
                val total = root.value("totalCount").toIntOrNull()
                val rank = root.value("athletePrRank").toIntOrNull()?.takeIf { it > 0 }
                return SegmentPage(rows, rows.isNotEmpty() && (total == null || page * data.size() < total), total,
                    rank, root.personalRecord(meters))
            }
            // A restricted response may return the overall board even for a personal filter.
            val expected = if (filter == BoardFilter.MINE) "my_results" else "overall"
            require(root.value("filter").let { it.isEmpty() || it == expected })
            val gender = when (filter) { BoardFilter.MEN -> "M"; BoardFilter.WOMEN -> "F"; else -> "all" }
            require(root.value("gender").let { it.isEmpty() || it == gender || filter == BoardFilter.MINE })
            val data = requireNotNull(root.getAsJsonArray("top_results"))
            val rows = data.mapNotNull { if (it.isJsonObject) SegmentEffort.parse(it.asJsonObject, meters) else null }
            require(data.size() == 0 || rows.isNotEmpty())
            val total = root.value("top_results_count").toIntOrNull()
            val size = root.value("per_page").toIntOrNull()?.takeIf { it > 0 } ?: 10
            return SegmentPage(rows, rows.isNotEmpty() && (total?.let { page * size < it } ?: (data.size() >= size)), total)
        }
    }
}

internal fun personalResults(rows: List<SegmentEffort>, current: SegmentEffort, mine: Boolean): List<SegmentEffort> {
    val merged = if (!mine) rows else {
        val match = rows.find { it.id == current.id }
        val selected = current.copy(date = match?.date?.takeIf {
            match.start != null && (current.start == null || match.start.toLocalTime() != java.time.LocalTime.MIDNIGHT)
        } ?: current.date,
            pulse = current.pulse ?: match?.pulse, watts = current.watts ?: match?.watts,
            activityId = current.activityId ?: match?.activityId)
        listOf(selected) + rows
    }
    return merged.distinctBy { it.id }.sortedWith(compareByDescending<SegmentEffort> { it.start }
        .thenByDescending { it.id.length }.thenByDescending { it.id })
}

internal fun previousBest(rows: List<SegmentEffort>, current: SegmentEffort): SegmentEffort? {
    val selected = rows.find { it.id == current.id } ?: current
    return rows.filter { row ->
        row.id != selected.id && when {
            row.activityId != null && row.activityId == selected.activityId && row.range != null && selected.range != null ->
                row.range.first < selected.range.first
            row.start == null || selected.start == null -> false
            row.start.toLocalDate() != selected.start.toLocalDate() -> row.start < selected.start
            row.start.toLocalTime() == java.time.LocalTime.MIDNIGHT || selected.start.toLocalTime() == java.time.LocalTime.MIDNIGHT ->
                row.id.toBigInteger() < selected.id.toBigInteger()
            else -> row.start < selected.start
        }
    }.minByOrNull { it.seconds }
}
