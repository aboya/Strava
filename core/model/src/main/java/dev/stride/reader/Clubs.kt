package dev.stride.reader

import com.google.gson.JsonArray
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

enum class ClubSport(val code: String, private val labelText: ModelText) {
    ALL("all", ModelText.ALL_SPORTS),
    CYCLING("cycling", ModelText.CYCLING),
    RUNNING("running", ModelText.RUN),
    TRIATHLON("triathlon", ModelText.TRIATHLON),
    HIKING("hiking", ModelText.HIKING),
    WALKING("walking", ModelText.WALK),
    SWIMMING("swimming", ModelText.SWIM),
    FOOTSPORTS("footsports", ModelText.RUN_WALK),
    EBIKING("ebiking", ModelText.E_BIKE),
    VIRTUAL_RIDE("virtual_ride", ModelText.VIRTUAL_RIDE_SHORT),
    VIRTUAL_RUN("virtual_run", ModelText.VIRTUAL_RUN_SHORT),
    OTHER("other", ModelText.MULTISPORT);

    val label get() = localized(labelText)
}

data class ClubSummary(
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

data class ClubSearchPage(
    val clubs: List<ClubSummary>,
    val nextPage: Int?
)

data class MapSearchLocation(
    val location: String,
    val country: String,
    val state: String,
    val city: String,
    val latLng: String
)

data class ClubDetail(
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

data class ClubLeaderboardEntry(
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

enum class ClubLeaderboardSort(private val labelText: ModelText) {
    DISTANCE(ModelText.DISTANCE_SHORT),
    BEST_ACTIVITY(ModelText.LONGEST_SHORT),
    ELEVATION(ModelText.GAIN),
    VELOCITY(ModelText.SPEED_SHORT),
    ACTIVITIES(ModelText.WORKOUTS_SHORT),
    TIME(ModelText.TIME),
    NAME(ModelText.NAME);

    val label get() = localized(labelText)
}

data class MentionEntity(
    val id: String,
    val display: String,
    val avatar: String?,
    val location: String
)

data class ClubPost(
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

data class ClubPostsPage(
    val posts: List<ClubPost>,
    val next: Cursor?,
    val canCreatePost: Boolean = false
)

object ClubParser {
    private val clubIdHref = Regex("""/clubs/([^/?#]+)""")
    private val memberDeleteHref = Regex("""/clubs/(\d+)/members/(\d+)""")
    private val pageParam = Regex("""[?&]page=(\d+)""")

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
        val first = entries?.firstOrNull().asObj ?: return null
        val locObj = first.getAsJsonObject("location")
        val lat = locObj.number("lat") ?: 0.0
        val lng = locObj.number("lng") ?: 0.0
        val details = first.getAsJsonObject("locality_details")
        val title = first.text("location_text").ifBlank { first.text("title") }
        MapSearchLocation(
            location = title,
            country = details.text("country").ifBlank { title },
            state = details.text("state"),
            city = details.text("city"),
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
        val arr = root.array("data") ?: return emptyList()
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val id = o.text("athlete_id_str").ifBlank { o.text("athlete_id") }
            if (id.isBlank()) return@mapNotNull null
            val fullName = listOf(o.text("athlete_firstname"), o.text("athlete_lastname"))
                .filter { it.isNotBlank() }.joinToString(" ").ifBlank { localized(ModelText.ATHLETE_SHORT) }
            ClubLeaderboardEntry(
                rank = o.int("rank") ?: 0,
                athleteId = id,
                name = fullName,
                avatarUrl = o.text("athlete_picture_url").takeIf { it.isNotEmpty() },
                distanceMeters = o.number("distance") ?: 0.0,
                bestActivityMeters = o.number("best_activities_distance") ?: 0.0,
                bestActivityId = o.text("best_activities_distance_activity_id_str")
                    .ifBlank { o.text("best_activities_distance_activity_id") }
                    .takeIf { it.isNotBlank() },
                elevGainMeters = o.number("elev_gain") ?: 0.0,
                numActivities = o.int("num_activities") ?: 0,
                movingTimeSeconds = o.int("moving_time") ?: 0,
                velocityMps = o.number("velocity") ?: 0.0
            )
        }
    }

    // The first page is HTML with the entries inside a component, the next ones are JSON.
    private class Entries(val rows: JsonArray?, val canCreatePost: Boolean = false)

    private fun entries(body: String): Entries {
        if (!body.trimStart().startsWith('<')) return Entries(JsonParser.parseString(body).asObj.array("entries"))
        val feed = Jsoup.parse(body).selectFirst(".react-feed-component[data-react-props]") ?: return Entries(null)
        val context = (feed.reactProps() ?: throw MarkupError("club.feed", "props")).obj("appContext")
        return Entries(context.array("preFetchedEntries"), context.flag("canCreateClubPost") == true)
    }

    fun recentActivities(body: String, clubId: String): Feed {
        val entries = entries(body).rows ?: return Feed(emptyList())
        val issues = MarkupIssues()
        val (workouts, next) = FeedParser.parseEntries(entries, clubId, issues = issues)
        return Feed(workouts, next, clubId, skipped = issues.items)
    }

    fun mentions(json: String): List<MentionEntity> = markup("mentions") {
        val arr = JsonParser.parseString(json).asJsonArray
        arr.mapNotNull { el ->
            val o = el.asObj ?: return@mapNotNull null
            val id = o.text("id")
            val display = o.text("display")
            if (id.isBlank() || display.isBlank()) return@mapNotNull null
            MentionEntity(
                id = id,
                display = display,
                avatar = o.text("profile").takeIf { it.startsWith("https://") },
                location = o.text("location")
            )
        }
    }

    fun adminStatus(json: String): Boolean = runCatching {
        JsonParser.parseString(json).asJsonObject.flag("userCanManageClub") == true
    }.getOrDefault(false)

    fun posts(body: String, clubId: String): ClubPostsPage {
        val feed = entries(body)
        val canCreate = feed.canCreatePost
        val entries = feed.rows ?: return ClubPostsPage(emptyList(), null, canCreate)
        val positions = mutableListOf<Position>()
        val items = entries.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val row = el.asJsonObject
            FeedParser.position(row["cursorData"])?.also(positions::add)
            if (row.text("entity") != "Post") return@mapNotNull null
            val post = row.obj("post") ?: return@mapNotNull null
            val id = post.text("entity_id_str").ifBlank { post.text("id") }
            if (id.isBlank()) return@mapNotNull null
            val timeLoc = row.obj("timeAndLocation")
            val date = timeLoc.text("displayDateAtTime").ifBlank { timeLoc.text("displayDate") }
            val text = row.text("body").ifBlank { post.text("post") }.trim()
            val photos = post.array("photos")?.mapNotNull { ph ->
                ph.asObj?.let { pObj ->
                    pObj.text("large").ifBlank { pObj.text("url") }.takeIf { it.startsWith("https://") }
                }
            }.orEmpty()
            val thread = post.array("comments")
                ?.mapNotNull { Comment.parse(it) }.orEmpty()
            ClubPost(
                id = id,
                title = post.text("title"),
                authorId = post.text("originator_id_str").ifBlank { post.text("originator_id") }.takeIf { it.isNotBlank() },
                authorName = post.text("originator_name").ifBlank { localized(ModelText.MEMBER) },
                authorAvatar = post.text("originator_avatar_url").takeIf { it.startsWith("https://") },
                date = date,
                body = text,
                photos = photos,
                kudos = post.int("kudos_count") ?: 0,
                comments = (post.int("num_comments") ?: 0).coerceAtLeast(thread.size),
                announcement = post.flag("announcement") == true,
                liked = post.flag("has_kudoed") == true,
                canKudo = post.flag("can_kudo") != false,
                commentsEnabled = post.flag("comments_enabled") != false,
                deletable = post.flag("deletable") == true,
                thread = thread
            )
        }
        return ClubPostsPage(items, Cursor.below(clubId, positions), canCreate)
    }

    fun postDetail(html: String, fallback: ClubPost): ClubPost {
        return runCatching {
            val post = nextProps(html).obj("post") ?: return fallback
            val title = post.text("title").ifBlank { fallback.title }
            val body = post.text("body").ifBlank { post.text("text") }.ifBlank { fallback.body }
            val kudosObj = post.obj("kudos")
            val kudosCount = kudosObj.int("count") ?: fallback.kudos
            val liked = kudosObj.flag("hasKudoed") ?: fallback.liked
            val perms = post.obj("permissions")
            val commentsArr = post.array("comments")
            val thread = commentsArr?.mapNotNull { el ->
                Comment.parse(el) ?: el.asObj?.let { c ->
                    val cid = c.text("id").takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: return@let null
                    val cAuthor = c.obj("athlete")
                    val cText = c.text("text").ifBlank { c.text("comment") }
                    if (cText.isBlank()) return@let null
                    Comment(
                        id = cid,
                        author = cAuthor.text("name").ifBlank { localized(ModelText.MEMBER) },
                        avatar = cAuthor.text("avatarUrl").ifBlank { cAuthor.text("avatar_url") }.ifBlank { null },
                        text = cText,
                        posted = null,
                        likes = c.int("likesCount") ?: 0,
                        liked = c.flag("hasLiked") == true,
                        athlete = Person.parse(cAuthor),
                        deletable = c.flag("deletable") == true || c.obj("permissions")?.flag("canDelete") == true
                    )
                }
            } ?: fallback.thread
            fallback.copy(
                title = title,
                body = body,
                kudos = kudosCount,
                liked = liked,
                commentsEnabled = post.flag("commentsEnabled") ?: fallback.commentsEnabled,
                deletable = perms.flag("canDelete") ?: fallback.deletable,
                comments = (post.int("commentCount") ?: 0).coerceAtLeast(thread.size),
                thread = thread
            )
        }.getOrDefault(fallback)
    }
}
