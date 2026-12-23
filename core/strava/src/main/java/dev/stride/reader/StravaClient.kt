package dev.stride.reader

import dev.stride.reader.strava.R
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

/**
 * The answer to a form or to a link that leads elsewhere: the site either redirects or renders a page.
 * Only the caller knows which redirect means success, so it names the target itself.
 */
sealed interface FormAnswer {
    data class Moved(val target: HttpUrl, val status: Int) : FormAnswer
    data class Page(val html: String) : FormAnswer
}

fun FormAnswer.moved(form: String, status: Int = 302, expected: (HttpUrl) -> Boolean): HttpUrl = when (this) {
    is FormAnswer.Page -> throw FormRejected(form, "page")
    is FormAnswer.Moved -> target.takeIf { this.status == status && Navigation.allowed(it.toString()) && expected(it) }
        ?: throw FormRejected(form, "redirect")
}

fun FormAnswer.movedTo(form: String, path: String): HttpUrl =
    moved(form) { it.encodedPath.trimEnd('/') == path }

const val JS_ACCEPT = "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript"
internal const val JSON_ACCEPT = "application/json, text/plain, */*"
private val JSON_MEDIA = "application/json".toMediaType()

// Header profiles. Each request picks the ones the website sends for the same call.

// Several pages and streams answer 403 to a non-browser User-Agent.
fun Request.Builder.desktop(english: Boolean = false): Request.Builder = apply {
    header("User-Agent", RecaptchaMinter.DESKTOP_UA)
    if (english) header("Accept-Language", "en-US")
}

fun Request.Builder.xhr(accept: String = JSON_ACCEPT): Request.Builder =
    header("Accept", accept).header("X-Requested-With", "XMLHttpRequest")

fun Request.Builder.from(referer: String, origin: Boolean = false): Request.Builder = apply {
    header("Referer", referer)
    if (origin) header("Origin", ORIGIN)
}

fun Request.Builder.csrf(token: String): Request.Builder = header("X-CSRF-Token", token)
fun Request.Builder.postJson(json: String): Request.Builder = post(json.toRequestBody(JSON_MEDIA))
internal fun Request.Builder.putJson(json: String): Request.Builder = put(json.toRequestBody(JSON_MEDIA))
internal fun Request.Builder.deleteJson(json: String): Request.Builder = delete(json.toRequestBody(JSON_MEDIA))
internal fun Request.Builder.postEmpty(): Request.Builder = post(ByteArray(0).toRequestBody())
internal fun jsonBody(json: String): RequestBody = json.toRequestBody(JSON_MEDIA)

fun activityUrl(id: ActivityId) = "$ORIGIN/activities/$id"

/**
 * The page CSRF token of the session. Any HTML page of the site carries it in `<meta name="csrf-token">`,
 * and the transport keeps the latest one it has seen. Screens no longer pass form metadata around.
 * Form tokens of single pages (upload, edit, settings) stay with their requests.
 * A token lives as long as the sign-in it came from.
 */
class Csrf(private val cookies: SessionCookies, private val dashboard: suspend () -> String) {
    private class Kept(val actions: FeedActions, val epoch: Int)

    @Volatile private var kept: Kept? = null
    private val lock = Mutex()

    // The token seen last, without a request. Reads that only add it when known use this.
    val known: FeedActions? get() = kept?.takeIf { it.epoch == cookies.epoch }?.actions

    fun capture(html: String, epoch: Int = cookies.epoch) {
        if (html.length < 16 || html.trimStart().firstOrNull() != '<') return
        FeedActions.fromPage(html)?.let { kept = Kept(it, epoch) }
    }

    fun forget() {
        kept = null
    }

    // Loads the dashboard when no page has been read yet in this session.
    suspend fun actions(): FeedActions = known ?: lock.withLock {
        known ?: run {
            val html = dashboard()
            requireNotNull(FeedActions.fromPage(html)) { "No CSRF token on the dashboard" }.also { kept = Kept(it, cookies.epoch) }
        }
    }

    // Rails answers 422 to a stale token and does nothing, so one repeat with a fresh token is safe.
    suspend fun <T> withActions(block: suspend (FeedActions) -> T): T {
        val first = actions()
        return try {
            block(first)
        } catch (e: HttpFailure) {
            if (e.status != 422) throw e
            if (known === first) forget()
            block(actions())
        }
    }
}

/**
 * Requests of one account. [only] answers everything in tests. [refused] hears when Strava does not accept
 * the session any more and [signIn] could not renew it.
 */
class StravaClient(
    private val cookies: SessionCookies,
    private val signIn: SignIn,
    private val only: OkHttpClient? = null,
    private val refused: () -> Unit = {}
) {
    val csrf = Csrf(cookies) { request(DASHBOARD) }

    // The upload URL is issued for one file. Send no Strava headers or redirects.
    suspend fun upload(target: UploadTarget, body: RequestBody) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(target.url).put(body).build()
        HttpTransport.execute(request, HttpTransport.uploadHttp) { response ->
            if (!response.isSuccessful) throw HttpFailure(response.code)
        }
    }

    // The body of a successful answer. A redirect is a failure here, see submit.
    suspend fun request(url: String, client: OkHttpClient? = null,
                                 configure: Request.Builder.() -> Unit = {}): String =
        executeRequest(url, client, configure = configure) { response, _ ->
            page(response)
        }

    private fun page(response: Response): String {
        val epoch = cookies.epoch
        return requireNotNull(response.body).string().also { csrf.capture(it, epoch) }
    }

    // Forms of the website, and links that only redirect.
    suspend fun submit(url: String, client: OkHttpClient? = null,
                                configure: Request.Builder.() -> Unit = {}): FormAnswer =
        executeRequest(url, client, allowRedirect = true, configure = configure) { response, target ->
            if (response.isRedirect) FormAnswer.Moved(target ?: throw FormRejected("redirect", "no target"), response.code)
            else FormAnswer.Page(page(response))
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
        desktop().xhr(JS_ACCEPT).from(activityUrl(id))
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
        } catch (failure: LoginRequired) {
            val renewed = signIn.renew(store, epoch)
            if (store.account != account) throw StaleSession()
            if (!renewed) throw expired(failure)
            // The page tokens of a write died with the old session. 422 is what a stale token gets,
            // so csrf.withActions repeats the write, and a form asks the user to try again.
            if (request.method != "GET") throw HttpFailure(422, localized(R.string.site_login_refreshed))
            try {
                attempt(store, account, request, client, allowRedirect, read)
            } catch (again: LoginRequired) {
                throw expired(again)
            }
        }
    }

    // Also for answers that tell in their text that nobody is signed in.
    fun expired(failure: LoginRequired) = failure.also { refused() }

    private suspend fun <T> attempt(store: SessionCookies, account: Int, plain: Request, client: OkHttpClient?,
                                    allowRedirect: Boolean, read: (Response, HttpUrl?) -> T): T {
        val url = plain.url.toString()
        val epoch = store.epoch
        val request = plain.newBuilder().header("Cookie", store.get(url) ?: throw LoginRequired()).build()
        val (result, updates) = withContext(Dispatchers.IO) {
            HttpTransport.execute(request, only ?: client ?: HttpTransport.http) { response ->
                if (store.account != account) throw StaleSession()
                val target = response.header("Location")?.let { request.url.resolve(it) }
                if (response.code == 401 || target?.let { Navigation.loginPage(it.toString()) || it.toString() == "$ORIGIN/" } == true) {
                    if (store.epoch == epoch) csrf.forget()
                    throw LoginRequired()
                }
                if (!response.isSuccessful && !(allowRedirect && response.isRedirect)) {
                    val raw = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                    val safe = failureDetail(raw)
                    Debug.log("HTTP ${response.code} ${request.method} ${request.url.encodedPath}: $safe")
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
    fun failureDetail(raw: String): String {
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
    suspend fun <T> overlay(url: String, referer: String = "$ORIGIN/maps",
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
            HttpTransport.execute(request, only ?: client ?: HttpTransport.http) { response ->
                if (response.isSuccessful && request.header("Cookie") != null && store.epoch == epoch) {
                    response.headers("Set-Cookie").forEach { store.set(url, it) }
                }
                read(request, response)
            }
        }
    }
}
