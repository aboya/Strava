package dev.stride.reader

import android.graphics.BitmapFactory
import android.webkit.CookieManager
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class LoginRequired : IOException()
internal class HttpFailure(val status: Int, val detail: String? = null) : IOException()

internal object Workouts {
    internal val timeoutSeconds: Int get() = HttpTransport.timeoutSeconds
    internal val profileHttp: OkHttpClient get() = HttpTransport.profileHttp
    internal val trophyHttp: OkHttpClient get() = HttpTransport.trophyHttp

    fun setTimeout(seconds: Int) = HttpTransport.setTimeout(seconds)

    // The upload URL is issued for one file. Send no Strava headers or redirects.
    suspend fun upload(target: UploadTarget, body: okhttp3.RequestBody) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(target.url).put(body).build()
        HttpTransport.execute(request, HttpTransport.uploadHttp) { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
        }
    }

    private val tileDownloads = Semaphore(3)

    fun attach(cacheDir: java.io.File) = HttpTransport.attachCache(cacheDir)

    suspend fun clearImages() = withContext(Dispatchers.IO) {
        HttpTransport.evictCaches()
        thumbnails.clear()
        synchronized(photos) { photos.clear(); photos.bytes = 0 }
        synchronized(maps) { maps.clear() }
    }

    internal fun activity(id: String): String {
        require(id.matches(Regex("[0-9]{1,20}")))
        return "$ORIGIN/activities/$id"
    }

    internal suspend fun request(url: String, edit: EditForm? = null, changes: Changes? = null,
                                client: OkHttpClient? = null, activityRedirect: Boolean = false,
                                configure: Request.Builder.() -> Unit = {}): String =
        executeRequest(url, client, configure = {
            if (edit != null) {
                header("Origin", ORIGIN)
                header("Referer", "$url/edit")
                post(edit.body(requireNotNull(changes)))
            } else if (url.startsWith("$DASHBOARD/feed?") || url.contains("/streams?")) {
                header("Accept", "application/json")
                header("X-Requested-With", "XMLHttpRequest")
            }
            configure()
        }) { response, target, requestUrl ->
            when {
                edit != null -> {
                    check(response.code == 302 && target == requestUrl)
                    ""
                }
                activityRedirect && response.isRedirect && target != null && Navigation.allowed(target.toString()) ->
                    target.encodedPath
                else -> requireNotNull(response.body).string()
            }
        }

    internal suspend fun requestRedirectLocation(
        url: String,
        client: OkHttpClient? = null,
        configure: Request.Builder.() -> Unit = {}
    ): String? = executeRequest(url, client, allowRedirect = true, configure = configure) { response, target, _ ->
        if (response.isRedirect) target?.takeIf { Navigation.allowed(it.toString()) }?.toString() else null
    }

    internal suspend fun requestBytes(
        url: String,
        client: OkHttpClient? = null,
        configure: Request.Builder.() -> Unit = {}
    ): ByteArray = executeRequest(url, client, configure = configure) { response, _, _ ->
        requireNotNull(response.body).bytes()
    }

    private suspend fun <T> executeRequest(
        url: String,
        client: OkHttpClient? = null,
        allowRedirect: Boolean = false,
        configure: Request.Builder.() -> Unit = {},
        read: (okhttp3.Response, okhttp3.HttpUrl?, okhttp3.HttpUrl) -> T
    ): T {
        val httpClient = client ?: HttpTransport.http
        val cookies = CookieManager.getInstance()
        val session = cookies.getCookie(url) ?: throw LoginRequired()
        val request = Request.Builder().url(url).header("Cookie", session).apply(configure).build()
        val (result, updates) = withContext(Dispatchers.IO) {
            HttpTransport.execute(request, httpClient) { response ->
                val target = response.header("Location")?.let { request.url.resolve(it) }
                if (response.code == 401 || target?.let { Navigation.loginPage(it.toString()) || it.toString() == "$ORIGIN/" } == true)
                    throw LoginRequired()
                if (!response.isSuccessful && !(allowRedirect && response.isRedirect)) {
                    val raw = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    val preview = if ('<' in raw) {
                        val d = org.jsoup.Jsoup.parse(raw)
                        listOfNotNull(
                            d.title().takeIf { it.isNotBlank() },
                            d.selectFirst("h1, h2, .error, [role=alert]")?.text()?.takeIf { it.isNotBlank() }
                        ).joinToString(" | ").ifBlank { d.body().text() }
                    } else raw
                    val safe = preview.replace(Regex("\\s+"), " ")
                        .replace(Regex("[A-Za-z0-9+/=_-]{40,}"), "…")
                        .take(400)
                    runCatching { Debug.log("HTTP ${response.code} ${request.method} ${request.url.encodedPath}: $safe") }
                    throw HttpFailure(response.code, safe.takeIf { it.isNotBlank() })
                }
                read(response, target, request.url) to response.headers("Set-Cookie")
            }
        }
        updates.forEach { cookies.setCookie(url, it) }
        return result
    }

    suspend fun submit(item: Workout, actions: FeedActions, action: SocialAction): Workout {
        val body = request(ORIGIN + action.path(item)) { actions.prepare(this, action) }
        return action.confirmed(item, body)
    }

    private suspend fun socialData(path: String, actions: FeedActions?) =
        request(ORIGIN + path) {
            if (actions != null) actions.read(this)
            else header("Accept", "application/json").header("X-Requested-With", "XMLHttpRequest")
        }

    suspend fun notifications(actions: FeedActions?): List<FeedNotification> {
        val body = socialData("/frontend/athlete/notifications", actions)
        return withContext(Dispatchers.Default) { parseNotifications(body) }
    }

    suspend fun markNotificationsRead(actions: FeedActions?) {
        if (actions == null) return
        request("$ORIGIN/frontend/athlete/notifications/mark_all_read") {
            actions.post(this)
        }
    }

    suspend fun likers(source: LikeSource, actions: FeedActions?): List<Person> {
        val body = socialData(source.path, actions)
        return withContext(Dispatchers.Default) { parseLikers(body) }
    }

    suspend fun athleteHtml(person: Person) = request(person.url)

    // Segment leaderboards leave most avatars empty. Activity and athlete pages carry them.
    // Athlete id to picture, or "" when the page has none.
    val avatars = mutableStateMapOf<String, String>()
    private val avatarLookups = Semaphore(3)

    fun keepAvatar(workout: Workout) {
        val id = workout.athleteId ?: return
        workout.avatar?.takeIf { it.startsWith("https://") }?.let { avatars[id] = it }
    }

    suspend fun athleteAvatar(person: Person) {
        if (person.id in avatars) return
        avatarLookups.withPermit {
            if (person.id in avatars) return@withPermit
            val html = athleteHtml(person)
            avatars[person.id] = withContext(Dispatchers.Default) { parseAthletePage(html, person.id).avatar }.orEmpty()
        }
    }

    private suspend fun <T> athleteData(person: Person, path: String, ajax: Boolean = false,
                                       client: OkHttpClient = profileHttp, parse: (String) -> T): T {
        val body = request(person.url + path, client = client) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept-Language", "en-US")
            header("Referer", if (path.isEmpty()) DASHBOARD else person.url)
            if (ajax) {
                header("X-Requested-With", "XMLHttpRequest")
                header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
            } else {
                header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            }
        }
        return withContext(Dispatchers.Default) { parse(body) }
    }

    suspend fun athlete(person: Person) = athleteData(person, "") { AthleteParser.overview(it, person.id) }

    internal fun followRequestBody(targetId: String, viewerId: String): String {
        val numeric = Regex("[1-9][0-9]{0,19}")
        require(targetId.matches(numeric) && viewerId.matches(numeric))
        return JsonObject().apply {
            addProperty("stm_source", "stm-source-follow-follows-index")
            add("follow", JsonObject().apply {
                addProperty("following_id", targetId.toLong())
                addProperty("follower_id", viewerId.toLong())
            })
        }.toString()
    }

    internal fun parseFollowResponse(body: String): FollowStatus {
        val json = com.google.gson.JsonParser.parseString(body).asJsonObject
        val followId = json["follow_id"]?.takeIf { it.isJsonPrimitive }?.asString?.trim()
            ?.takeIf { it.matches(Regex("[1-9][0-9]{0,19}")) }
        val approved = json["approved"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        return if (approved) FollowStatus.Following(followId) else FollowStatus.Requested(followId)
    }

    suspend fun followAthlete(targetId: String, viewerId: String, csrf: String): FollowStatus {
        val payload = followRequestBody(targetId, viewerId)
        val body = request("$ORIGIN/athletes/$viewerId/follows", client = profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
            header("Accept-Language", "en-US")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/athletes/$targetId")
            post(payload.toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) { parseFollowResponse(body) }
    }

    suspend fun unfollowAthlete(targetId: String, viewerId: String, followId: String, csrf: String) {
        val numeric = Regex("[1-9][0-9]{0,19}")
        require(targetId.matches(numeric) && viewerId.matches(numeric) && followId.matches(numeric))
        request("$ORIGIN/athletes/$viewerId/follows/$followId?stm_source=stm-source-follow-follows-index", client = profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
            header("Accept-Language", "en-US")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/athletes/$targetId")
            delete()
        }
    }

    suspend fun groupAthletes(activityId: String, headers: StreamHeaders?): List<CompanionAthlete> {
        require(activityId.matches(Regex("[1-9][0-9]{0,19}")))
        val body = activityData("$ORIGIN/feed/activity/$activityId/group_athletes", activityId, headers)
        return withContext(Dispatchers.Default) { WorkoutHtml.parseGroupAthletes(body) }
    }

    suspend fun interval(person: Person, previous: Graph, choice: IntervalChoice) =
        athleteData(person, choice.path(previous.choice) + "&_=" + System.currentTimeMillis(), true) {
            AthleteParser.interval(it, person.id, previous, choice)
        }

    suspend fun trophies(person: Person) = athleteData(person, "/trophy-case", client = trophyHttp, parse = AthleteTabs::trophies)

    private fun paging(page: Int) = if (page > 1) "&page=$page&page_uses_modern_javascript=true" else ""

    suspend fun connections(person: Person, type: Connections, page: Int) =
        athleteData(person, "/follows?type=${type.wire}" + paging(page), parse = AthleteTabs::people)

    suspend fun segments(person: Person, top: Boolean, sport: SegmentSport, page: Int) =
        athleteData(person, "/segments/leader?top_tens=$top" +
            (sport.code?.let { "&activity_types%5B%5D=$it" } ?: "") + paging(page), parse = AthleteTabs::segments)

    suspend fun stats(person: Person, year: Int?) = athleteData(person,
        "/profile_sidebar_comparison?hl=en-US" + (year?.let { "&ytd_year=$it" } ?: ""), true) { AthleteTabs.stats(it, year) }

    // Streams answer 403 to a non-browser User-Agent.
    internal suspend fun activityData(url: String, id: String, metadata: StreamHeaders?) = request(url) {
        header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        header("X-Requested-With", "XMLHttpRequest")
        header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
        header("Referer", activity(id))
        metadata?.applyTo(this)
    }

    suspend fun leaderboard(page: Details, segment: Segment, filter: BoardFilter, index: Int): SegmentPage {
        val body = leaderboardBody(page, segment, filter, index)
        return withContext(Dispatchers.Default) { SegmentPage.parse(body, segment.meters, filter, index) }
    }

    suspend fun leaderboardBody(page: Details, segment: Segment, filter: BoardFilter, index: Int) =
        leaderboardBody(segment.id, filter, index, page.streams, null)

    suspend fun mapBoard(item: ExploreLine, filter: BoardFilter, index: Int, actions: FeedActions?) =
        segmentBoard(item.id, item.meters, filter, index, actions)

    suspend fun segmentBoard(id: String, meters: Double?, filter: BoardFilter, index: Int, actions: FeedActions?): SegmentPage {
        val body = leaderboardBody(id, filter, index, null, actions)
        return withContext(Dispatchers.Default) { SegmentPage.parse(body, meters, filter, index) }
    }

    private suspend fun leaderboardBody(id: String, filter: BoardFilter, index: Int,
                                        streams: StreamHeaders?, actions: FeedActions?): String {
        val url = filter.url(id, index)
        return request(url) {
            actions?.read(this)
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept-Language", "en-US")
            header("Accept", "application/json")
            header("X-Requested-With", "XMLHttpRequest")
            header("Referer", "$ORIGIN/segments/$id")
            streams?.applyTo(this)
        }
    }

    private suspend fun segmentHtml(id: String): String {
        require(id.matches(Regex("[1-9][0-9]{0,19}")))
        return request("$ORIGIN/segments/$id") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept-Language", "en-US")
            header("Accept", "text/html")
        }
    }

    suspend fun segmentOverview(segment: Segment): SegmentOverview {
        val html = segmentHtml(segment.id)
        return withContext(Dispatchers.Default) { SegmentOverview.parse(html, segment) }
    }

    suspend fun mapSegment(id: String): MapSegment {
        val html = segmentHtml(id)
        return withContext(Dispatchers.Default) { MapSegment.parse(html, id) }
    }

    suspend fun personalPage(page: Details, segment: Segment, overview: SegmentOverview?, index: Int): SegmentPage {
        val data = if (overview?.subscriber == true) {
            leaderboard(page, overview.segment, BoardFilter.MINE, index)
        } else activityResults(page, segment, index)
        val viewer = overview?.viewer ?: page.workout.athleteId?.takeIf { page.workout.mine }
        require(data.rows.all { it.person == null || viewer == null || it.person.id == viewer })
        return data
    }

    private suspend fun activityResults(page: Details, segment: Segment, index: Int): SegmentPage {
        val url = "$ORIGIN/segments/${segment.id}/leaderboard?filter=my_results&gender=all&page=$index&per_page=10&viewer_context=true"
        val body = activityData(url, requireNotNull(page.workout.id), page.streams)
        return withContext(Dispatchers.Default) { SegmentPage.parse(body, segment.meters, BoardFilter.MINE, index) }
    }

    // The website links to the effort when the leaderboard omits activity_id.
    suspend fun segmentActivity(row: SegmentEffort): String {
        row.activityId?.let { return it }
        require(row.id.matches(Regex("[1-9][0-9]{0,19}")))
        val path = request("$ORIGIN/segment_efforts/${row.id}", activityRedirect = true) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html")
        }
        return requireNotNull(Regex("^/activities/([1-9][0-9]{0,19})(?:/|$)").find(path)?.groupValues?.get(1))
    }

    suspend fun tile(tile: MapTile, source: TileSource) = tileDownloads.withPermit {
        withContext(Dispatchers.IO) {
            HttpTransport.execute(source.request(tile), HttpTransport.tileHttp) { response ->
                val body = response.body ?: return@execute null
                if (!response.isSuccessful || body.contentType()?.type != "image") return@execute null
                BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap()
            }
        }
    }

    private suspend fun galleryRequest(url: String, actions: FeedActions?, post: Boolean = false): String {
        val form = actions ?: requireNotNull(FeedActions.fromPage(request("$ORIGIN/challenges") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        }))
        return request(url) {
            form.read(this)
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/challenges")
            if (post) {
                header("Origin", ORIGIN)
                post(ByteArray(0).toRequestBody())
            }
        }
    }

    suspend fun challenges(sport: ChallengeSport, actions: FeedActions?): List<GalleryChallenge> {
        val body = galleryRequest(sport.url, actions)
        return withContext(Dispatchers.Default) { GalleryChallenge.parse(body) }
    }

    suspend fun toggleChallenge(card: GalleryChallenge, actions: FeedActions?) {
        check(galleryRequest(card.actionUrl, actions, post = true).isBlank())
    }

    suspend fun challengeContext(challenge: GalleryChallenge): Pair<ChallengeContext, FeedActions?> {
        val html = request(challenge.url) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/challenges")
        }
        return withContext(Dispatchers.Default) {
            ChallengeParser.parseContext(html) to FeedActions.fromPage(html)
        }
    }

    suspend fun challengeLeaderboard(
        challenge: GalleryChallenge,
        filter: LeaderboardFilter,
        gender: GenderFilter,
        clubId: String?,
        countryIso3: String?,
        after: LeaderboardEntry?,
        actions: FeedActions?
    ): ChallengeLeaderboardPage {
        val form = actions ?: requireNotNull(FeedActions.fromPage(request("$ORIGIN/challenges") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        }))
        val base = "$ORIGIN/frontend/challenges/${challenge.id}/leaderboard"
        val query = buildString {
            when (filter) {
                LeaderboardFilter.OVERALL -> append("?category=gender&sub_category=${gender.subCategory}")
                LeaderboardFilter.FOLLOWING -> append("?category=following")
                LeaderboardFilter.CLUB -> append("?category=club&sub_category=${requireNotNull(clubId)}")
                LeaderboardFilter.COUNTRY -> append("?category=country&sub_category=${requireNotNull(countryIso3)}")
            }
            append("&limit=20")
            if (after != null) {
                append("&after_athlete_id=${after.athleteId}&after_rank=${after.place}&after_value=${after.value}")
            }
        }
        val body = request(base + query) {
            form.read(this)
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", challenge.url)
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
        }
        return withContext(Dispatchers.Default) {
            ChallengeParser.parseLeaderboard(body)
        }
    }

    suspend fun myClubs(): List<ClubSummary> {
        val html = request("$ORIGIN/clubs/search") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        }
        return withContext(Dispatchers.Default) { ClubParser.myClubs(html) }
    }

    suspend fun searchClubs(text: String, countryQuery: String, sport: ClubSport, page: Int = 1): ClubSearchPage {
        val resolved = if (countryQuery.isNotBlank()) {
            val mapUrl = "$ORIGIN/api/v3/map-search".toHttpUrl().newBuilder()
                .addQueryParameter("q", countryQuery.trim())
                .addQueryParameter("limit", "1")
                .build().toString()
            val mapJson = runCatching { request(mapUrl) }.getOrNull()
            mapJson?.let { ClubParser.mapSearch(it) }
        } else null
        val url = "$ORIGIN/clubs/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("utf8", "✓")
            addQueryParameter("text", text.trim())
            if (countryQuery.isNotBlank()) {
                val loc = resolved?.location?.ifBlank { countryQuery.trim() } ?: countryQuery.trim()
                val country = resolved?.country?.ifBlank { countryQuery.trim() } ?: countryQuery.trim()
                addQueryParameter("location", loc)
                addQueryParameter("[country]", country)
                addQueryParameter("[state]", resolved?.state.orEmpty())
                addQueryParameter("[city]", resolved?.city.orEmpty())
                addQueryParameter("[lat_lng]", resolved?.latLng.orEmpty())
            }
            addQueryParameter("sport_type", sport.code)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build().toString()
        val html = request(url) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/clubs/search")
        }
        return withContext(Dispatchers.Default) { ClubParser.search(html) }
    }

    private suspend fun clubCsrf(clubId: String, actions: FeedActions?): String =
        actions?.token ?: requireNotNull(FeedActions.fromPage(request("$ORIGIN/clubs/$clubId"))).token

    suspend fun joinClub(clubId: String, actions: FeedActions?) {
        val csrf = clubCsrf(clubId, actions)
        val body = FormBody.Builder()
            .add("_method", "create")
            .add("authenticity_token", csrf)
            .build()
        request("$ORIGIN/clubs/$clubId/members", activityRedirect = true) {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId")
            post(body)
        }
    }

    suspend fun leaveClub(clubId: String, athleteId: String, actions: FeedActions?) {
        val csrf = clubCsrf(clubId, actions)
        val body = FormBody.Builder()
            .add("_method", "delete")
            .add("authenticity_token", csrf)
            .build()
        request("$ORIGIN/clubs/$clubId/members/$athleteId", activityRedirect = true) {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId")
            post(body)
        }
    }

    suspend fun clubDetail(clubPath: String, fallbackId: String = clubPath): ClubDetail {
        val html = request("$ORIGIN/clubs/$clubPath") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        }
        return withContext(Dispatchers.Default) { ClubParser.detail(html, fallbackId, clubPath) }
    }

    suspend fun clubLeaderboard(
        clubId: String,
        lastWeek: Boolean,
        sortBy: String? = null,
        perPage: Int? = null
    ): List<ClubLeaderboardEntry> {
        val url = "$ORIGIN/clubs/$clubId/leaderboard".toHttpUrl().newBuilder().apply {
            if (lastWeek) addQueryParameter("week_offset", "1")
            if (perPage != null) addQueryParameter("per_page", perPage.toString())
            if (sortBy != null) addQueryParameter("sort_by", sortBy)
        }.build().toString()
        val json = request(url) {
            header("Accept", "text/javascript, application/javascript, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("Referer", "$ORIGIN/clubs/$clubId")
        }
        return withContext(Dispatchers.Default) { ClubParser.leaderboard(json) }
    }

    suspend fun clubRecentActivities(clubId: String, cursor: Cursor? = null): Feed {
        val url = if (cursor == null) {
            "$ORIGIN/clubs/$clubId/recent_activity"
        } else {
            "$DASHBOARD/feed".toHttpUrl().newBuilder()
                .addQueryParameter("feed_type", "club")
                .addQueryParameter("athlete_id", cursor.athlete)
                .addQueryParameter("before", cursor.before.toString())
                .apply { cursor.rank?.let { addQueryParameter("cursor", it.toString()) } }
                .build().toString()
        }
        val body = request(url) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/clubs/$clubId/recent_activity")
        }
        return withContext(Dispatchers.Default) { ClubParser.recentActivities(body, clubId) }
    }

    suspend fun clubPosts(clubId: String, cursor: Cursor? = null, athleteId: String? = null): ClubPostsPage {
        val url = if (cursor == null) {
            "$ORIGIN/clubs/$clubId/discussion"
        } else {
            "$ORIGIN/clubs/$clubId/post_feed".toHttpUrl().newBuilder()
                .addQueryParameter("feed_type", "club_posts")
                .addQueryParameter("athlete_id", athleteId ?: cursor.athlete)
                .addQueryParameter("club_id", clubId)
                .addQueryParameter("before", cursor.before.toString())
                .apply { cursor.rank?.let { addQueryParameter("cursor", it.toString()) } }
                .build().toString()
        }
        val body = request(url) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/clubs/$clubId/discussion")
            if (cursor != null) {
                header("Accept", "application/json, text/plain, */*")
                header("X-Requested-With", "XMLHttpRequest")
            }
        }
        return withContext(Dispatchers.Default) { ClubParser.posts(body, clubId) }
    }

    suspend fun clubAdminStatus(clubId: String, actions: FeedActions?): Boolean {
        val form = actions ?: FeedActions.fromPage(request("$ORIGIN/clubs/$clubId"))
        val body = JsonObject().apply { addProperty("clubId", clubId) }.toString()
        val resp = request("$ORIGIN/api/next/data/clubs/waivers/check-admin-status") {
            form?.read(this)
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId/discussion")
            post(body.toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) { ClubParser.adminStatus(resp) }
    }

    suspend fun mentionableEntities(parentType: String? = null, parentId: String? = null): List<MentionEntity> {
        val url = "$ORIGIN/athlete/mentionable_entities".toHttpUrl().newBuilder().apply {
            if (parentType != null && parentId != null) {
                addQueryParameter("parent_type", parentType)
                addQueryParameter("parent_id", parentId)
                addQueryParameter("surface_type", "comment")
            }
        }.build().toString()
        val json = request(url) {
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
        }
        return withContext(Dispatchers.Default) { ClubParser.mentions(json) }
    }

    suspend fun clubPostDetail(clubId: String, post: ClubPost): ClubPost {
        val html = request("$ORIGIN/clubs/$clubId/posts/${post.id}") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        }
        return withContext(Dispatchers.Default) { ClubParser.postDetail(html, post) }
    }

    suspend fun createClubPost(
        clubId: String,
        clubName: String,
        clubAvatar: String?,
        title: String,
        text: String,
        photoFile: java.io.File? = null,
        athleteId: String? = null,
        actions: FeedActions? = null
    ) {
        val csrf = clubCsrf(clubId, actions)
        val photoUuid = if (photoFile != null) {
            val uid = java.util.UUID.randomUUID().toString().replace("-", "").take(11)
            val aid = athleteId ?: clubDetail(clubId).athleteId ?: throw IllegalStateException("No athleteId")
            val meta = JsonObject().apply {
                addProperty("athlete_id", aid)
                addProperty("uuid", uid)
                addProperty("taken_at", System.currentTimeMillis())
                addProperty("media_type", 1)
            }.toString()
            val metaResp = request("$ORIGIN/photos/metadata") {
                header("Origin", ORIGIN)
                header("Referer", "$ORIGIN/clubs/$clubId/posts/new")
                header("X-Requested-With", "XMLHttpRequest")
                header("Accept", "application/json")
                header("X-CSRF-Token", csrf)
                put(meta.toRequestBody("application/json".toMediaType()))
            }
            val target = UploadTarget.parse(metaResp, 1)
            upload(target, photoFile.asRequestBody(target.contentType))
            uid
        } else null

        val payload = JsonObject().apply {
            addProperty("text", text.trim())
            addProperty("title", title.trim())
            add("author", JsonObject().apply {
                addProperty("id", clubId)
                addProperty("type", "Club")
                addProperty("name", clubName)
                addProperty("profileImageUrl", clubAvatar.orEmpty())
            })
            add("photos", JsonObject().apply {
                if (photoUuid != null) {
                    add(photoUuid, JsonObject().apply {
                        addProperty("media_type", 1)
                        addProperty("rank", 1)
                        addProperty("caption", "")
                    })
                }
            })
            addProperty("allow_comments", true)
            add("shared_contents", JsonArray())
            if (photoUuid != null) addProperty("default_photo_id", photoUuid)
            addProperty("announcement", true)
        }.toString()

        request("$ORIGIN/clubs/$clubId/posts") {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId/posts/new")
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            post(payload.toRequestBody("application/json".toMediaType()))
        }
    }

    suspend fun deleteClubPost(postId: String, clubId: String, actions: FeedActions?) {
        val csrf = clubCsrf(clubId, actions)
        request("$ORIGIN/posts/$postId") {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId/posts/$postId")
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            delete()
        }
    }

    suspend fun kudoClubPost(postId: String, clubId: String, actions: FeedActions?) {
        val csrf = clubCsrf(clubId, actions)
        request("$ORIGIN/feed/post/$postId/kudo") {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId/discussion")
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            post(ByteArray(0).toRequestBody())
        }
    }

    suspend fun commentClubPost(postId: String, clubId: String, text: String, actions: FeedActions?): Comment {
        val csrf = clubCsrf(clubId, actions)
        val body = JsonObject().apply { addProperty("comment", text) }.toString()
        val resp = request("$ORIGIN/feed/post/$postId/comment") {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId/posts/$postId")
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            post(body.toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) {
            requireNotNull(Comment.parse(com.google.gson.JsonParser.parseString(resp)))
        }
    }

    suspend fun deleteFeedComment(commentId: String, clubId: String, actions: FeedActions?) {
        val csrf = clubCsrf(clubId, actions)
        val body = JsonObject().apply { addProperty("id", commentId.toLong()) }.toString()
        request("$ORIGIN/feed/comment") {
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/clubs/$clubId/discussion")
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrf)
            delete(body.toRequestBody("application/json".toMediaType()))
        }
    }

    private suspend fun segmentStars(actions: FeedActions?, json: String? = null): String {
        val form = actions ?: requireNotNull(maps().second)
        return request("$ORIGIN/api/next/data/segments/starred") {
            form.read(this)
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/maps")
            post(json?.toRequestBody("application/json".toMediaType()) ?: ByteArray(0).toRequestBody())
        }
    }

    suspend fun starredSegments(actions: FeedActions?) = starredIds(segmentStars(actions))

    suspend fun setStarred(id: String, star: Boolean, actions: FeedActions?) {
        check(segmentStars(actions, starBody(id, star)).isBlank())
    }

    suspend fun savedSegments(tab: SegmentTab, page: Int): SegmentListPage {
        require(page > 0)
        val suffix = if (page == 1) "" else "?page=$page"
        val html = request("$ORIGIN/athlete/segments/${tab.path}$suffix") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept-Language", "en-US")
        }
        return withContext(Dispatchers.Default) { parseSegmentList(html, tab) }
    }

    suspend fun routeGpx(id: String): RouteGpx {
        require(id.matches(Regex("[1-9][0-9]{0,19}")))
        val body = request("$ORIGIN/routes/$id/export_gpx", client = profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/routes/$id")
        }
        return withContext(Dispatchers.Default) { RouteGpx(body) }
    }

    suspend fun routeActions() = FeedActions.fromPage(request("$ORIGIN/athlete/routes") {
        header("User-Agent", RecaptchaMinter.DESKTOP_UA)
    })

    suspend fun savedRoutes(filter: RouteFilter, after: String, actions: FeedActions?): RouteListPage {
        val body = request("$ORIGIN/api/next/data/routes/my-routes") {
            actions?.read(this)
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", "$ORIGIN/athlete/routes")
            header("Origin", ORIGIN)
            post(filter.body(after).toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) { parseSavedRoutes(body) }
    }

    suspend fun maps(): Pair<Camera, FeedActions?> {
        val html = request("$ORIGIN/maps") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html")
        }
        return withContext(Dispatchers.Default) { mapHome(html) to FeedActions.fromPage(html) }
    }

    suspend fun routes(view: Viewport, sport: ExploreSport, actions: FeedActions?): List<ExploreLine> {
        val body = request("$ORIGIN/api/next/data/maps/suggested-routes-by-source-geo") {
            actions?.read(this)
            header("Referer", "$ORIGIN/maps")
            header("Origin", ORIGIN)
            post(view.query(sport).toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) { suggestedRoutes(body) }
    }

    // Account-specific overlays stay out of the public base map cache.
    private val overlays = Semaphore(5)
    private suspend fun <T> overlay(url: String, referer: String = "$ORIGIN/maps",
                                    decode: (okhttp3.ResponseBody) -> T): T = overlays.withPermit {
        val builder = Request.Builder().url(url).header("Referer", referer).header("Origin", ORIGIN)
        CookieManager.getInstance().getCookie(url)?.let { builder.header("Cookie", it) }
        withContext(Dispatchers.IO) {
            HttpTransport.execute(builder.build()) { response ->
                if (!response.isSuccessful) throw HttpFailure(response.code)
                decode(requireNotNull(response.body))
            }
        }
    }

    suspend fun flybyMatches(id: String): List<FlybyEntry> {
        require(id.matches(flybyId))
        return overlay("https://nene.strava.com/flyby/matches/$id", "$ORIGIN/flyby/") {
            parseFlybyMatches(it.string(), id)
        }
    }

    suspend fun flybyTrack(id: String, other: String): FlybyTrack {
        require(id.matches(flybyId) && other.matches(flybyId))
        return overlay("https://nene.strava.com/flyby/stream_compare/$id/$other", "$ORIGIN/flyby/") {
            parseFlybyTrack(it.string())
        }
    }

    // Resolve only the profile redirect. The usual thumbnail loader validates the CDN and fetches the image.
    suspend fun flybyAvatar(id: String) {
        require(id.matches(flybyId))
        avatarLookups.withPermit {
            if (!avatars[id].isNullOrEmpty()) return@withPermit
            val url = "$ORIGIN/athletes/$id/avatar?size=medium"
            val request = Request.Builder().url(url).apply {
                CookieManager.getInstance().getCookie(url)?.let { header("Cookie", it) }
            }.build()
            val picture = withContext(Dispatchers.IO) {
                HttpTransport.execute(request) { it.header("Location")?.toHttpUrlOrNull() }
            }
            if (picture != null && picture.isHttps && picture.host in setOf(
                    "dgalywyr863hv.cloudfront.net", "d3nn82uaxijpm6.cloudfront.net")) avatars[id] = picture.toString()
        }
    }

    suspend fun segmentTile(tile: MapTile, owner: String, sport: ExploreSport, top10: Boolean = false,
                            onFeature: ((String) -> Unit)? = null): List<ExploreLine> {
        require(owner.matches(Regex("[1-9][0-9]{0,19}")))
        val url = "https://cdn-1.strava.com/tiles/segments/$owner/${tile.z}/${tile.x}/${tile.y}?" +
            SegmentTiles.query(sport, top10)
        return overlay(url) { body ->
            require(!body.source().request(4L * 1024 * 1024 + 1))
            SegmentTiles.read(tile, body.bytes(), onFeature)
        }
    }

    suspend fun heatTile(tile: MapTile) = overlay(
        "https://content-a.strava.com/identified/globalheat/all/grayscale/${tile.z}/${tile.x}/${tile.y}@2x.png?v=20&missing=empty"
    ) { body ->
        require(body.contentType()?.type == "image")
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        requireNotNull(BitmapFactory.decodeStream(body.byteStream(), null, options)).asImageBitmap()
    }

    private val thumbnails = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, androidx.compose.ui.graphics.ImageBitmap>(64, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, androidx.compose.ui.graphics.ImageBitmap>?) =
                size > 64
        }
    )

    // Keep scrolling through a large grid from queuing dozens of simultaneous CDN downloads.
    private val trophyDownloads = Semaphore(4)
    suspend fun trophyIcon(url: String) = trophyDownloads.withPermit { thumbnail(url) }

    suspend fun thumbnail(url: String) = withContext(Dispatchers.IO) {
        val address = url.toHttpUrlOrNull() ?: return@withContext null
        if (!address.isHttps || address.port != 443 ||
            address.host !in setOf("dgalywyr863hv.cloudfront.net", "lh3.googleusercontent.com", "lh6.googleusercontent.com",
                "phoots.strava.com", "d3nn82uaxijpm6.cloudfront.net")) return@withContext null
        thumbnails.get(url)?.let { return@withContext it }
        image(address, 4194304, 256)?.also { thumbnails.put(url, it) }
    }

    // Decoded pictures are bounded by pixel count, not by entries.
    private val photos = object : LinkedHashMap<String, androidx.compose.ui.graphics.ImageBitmap>(16, .75f, true) {
        var bytes = 0L
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, androidx.compose.ui.graphics.ImageBitmap>): Boolean {
            if (bytes <= 48L * 1024 * 1024) return false
            bytes -= eldest.value.width.toLong() * eldest.value.height * 4
            return true
        }
    }

    fun cachedPhoto(url: String, edge: Int) = synchronized(photos) { photos["$edge $url"] }

    // Activity photos come from public CDNs. Never attach account headers.
    suspend fun photo(url: String, edge: Int) = withContext(Dispatchers.IO) {
        if (!Photo.allowed(url)) return@withContext null
        val address = url.toHttpUrlOrNull()?.takeIf { it.isHttps && it.port == 443 } ?: return@withContext null
        val key = "$edge $url"
        synchronized(photos) { photos[key] }?.let { return@withContext it }
        image(address, 16777216, edge)?.also { bitmap ->
            synchronized(photos) {
                photos.bytes += bitmap.width.toLong() * bitmap.height * 4
                photos[key] = bitmap
            }
        }
    }

    private fun image(address: okhttp3.HttpUrl, limit: Long, edge: Int) =
        HttpTransport.execute(Request.Builder().url(address).build(), HttpTransport.mediaHttp) { response ->
            val body = response.body ?: return@execute null
            if (!response.isSuccessful || body.contentType()?.type?.let { it != "image" } == true || body.contentLength() > limit)
                return@execute null
            val input = body.source()
            if (input.request(limit + 1)) return@execute null
            val bytes = input.readByteArray()
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            options.inJustDecodeBounds = false
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > edge)
                options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }

    private val maps = object : LinkedHashMap<String, androidx.compose.ui.graphics.ImageBitmap>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, androidx.compose.ui.graphics.ImageBitmap>?) =
            size > 24
    }

    fun cachedMap(url: String) = synchronized(maps) { maps[url] }

    // Public map previews use a separate CDN. Never attach account headers.
    suspend fun map(url: String) = withContext(Dispatchers.IO) {
        synchronized(maps) { maps[url] }?.let { return@withContext it }
        val address = url.toHttpUrlOrNull() ?: return@withContext null
        if (!address.isHttps || address.host != "d3o5xota0a1fcr.cloudfront.net" || address.port != 443)
            return@withContext null
        HttpTransport.execute(Request.Builder().url(address).build(), HttpTransport.mediaHttp) { response ->
            val body = response.body ?: return@execute null
            if (!response.isSuccessful || body.contentType()?.type != "image") return@execute null
            BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap()
        }?.also { synchronized(maps) { maps[url] = it } }
    }
}
