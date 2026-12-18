package dev.stride.reader

import android.graphics.BitmapFactory
import android.webkit.CookieManager
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    @Volatile internal var timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS
        private set

    private fun baseClient(seconds: Int) = OkHttpClient.Builder()
        .connectTimeout(seconds.toLong(), TimeUnit.SECONDS)
        .readTimeout(seconds.toLong(), TimeUnit.SECONDS)
        .writeTimeout(seconds.toLong(), TimeUnit.SECONDS)
        .callTimeout(seconds.toLong(), TimeUnit.SECONDS)
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private fun profileClient(base: OkHttpClient, seconds: Int) = base.newBuilder()
        .readTimeout(maxOf(40, seconds).toLong(), TimeUnit.SECONDS)
        .callTimeout(maxOf(50, seconds + 10).toLong(), TimeUnit.SECONDS)
        .build()

    // Large collections are rendered server-side in one response. A tag filter over a long training
    // history takes Strava more than 30 seconds the first time; a repeated search answers at once.
    private fun trophyClient(base: OkHttpClient, seconds: Int) = base.newBuilder()
        .readTimeout(maxOf(90, seconds).toLong(), TimeUnit.SECONDS)
        .callTimeout(maxOf(100, seconds + 10).toLong(), TimeUnit.SECONDS)
        .build()

    @Volatile private var http = baseClient(DEFAULT_TIMEOUT_SECONDS)
    @Volatile internal var profileHttp = profileClient(http, DEFAULT_TIMEOUT_SECONDS)
        private set
    @Volatile internal var trophyHttp = trophyClient(http, DEFAULT_TIMEOUT_SECONDS)
        private set

    private val uploadHttp = http.newBuilder()
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .build()

    @Synchronized fun setTimeout(seconds: Int) {
        val clamped = seconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
        if (clamped == timeoutSeconds) return
        timeoutSeconds = clamped
        val base = baseClient(clamped)
        http = base
        profileHttp = profileClient(base, clamped)
        trophyHttp = trophyClient(base, clamped)
        if (mediaCache != null) {
            val sec = clamped.toLong()
            media = media.newBuilder()
                .connectTimeout(sec, TimeUnit.SECONDS)
                .readTimeout(sec, TimeUnit.SECONDS)
                .writeTimeout(sec, TimeUnit.SECONDS)
                .callTimeout(sec, TimeUnit.SECONDS)
                .build()
            tileHttp = tileHttp.newBuilder()
                .connectTimeout(sec, TimeUnit.SECONDS)
                .readTimeout(sec, TimeUnit.SECONDS)
                .writeTimeout(sec, TimeUnit.SECONDS)
                .callTimeout(sec, TimeUnit.SECONDS)
                .build()
        } else {
            media = base
            tileHttp = base
        }
    }

    // The upload URL is issued for one file. Send no Strava headers or redirects.
    suspend fun upload(target: UploadTarget, body: okhttp3.RequestBody) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(target.url).put(body).build()
        uploadHttp.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
        }
    }

    // Public CDN pictures do not change under one address, so they stay on disk for a month
    // whatever the CDN says, within 64 MB. This client never carries account cookies.
    @Volatile private var media = http
    private var mediaCache: okhttp3.Cache? = null
    @Volatile private var tileHttp = http
    private val tileDownloads = Semaphore(3)

    @Synchronized fun attach(cacheDir: java.io.File) {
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

    internal fun activity(id: String): String {
        require(id.matches(Regex("[0-9]{1,20}")))
        return "$ORIGIN/activities/$id"
    }

    internal suspend fun request(url: String, edit: EditForm? = null, changes: Changes? = null,
                                client: OkHttpClient? = null, activityRedirect: Boolean = false,
                                configure: Request.Builder.() -> Unit = {}): String {
        val httpClient = client ?: http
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
            httpClient.newCall(request).execute().use { response ->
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
