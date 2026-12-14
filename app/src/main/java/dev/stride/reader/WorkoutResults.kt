package dev.stride.reader

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import org.jsoup.Jsoup

internal data class ResultRow(
    val title: String,
    val values: String,
    val rank: Int? = null,
    val crown: Boolean = false,
    val note: String = "",
    val starred: Boolean = false,
    val segment: Segment? = null
) {
    val awarded get() = rank != null || crown || note.isNotEmpty()
}

internal data class WorkoutResults(
    val best: List<ResultRow>,
    val segments: List<ResultRow>,
    val challenges: Int,
    val loading: Boolean = false,
    val failed: Boolean = false
) {
    val achievements get() = best.count { it.awarded } + segments.count { it.awarded }
    val highlights get() = segments.sortedBy {
        when {
            it.crown -> 0
            it.awarded -> it.rank ?: 11
            else -> 12
        }
    }.take(3).ifEmpty { best.filter { it.awarded }.take(3) }
}

internal object ResultParser {
    private fun JsonObject.text(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
    private fun JsonObject.child(name: String) = get(name)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.rows(name: String) = get(name)?.takeIf { it.isJsonArray }?.asJsonArray
        ?.mapNotNull { it.takeIf { it.isJsonObject }?.asJsonObject }.orEmpty()
    private fun String.plain() = if ('<' in this || '&' in this) Jsoup.parseBodyFragment(this).text() else trim()

    // Read one JSON value only. A second argument and more JavaScript follow it on the page.
    fun segments(scripts: List<String>, activityDate: String = ""): List<ResultRow> {
        val marker = "pageView.segmentEfforts().reset("
        val script = scripts.firstOrNull { marker in it } ?: return emptyList()
        val data = runCatching {
            JsonReader(script.substringAfter(marker).reader()).use { JsonParser.parseReader(it).asJsonObject }
        }.getOrNull() ?: return emptyList()
        val awards = data.rows("achievements").mapNotNull { it.child("segment_effort") }.associateBy { it.text("id") }
        return data.rows("efforts").mapNotNull { e ->
            if (e.text("hidden_by_athlete") == "true") return@mapNotNull null
            val name = e.text("display_name").ifBlank { e.text("name") }.plain().ifBlank { return@mapNotNull null }
            val time = e.text("elapsed_time_raw").toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() }
                ?.let(::duration) ?: e.text("elapsed_time").plain()
            val sprite = e.text("achievement_sprite_name").removePrefix("icon-")
            val rank = (e.text("effort_rank").toIntOrNull() ?: sprite.removePrefix("at-pr-").toIntOrNull())
                ?.takeIf { it > 0 }
            val crown = sprite in setOf("kom", "qom", "cr", "segment-effort-1") ||
                rank == 1 && e.text("entry_type").lowercase() in setOf("kom", "qom", "cr", "overall", "course_record")
            ResultRow(name, listOf(e.text("distance").plain(), time, e.text("avg_speed").plain())
                .filter { it.isNotBlank() }.joinToString("    "), rank, crown,
                e.text("achievement_description").plain(), e.text("starred_by_current_athlete") == "true",
                Segment.parse(e, name, awards[e.text("id")], activityDate))
        }
    }

    // Skip location, heart rate and other potentially large streams when reading best efforts.
    private class Response(val activities: List<ActivityData>?)
    private class ActivityData(val achievements: List<JsonObject>?, val bestEfforts: List<JsonObject>?, val streams: Streams?)
    private class Streams(val distance: List<Double?>?)
    private val gson = Gson()

    private val medals = listOf("AllTimeBestEffortFirst", "AllTimeBestEffortSecond", "AllTimeBestEffortThird")

    fun request(id: String): String {
        require(id.matches(Regex("[1-9][0-9]{0,18}")))
        return JsonObject().apply {
            addProperty("id", id.toLong())
            add("achievementEntityTypes", com.google.gson.JsonArray().apply { medals.forEach { add(it) } })
        }.toString()
    }

    fun best(body: String): List<ResultRow> {
        val activities = requireNotNull(gson.fromJson(body, Response::class.java).activities)
        if (activities.isEmpty()) return emptyList()
        val activity = activities.single()
        val ranks = activity.achievements.orEmpty().mapNotNull { award ->
            val rank = medals.indexOf(award.text("achievementEntityType")) + 1
            if (rank == 0) null else award.text("entityId") to rank
        }.toMap()
        fun meters(index: String) = index.toIntOrNull()?.let { activity.streams?.distance?.getOrNull(it) }
        return activity.bestEfforts.orEmpty().mapNotNull { e ->
            val type = e.child("bestEffortTypeData") ?: return@mapNotNull null
            val name = type.text("displayText").ifBlank { return@mapNotNull null }
            if (type.child("category")?.text("typeValue") != "Distance") return@mapNotNull null
            val seconds = e.text("value").toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() } ?: return@mapNotNull null
            val start = meters(e.text("streamStartIndex"))
            val end = meters(e.text("streamEndIndex"))
            val pace = if (start != null && end != null && end > start)
                "    " + duration(seconds * 1000 / (end - start)) + " /km" else ""
            val rank = ranks[e.text("id")]
            val note = when (rank) {
                1 -> "Личный рекорд"
                2 -> "2-й результат за всё время"
                3 -> "3-й результат за всё время"
                else -> ""
            }
            ResultRow(name, duration(seconds) + pace, rank, note = note)
        }
    }
}
