package dev.stride.reader

import kotlinx.coroutines.CancellationException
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

// The user signed out or changed the account while the request was running.
internal class StaleSession : CancellationException("Another session")

/**
 * The answer to a form or to a link that leads elsewhere: the site either redirects or renders a page.
 * Only the caller knows which redirect means success, so it names the target itself.
 */
internal sealed interface FormAnswer {
    data class Moved(val target: HttpUrl, val status: Int) : FormAnswer
    data class Page(val html: String) : FormAnswer
}

// Strava did not take the form: it answered with a page, or led somewhere else than after a success.
internal class FormRejected(val form: String, val reason: String) : IOException("$form: $reason")

internal fun FormAnswer.moved(form: String, status: Int = 302, expected: (HttpUrl) -> Boolean): HttpUrl = when (this) {
    is FormAnswer.Page -> throw FormRejected(form, "page")
    is FormAnswer.Moved -> target.takeIf { this.status == status && Navigation.allowed(it.toString()) && expected(it) }
        ?: throw FormRejected(form, "redirect")
}

internal fun FormAnswer.movedTo(form: String, path: String): HttpUrl =
    moved(form) { it.encodedPath.trimEnd('/') == path }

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
    // StravaCookies puts its store here. Tests swap it for a map and answer requests with an interceptor.
    @Volatile var cookies: SessionCookies = CookieStore()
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

    // The body of a successful answer. A redirect is a failure here, see submit.
    internal suspend fun request(url: String, client: OkHttpClient? = null,
                                 configure: Request.Builder.() -> Unit = {}): String =
        executeRequest(url, client, configure = configure) { response, _ ->
            requireNotNull(response.body).string().also(Csrf::capture)
        }

    // Forms of the website, and links that only redirect.
    internal suspend fun submit(url: String, client: OkHttpClient? = null,
                                configure: Request.Builder.() -> Unit = {}): FormAnswer =
        executeRequest(url, client, allowRedirect = true, configure = configure) { response, target ->
            if (response.isRedirect) FormAnswer.Moved(target ?: throw FormRejected("redirect", "no target"), response.code)
            else FormAnswer.Page(requireNotNull(response.body).string().also(Csrf::capture))
        }

    // Pictures may live on a CDN that knows nothing about the session.
    internal suspend fun requestBytes(url: String, client: OkHttpClient? = null,
                                      configure: Request.Builder.() -> Unit = {}): ByteArray =
        side(url, client, configure) { _, response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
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
        read: (Response, HttpUrl?) -> T
    ): T {
        val store = cookies
        val epoch = store.epoch
        val account = store.account
        val request = Request.Builder().url(url).apply(configure).build()
        return try {
            attempt(store, account, request, client, allowRedirect, read)
        } catch (expired: LoginRequired) {
            val renewed = SignIn.renew(store, epoch)
            if (store.account != account) throw StaleSession()
            if (!renewed) throw expired
            // The page tokens of a write died with the old session. 422 is what a stale token gets,
            // so Csrf.withActions repeats the write, and a form asks the user to try again.
            if (request.method != "GET") throw HttpFailure(422, "Вход обновлён, повторите действие")
            attempt(store, account, request, client, allowRedirect, read)
        }
    }

    private suspend fun <T> attempt(store: SessionCookies, account: Int, plain: Request, client: OkHttpClient?,
                                    allowRedirect: Boolean, read: (Response, HttpUrl?) -> T): T {
        val url = plain.url.toString()
        val epoch = store.epoch
        val request = plain.newBuilder().header("Cookie", store.get(url) ?: throw LoginRequired()).build()
        val (result, updates) = withContext(Dispatchers.IO) {
            HttpTransport.execute(request, testClient ?: client ?: HttpTransport.http) { response ->
                if (store.account != account) throw StaleSession()
                val target = response.header("Location")?.let { request.url.resolve(it) }
                if (response.code == 401 || target?.let { Navigation.loginPage(it.toString()) || it.toString() == "$ORIGIN/" } == true) {
                    if (store.epoch == epoch) Csrf.forget()
                    throw LoginRequired()
                }
                if (!response.isSuccessful && !(allowRedirect && response.isRedirect)) {
                    val raw = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    val safe = failureDetail(raw)
                    runCatching { Debug.log("HTTP ${response.code} ${request.method} ${request.url.encodedPath}: $safe") }
                    throw HttpFailure(response.code, safe.takeIf { it.isNotBlank() })
                }
                read(response, target) to response.headers("Set-Cookie")
            }
        }
        if (store.account != account) throw StaleSession()
        if (store.epoch == epoch) updates.forEach { store.set(url, it) }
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
        side(url, configure = { from(referer, origin = true) }) { _, response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
            decode(requireNotNull(response.body))
        }
    }

    // One redirect hop with the session cookie, without following it.
    internal suspend fun redirectTarget(url: String): HttpUrl? = side(url) { request, response ->
        response.header("Location")?.let { request.url.resolve(it) }
    }

    // Requests that work without a session too. They send and keep its cookies when there is one,
    // and a refusal here does not mean that the session has expired.
    private suspend fun <T> side(url: String, client: OkHttpClient? = null, configure: Request.Builder.() -> Unit = {},
                                 read: (Request, Response) -> T): T {
        val store = cookies
        val epoch = store.epoch
        val request = Request.Builder().url(url).apply(configure)
            .apply { store.get(url)?.let { header("Cookie", it) } }.build()
        return withContext(Dispatchers.IO) {
            HttpTransport.execute(request, testClient ?: client ?: HttpTransport.http) { response ->
                if (response.isSuccessful && request.header("Cookie") != null && store.epoch == epoch) {
                    response.headers("Set-Cookie").forEach { store.set(url, it) }
                }
                read(request, response)
            }
        }
    }
}
