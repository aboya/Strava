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
            val data = element.asObj ?: return null
            val url = data.text("large").takeIf(::allowed) ?: return null
            val size = data.obj("dimensions")
                .obj("large")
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

        fun parseList(items: JsonElement?) = items.asList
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
    val race: Boolean? = null,
    val sportCode: String? = null,
    val numbers: ActivityStats? = null
) {
    companion object {
        // A workout known only by its id, before its page loads.
        fun ref(id: String, mine: Boolean = false, title: String = "") =
            Workout(id, "", title, "", "", emptyList(), 0, 0, mine = mine)
    }
}

enum class FeedType(val wire: String, private val labelText: ModelText) {
    MINE("my_activity", ModelText.ME), FOLLOWING("following", ModelText.FOLLOWING);

    val label get() = localized(labelText)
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
    const val VERSION = 5

    private val tags = Regex("<[^>]+>")
    val labels = MetricLabel.site

    private val minutes = Regex("""(\d)m\b""")
    private val seconds = Regex("""(\d)s\b""")

    // Times come as "1h 5m" or "30s", with the letter next to the digit. Meters have a space: "123 m".
    private fun metricText(raw: String) = siteUnits(raw.replace(tags, "")
        .replace("&nbsp;", " ").replace("&amp;", "&").trim()
        .replace(minutes) { localized(ModelText.MINUTES_VALUE, it.groupValues[1]) }.replace(seconds) { localized(ModelText.SECONDS_VALUE, it.groupValues[1]) })

    // The initial dashboard comes as HTML. Subsequent pages are JSON.
    // Never execute the scripts from a captured page.
    private fun dashboard(body: String): JsonObject? = nextProps(body).obj("dashboardData")

    // A missing feed indicates a different page layout. An empty entries array is valid.
    fun parse(body: String, type: FeedType = FeedType.FOLLOWING, athleteId: String? = null): Feed? =
        runCatching { read(body, type, athleteId) }.getOrNull()

    // Like parse, but names what is missing when the page has another layout.
    fun read(body: String, type: FeedType = FeedType.FOLLOWING, athleteId: String? = null): Feed = markup("feed") {
        val html = body.trimStart().startsWith('<')
        val data = if (html) dashboard(body) ?: throw MarkupError("feed", "no dashboardData") else null
        if (html && data.text("feedType") != type.wire) throw MarkupError("feed", "feedType")
        val root = if (html) data.obj("feed") ?: throw MarkupError("feed", "no feed") else JsonParser.parseString(body).asJsonObject
        val current = data.obj("currentAthlete")
        val athlete = athleteId ?: if (html) current.text("id") else root.text("athleteId")
        val streak = current.obj("activeStreak")
        val stats = if (athlete.isNotBlank() && current.text("id") == athlete) AthleteStats(
            streak.text("length").toIntOrNull()?.takeIf { it >= 0 },
            streak.text("streakStatus") == "Expired",
            data.text("activityCount").toIntOrNull()?.takeIf { it >= 0 }
        ).takeIf { it.streakWeeks != null || it.activityCount != null } else null
        val entries = root.array("entries") ?: throw MarkupError("feed", "no entries")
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
            if (type != null && row.text("feedType").let { it.isNotEmpty() && it != type.wire }) return@mapNotNull null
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
    fun activities(row: JsonObject): List<JsonObject> = when (row.text("entity")) {
        "Activity" -> listOfNotNull(row.obj("activity"))
        "GroupActivity" -> row.obj("rowData")
            .array("activities")
            ?.filter { it.isJsonObject }?.mapNotNull { member(row, it.asJsonObject) }.orEmpty()
        else -> emptyList()
    }

    private fun member(row: JsonObject, activity: JsonObject): JsonObject? {
        val key = activity.text("activity_id").ifEmpty { return null }
        fun shared(name: String) = row.obj(name)?.get(key)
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
    fun position(element: JsonElement?): Position? {
        val data = element.asObj ?: return null
        val updated = data.text("updated_at").toBigDecimalOrNull()?.toLong() ?: return null
        return Position(updated, data.text("rank").toBigDecimalOrNull()?.toLong())
    }

    // tagKeys comes with every observed entry, [] without tags. A race also has workoutType "race".
    // "competition" is assumed from the tag name and has not been seen in a dump.
    private val raceKeys = setOf("race", "competition")

    fun race(activity: JsonObject): Boolean? {
        val keys = activity.array("tagKeys")
            ?.mapNotNull { it.asText }
        val type = activity.text("workoutType")
        if (keys == null && type.isEmpty()) return null
        return type in raceKeys || keys.orEmpty().any { it in raceKeys }
    }

    fun workout(activity: JsonObject): Workout {
        val stats = activity.array("stats")
            ?.filter { it.isJsonObject }
            ?.associate { it.asJsonObject.text("key") to metricText(it.asJsonObject.text("value")) }
            .orEmpty()
        val metrics = stats.filterKeys { !it.endsWith("_subtitle") }.mapNotNull { (key, value) ->
            val label = stats[key + "_subtitle"] ?: return@mapNotNull null
            if (value.isBlank()) return@mapNotNull null
            Metric(labels[label] ?: label, value)
        }
        val sport = Sport.label(activity.text("type").ifEmpty { null })
        fun child(key: String) = activity.obj(key)
        val social = child("kudosAndComments")
        val media = child("mapAndPhotos")
        val map = media.obj("activityMap")
        return Workout(
            mine = activity.text("ownedByCurrentAthlete") == "true",
            description = plainDescription(activity.text("description")),
            location = child("timeAndLocation").text("location"),
            device = activity.text("deviceName"),
            athleteId = child("athlete").text("athleteId").takeIf { it.matches(Regex("[0-9]{1,20}")) },
            avatar = child("athlete").text("avatarUrl").ifBlank { null },
            elapsedSeconds = activity.text("elapsedTime").toIntOrNull(),
            challenge = child("maharajAchievement")?.takeIf { it.text("type") == "challenge_completion" }
                ?.let { Challenge(it.text("text"), it.text("image"), it.text("subtitle"), it.text("url")) },
            highlight = Highlight.parse(child("maharajAchievement")),
            awards = activity.array("segAndBestEffortAchievements")
                ?.mapNotNull(Award::parse).orEmpty(),
            liked = social.text("hasKudoed") == "true",
            canLike = social.text("canKudo") == "true" && activity.text("ownedByCurrentAthlete") != "true",
            commentsEnabled = social.text("commentsEnabled") == "true",
            thread = social.array("comments")
                ?.mapNotNull { Comment.parse(it) }.orEmpty(),
            mapUrl = map.text("url").ifBlank { null },
            darkMapUrl = map.text("dark_url").ifBlank { null },
            photos = Photo.parseList(media?.get("photoList")),
            id = activity.text("id").takeIf { it.matches(Regex("[0-9]{1,20}")) },
            author = child("athlete").text("athleteName").ifEmpty {
                if (activity.text("ownedByCurrentAthlete") == "true") localized(ModelText.YOU) else localized(ModelText.ATHLETE)
            },
            title = activity.text("activityName").ifEmpty { if (Sport.of(sport) == Sport.RUN) localized(ModelText.RUN_TITLE) else sport },
            sport = sport,
            date = child("timeAndLocation").text("displayDateAtTime").ifEmpty {
                child("timeAndLocation").text("displayDate")
            },
            metrics = metrics,
            numbers = ActivityStats.of(metrics, activity.int("elapsedTime")),
            sportCode = activity.field("type"),
            race = race(activity),
            kudos = social.text("kudosCount").toIntOrNull() ?: 0,
            comments = social.text("commentCount").toIntOrNull()
                ?: social.array("comments")?.size() ?: 0
        )
    }
}
