package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class Metric(val label: String, val value: String)

data class Workout(
    val id: String?,
    val author: String,
    val title: String,
    val sport: String,
    val date: String,
    val metrics: List<Metric>,
    val kudos: Int,
    val comments: Int
)

data class Feed(val workouts: List<Workout>, val hasMore: Boolean)

object FeedParser {
    private val nextScript = Regex(
        """<script\b[^>]*\sid\s*=\s*["']__NEXT_DATA__["'][^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val tags = Regex("<[^>]+>")
    private val labels = mapOf(
        "Distance" to "Дистанция", "Pace" to "Темп", "Time" to "Время",
        "Elevation" to "Набор высоты", "Elev Gain" to "Набор высоты",
        "Speed" to "Скорость", "Moving Time" to "В движении"
    )
    private val sports = mapOf(
        "Run" to "Бег", "Ride" to "Велосипед", "Walk" to "Ходьба",
        "Swim" to "Плавание", "Hike" to "Поход", "TrailRun" to "Трейл",
        "VirtualRide" to "Велотренажёр", "Workout" to "Тренировка"
    )

    private fun JsonObject?.string(key: String) =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

    private fun metricText(raw: String) = raw.replace(tags, "")
        .replace("&nbsp;", " ").replace("&amp;", "&").trim()
        .replace("km", "км").replace(Regex("""(\d)m\b"""), "$1 мин")
        .replace(Regex("""(\d)s\b"""), "$1 с")

    // The initial dashboard comes as HTML. Subsequent pages are JSON.
    // Never execute the scripts from a captured page.
    private fun feedObject(body: String): JsonObject? {
        if (!body.trimStart().startsWith('<')) return JsonParser.parseString(body).asJsonObject
        val start = nextScript.find(body)?.range?.last?.plus(1) ?: return null
        val end = body.indexOf("</script>", start, ignoreCase = true)
        if (end < 0) return null
        val dashboard = JsonParser.parseString(body.substring(start, end)).asJsonObject
            .getAsJsonObject("props")?.getAsJsonObject("pageProps")
            ?.getAsJsonObject("dashboardData") ?: return null
        if (dashboard.string("feedType") != "following") return null
        return dashboard.getAsJsonObject("feed")
    }

    // A missing feed indicates a different page layout. An empty entries array is valid.
    fun parse(body: String): Feed? = runCatching {
        val root = feedObject(body) ?: return null
        val entries = root.getAsJsonArray("entries") ?: return null
        val workouts = entries.mapNotNull { item ->
            if (!item.isJsonObject) return@mapNotNull null
            val row = item.asJsonObject
            if (row.string("entity") != "Activity") return@mapNotNull null
            val activity = row["activity"]?.takeIf { it.isJsonObject } ?: return@mapNotNull null
            runCatching { workout(activity.asJsonObject) }.getOrNull()
        }
        val hasMore = root.getAsJsonObject("pagination").string("hasMore") == "true"
        val contentCount = entries.count { it.isJsonObject && it.asJsonObject.string("entity") != "FancyPromo" }
        Feed(workouts, hasMore || contentCount > workouts.size)
    }.getOrNull()

    private fun workout(activity: JsonObject): Workout {
        val stats = activity.get("stats")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.filter { it.isJsonObject }
            ?.associate { it.asJsonObject.string("key") to metricText(it.asJsonObject.string("value")) }
            .orEmpty()
        val metrics = stats.filterKeys { !it.endsWith("_subtitle") }.mapNotNull { (key, value) ->
            val label = stats[key + "_subtitle"] ?: return@mapNotNull null
            if (value.isBlank()) return@mapNotNull null
            Metric(labels[label] ?: label, value)
        }
        val sport = activity.string("type").let { sports[it] ?: it.ifEmpty { "Тренировка" } }
        fun child(key: String) = activity[key]?.takeIf { it.isJsonObject }?.asJsonObject
        val social = child("kudosAndComments")
        return Workout(
            id = activity.string("id").takeIf { it.matches(Regex("[0-9]{1,20}")) },
            author = child("athlete").string("athleteName").ifEmpty {
                if (activity.string("ownedByCurrentAthlete") == "true") "Вы" else "Спортсмен"
            },
            title = activity.string("activityName").ifEmpty { if (sport == "Бег") "Пробежка" else sport },
            sport = sport,
            date = child("timeAndLocation").string("displayDateAtTime").ifEmpty {
                child("timeAndLocation").string("displayDate")
            },
            metrics = metrics,
            kudos = social.string("kudosCount").toIntOrNull() ?: 0,
            comments = social.string("commentCount").toIntOrNull()
                ?: social?.get("comments")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
        )
    }
}
