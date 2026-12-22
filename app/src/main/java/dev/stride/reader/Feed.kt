package dev.stride.reader

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class Metric(val label: String, val value: String)

// The large image is also the poster for a video. Its HLS playlist is a separate URL.
data class Photo(val url: String, val width: Int?, val height: Int?, val video: Boolean = false,
                 val videoUrl: String? = null, val thumbnail: String? = null,
                 val mediaId: String? = null, val caption: String = "", val editable: Boolean = false,
                 val activityId: String? = null) {
    companion object {
        private val hosts = setOf(
            "dgtzuqphqg23d.cloudfront.net",
            "d35tn3x5zm6xrc.cloudfront.net",
            "sport-image.strava.com",
            "dgalywyr863hv.cloudfront.net",
            "d3nn82uaxijpm6.cloudfront.net"
        )

        fun allowed(url: String) = url.startsWith("https://") && url.substringAfter("https://").substringBefore('/') in hosts

        fun parse(element: JsonElement): Photo? {
            val data = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            fun JsonObject?.text(key: String) = this?.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val url = data.text("large").takeIf(::allowed) ?: return null
            val size = data["dimensions"]?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get("large")?.takeIf { it.isJsonObject }?.asJsonObject
            val width = size.text("width").toIntOrNull()?.takeIf { it > 0 }
            val height = size.text("height").toIntOrNull()?.takeIf { it > 0 }
            val videoUrl = data.text("video").takeIf(::allowed)
            val id = data.text("photo_id").takeIf(mediaUuid::matches)
            val owner = data.text("owner_id")
            val editable = id != null && data.text("editable") == "true" &&
                owner.isNotBlank() && owner == data.text("viewing_athlete_id")
            val caption = org.jsoup.parser.Parser.unescapeEntities(data.text("caption_escaped"), false)
            return Photo(url, width, height, data.text("media_type") == "2" || videoUrl != null,
                videoUrl, data.text("thumbnail").takeIf(::allowed), id, caption, editable,
                data.text("activity_id_str").ifBlank { data.text("activity_id") }.takeIf { it.toLongOrNull() != null })
        }

        fun parseList(items: JsonElement?) = items?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull(::parse)?.distinctBy { it.url }.orEmpty()
    }
}

/**
 * An activity as a feed card shows it: what the feed, a club or a profile list gives. Opening the
 * activity reads its page into an [ActivityPage]; `withPage` merges the page's text back into the card.
 * Numbers for calculations come from [stats] (SI units), sport checks from [kind]; [metrics] are for display.
 */
data class Workout(
    val id: String?,
    val author: String,
    val title: String,
    val sport: String,
    val date: String,
    val metrics: List<Metric>,
    val kudos: Int,
    val comments: Int,
    val mine: Boolean = false,
    val description: String = "",
    val location: String = "",
    val mapUrl: String? = null,
    val darkMapUrl: String? = null,
    val device: String = "",
    val avatar: String? = null,
    val gear: String = "",
    val elapsedSeconds: Int? = null,
    val challenge: Challenge? = null,
    val liked: Boolean = false,
    val canLike: Boolean = false,
    val commentsEnabled: Boolean = false,
    val thread: List<Comment> = emptyList(),
    val photos: List<Photo> = emptyList(),
    // Position in the feed from cursorData. Null outside the feed.
    val position: Position? = null,
    val athleteId: String? = null,
    // Segment places and personal records from segAndBestEffortAchievements, in the site's order.
    val awards: List<Award> = emptyList(),
    val highlight: Highlight? = null,
    // Race or Competition tag. Null when the source carries no tags.
    val race: Boolean? = null
) {
    companion object {
        // A workout known only by its id, before its page loads.
        fun ref(id: String, mine: Boolean = false, title: String = "") =
            Workout(id, "", title, "", "", emptyList(), 0, 0, mine = mine)
    }
}

enum class FeedType(val wire: String, val label: String) {
    MINE("my_activity", "Я"), FOLLOWING("following", "Подписки")
}

// cursorData of an entry. A larger rank is higher in the feed. updated_at is in seconds.
data class Position(val updated: Long, val rank: Long?) {
    // my_activity entries come without a rank. Within one feed either all entries have it or none.
    val order get() = rank ?: updated
}

data class Cursor(val athlete: String, val before: Long, val rank: Long?) {
    // The site asks for entries below the smallest updated_at and rank loaded so far.
    // Entries are not sorted by updated_at, so the last entry alone can point back up the feed.
    fun lower(other: Position) = Cursor(athlete, minOf(before, other.updated),
        listOfNotNull(rank, other.rank).minOrNull())

    fun lower(other: Cursor) = Cursor(athlete, minOf(before, other.before),
        listOfNotNull(rank, other.rank).minOrNull())

    companion object {
        fun below(athlete: String, positions: List<Position>): Cursor? {
            if (positions.isEmpty() || !athlete.matches(Regex("[0-9]{1,20}"))) return null
            return Cursor(athlete, positions.minOf { it.updated }, positions.mapNotNull { it.rank }.minOrNull())
        }
    }
}

data class AthleteStats(val streakWeeks: Int?, val expired: Boolean, val activityCount: Int?)

// next is null at the end of the feed. The site stops only when a page comes back empty.
// skipped lists entries a parser could not read. They are counted, not hidden.
data class Feed(val workouts: List<Workout>, val next: Cursor? = null,
                val athlete: String? = null, val athleteStats: AthleteStats? = null,
                val skipped: List<MarkupIssue> = emptyList()) {
    val hasMore get() = next != null

    // True when there are no more pages or loaded workouts already reach back to cutoffSeconds.
    fun coversSince(cutoffSeconds: Long): Boolean {
        val cursor = next ?: return true
        val oldest = workouts.mapNotNull { it.position?.updated }.minOrNull() ?: cursor.before
        return oldest <= cutoffSeconds
    }

    fun append(page: Feed): Feed {
        val seen = workouts.mapNotNull { it.id }.toMutableSet()
        val more = page.workouts.filter { it.id == null || seen.add(it.id) }
        val cursor = page.next?.let { next?.lower(it) ?: it }
        // A page that moves the cursor nowhere would be requested again forever.
        val moved = cursor?.takeUnless { it == next && more.isEmpty() }
        return copy(workouts = workouts + more, next = moved, skipped = skipped + page.skipped)
    }

    // A fresh first page on top of what is already loaded. Entries in the range of the fresh page
    // take its version, which carries new titles, photos and counters. Entries in that range that
    // the page no longer has were deleted or hidden. Older entries and the cursor stay.
    // Without a shared entry there may be a gap between the two, so the fresh page replaces everything.
    fun refresh(fresh: Feed): Feed {
        val ids = fresh.workouts.mapNotNull { it.id }.toSet()
        val floor = fresh.workouts.mapNotNull { it.position?.order }.minOrNull()
        val sameAccount = athlete == null || fresh.athlete == null || athlete == fresh.athlete
        if (floor == null || fresh.next == null || !sameAccount || workouts.none { it.id in ids }) return fresh
        val older = workouts.filter { it.id !in ids && (it.position?.order ?: return fresh) < floor }
        return fresh.copy(workouts = fresh.workouts + older, next = next?.lower(fresh.next))
    }

    // At most count entries updated since the given second. The cursor follows the entries that remain.
    fun trim(count: Int, since: Long = 0): Feed {
        val kept = workouts.filter { (it.position?.updated ?: Long.MAX_VALUE) >= since }.take(count)
        if (kept.size == workouts.size) return this
        val athlete = next?.athlete ?: athlete ?: return copy(workouts = kept, next = null)
        return copy(workouts = kept, next = Cursor.below(athlete, kept.mapNotNull { it.position }))
    }
}

object FeedParser {
    // Raise when a page yields different workouts, so cached pages are read again.
    const val VERSION = 4

    private val nextScript = Regex(
        """<script\b[^>]*\sid\s*=\s*["']__NEXT_DATA__["'][^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val tags = Regex("<[^>]+>")
    internal val labels = MetricLabel.site

    private fun JsonObject?.string(key: String) =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

    private fun metricText(raw: String) = raw.replace(tags, "")
        .replace("&nbsp;", " ").replace("&amp;", "&").trim()
        .replace("km", "км").replace(Regex("""(\d)m\b"""), "$1 мин")
        .replace(Regex("""(\d)s\b"""), "$1 с")

    // The initial dashboard comes as HTML. Subsequent pages are JSON.
    // Never execute the scripts from a captured page.
    private fun dashboard(body: String): JsonObject? {
        val start = nextScript.find(body)?.range?.last?.plus(1) ?: return null
        val end = body.indexOf("</script>", start, ignoreCase = true)
        if (end < 0) return null
        return JsonParser.parseString(body.substring(start, end)).asJsonObject
            .getAsJsonObject("props")?.getAsJsonObject("pageProps")
            ?.getAsJsonObject("dashboardData")
    }

    // A missing feed indicates a different page layout. An empty entries array is valid.
    fun parse(body: String, type: FeedType = FeedType.FOLLOWING, athleteId: String? = null): Feed? =
        runCatching { read(body, type, athleteId) }.getOrNull()

    // Like parse, but names what is missing when the page has another layout.
    fun read(body: String, type: FeedType = FeedType.FOLLOWING, athleteId: String? = null): Feed = markup("feed") {
        val html = body.trimStart().startsWith('<')
        val data = if (html) dashboard(body) ?: throw MarkupError("feed", "no dashboardData") else null
        if (html && data.string("feedType") != type.wire) throw MarkupError("feed", "feedType")
        val root = if (html) data?.getAsJsonObject("feed") ?: throw MarkupError("feed", "no feed") else JsonParser.parseString(body).asJsonObject
        val current = data?.get("currentAthlete")?.takeIf { it.isJsonObject }?.asJsonObject
        val athlete = athleteId ?: if (html) current.string("id") else root.string("athleteId")
        val streak = current?.get("activeStreak")?.takeIf { it.isJsonObject }?.asJsonObject
        val stats = if (athlete.isNotBlank() && current.string("id") == athlete) AthleteStats(
            streak.string("length").toIntOrNull()?.takeIf { it >= 0 },
            streak.string("streakStatus") == "Expired",
            data.string("activityCount").toIntOrNull()?.takeIf { it >= 0 }
        ).takeIf { it.streakWeeks != null || it.activityCount != null } else null
        val entries = root.getAsJsonArray("entries") ?: throw MarkupError("feed", "no entries")
        val issues = MarkupIssues()
        val (workouts, next) = parseEntries(entries, athlete, type, issues)
        Feed(workouts, next, athlete.ifBlank { null }, stats, issues.items)
    }

    internal fun parseEntries(entries: JsonArray, athlete: String, type: FeedType? = null,
                              issues: MarkupIssues = MarkupIssues()): Pair<List<Workout>, Cursor?> {
        val positions = mutableListOf<Position>()
        val workouts = entries.mapNotNull { item ->
            if (!item.isJsonObject) return@mapNotNull null
            val row = item.asJsonObject
            if (type != null && row.string("feedType").let { it.isNotEmpty() && it != type.wire }) return@mapNotNull null
            // Clubs, promos and other entries do not show, but still move the cursor.
            val position = position(row["cursorData"])?.also(positions::add)
            activities(row).mapNotNull { activity ->
                issues.row("feed.entry") { workout(activity).copy(position = position) }
                    ?.takeIf { type != FeedType.MINE || it.mine }
            }
        }.flatten()
        val seen = mutableSetOf<String>()
        return workouts.filter { it.id == null || seen.add(it.id) } to Cursor.below(athlete, positions)
    }

    // A joint workout comes as one GroupActivity entry with an activity per athlete.
    // Strava merges an activity into it when a companion uploads, so it leaves the plain entries.
    internal fun activities(row: JsonObject): List<JsonObject> = when (row.string("entity")) {
        "Activity" -> listOfNotNull(row["activity"]?.takeIf { it.isJsonObject }?.asJsonObject)
        "GroupActivity" -> row["rowData"]?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("activities")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.filter { it.isJsonObject }?.mapNotNull { member(row, it.asJsonObject) }.orEmpty()
        else -> emptyList()
    }

    private fun member(row: JsonObject, activity: JsonObject): JsonObject? {
        val key = activity.string("activity_id").ifEmpty { return null }
        fun shared(name: String) = row[name]?.takeIf { it.isJsonObject }?.asJsonObject?.get(key)
        return JsonObject().apply {
            addProperty("id", key)
            add("ownedByCurrentAthlete", activity["owned_by_current_athlete"])
            add("activityName", activity["name"])
            add("athlete", JsonObject().apply {
                add("athleteId", activity["athlete_id"])
                add("athleteName", activity["athlete_name"])
                add("avatarUrl", activity["athlete_avatar_url"])
            })
            for (field in listOf("type", "stats", "description")) add(field, activity[field])
            add("tagKeys", activity["tag_keys"])
            add("deviceName", activity["device_name"])
            add("elapsedTime", activity["elapsed_time"])
            add("timeAndLocation", row["timeAndLocation"])
            add("mapAndPhotos", shared("photos"))
            add("kudosAndComments", shared("kudosAndComments"))
        }
    }

    // JSON pages send the rank as a double, "1797141186325.0". A long parse drops it.
    internal fun position(element: JsonElement?): Position? {
        val data = element?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val updated = data.string("updated_at").toBigDecimalOrNull()?.toLong() ?: return null
        return Position(updated, data.string("rank").toBigDecimalOrNull()?.toLong())
    }

    // tagKeys comes with every observed entry, [] without tags. A race also has workoutType "race".
    // "competition" is assumed from the tag name and has not been seen in a dump.
    private val raceKeys = setOf("race", "competition")

    internal fun race(activity: JsonObject): Boolean? {
        val keys = activity["tagKeys"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?.mapNotNull { it.takeIf { key -> key.isJsonPrimitive }?.asString }
        val type = activity.string("workoutType")
        if (keys == null && type.isEmpty()) return null
        return type in raceKeys || keys.orEmpty().any { it in raceKeys }
    }

    internal fun workout(activity: JsonObject): Workout {
        val stats = activity.get("stats")?.takeIf { it.isJsonArray }?.asJsonArray
            ?.filter { it.isJsonObject }
            ?.associate { it.asJsonObject.string("key") to metricText(it.asJsonObject.string("value")) }
            .orEmpty()
        val metrics = stats.filterKeys { !it.endsWith("_subtitle") }.mapNotNull { (key, value) ->
            val label = stats[key + "_subtitle"] ?: return@mapNotNull null
            if (value.isBlank()) return@mapNotNull null
            Metric(labels[label] ?: label, value)
        }
        val sport = Sport.label(activity.string("type").ifEmpty { null })
        fun child(key: String) = activity[key]?.takeIf { it.isJsonObject }?.asJsonObject
        val social = child("kudosAndComments")
        val media = child("mapAndPhotos")
        val map = media?.get("activityMap")?.takeIf { it.isJsonObject }?.asJsonObject
        return Workout(
            mine = activity.string("ownedByCurrentAthlete") == "true",
            description = plainDescription(activity.string("description")),
            location = child("timeAndLocation").string("location"),
            device = activity.string("deviceName"),
            athleteId = child("athlete").string("athleteId").takeIf { it.matches(Regex("[0-9]{1,20}")) },
            avatar = child("athlete").string("avatarUrl").ifBlank { null },
            elapsedSeconds = activity.string("elapsedTime").toIntOrNull(),
            challenge = child("maharajAchievement")?.takeIf { it.string("type") == "challenge_completion" }
                ?.let { Challenge(it.string("text"), it.string("image"), it.string("subtitle"), it.string("url")) },
            highlight = Highlight.parse(child("maharajAchievement")),
            awards = activity["segAndBestEffortAchievements"]?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull(Award::parse).orEmpty(),
            liked = social.string("hasKudoed") == "true",
            canLike = social.string("canKudo") == "true" && activity.string("ownedByCurrentAthlete") != "true",
            commentsEnabled = social.string("commentsEnabled") == "true",
            thread = social?.get("comments")?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { Comment.parse(it) }.orEmpty(),
            mapUrl = map.string("url").ifBlank { null },
            darkMapUrl = map.string("dark_url").ifBlank { null },
            photos = Photo.parseList(media?.get("photoList")),
            id = activity.string("id").takeIf { it.matches(Regex("[0-9]{1,20}")) },
            author = child("athlete").string("athleteName").ifEmpty {
                if (activity.string("ownedByCurrentAthlete") == "true") "Вы" else "Спортсмен"
            },
            title = activity.string("activityName").ifEmpty { if (Sport.of(sport) == Sport.RUN) "Пробежка" else sport },
            sport = sport,
            date = child("timeAndLocation").string("displayDateAtTime").ifEmpty {
                child("timeAndLocation").string("displayDate")
            },
            metrics = metrics,
            race = race(activity),
            kudos = social.string("kudosCount").toIntOrNull() ?: 0,
            comments = social.string("commentCount").toIntOrNull()
                ?: social?.get("comments")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
        )
    }
}
