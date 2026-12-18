package dev.stride.reader

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

internal enum class ClubSport(val code: String, val label: String) {
    ALL("all", "Все виды"),
    CYCLING("cycling", "Велоспорт"),
    RUNNING("running", "Бег"),
    TRIATHLON("triathlon", "Триатлон"),
    HIKING("hiking", "Хайкинг"),
    WALKING("walking", "Ходьба"),
    SWIMMING("swimming", "Плавание"),
    FOOTSPORTS("footsports", "Бег/Ходьба"),
    EBIKING("ebiking", "Электровелосипед"),
    VIRTUAL_RIDE("virtual_ride", "Вирт. вело"),
    VIRTUAL_RUN("virtual_run", "Вирт. бег"),
    OTHER("other", "Мультиспорт")
}

internal data class ClubSummary(
    val id: String,
    val slug: String,
    val name: String,
    val avatarUrl: String?,
    val location: String = "",
    val membersText: String = "",
    val sport: String = "",
    val clubType: String = "",
    val canJoin: Boolean = false,
    val joined: Boolean = false
) {
    val pathSegment: String get() = slug.ifBlank { id }
    val subtitle: String
        get() = listOf(sport, location, membersText, clubType).filter { it.isNotBlank() }.joinToString(" · ")
}

internal data class ClubSearchPage(
    val clubs: List<ClubSummary>,
    val nextPage: Int?
)

internal data class MapSearchLocation(
    val location: String,
    val country: String,
    val state: String,
    val city: String,
    val latLng: String
)

internal data class ClubDetail(
    val id: String,
    val slug: String,
    val name: String,
    val avatarUrl: String?,
    val coverUrl: String?,
    val location: String,
    val sport: String,
    val website: String,
    val description: String,
    val membersText: String,
    val joined: Boolean,
    val canJoin: Boolean,
    val athleteId: String?
)

internal data class ClubLeaderboardEntry(
    val rank: Int,
    val athleteId: String,
    val name: String,
    val avatarUrl: String?,
    val distanceMeters: Double,
    val bestActivityMeters: Double,
    val bestActivityId: String?,
    val elevGainMeters: Double,
    val numActivities: Int,
    val movingTimeSeconds: Int,
    val velocityMps: Double
)

internal enum class ClubLeaderboardSort(val label: String) {
    DISTANCE("Дист."),
    BEST_ACTIVITY("Макс."),
    ELEVATION("Набор"),
    VELOCITY("Скор."),
    ACTIVITIES("Трен."),
    TIME("Время"),
    NAME("Имя")
}

internal data class MentionEntity(
    val id: String,
    val display: String,
    val avatar: String?,
    val location: String
)

internal data class ClubPost(
    val id: String,
    val title: String = "",
    val authorId: String?,
    val authorName: String,
    val authorAvatar: String?,
    val date: String,
    val body: String,
    val photos: List<String>,
    val kudos: Int,
    val comments: Int,
    val announcement: Boolean,
    val liked: Boolean = false,
    val canKudo: Boolean = false,
    val commentsEnabled: Boolean = true,
    val deletable: Boolean = false,
    val thread: List<Comment> = emptyList()
)

internal data class ClubPostsPage(
    val posts: List<ClubPost>,
    val next: Cursor?,
    val canCreatePost: Boolean = false
)

internal object ClubParser {
    private val clubIdHref = Regex("""/clubs/([^/?#]+)""")
    private val memberDeleteHref = Regex("""/clubs/(\d+)/members/(\d+)""")
    private val pageParam = Regex("""[?&]page=(\d+)""")

    private fun JsonObject?.str(key: String): String {
        val v = this?.get(key) ?: return ""
        return if (v.isJsonPrimitive) v.asString else ""
    }

    private fun JsonObject?.dbl(key: String): Double {
        val v = this?.get(key) ?: return 0.0
        return if (v.isJsonPrimitive) runCatching { v.asDouble }.getOrDefault(0.0) else 0.0
    }

    private fun JsonObject?.integer(key: String): Int {
        val v = this?.get(key) ?: return 0
        return if (v.isJsonPrimitive) runCatching { v.asInt }.getOrDefault(0) else 0
    }

    fun myClubs(html: String): List<ClubSummary> {
        val doc = Jsoup.parse(html)
        return doc.select("ul.grid.clubs > li").mapNotNull { li ->
            val link = li.selectFirst("a.avatar-content[href]") ?: return@mapNotNull null
            val id = link.attr("data-club-id").trim()
            val href = link.attr("href").trim()
            val slug = clubIdHref.find(href)?.groupValues?.getOrNull(1).orEmpty()
            val resolvedId = id.ifBlank { slug }
            if (resolvedId.isBlank()) return@mapNotNull null
            val name = li.selectFirst(".avatar")?.attr("title")?.trim().orEmpty()
                .ifBlank { li.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
                .ifBlank { slug }
            val avatar = li.selectFirst("img.avatar-img")?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
            ClubSummary(
                id = resolvedId,
                slug = slug,
                name = name,
                avatarUrl = avatar,
                joined = true
            )
        }
    }

    fun search(html: String): ClubSearchPage {
        val doc = Jsoup.parse(html)
        val rows = doc.select("ul.list-clubs > li.row, li.row").mapNotNull { li ->
            val nameLink = li.selectFirst("a.club-name-link") ?: return@mapNotNull null
            val id = nameLink.attr("data-club-id").trim()
            val href = nameLink.attr("href").trim()
            val slug = clubIdHref.find(href)?.groupValues?.getOrNull(1).orEmpty()
            val resolvedId = id.ifBlank { slug }
            if (resolvedId.isBlank()) return@mapNotNull null
            val name = nameLink.text().trim()
            val avatar = li.selectFirst("img.club-image")?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
            val location = li.selectFirst(".club-details .location")?.text()?.trim().orEmpty()
            val joinBtn = li.selectFirst("a[data-method=create][href*=/members]")
            val leaveBtn = li.selectFirst("a[data-method=delete][href*=/members/]")
            val spans2 = li.select("> div.spans2")
            val membersText = spans2.getOrNull(0)?.text()?.trim().orEmpty()
            val sport = spans2.getOrNull(1)?.text()?.trim().orEmpty()
            val clubType = li.selectFirst("> div.spans3")?.text()?.trim().orEmpty()
            ClubSummary(
                id = resolvedId,
                slug = slug,
                name = name,
                avatarUrl = avatar,
                location = location,
                membersText = membersText,
                sport = sport,
                clubType = clubType,
                canJoin = joinBtn != null,
                joined = leaveBtn != null
            )
        }
        val nextHref = doc.selectFirst(".pagination .next_page a[href]")?.attr("href")
        val nextPage = nextHref?.let { pageParam.find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
        return ClubSearchPage(rows, nextPage)
    }

    fun mapSearch(json: String): MapSearchLocation? = runCatching {
        val entries = JsonParser.parseString(json).asJsonObject.getAsJsonArray("entries")
        val first = entries?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val locObj = first.getAsJsonObject("location")
        val lat = locObj.dbl("lat")
        val lng = locObj.dbl("lng")
        val details = first.getAsJsonObject("locality_details")
        val title = first.str("location_text").ifBlank { first.str("title") }
        MapSearchLocation(
            location = title,
            country = details.str("country").ifBlank { title },
            state = details.str("state"),
            city = details.str("city"),
            latLng = if (lat != 0.0 || lng != 0.0) "$lat,$lng" else ""
        )
    }.getOrNull()

    fun detail(html: String, fallbackId: String, fallbackSlug: String = ""): ClubDetail {
        val doc = Jsoup.parse(html)
        val leaveLink = doc.selectFirst("a[data-method=delete][href*=/members/]")
        val leaveMatch = leaveLink?.attr("href")?.let { memberDeleteHref.find(it) }
        val resolvedId = leaveMatch?.groupValues?.getOrNull(1)
            ?: Regex("""/clubs/(\d+)/(?:leaderboard|recent_activity|discussion|members)""")
                .find(html)?.groupValues?.getOrNull(1)
            ?: fallbackId
        val athleteId = leaveMatch?.groupValues?.getOrNull(2)
            ?: Regex(""""currentAthleteId"\s*:\s*"?(\d+)"?""").find(html)?.groupValues?.getOrNull(1)
        val coverUrl = doc.selectFirst(".cover-photo img.cover-photo-image")?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
        val avatarUrl = doc.selectFirst(".avatar-club img.avatar-img")?.attr("src")?.trim()?.takeIf { it.isNotEmpty() }
        val name = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifBlank { fallbackSlug.ifBlank { resolvedId } }
        val locEl = doc.selectFirst(".club-meta .location")
        val sport = locEl?.selectFirst(".app-icon")?.attr("title")?.trim().orEmpty()
            .ifBlank { locEl?.selectFirst(".app-icon")?.text()?.trim().orEmpty() }
        val location = locEl?.let { el ->
            val clone = el.clone()
            clone.select(".app-icon-wrapper, .app-icon").remove()
            clone.text().trim()
        }.orEmpty()
        val website = doc.selectFirst(".club-meta .text-footnote a")?.attr("href")?.trim().orEmpty()
        val descEl = doc.selectFirst(".club-description")
        val description = descEl?.let(::extractParagraphs).orEmpty()
        val membersText = doc.selectFirst("a[href*=/members]")?.parent()?.ownText()?.trim().orEmpty()
            .ifBlank {
                Regex("""(\d[\d,\s]*\s+members?)""", RegexOption.IGNORE_CASE)
                    .find(doc.selectFirst(".members, .club-members, .spans11")?.text().orEmpty())
                    ?.groupValues?.getOrNull(1)?.trim().orEmpty()
            }
        val joinBtn = doc.select("button.btn-primary, a.button")
            .firstOrNull { it.text().contains("Join", ignoreCase = true) }
        return ClubDetail(
            id = resolvedId,
            slug = fallbackSlug,
            name = name,
            avatarUrl = avatarUrl,
            coverUrl = coverUrl,
            location = location,
            sport = sport,
            website = website,
            description = description,
            membersText = membersText,
            joined = leaveLink != null,
            canJoin = joinBtn != null,
            athleteId = athleteId
        )
    }

    private fun extractParagraphs(el: Element): String {
        val parts = el.select("p").map { p ->
            p.html().replace(Regex("""\s*<br\s*/?>\s*""", RegexOption.IGNORE_CASE), "\n")
                .let { Jsoup.parse(it).wholeText().trim() }
        }.filter { it.isNotBlank() }
        return if (parts.isNotEmpty()) parts.joinToString("\n\n") else el.text().trim()
    }

    fun leaderboard(json: String): List<ClubLeaderboardEntry> {
        val root = JsonParser.parseString(json).asJsonObject
        val arr = root.getAsJsonArray("data") ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val id = o.str("athlete_id_str").ifBlank { o.str("athlete_id") }
            if (id.isBlank()) return@mapNotNull null
            val fullName = listOf(o.str("athlete_firstname"), o.str("athlete_lastname"))
                .filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Атлет" }
            ClubLeaderboardEntry(
                rank = o.integer("rank"),
                athleteId = id,
                name = fullName,
                avatarUrl = o.str("athlete_picture_url").takeIf { it.isNotEmpty() },
                distanceMeters = o.dbl("distance"),
                bestActivityMeters = o.dbl("best_activities_distance"),
                bestActivityId = o.str("best_activities_distance_activity_id_str")
                    .ifBlank { o.str("best_activities_distance_activity_id") }
                    .takeIf { it.isNotBlank() },
                elevGainMeters = o.dbl("elev_gain"),
                numActivities = o.integer("num_activities"),
                movingTimeSeconds = o.integer("moving_time"),
                velocityMps = o.dbl("velocity")
            )
        }
    }

    private fun reactAppContext(html: String): JsonObject? {
        val doc = Jsoup.parse(html)
        val el = doc.selectFirst(".react-feed-component[data-react-props]") ?: return null
        val props = JsonParser.parseString(el.attr("data-react-props")).asJsonObject
        return props.getAsJsonObject("appContext")
    }

    private fun reactFeedEntries(html: String): JsonArray? =
        reactAppContext(html)?.getAsJsonArray("preFetchedEntries")

    private fun feedEntries(body: String): Pair<JsonArray?, Boolean> {
        val html = body.trimStart().startsWith('<')
        return if (html) {
            reactFeedEntries(body) to true
        } else {
            runCatching { JsonParser.parseString(body).asJsonObject.getAsJsonArray("entries") }.getOrNull() to false
        }
    }

    fun recentActivities(body: String, clubId: String): Feed {
        val (entries, html) = feedEntries(body)
        if (entries == null) return Feed(emptyList())
        val (workouts, next) = FeedParser.parseEntries(entries, clubId)
        val actions = if (html) FeedActions.fromPage(body) else null
        return Feed(workouts, next, actions, clubId)
    }

    private fun JsonObject?.bool(key: String): Boolean =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean == true

    fun mentions(json: String): List<MentionEntity> = runCatching {
        val arr = JsonParser.parseString(json).asJsonArray
        arr.mapNotNull { el ->
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = o.str("id")
            val display = o.str("display")
            if (id.isBlank() || display.isBlank()) return@mapNotNull null
            MentionEntity(
                id = id,
                display = display,
                avatar = o.str("profile").takeIf { it.startsWith("https://") },
                location = o.str("location")
            )
        }
    }.getOrDefault(emptyList())

    fun adminStatus(json: String): Boolean = runCatching {
        JsonParser.parseString(json).asJsonObject.bool("userCanManageClub")
    }.getOrDefault(false)

    fun posts(body: String, clubId: String): ClubPostsPage {
        val (entries, html) = feedEntries(body)
        val canCreate = if (html) reactAppContext(body)?.bool("canCreateClubPost") == true else false
        if (entries == null) return ClubPostsPage(emptyList(), null, canCreate)
        val positions = mutableListOf<Position>()
        val items = entries.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val row = el.asJsonObject
            FeedParser.position(row["cursorData"])?.also(positions::add)
            if (row.str("entity") != "Post") return@mapNotNull null
            val post = row["post"]?.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = post.str("entity_id_str").ifBlank { post.str("id") }
            if (id.isBlank()) return@mapNotNull null
            val timeLoc = row["timeAndLocation"]?.takeIf { it.isJsonObject }?.asJsonObject
            val date = timeLoc.str("displayDateAtTime").ifBlank { timeLoc.str("displayDate") }
            val text = row.str("body").ifBlank { post.str("post") }.trim()
            val photos = post["photos"]?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { ph ->
                ph.takeIf { it.isJsonObject }?.asJsonObject?.let { pObj ->
                    pObj.str("large").ifBlank { pObj.str("url") }.takeIf { it.startsWith("https://") }
                }
            }.orEmpty()
            val thread = post["comments"]?.takeIf { it.isJsonArray }?.asJsonArray
                ?.mapNotNull { Comment.parse(it) }.orEmpty()
            ClubPost(
                id = id,
                title = post.str("title"),
                authorId = post.str("originator_id_str").ifBlank { post.str("originator_id") }.takeIf { it.isNotBlank() },
                authorName = post.str("originator_name").ifBlank { "Участник" },
                authorAvatar = post.str("originator_avatar_url").takeIf { it.startsWith("https://") },
                date = date,
                body = text,
                photos = photos,
                kudos = post.integer("kudos_count"),
                comments = post.integer("num_comments").coerceAtLeast(thread.size),
                announcement = post.bool("announcement"),
                liked = post.bool("has_kudoed"),
                canKudo = post["can_kudo"]?.takeIf { it.isJsonPrimitive }?.asBoolean != false,
                commentsEnabled = post["comments_enabled"]?.takeIf { it.isJsonPrimitive }?.asBoolean != false,
                deletable = post.bool("deletable"),
                thread = thread
            )
        }
        return ClubPostsPage(items, Cursor.below(clubId, positions), canCreate)
    }

    fun postDetail(html: String, fallback: ClubPost): ClubPost {
        val doc = Jsoup.parse(html)
        val next = doc.selectFirst("#__NEXT_DATA__")?.data() ?: return fallback
        return runCatching {
            val post = JsonParser.parseString(next).asJsonObject
                .getAsJsonObject("props")?.getAsJsonObject("pageProps")
                ?.getAsJsonObject("post") ?: return fallback
            val title = post.str("title").ifBlank { fallback.title }
            val body = post.str("body").ifBlank { post.str("text") }.ifBlank { fallback.body }
            val kudosObj = post["kudos"]?.takeIf { it.isJsonObject }?.asJsonObject
            val kudosCount = kudosObj?.integer("count") ?: fallback.kudos
            val liked = kudosObj?.bool("hasKudoed") ?: fallback.liked
            val perms = post["permissions"]?.takeIf { it.isJsonObject }?.asJsonObject
            val commentsArr = post["comments"]?.takeIf { it.isJsonArray }?.asJsonArray
            val thread = commentsArr?.mapNotNull { el ->
                Comment.parse(el) ?: el.takeIf { it.isJsonObject }?.asJsonObject?.let { c ->
                    val cid = c.str("id").takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: return@let null
                    val cAuthor = c["athlete"]?.takeIf { it.isJsonObject }?.asJsonObject
                    val cText = c.str("text").ifBlank { c.str("comment") }
                    if (cText.isBlank()) return@let null
                    Comment(
                        id = cid,
                        author = cAuthor.str("name").ifBlank { "Участник" },
                        avatar = cAuthor.str("avatarUrl").ifBlank { cAuthor.str("avatar_url") }.ifBlank { null },
                        text = cText,
                        posted = null,
                        likes = c.integer("likesCount"),
                        liked = c.bool("hasLiked"),
                        athlete = Person.parse(cAuthor),
                        deletable = c.bool("deletable") || c["permissions"]?.takeIf { it.isJsonObject }?.asJsonObject?.bool("canDelete") == true
                    )
                }
            } ?: fallback.thread
            fallback.copy(
                title = title,
                body = body,
                kudos = kudosCount,
                liked = liked,
                commentsEnabled = post["commentsEnabled"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: fallback.commentsEnabled,
                deletable = perms?.bool("canDelete") ?: fallback.deletable,
                comments = post.integer("commentCount").coerceAtLeast(thread.size),
                thread = thread
            )
        }.getOrDefault(fallback)
    }
}
