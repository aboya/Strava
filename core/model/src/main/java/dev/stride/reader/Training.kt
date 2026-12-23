package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

const val TRAINING = "$ORIGIN/athlete/training"
internal val raceTags = setOf("1", "15") // Race and Competition in the training list.
enum class TrainingOrder(val field: String, private val labelText: ModelText) {
    DATE("start_date_local", ModelText.DATE), TIME("moving_time", ModelText.TIME),
    DISTANCE("distance", ModelText.DISTANCE), ELEVATION("elev_gain", ModelText.GAIN);

    val label get() = localized(labelText)
}

val trainingTags get() = linkedMapOf(
    "1" to localized(ModelText.RACE), "2" to localized(ModelText.WORKOUT), "0" to localized(ModelText.LONG_RUN), "3" to localized(ModelText.COMMUTE),
    "14" to localized(ModelText.FOR_A_CAUSE), "12" to localized(ModelText.RECOVERY), "16" to localized(ModelText.WITH_KID),
    "13" to localized(ModelText.WITH_PET)
)

enum class GearKind(val sport: String, val field: String) {
    BIKE("Ride", "bike_id"), SHOE("Run", "athlete_gear_id")
}

data class TrainingGear(val kind: GearKind, val id: String)

data class TrainingFilter(
    val keywords: String = "", val sport: String = "", val tags: Set<String> = emptySet(),
    val privateOnly: Boolean = false, val indoor: Boolean = false, val gear: TrainingGear? = null,
    val order: TrainingOrder = TrainingOrder.DATE, val ascending: Boolean = false
) {
    val filtered get() = tags.isNotEmpty() || privateOnly || indoor || sport.isNotEmpty() || gear != null
    val effectiveSport get() = sport.ifEmpty { gear?.kind?.sport.orEmpty() }

    fun reset() = TrainingFilter(keywords = keywords, order = order, ascending = ascending)

    fun withSport(id: String, options: TrainingOptions) = copy(
        sport = id, tags = tags.intersect(options.tags(id).keys),
        gear = gear?.takeIf { id.isNotEmpty() && it in options.gear(id) }
    )

    fun withGear(item: TrainingGear?, options: TrainingOptions): TrainingFilter {
        val updated = copy(gear = item)
        return updated.copy(tags = tags.intersect(options.tags(updated.effectiveSport).keys))
    }

    fun sortedBy(field: TrainingOrder) = copy(order = field, ascending = order == field && !ascending)

    fun url(searchId: String, page: Int): String {
        require(page > 0)
        return "${TRAINING}_activities".toHttpUrl().newBuilder()
            .addQueryParameter("keywords", keywords.trim())
            .addQueryParameter("sport_type", effectiveSport)
            .addQueryParameter("tags", tags.joinToString(","))
            .addQueryParameter("commute", "")
            .addQueryParameter("private_activities", if (privateOnly) "true" else "")
            .addQueryParameter("trainer", if (indoor) "true" else "")
            .addQueryParameter("gear", gear?.id.orEmpty())
            .addQueryParameter("search_session_id", searchId)
            .addQueryParameter("new_activity_only", "false")
            .addQueryParameter("order", order.field + if (ascending) " ASC" else " DESC")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", "20")
            .build().toString()
    }
}

data class TrainingOptions(
    val sports: Map<String, String> = Sport.common,
    val shoes: Map<String, String> = emptyMap(),
    val bikes: Map<String, String> = emptyMap(),
    val allowed: Map<String, Set<String>> = emptyMap()
) {
    fun gear(sport: String) = buildMap {
        if (sport.isEmpty() || sport.endsWith("Ride") || sport == "Handcycle" || sport == "Velomobile") {
            bikes.forEach { (id, label) -> put(TrainingGear(GearKind.BIKE, id), label) }
        }
        if (sport.isEmpty() || sport in shoeSports) {
            shoes.forEach { (id, label) -> put(TrainingGear(GearKind.SHOE, id), label) }
        }
    }

    fun tags(sport: String) = trainingTags.filterKeys { sport.isEmpty() || allowed[it]?.contains(sport) != false }

    companion object {
        fun parse(html: String): TrainingOptions {
            val doc = Jsoup.parse(html)
            fun options(id: String) = doc.select("#$id option[value]").filter {
                !it.hasAttr("disabled") && it.attr("value").isNotBlank()
            }.associate { it.attr("value") to it.text() }
            val sports = options("sport_type").mapValues { (id, label) -> Sport.labels[id] ?: label }
            require(sports.isNotEmpty())
            val limits = doc.select(".tag-filter-option[data-sport-types]").associate { row ->
                row.selectFirst("input")?.attr("value").orEmpty() to
                    JsonParser.parseString(row.attr("data-sport-types")).asJsonArray.map { it.asString }.toSet()
            }
            return TrainingOptions(sports, options("gear_shoe"), options("gear_bike"), limits)
        }
    }
}

data class TrainingStat(
    val id: String, val sport: String, val start: Long?, val local: Long?,
    val seconds: Long?, val meters: Double?, val race: Boolean?
) {
    fun instant(zone: ZoneId): Instant? = start?.let(Instant::ofEpochSecond)
        ?: local?.let { Instant.ofEpochSecond(it).atOffset(ZoneOffset.UTC).toLocalDateTime().atZone(zone).toInstant() }
}

data class TrainingPage(val rows: List<Workout>, val total: Int, val next: Int?, val filteredLocally: Boolean = false,
                                val stats: List<TrainingStat> = emptyList(), val skipped: List<MarkupIssue> = emptyList()) {
    companion object {
        fun parse(json: String, requested: Int, filter: TrainingFilter = TrainingFilter()): TrainingPage {
            val data = JsonParser.parseString(json).asJsonObject
            val page = data["page"].asInt
            val size = data["perPage"].asInt
            val total = data["total"].asInt
            require(page == requested && size > 0 && total >= 0)
            val models = data.getAsJsonArray("models")
            val gear = filter.gear
            val stats = mutableListOf<TrainingStat>()
            val issues = MarkupIssues()
            val rows = models.mapNotNull { model ->
                issues.row("training.row") {
                    val row = requireNotNull(model.asObj)
                    // Rides can also have an athlete_gear_id. Only bike_id identifies a bicycle.
                    if (gear != null && (row.field("sport_type") != filter.effectiveSport ||
                        row.field(gear.kind.field) != gear.id)) return@row null
                    workout(row, stats)
                }
            }
            val next = if (models.size() > 0 && page.toLong() * size < total) page + 1 else null
            return TrainingPage(rows, total, next, rows.size != models.size(), stats, issues.items)
        }

        private val clock = DateTimeFormatter.ofPattern("HH:mm")
        private val compactOffset = Regex("""([+-]\d\d)(\d\d)$""")

        private fun workout(row: JsonObject, stats: MutableList<TrainingStat>): Workout {
            fun value(key: String) = row.text(key)
            fun number(key: String) = value(key).toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
            val id = value("id_str").ifEmpty { value("id") }
            require(id.matches(Regex("[0-9]{1,20}")))
            val sport = value("sport_type")
            val localSeconds = value("start_date_local_raw").toLongOrNull()
            val local = localSeconds?.let { Instant.ofEpochSecond(it).atOffset(ZoneOffset.UTC) }
            // start_time is absolute (+0000 in the captured pages). The sort key encodes wall time as UTC.
            val start = value("start_time").takeIf { it.isNotBlank() }?.let {
                runCatching { OffsetDateTime.parse(it.replace(compactOffset, "$1:$2")).toEpochSecond() }.getOrNull()
            }
            val tags = row.obj("tags")
            // Both fields come with every row of the captured pages. Without them the tag is unknown.
            val race = if (tags == null && !row.has("selected_tag_type")) null else value("selected_tag_type") in raceTags ||
                raceTags.any { tags?.get(it)?.takeIf { v -> v.isJsonPrimitive }?.asBoolean == true }
            val distance = number("distance_raw")
            val elevation = number("elevation_gain_raw")
            val moving = number("moving_time_raw")
            val elapsed = number("elapsed_time_raw")?.toInt()
            val numbers = ActivityStats(distance, moving?.toInt(), elapsed, elevation,
                rawDistance = distance != null, rawElevation = elevation != null)
            val date = local?.let { calendarDate(it.toLocalDate()) + " · " + clock.format(it) } ?: value("start_date")
            val metrics = buildList {
                distance?.let {
                    add(Metric(MetricLabel.DISTANCE, if (it < 1000) localized(ModelText.METERS_VALUE, it.roundToInt()) else localized(ModelText.KM_VALUE, String.format(Locale.ROOT, "%.2f", it / 1000))))
                }
                moving?.let { add(Metric(MetricLabel.MOVING, duration(it))) }
                elevation?.let { add(Metric(MetricLabel.ELEVATION, localized(ModelText.METERS_VALUE, it.roundToInt()))) }
                number("suffer_score")?.let { add(Metric(localized(ModelText.RELATIVE_EFFORT), it.roundToInt().toString())) }
            }
            return Workout(id, localized(ModelText.YOU), value("name").ifBlank { localized(ModelText.WORKOUT) },
                Sport.labels[sport] ?: value("activity_type_display_name").ifBlank { sport },
                date, metrics, 0, 0, mine = true, description = plainDescription(value("description")),
                elapsedSeconds = elapsed, race = race, sportCode = sport.ifBlank { null }, numbers = numbers
            ).also { stats += TrainingStat(id, sport, start, localSeconds, moving?.toLong(), distance, race) }
        }
    }
}
