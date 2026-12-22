package dev.stride.reader

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException

internal class LoginRequired : IOException()
internal class HttpFailure(val status: Int, val detail: String? = null) : IOException()

// Cookies of the signed-in account. The app keeps them in the WebView store that the login screen fills.
internal interface SessionCookies {
    fun get(url: String): String?
    fun set(url: String, header: String)
}

internal object WebViewCookies : SessionCookies {
    override fun get(url: String): String? = CookieManager.getInstance().getCookie(url)
    override fun set(url: String, header: String) = CookieManager.getInstance().setCookie(url, header)
}

// Numeric Strava ids: activities, athletes, segments, clubs, routes, efforts.
internal object StravaIds {
    val pattern = Regex("[1-9][0-9]{0,19}")
    fun valid(id: String?) = id != null && pattern.matches(id)
    fun check(vararg ids: String) = ids.forEach { require(pattern.matches(it)) { "Not a Strava id" } }
}

internal const val JS_ACCEPT = "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript"
internal const val JSON_ACCEPT = "application/json, text/plain, */*"
private val JSON_MEDIA = "application/json".toMediaType()

// Header profiles. Each request picks the ones the website sends for the same call.

// Several pages and streams answer 403 to a non-browser User-Agent.
internal fun Request.Builder.desktop(english: Boolean = false): Request.Builder = apply {
    header("User-Agent", RecaptchaMinter.DESKTOP_UA)
    if (english) header("Accept-Language", "en-US")
}

internal fun Request.Builder.xhr(accept: String = JSON_ACCEPT): Request.Builder =
    header("Accept", accept).header("X-Requested-With", "XMLHttpRequest")

internal fun Request.Builder.from(referer: String, origin: Boolean = false): Request.Builder = apply {
    header("Referer", referer)
    if (origin) header("Origin", ORIGIN)
}

internal fun Request.Builder.csrf(token: String): Request.Builder = header("X-CSRF-Token", token)
internal fun Request.Builder.postJson(json: String): Request.Builder = post(json.toRequestBody(JSON_MEDIA))
internal fun Request.Builder.putJson(json: String): Request.Builder = put(json.toRequestBody(JSON_MEDIA))
internal fun Request.Builder.deleteJson(json: String): Request.Builder = delete(json.toRequestBody(JSON_MEDIA))
internal fun Request.Builder.postEmpty(): Request.Builder = post(ByteArray(0).toRequestBody())
internal fun jsonBody(json: String): RequestBody = json.toRequestBody(JSON_MEDIA)

/**
 * The page CSRF token of the session. Any HTML page of the site carries it in `<meta name="csrf-token">`,
 * and the transport keeps the latest one it has seen. Screens no longer pass form metadata around.
 * Form tokens of single pages (upload, edit, settings) stay with their requests.
 */
internal object Csrf {
    @Volatile private var current: FeedActions? = null
    private val lock = Mutex()

    // The token seen last, without a request. Reads that only add it when known use this.
    val known: FeedActions? get() = current

    fun capture(html: String) {
        if (html.length < 16 || html.trimStart().firstOrNull() != '<') return
        FeedActions.fromPage(html)?.let { current = it }
    }

    fun forget() {
        current = null
    }

    // Loads the dashboard when no page has been read yet in this session.
    suspend fun actions(): FeedActions = current ?: lock.withLock {
        current ?: run {
            val html = StravaClient.request(DASHBOARD)
            requireNotNull(FeedActions.fromPage(html)) { "No CSRF token on the dashboard" }.also { current = it }
        }
    }

    // Rails answers 422 to a stale token and does nothing, so one repeat with a fresh token is safe.
    suspend fun <T> withActions(block: suspend (FeedActions) -> T): T {
        val first = actions()
        return try {
            block(first)
        } catch (e: HttpFailure) {
            if (e.status != 422) throw e
            if (current === first) current = null
            block(actions())
        }
    }
}

internal object StravaClient {
    // Tests swap the WebView store for a map and answer requests with an interceptor.
    @Volatile var cookies: SessionCookies = WebViewCookies
    @Volatile internal var testClient: OkHttpClient? = null

    internal val timeoutSeconds: Int get() = HttpTransport.timeoutSeconds
    internal val profileHttp: OkHttpClient get() = HttpTransport.profileHttp
    internal val trophyHttp: OkHttpClient get() = HttpTransport.trophyHttp

    fun setTimeout(seconds: Int) = HttpTransport.setTimeout(seconds)

    fun attach(cacheDir: java.io.File) = HttpTransport.attachCache(cacheDir)

    internal fun activity(id: ActivityId) = "$ORIGIN/activities/$id"

    // The upload URL is issued for one file. Send no Strava headers or redirects.
    suspend fun upload(target: UploadTarget, body: RequestBody) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(target.url).put(body).build()
        HttpTransport.execute(request, HttpTransport.uploadHttp) { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
        }
    }

    internal suspend fun request(url: String, edit: EditForm? = null, changes: Changes? = null,
                                client: OkHttpClient? = null, activityRedirect: Boolean = false,
                                configure: Request.Builder.() -> Unit = {}): String =
        executeRequest(url, client, configure = {
            if (edit != null) {
                from("$url/edit", origin = true)
                post(edit.body(requireNotNull(changes)))
            } else if (url.startsWith("$DASHBOARD/feed?") || url.contains("/streams?")) {
                xhr("application/json")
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
                else -> requireNotNull(response.body).string().also(Csrf::capture)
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

    // Activity streams and other XHR data under the activity page.
    internal suspend fun activityData(url: String, id: ActivityId, metadata: StreamHeaders?) = request(url) {
        desktop().xhr(JS_ACCEPT).from(activity(id))
        metadata?.applyTo(this)
    }

    private suspend fun <T> executeRequest(
        url: String,
        client: OkHttpClient? = null,
        allowRedirect: Boolean = false,
        configure: Request.Builder.() -> Unit = {},
        read: (Response, HttpUrl?, HttpUrl) -> T
    ): T {
        val httpClient = testClient ?: client ?: HttpTransport.http
        val store = cookies
        val session = store.get(url) ?: throw LoginRequired()
        val request = Request.Builder().url(url).header("Cookie", session).apply(configure).build()
        val (result, updates) = withContext(Dispatchers.IO) {
            HttpTransport.execute(request, httpClient) { response ->
                val target = response.header("Location")?.let { request.url.resolve(it) }
                if (response.code == 401 || target?.let { Navigation.loginPage(it.toString()) || it.toString() == "$ORIGIN/" } == true) {
                    Csrf.forget()
                    throw LoginRequired()
                }
                if (!response.isSuccessful && !(allowRedirect && response.isRedirect)) {
                    val raw = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    val safe = failureDetail(raw)
                    runCatching { Debug.log("HTTP ${response.code} ${request.method} ${request.url.encodedPath}: $safe") }
                    throw HttpFailure(response.code, safe.takeIf { it.isNotBlank() })
                }
                read(response, target, request.url) to response.headers("Set-Cookie")
            }
        }
        updates.forEach { store.set(url, it) }
        return result
    }

    // A short reason from an error page without tokens or long ids.
    internal fun failureDetail(raw: String): String {
        val preview = if ('<' in raw) {
            val d = org.jsoup.Jsoup.parse(raw)
            listOfNotNull(
                d.title().takeIf { it.isNotBlank() },
                d.selectFirst("h1, h2, .error, [role=alert]")?.text()?.takeIf { it.isNotBlank() }
            ).joinToString(" | ").ifBlank { d.body().text() }
        } else raw
        return preview.replace(Regex("\\s+"), " ")
            .replace(Regex("[A-Za-z0-9+/=_-]{40,}"), "…")
            .take(400)
    }

    // Account overlays on other Strava hosts: map tiles, heatmap, Flyby. They stay out of the public base map cache.
    private val overlays = Semaphore(5)
    internal suspend fun <T> overlay(url: String, referer: String = "$ORIGIN/maps",
                                     decode: (ResponseBody) -> T): T = overlays.withPermit {
        val builder = Request.Builder().url(url).header("Referer", referer).header("Origin", ORIGIN)
        cookies.get(url)?.let { builder.header("Cookie", it) }
        withContext(Dispatchers.IO) {
            HttpTransport.execute(builder.build()) { response ->
                if (!response.isSuccessful) throw HttpFailure(response.code)
                decode(requireNotNull(response.body))
            }
        }
    }

    // One redirect hop with the session cookie, without following it.
    internal suspend fun redirectTarget(url: String): HttpUrl? {
        val request = Request.Builder().url(url).apply {
            cookies.get(url)?.let { header("Cookie", it) }
        }.build()
        return withContext(Dispatchers.IO) {
            HttpTransport.execute(request) { response -> response.header("Location")?.let { request.url.resolve(it) } }
        }
    }
}
