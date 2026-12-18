package dev.stride.reader

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Автологин прямыми HTTP-запросами по протоколу из дампа flows_login
 * (см. память login-protocol). reCAPTCHA-токен берётся у [RecaptchaMinter];
 * сессию ведёт собственный CookieJar OkHttp. При успехе cookie `_strava4_session`
 * переносится в общий Android CookieManager, и лента открывается в WebView как
 * при восстановленной сессии.
 *
 * Пароль нигде не логируется и не покидает запрос к strava.com.
 */
class StravaLogin(private val minter: RecaptchaMinter) {
    enum class Result {
        SUCCESS,       // получена рабочая сессия
        NEEDS_MANUAL,  // нужен ручной вход (нет пароля, требуется код с почты, отказ входа)
        FAILED         // сеть/разметка/капча — можно повторить позже
    }

    private val jar = SimpleCookieJar()
    private val client = OkHttpClient.Builder()
        .cookieJar(jar)
        .followRedirects(false)
        .connectTimeout(Workouts.timeoutSeconds.toLong(), TimeUnit.SECONDS)
        .readTimeout(Workouts.timeoutSeconds.toLong(), TimeUnit.SECONDS)
        .build()

    suspend fun signIn(account: Account): Result = withContext(Dispatchers.IO) {
        if (account.email.isBlank() || account.password.isEmpty()) return@withContext Result.NEEDS_MANUAL

        val csrf = fetchCsrf() ?: return@withContext Result.FAILED

        val otpToken = minter.mint("login_form_email") ?: return@withContext Result.FAILED
        val otp = postForm(
            "$ORIGIN/login/request_otp", csrf, linkedMapOf(
                "auth_version" to "v4",
                "g-recaptcha-response" to otpToken,
                "g-recaptcha-sitekey-target" to "default",
                "email" to account.email,
                "logging_in" to "true",
                "country" to ""
            )
        ) ?: return@withContext Result.FAILED
        // Без доступа к почте поддержан только вход по паролю.
        if (!otp.optBoolean("use_password", false)) return@withContext Result.NEEDS_MANUAL

        val sessionToken = minter.mint("otp_input") ?: return@withContext Result.FAILED
        val session = postForm(
            "$ORIGIN/session", csrf, linkedMapOf(
                "auth_version" to "v4",
                "g-recaptcha-response" to sessionToken,
                "g-recaptcha-sitekey-target" to "default",
                "country" to "",
                "email" to account.email,
                "remember_me" to "on",
                "password" to account.password
            )
        ) ?: return@withContext Result.FAILED

        if (!session.optBoolean("success", false)) return@withContext Result.NEEDS_MANUAL
        if (!exportCookies()) return@withContext Result.FAILED
        Result.SUCCESS
    }

    private fun fetchCsrf(): String? {
        val request = Request.Builder().url("$ORIGIN/login")
            .header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            .header("Accept", "text/html")
            .header("Accept-Language", "en-US")
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                CSRF_META.find(body)?.groupValues?.get(1)
            }
        }.getOrNull()
    }

    private fun postForm(url: String, csrf: String, fields: Map<String, String>): JSONObject? {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
        fields.forEach { (key, value) -> body.addFormDataPart(key, value) }
        val request = Request.Builder().url(url).post(body.build())
            .header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "en-US")
            .header("X-Requested-With", "XMLHttpRequest")
            .header("X-CSRF-Token", csrf)
            .header("Origin", ORIGIN)
            .header("Referer", "$ORIGIN/login")
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return null
                JSONObject(text)
            }
        }.getOrNull()
    }

    // Переносим cookies в общий CookieManager, чтобы WebView открыл /dashboard.
    private fun exportCookies(): Boolean {
        val stored = jar.all()
        if (stored.none { it.name == SESSION_COOKIE }) return false
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        stored.forEach { cookie ->
            val attributes = buildString {
                append("${cookie.name}=${cookie.value}")
                if (!cookie.hostOnly) append("; Domain=${cookie.domain}")
                append("; Path=${cookie.path}")
                if (cookie.secure) append("; Secure")
                if (cookie.httpOnly) append("; HttpOnly")
            }
            manager.setCookie("$ORIGIN/", attributes)
        }
        manager.flush()
        return true
    }

    private class SimpleCookieJar : CookieJar {
        private val store = mutableListOf<Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            cookies.forEach { fresh ->
                store.removeAll { it.name == fresh.name && it.domain == fresh.domain }
                store.add(fresh)
            }
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> = store.filter { it.matches(url) }

        @Synchronized
        fun all(): List<Cookie> = store.toList()
    }

    companion object {
        private const val SESSION_COOKIE = "_strava4_session"
        private val CSRF_META = Regex("""<meta name="csrf" content="([^"]+)"""")
    }
}
