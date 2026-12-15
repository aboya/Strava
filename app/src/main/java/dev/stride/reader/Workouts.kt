package dev.stride.reader

import android.graphics.BitmapFactory
import android.webkit.CookieManager
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class LoginRequired : IOException()
internal class HttpFailure(val status: Int) : IOException()

internal object Workouts {
    private val http = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private val profileHttp = http.newBuilder()
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(50, TimeUnit.SECONDS)
        .build()

    // Large collections are rendered server-side in one response. A tag filter over a long training
    // history takes Strava more than 30 seconds the first time; a repeated search answers at once.
    private val trophyHttp = profileHttp.newBuilder()
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(100, TimeUnit.SECONDS)
        .build()

    // Public CDN pictures do not change under one address, so they stay on disk for a month
    // whatever the CDN says, within 64 MB. This client never carries account cookies.
    @Volatile private var media = http
    private var mediaCache: okhttp3.Cache? = null
    private var tileHttp = http
    private val tileDownloads = Semaphore(3)

    fun attach(cacheDir: java.io.File) {
        if (mediaCache != null) return
        // Separate public client, with the tile server's own HTTP caching policy.
        tileHttp = http.newBuilder().cache(okhttp3.Cache(java.io.File(cacheDir, "tiles"), 48L * 1024 * 1024)).build()
        val cache = okhttp3.Cache(java.io.File(cacheDir, "images"), 64L * 1024 * 1024)
        mediaCache = cache
        media = http.newBuilder().cache(cache).addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isSuccessful) response
            else response.newBuilder().header("Cache-Control", "public, max-age=2592000").removeHeader("Pragma").build()
        }.build()
    }

    suspend fun clearImages() = withContext(Dispatchers.IO) {
        runCatching { mediaCache?.evictAll() }
        runCatching { tileHttp.cache?.evictAll() }
        thumbnails.clear()
        synchronized(photos) { photos.clear(); photos.bytes = 0 }
        synchronized(maps) { maps.clear() }
    }

    fun feedUrl(type: FeedType, cursor: Cursor?): String {
        if (cursor == null) return when (type) {
            FeedType.MINE -> "$DASHBOARD?feed_type=my_activity"
            FeedType.FOLLOWING -> DASHBOARD
        }
        return "$DASHBOARD/feed".toHttpUrl().newBuilder()
            .addQueryParameter("feed_type", type.wire)
            .addQueryParameter("athlete_id", cursor.athlete)
            .addQueryParameter("before", cursor.before.toString())
            .apply { cursor.rank?.let { addQueryParameter("cursor", it.toString()) } }
            .build().toString()
    }

    private fun activity(id: String): String {
        require(id.matches(Regex("[0-9]{1,20}")))
        return "$ORIGIN/activities/$id"
    }

    private suspend fun request(url: String, edit: EditForm? = null, changes: Changes? = null,
                                client: OkHttpClient = http, activityRedirect: Boolean = false,
                                configure: Request.Builder.() -> Unit = {}): String {
        val cookies = CookieManager.getInstance()
        val session = cookies.getCookie(url) ?: throw LoginRequired()
        val request = Request.Builder().url(url).header("Cookie", session).apply {
            if (edit != null) {
                header("Origin", ORIGIN)
                header("Referer", "$url/edit")
                post(edit.body(requireNotNull(changes)))
            } else if (url.startsWith("$DASHBOARD/feed?") || url.contains("/streams?")) {
                header("Accept", "application/json")
                header("X-Requested-With", "XMLHttpRequest")
            }
            configure()
        }.build()
        val (body, updates) = withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                val target = response.header("Location")?.let { request.url.resolve(it) }
                if (response.code == 401 || target?.let { Navigation.loginPage(it.toString()) || it.toString() == "$ORIGIN/" } == true)
                    throw LoginRequired()
                val result = if (edit != null) {
                    check(response.code == 302 && target == request.url)
                    ""
                } else if (activityRedirect && response.isRedirect && target != null && Navigation.allowed(target.toString())) {
                    target.encodedPath
                } else {
                    if (!response.isSuccessful) throw HttpFailure(response.code)
                    requireNotNull(response.body).string()
                }
                result to response.headers("Set-Cookie")
            }
        }
        updates.forEach { cookies.setCookie(url, it) }
        return body
    }

    suspend fun feed(type: FeedType, cursor: Cursor? = null): Feed {
        val body = request(feedUrl(type, cursor))
        return withContext(Dispatchers.Default) {
            requireNotNull(FeedParser.parse(body, type, cursor?.athlete))
        }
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

    suspend fun activityHtml(id: String) = request(activity(id))

    suspend fun trainingOptions(): TrainingOptions {
        val html = request(TRAINING) { header("Accept-Language", "en-US") }
        return withContext(Dispatchers.Default) { TrainingOptions.parse(html) }
    }

    suspend fun training(filter: TrainingFilter, searchId: String, page: Int): TrainingPage {
        val body = request(filter.url(searchId, page), client = trophyHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", TRAINING)
            header("X-Requested-With", "XMLHttpRequest")
            header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
        }
        return withContext(Dispatchers.Default) { TrainingPage.parse(body, page, filter) }
    }

    suspend fun calendar(year: Int): CalendarYear {
        require(year in 1990..2200)
        val html = request("$ORIGIN/athlete/calendar/$year")
        return withContext(Dispatchers.Default) { requireNotNull(CalendarParser.parse(html, year)) }
    }

    suspend fun details(item: Workout): Details {
        val html = activityHtml(requireNotNull(item.id))
        return withContext(Dispatchers.Default) { WorkoutHtml.details(html, item) }
    }

    // Streams answer 403 to a non-browser User-Agent.
    private suspend fun activityData(url: String, id: String, metadata: StreamHeaders?) = request(url) {
        header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        header("X-Requested-With", "XMLHttpRequest")
        header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
        header("Referer", activity(id))
        metadata?.applyTo(this)
    }

    suspend fun bestEfforts(details: Details): List<ResultRow> {
        val id = requireNotNull(details.workout.id)
        val body = request("$ORIGIN/api/next/data/activities/best-efforts", client = profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("Origin", ORIGIN)
            header("Referer", "${activity(id)}/best-efforts")
            details.streams?.applyTo(this)
            post(ResultParser.request(id).toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) { ResultParser.best(body) }
    }

    suspend fun laps(details: Details, streams: SegmentStreams?): Profile? {
        require(details.showLaps)
        val id = requireNotNull(details.workout.id)
        val body = activityData("${activity(id)}/lap_efforts", id, details.streams)
        return withContext(Dispatchers.Default) { parseLaps(body, streams) }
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

    suspend fun leaderGpx(item: ExploreLine, leader: SegmentEffort): GpxTrack {
        val id = segmentActivity(leader)
        val page = details(leader.workout(id, FeedParser.sports[item.sport] ?: "Тренировка", false))
        val effort = page.segments.mapNotNull { it.segment }
            .single { it.id == item.id && it.effort.id == leader.id }.effort
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time"))
        return withContext(Dispatchers.Default) { leaderTrack(body, leader, effort) }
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

    suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean = false): Profile? {
        val body = streams(item, headers)
        return withContext(Dispatchers.Default) {
            parseProfile(body, clockSeconds(item.stat("В движении")),
                clockSeconds(item.stat("Общее время")) ?: item.elapsedSeconds, keepStreams)
        }
    }

    suspend fun streams(item: Workout, headers: StreamHeaders?, types: List<String> = streamTypes(item)): String {
        val id = requireNotNull(item.id)
        val url = "${activity(id)}/streams".toHttpUrl().newBuilder()
        for (stream in types) {
            url.addQueryParameter("stream_types[]", stream)
        }
        url.addQueryParameter("_", System.currentTimeMillis().toString())
        return activityData(url.build().toString(), id, headers)
    }

    fun streamTypes(item: Workout) = buildList {
        addAll(listOf("resting", "altitude", "heartrate", "distance", "time", "watts"))
        if (item.sport in listOf("Бег", "Трейл", "VirtualRun")) add("grade_adjusted_distance")
        // The site requests the estimate for rides without a power meter.
        if (item.sport in listOf("Велосипед", "Велотренажёр") || item.sport.endsWith("Ride")) add("watts_calc")
    }

    suspend fun route(page: Details): Route? {
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy"))
        return withContext(Dispatchers.Default) { Route.parse(body) }
    }

    suspend fun tile(tile: MapTile, source: TileSource) = tileDownloads.withPermit {
        withContext(Dispatchers.IO) {
            tileHttp.newCall(source.request(tile)).execute().use { response ->
                val body = response.body ?: return@use null
                if (!response.isSuccessful || body.contentType()?.type != "image") return@use null
                BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap()
            }
        }
    }

    private suspend fun galleryRequest(url: String, actions: FeedActions?, post: Boolean = false): String {
        val form = actions ?: requireNotNull(FeedActions.fromPage(request("$ORIGIN/challenges")))
        return request(url) {
            form.read(this)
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
            http.newCall(builder.build()).execute().use { response ->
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
                http.newCall(request).execute().use { it.header("Location")?.toHttpUrlOrNull() }
            }
            if (picture != null && picture.isHttps && picture.host in setOf(
                    "dgalywyr863hv.cloudfront.net", "d3nn82uaxijpm6.cloudfront.net")) avatars[id] = picture.toString()
        }
    }

    suspend fun segmentTile(tile: MapTile, owner: String): List<ExploreLine> {
        require(owner.matches(Regex("[1-9][0-9]{0,19}")))
        val url = "https://cdn-1.strava.com/tiles/segments/$owner/${tile.z}/${tile.x}/${tile.y}" +
            "?intent=popular&elevation_filter=all&surface_types=0&distance_min=0" +
            "&creator=false&starred=false&top_10=false&overall=false&verified=false"
        return overlay(url) { body ->
            require(!body.source().request(4L * 1024 * 1024 + 1))
            SegmentTiles.read(tile, body.bytes())
        }
    }

    suspend fun heatTile(tile: MapTile) = overlay(
        "https://content-a.strava.com/identified/globalheat/all/grayscale/${tile.z}/${tile.x}/${tile.y}@2x.png?v=20&missing=empty"
    ) { body ->
        require(body.contentType()?.type == "image")
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        requireNotNull(BitmapFactory.decodeStream(body.byteStream(), null, options)).asImageBitmap()
    }

    suspend fun editor(item: Workout): EditForm {
        require(item.mine)
        val id = requireNotNull(item.id)
        val html = request("${activity(id)}/edit")
        return withContext(Dispatchers.Default) { WorkoutHtml.edit(html, id) }
    }

    suspend fun save(item: Workout, form: EditForm, changes: Changes) {
        require(item.mine)
        request(activity(requireNotNull(item.id)), form, changes)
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
        media.newCall(Request.Builder().url(address).build()).execute().use { response ->
            val body = response.body ?: return@use null
            if (!response.isSuccessful || body.contentType()?.type?.let { it != "image" } == true || body.contentLength() > limit)
                return@use null
            val input = body.source()
            if (input.request(limit + 1)) return@use null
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
        media.newCall(Request.Builder().url(address).build()).execute().use { response ->
            val body = response.body ?: return@use null
            if (!response.isSuccessful || body.contentType()?.type != "image") return@use null
            BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap()
        }?.also { synchronized(maps) { maps[url] = it } }
    }
}
