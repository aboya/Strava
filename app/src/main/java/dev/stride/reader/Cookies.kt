package dev.stride.reader

import android.content.Context
import android.webkit.CookieManager
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.atomic.AtomicBoolean

internal const val SESSION_COOKIE = "_strava4_session"

/** Cookies of the signed-in account, as the transport sees them. */
internal interface SessionCookies {
    // Grows with every new sign-in. Cookies of an answer to an older sign-in are not kept.
    val epoch: Int get() = 0
    // Grows when the user signs out or signs in by hand. Answers from before belong to nobody.
    val account: Int get() = 0
    fun get(url: String): String?
    fun set(url: String, header: String)
}

/** The jar itself. [load] runs once, on the first use; [changed] asks the owner to save [encode] soon. */
internal class CookieStore(
    private val load: () -> String? = { null },
    private val changed: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis
) : SessionCookies {
    // The WebView tells only names and values, so the real domain and path of an imported cookie
    // are unknown. The first Set-Cookie with its name replaces it.
    private class Kept(val cookie: Cookie, val imported: Boolean)

    private var boundOwner: String? = null
    private val kept by lazy { load()?.let(::decode).orEmpty().toMutableList() }

    // Only the authenticated dashboard can establish which account owns disk snapshots.
    val owner: String? get() = synchronized(this) { kept; boundOwner }
    fun bindOwner(id: String?) {
        synchronized(this) {
            kept
            if (id == boundOwner) return
            boundOwner = id
        }
        changed()
    }
    @Volatile override var epoch = 0
        private set
    @Volatile override var account = 0
        private set

    override fun get(url: String): String? = synchronized(this) {
        val target = url.toHttpUrl()
        kept.filter { it.cookie.expiresAt > now() && it.cookie.matches(target) }
            .sortedByDescending { it.cookie.path.length }
            .joinToString("; ") { "${it.cookie.name}=${it.cookie.value}" }
            .ifEmpty { null }
    }

    override fun set(url: String, header: String) {
        val fresh = Cookie.parse(url.toHttpUrl(), header) ?: return
        synchronized(this) { put(Kept(fresh, false)) }
        changed()
    }

    private fun put(fresh: Kept) {
        val cookie = fresh.cookie
        kept.removeAll {
            it.cookie.name == cookie.name &&
                (it.imported || it.cookie.domain == cookie.domain && it.cookie.path == cookie.path)
        }
        if (cookie.expiresAt > now()) kept += fresh
    }

    /** A login without the WebView. [sameAccount] keeps the answers that are still on their way. */
    fun replace(cookies: List<Cookie>, sameAccount: Boolean, expectedAccount: Int? = null) {
        synchronized(this) {
            if (expectedAccount != null && account != expectedAccount) throw StaleSession()
            kept.clear()
            if (!sameAccount) boundOwner = null
            cookies.forEach { put(Kept(it, false)) }
            epoch++
            if (!sameAccount) account++
        }
        changed()
    }

    /** Cookie headers by URL, as the login page left them. False without a session among them. */
    fun import(headers: Map<String, String?>): Boolean {
        val fresh = headers.flatMap { (url, header) -> header.orEmpty().split(';').mapNotNull { pair(url, it) } }
        if (fresh.none { it.name == SESSION_COOKIE }) return false
        synchronized(this) {
            kept.clear()
            boundOwner = null
            fresh.distinctBy { it.name }.forEach { kept += Kept(it, true) }
            epoch++
            account++
        }
        changed()
        return true
    }

    private fun pair(url: String, text: String): Cookie? {
        val name = text.substringBefore('=', "").trim()
        if (name.isEmpty()) return null
        return Cookie.parse(url.toHttpUrl(), "$name=${text.substringAfter('=').trim()}; Domain=strava.com; Path=/; Secure; HttpOnly")
    }

    fun clear() {
        synchronized(this) {
            kept.clear()
            boundOwner = null
            epoch++
            account++
        }
        changed()
    }

    fun encode(): String = synchronized(this) {
        val cookies = JsonArray().apply {
            kept.forEach { item ->
                add(JsonObject().apply {
                    addProperty("name", item.cookie.name)
                    addProperty("value", item.cookie.value)
                    addProperty("domain", item.cookie.domain)
                    addProperty("path", item.cookie.path)
                    addProperty("expires", item.cookie.expiresAt)
                    addProperty("secure", item.cookie.secure)
                    addProperty("httpOnly", item.cookie.httpOnly)
                    addProperty("hostOnly", item.cookie.hostOnly)
                    addProperty("imported", item.imported)
                })
            }
        }
        JsonObject().apply {
            boundOwner?.let { addProperty("owner", it) }
            add("cookies", cookies)
        }.toString()
    }

    private fun decode(json: String): List<Kept> {
        val root = JsonParser.parseString(json)
        boundOwner = root.asObj.id("owner")
        // Older versions saved just the array. Require one fresh dashboard before restoring a cache.
        return (root.asList ?: root.asObj.array("cookies") ?: return emptyList()).map(::decodeCookie)
    }

    private fun decodeCookie(row: com.google.gson.JsonElement): Kept {
        val item = row.asJsonObject
        val domain = item["domain"].asString
        val cookie = Cookie.Builder().name(item["name"].asString).value(item["value"].asString)
            .path(item["path"].asString).expiresAt(item["expires"].asLong)
        if (item["hostOnly"].asBoolean) cookie.hostOnlyDomain(domain) else cookie.domain(domain)
        if (item["secure"].asBoolean) cookie.secure()
        if (item["httpOnly"].asBoolean) cookie.httpOnly()
        return Kept(cookie.build(), item["imported"].asBoolean)
    }
}

/**
 * The app's own cookie file, encrypted with a Keystore key like the account. The login WebView keeps its
 * cookies apart: they are read once after a login by hand and never written back.
 */
internal object StravaCookies {
    private val hosts = listOf("www", "content-a", "cdn-1", "nene").map { "https://$it.strava.com/" }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saving = AtomicBoolean()
    @Volatile private var file: AccountStore? = null
    val store = CookieStore(::read, ::saveSoon)

    fun attach(context: Context) {
        if (file != null) return
        file = AccountStore(context.applicationContext, "cookies")
        StravaClient.cookies = store
        // Decrypt ahead of the first request.
        scope.launch { store.get(ORIGIN) }
    }

    private fun read(): String? {
        val saved = try {
            file?.read()?.password
        } catch (e: Exception) {
            Debug.log("Куки: ${Debug.failure(e)}")
            null
        }
        // First start of a version with its own file: the session is still in the WebView.
        return saved ?: CookieStore().apply { import(webView()) }.encode().also { saveSoon() }
    }

    private fun webView() = CookieManager.getInstance().let { manager -> hosts.associateWith { manager.getCookie(it) } }

    fun importWebView(): Boolean = store.import(webView())

    // Strava renews the session cookie in every answer. Writes within half a second go to the file together.
    private fun saveSoon() {
        if (!saving.compareAndSet(false, true)) return
        scope.launch {
            delay(500)
            saving.set(false)
            save()
        }
    }

    @Synchronized private fun save() {
        try {
            file?.save(Account("cookies", store.encode()))
        } catch (e: Exception) {
            Debug.log("Куки: ${Debug.failure(e)}")
        }
    }

    fun flush() {
        scope.launch { save() }
    }
}

/**
 * Signs in again when Strava stops accepting the session. Requests that fail together share one
 * sign-in, and a sign-in that failed is not repeated for the same session.
 */
internal object SignIn {
    // Set while an Activity can run the login. True after a new session is in the cookie store.
    @Volatile var provider: (suspend () -> Boolean)? = null
    private val lock = Mutex()
    private var failed: Pair<SessionCookies, Int>? = null

    suspend fun renew(store: SessionCookies, epoch: Int): Boolean = lock.withLock {
        val run = provider ?: return false
        if (store.epoch != epoch) return true
        if (failed == store to epoch) return false
        run().also { if (!it) failed = store to epoch }
    }
}
