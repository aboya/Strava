package dev.stride.reader

import android.graphics.BitmapFactory
import android.webkit.CookieManager
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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

    // Public CDN pictures do not change under one address, so they stay on disk for a month
    // whatever the CDN says, within 64 MB. This client never carries account cookies.
    @Volatile private var media = http
    private var mediaCache: okhttp3.Cache? = null

    fun attach(cacheDir: java.io.File) {
        if (mediaCache != null) return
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
            http.newCall(request).execute().use { response ->
                val target = response.header("Location")?.let { request.url.resolve(it) }
                if (response.code == 401 || target?.let { Navigation.loginPage(it.toString()) || it.toString() == "$ORIGIN/" } == true)
                    throw LoginRequired()
                val result = if (edit != null) {
                    check(response.code == 302 && target == request.url)
                    ""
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

    suspend fun likers(source: LikeSource, actions: FeedActions?): List<Person> {
        val body = request(ORIGIN + source.path) {
            if (actions != null) actions.read(this)
            else header("Accept", "application/json").header("X-Requested-With", "XMLHttpRequest")
        }
        return withContext(Dispatchers.Default) { parseLikers(body) }
    }

    suspend fun athleteHtml(person: Person) = request(person.url)

    suspend fun athlete(person: Person): AthletePage {
        val html = athleteHtml(person)
        return withContext(Dispatchers.Default) { parseAthletePage(html, person.id) }
    }

    suspend fun activityHtml(id: String) = request(activity(id))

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

    suspend fun laps(details: Details): Profile? {
        require(details.showLaps)
        val id = requireNotNull(details.workout.id)
        val body = activityData("${activity(id)}/lap_efforts", id, details.streams)
        return withContext(Dispatchers.Default) { parseLaps(body) }
    }

    suspend fun profile(item: Workout, headers: StreamHeaders?): Profile? {
        val body = streams(item, headers)
        return withContext(Dispatchers.Default) {
            parseProfile(body, clockSeconds(item.stat("В движении")),
                clockSeconds(item.stat("Общее время")) ?: item.elapsedSeconds)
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

    suspend fun thumbnail(url: String) = withContext(Dispatchers.IO) {
        val address = url.toHttpUrlOrNull() ?: return@withContext null
        if (!address.isHttps || address.port != 443 ||
            address.host !in setOf("dgalywyr863hv.cloudfront.net", "lh3.googleusercontent.com")) return@withContext null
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
