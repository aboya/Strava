package dev.stride.reader

import android.graphics.BitmapFactory
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

// Least recently used values bounded by their total weight.
internal class WeightedLru<V : Any>(private val budget: Long, private val weight: (V) -> Long) {
    private val entries = LinkedHashMap<String, V>(16, .75f, true)
    var total = 0L
        private set

    @Synchronized operator fun get(key: String): V? = entries[key]

    @Synchronized operator fun set(key: String, value: V) {
        entries.put(key, value)?.let { total -= weight(it) }
        total += weight(value)
        val iterator = entries.entries.iterator()
        while (total > budget && entries.size > 1 && iterator.hasNext()) {
            val eldest = iterator.next()
            if (eldest.key == key) continue
            total -= weight(eldest.value)
            iterator.remove()
        }
    }

    @Synchronized fun clear() {
        entries.clear()
        total = 0
    }

    @Synchronized fun size() = entries.size
}

private fun ImageBitmap.bytes() = width.toLong() * height * 4

/**
 * Decoded pictures for the UI. Everything here comes from public CDNs without account headers,
 * except the avatar redirect of [flybyAvatar], which only reads the target address.
 */
internal object Images {
    private val avatarHosts = setOf("dgalywyr863hv.cloudfront.net", "d3nn82uaxijpm6.cloudfront.net")
    private val thumbnailHosts = avatarHosts + setOf("lh3.googleusercontent.com", "lh6.googleusercontent.com", "phoots.strava.com")
    private const val MAP_HOST = "d3o5xota0a1fcr.cloudfront.net"

    private fun https(url: String, hosts: Set<String>? = null): HttpUrl? =
        url.toHttpUrlOrNull()?.takeIf { it.isHttps && it.port == 443 && (hosts == null || it.host in hosts) }

    // Budgets by decoded size: 64 thumbnails at 256 px, about 24 map previews, large photos.
    private val thumbnails = WeightedLru<ImageBitmap>(16L * 1024 * 1024) { it.bytes() }
    private val photos = WeightedLru<ImageBitmap>(48L * 1024 * 1024) { it.bytes() }
    private val maps = WeightedLru<ImageBitmap>(24L * 1024 * 1024) { it.bytes() }

    // Segment leaderboards leave most avatars empty. Activity and athlete pages carry them.
    // Athlete id to picture, or "" when the page has none. Compose state, so rows redraw when one arrives.
    val avatars = mutableStateMapOf<String, String>()
    private val avatarLookups = Semaphore(3)

    // Keep scrolling through a large grid from queuing dozens of simultaneous CDN downloads.
    private val trophyDownloads = Semaphore(4)

    suspend fun clear() = withContext(Dispatchers.IO) {
        HttpTransport.evictCaches()
        thumbnails.clear()
        photos.clear()
        maps.clear()
    }

    fun keepAvatar(workout: Workout) {
        val id = workout.athleteId ?: return
        workout.avatar?.takeIf { it.startsWith("https://") }?.let { avatars[id] = it }
    }

    suspend fun athleteAvatar(person: Person) {
        if (person.id in avatars) return
        avatarLookups.withPermit {
            if (person.id in avatars) return@withPermit
            val html = AthleteApi.athleteHtml(person)
            avatars[person.id] = withContext(Dispatchers.Default) { parseAthletePage(html, person.id).avatar }.orEmpty()
        }
    }

    // Resolve only the profile redirect. The thumbnail loader validates the CDN and fetches the image.
    suspend fun flybyAvatar(id: String) {
        StravaIds.check(id)
        avatarLookups.withPermit {
            if (!avatars[id].isNullOrEmpty()) return@withPermit
            val picture = StravaClient.redirectTarget("$ORIGIN/athletes/$id/avatar?size=medium")
            if (picture != null && https(picture.toString(), avatarHosts) != null) avatars[id] = picture.toString()
        }
    }

    suspend fun trophyIcon(url: String) = trophyDownloads.withPermit { thumbnail(url) }

    suspend fun thumbnail(url: String) = withContext(Dispatchers.IO) {
        val address = https(url, thumbnailHosts) ?: return@withContext null
        thumbnails[url]?.let { return@withContext it }
        image(address, 4194304, 256)?.also { thumbnails[url] = it }
    }

    fun cachedPhoto(url: String, edge: Int) = photos["$edge $url"]

    suspend fun photo(url: String, edge: Int) = withContext(Dispatchers.IO) {
        if (!Photo.allowed(url)) return@withContext null
        val address = https(url) ?: return@withContext null
        val key = "$edge $url"
        photos[key]?.let { return@withContext it }
        image(address, 16777216, edge)?.also { photos[key] = it }
    }

    fun cachedMap(url: String) = maps[url]

    // Public map previews use a separate CDN.
    suspend fun map(url: String) = withContext(Dispatchers.IO) {
        maps[url]?.let { return@withContext it }
        val address = https(url, setOf(MAP_HOST)) ?: return@withContext null
        HttpTransport.execute(Request.Builder().url(address).build(), HttpTransport.mediaHttp) { response ->
            val body = response.body ?: return@execute null
            if (!response.isSuccessful || body.contentType()?.type != "image") return@execute null
            BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap()
        }?.also { maps[url] = it }
    }

    private fun image(address: HttpUrl, limit: Long, edge: Int) =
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
}
