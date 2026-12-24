package dev.stride.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.Request
import org.json.JSONObject

/**
 * Автологин прямыми HTTP-запросами по протоколу из дампа flows_login
 * (см. память login-protocol). reCAPTCHA-токен берётся у [RecaptchaMinter];
 * вход ведёт собственный CookieJar OkHttp. При успехе его cookie заменяют
 * содержимое [StravaCookies].
 *
 * Пароль нигде не логируется и не покидает запрос к strava.com.
 */
class StravaLogin(private val minter: RecaptchaMinter, private val store: CookieStore) {
    enum class Result {
        SUCCESS,       // получена рабочая сессия
        NEEDS_MANUAL,  // нужен ручной вход (нет пароля, требуется код с почты, отказ входа)
        FAILED         // сеть/разметка/капча — можно повторить позже
    }

    private val jar = SimpleCookieJar()
    private fun client() = HttpTransport.newBuilder { cookieJar(jar) }.build()

    suspend fun signIn(account: Account, sameAccount: Boolean): Result = withContext(Dispatchers.IO) {
        if (account.email.isBlank() || account.password.isEmpty()) return@withContext Result.NEEDS_MANUAL

        val expectedAccount = store.account
        val csrf = fetchCsrf() ?: run {
            Debug.log("Вход: не удалось получить CSRF со страницы /login")
            return@withContext Result.FAILED
        }

        val otpToken = minter.mint("login_form_email") ?: run {
            Debug.log("Вход: reCAPTCHA (login_form_email) не выдала токен")
            return@withContext Result.FAILED
        }
        val otp = postForm(
            "$ORIGIN/login/request_otp", csrf, linkedMapOf(
                "auth_version" to "v4",
                "g-recaptcha-response" to otpToken,
                "g-recaptcha-sitekey-target" to "default",
                "email" to account.email,
                "logging_in" to "true",
                "country" to ""
            )
        ) ?: run {
            Debug.log("Вход: /login/request_otp не ответил (сеть/разметка)")
            return@withContext Result.FAILED
        }
        // Без доступа к почте поддержан только вход по паролю.
        if (!otp.optBoolean("use_password", false)) {
            Debug.log("Вход: request_otp use_password=false, ключи=${otp.keys().asSequence().toList().sorted()}")
            return@withContext Result.NEEDS_MANUAL
        }

        val sessionToken = minter.mint("otp_input") ?: run {
            Debug.log("Вход: reCAPTCHA (otp_input) не выдала токен")
            return@withContext Result.FAILED
        }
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
        ) ?: run {
            Debug.log("Вход: /session не ответил (сеть/разметка)")
            return@withContext Result.FAILED
        }

        if (!session.optBoolean("success", false)) {
            Debug.log("Вход: session success=false, ключи=${session.keys().asSequence().toList().sorted()}")
            return@withContext Result.NEEDS_MANUAL
        }
        val cookies = jar.all()
        if (cookies.none { it.name == SESSION_COOKIE }) {
            Debug.log("Вход: session success, но нет cookie $SESSION_COOKIE")
            return@withContext Result.FAILED
        }
        store.replace(cookies, sameAccount, expectedAccount)
        Result.SUCCESS
    }

    private fun fetchCsrf(): String? {
        val request = Request.Builder().url("$ORIGIN/login")
            .header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            .header("Accept", "text/html")
            .header("Accept-Language", "en-US")
            .build()
        return runCatching {
            HttpTransport.execute(request, client()) { resp ->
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
            HttpTransport.execute(request, client()) { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return null
                JSONObject(text)
            }
        }.getOrNull()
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
        private val CSRF_META = Regex("""<meta name="csrf" content="([^"]+)"""")
    }
}
