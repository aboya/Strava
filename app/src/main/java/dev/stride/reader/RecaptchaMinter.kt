package dev.stride.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Выдаёт токен Google reCAPTCHA Enterprise в скрытом WebView.
 *
 * Документ открывается с базовым адресом strava.com (`loadDataWithBaseURL`),
 * поэтому у reCAPTCHA правильный origin — ключ сайта привязан к этому домену.
 * Токен зависит от ключа и домена, а не от сессии: сессией владеет OkHttp в
 * [StravaLogin]. WebView существует только ради токена и уничтожается после.
 *
 * Имена action взяты из кода страницы входа: `otp_input` для POST /session,
 * `login_form_*` для POST /login/request_otp (см. память login-protocol).
 * Десктопный UA заставляет Strava/Google выбрать ключ target=default из дампа.
 */
class RecaptchaMinter(private val activity: Activity) {
    private var view: WebView? = null
    private val ready = CompletableDeferred<Boolean>()

    @Volatile
    private var pending: CompletableDeferred<String?>? = null

    private val page = """
        <!doctype html><html><head><meta charset="utf-8">
        <script src="https://www.google.com/recaptcha/enterprise.js?render=$SITE_KEY"></script>
        <script>
          function mint(action) {
            try {
              grecaptcha.enterprise.ready(function () {
                grecaptcha.enterprise.execute('$SITE_KEY', { action: action }).then(
                  function (t) { Bridge.token(t || ''); },
                  function () { Bridge.token(''); }
                );
              });
            } catch (e) { Bridge.token(''); }
          }
        </script></head><body></body></html>
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private suspend fun start() = withContext(Dispatchers.Main) {
        if (view != null) return@withContext
        val web = WebView(activity)
        view = web
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = DESKTOP_UA
            allowFileAccess = false
            allowContentAccess = false
        }
        web.addJavascriptInterface(Bridge(), "Bridge")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView, url: String) {
                if (!ready.isCompleted) ready.complete(true)
            }
        }
        // Прикрепляем невидимо (1×1 px): неприсоединённый WebView троттлит JS/таймеры.
        web.visibility = View.INVISIBLE
        (activity.window.decorView as? ViewGroup)?.addView(web, ViewGroup.LayoutParams(1, 1))
        web.loadDataWithBaseURL("$ORIGIN/login", page, "text/html", "utf-8", null)
    }

    /** Токен для указанного action, либо null при ошибке или таймауте. */
    suspend fun mint(action: String): String? = withContext(Dispatchers.Main) {
        start()
        if (withTimeoutOrNull(READY_TIMEOUT) { ready.await() } != true) return@withContext null
        val slot = CompletableDeferred<String?>()
        pending = slot
        view?.evaluateJavascript("mint(${jsString(action)});", null)
        val token = withTimeoutOrNull(MINT_TIMEOUT) { slot.await() }
        pending = null
        token?.takeIf { it.isNotEmpty() }
    }

    suspend fun release() = withContext(Dispatchers.Main) {
        view?.apply {
            stopLoading()
            removeJavascriptInterface("Bridge")
            (parent as? ViewGroup)?.removeView(this)
            destroy()
        }
        view = null
    }

    private inner class Bridge {
        // Вызывается из JS в фоновом потоке WebView; CompletableDeferred потокобезопасен.
        @JavascriptInterface
        fun token(value: String) {
            pending?.complete(value)
        }
    }

    companion object {
        const val SITE_KEY = "6LenbGQqAAAAAD7oy7S_2cy9StSRwXShZBmUgjfY"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:143.0) Gecko/20100101 Firefox/143.0"
        private const val READY_TIMEOUT = 20_000L
        private const val MINT_TIMEOUT = 30_000L

        private fun jsString(s: String) =
            "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
    }
}
