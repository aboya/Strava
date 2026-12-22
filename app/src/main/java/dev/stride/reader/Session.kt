package dev.stride.reader

import dev.stride.reader.activity.ActivityStore
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.google.gson.Gson
import kotlinx.coroutines.launch

class Session(private val owner: ComponentActivity) {
    val accounts = AccountStore(owner)
    var hasPassword by mutableStateOf(false)
        private set
    private val preferences = owner.getSharedPreferences("navigation", Activity.MODE_PRIVATE)
    private var returning: Boolean
        get() = preferences.getBoolean("checkDashboard", false)
        set(value) { preferences.edit { putBoolean("checkDashboard", value) } }

    var screen by mutableStateOf(if (returning) Screen.CHECK else Screen.HOME)
        private set
    var message by mutableStateOf("")
        private set
    private val live = FeedStore(owner.lifecycleScope, FeedCache(java.io.File(owner.cacheDir, "feed")))
    // The sample screen swaps in its own offline store.
    internal var feeds by mutableStateOf(live)
        private set
    var loading by mutableStateOf(false)
        private set
    private var browser: WebView? = null
    private var navigation = 0
    private var lastChecked = 0L
    private var triedEmail = false
    private var retryLogin = false
    private var openedFromFeed = false
    private var autoSigningIn = false
    private var autoAttempted = false

    init {
        HttpTransport.configure(NetworkSettings(owner).readConfig())
        HttpTransport.attachCache(owner.cacheDir)
        ActivityStore.attach(owner)
    }

    private fun asset(name: String) = owner.assets.open(name).bufferedReader().use { it.readText() }

    @SuppressLint("SetJavaScriptEnabled")
    fun createBrowser(): WebView {
        WebView.setWebContentsDebuggingEnabled(false)
        val view = WebView(owner)
        browser = view
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        view.webViewClient = Client()
        CookieManager.getInstance().setAcceptCookie(true)
        view.loadUrl(if (screen == Screen.LOGIN) LOGIN else DASHBOARD)
        return view
    }

    fun release(view: WebView) {
        if (browser === view) {
            if (screen != Screen.CHECK) navigation++
            browser = null
        }
        view.stopLoading()
        view.webViewClient = WebViewClient()
        view.destroy()
    }

    fun login() {
        triedEmail = false
        hasPassword = runCatching { !accounts.read()?.password.isNullOrEmpty() }.getOrDefault(false)
        message = ""
        open(Screen.LOGIN, LOGIN)
    }

    // Вызывается один раз при запуске. Если сессии нет, но сохранён пароль —
    // пробуем войти автоматически, иначе показываем приветствие или проверку.
    fun startup() {
        if (screen == Screen.CHECK) refresh(instant = true) else if (screen == Screen.HOME) autoSignIn()
    }

    // Прямой вход без участия пользователя: токен reCAPTCHA из скрытого WebView,
    // сам вход — на OkHttp, затем лента открывается по перенесённой cookie.
    // Возвращает true, если попытка запущена.
    fun autoSignIn(): Boolean {
        if (autoSigningIn) return false
        val account = runCatching { accounts.read() }.getOrNull() ?: return false
        if (account.email.isBlank() || account.password.isEmpty()) return false
        autoSigningIn = true
        autoAttempted = true
        navigation++
        message = ""
        loading = true
        screen = Screen.AUTH
        owner.lifecycleScope.launch {
            val minter = RecaptchaMinter(owner)
            val result = runCatching { StravaLogin(minter).signIn(account) }
                .getOrDefault(StravaLogin.Result.FAILED)
            runCatching { minter.release() }
            autoSigningIn = false
            if (screen != Screen.AUTH) return@launch
            when (result) {
                StravaLogin.Result.SUCCESS -> {
                    returning = true
                    refresh(instant = false)
                }
                StravaLogin.Result.NEEDS_MANUAL -> login()
                StravaLogin.Result.FAILED ->
                    home("Не удалось войти автоматически. Войдите в Strava вручную.")
            }
        }
        return true
    }

    fun accountChanged(deleted: Boolean) {
        if (deleted) {
            hasPassword = false
            logout()
        } else if (screen == Screen.LOGIN) {
            login()
        } else if (screen != Screen.FEED) {
            home("Настройки сохранены. Войдите в Strava, чтобы открыть ленту.")
        }
    }

    fun useSavedPassword() {
        val view = browser ?: return
        if (screen != Screen.LOGIN || !Navigation.loginPage(view.url)) return
        val account = runCatching { accounts.read() }.getOrNull() ?: return
        if (account.password.isEmpty()) return
        val json = Gson()
        // Only fill on an explicit tap, on Strava's own form. The user submits the form.
        view.evaluateJavascript("""
            (() => {
                if (location.origin !== '$ORIGIN' || location.pathname !== '/login') return false;
                const field = [...document.querySelectorAll('input[type=password][name=password]')]
                    .find(el => el.getClientRects().length && !el.disabled && !el.readOnly);
                if (!field || field.value || !field.form || new URL(field.form.action).origin !== location.origin) return false;
                const address = field.form.querySelector('input[name=email]');
                if (address && address.value.trim().toLowerCase() !== ${json.toJson(account.email.lowercase())}) return false;
                Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, ${json.toJson(account.password)});
                field.dispatchEvent(new Event('input', {bubbles:true}));
                field.dispatchEvent(new Event('change', {bubbles:true}));
                return true;
            })()
        """.trimIndent()) { result ->
            if (result != "true" && screen == Screen.LOGIN) {
                Toast.makeText(owner, "Проверьте email и откройте пустое поле пароля.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Loading the own activities also checks the session. On a start with a live session the cached
    // feed shows at once and the check runs behind it. After a sign-in the cache waits for the check,
    // because a different account may have signed in.
    fun refresh(instant: Boolean = false) {
        val current = ++navigation
        feeds = live
        screen = Screen.CHECK
        loading = true
        owner.lifecycleScope.launch {
            val tab = live[FeedType.MINE]
            if (instant && live.restore(FeedType.MINE) && current == navigation) {
                live.selected = 0
                screen = Screen.FEED
            }
            try {
                live.restore(FeedType.MINE)
                live.refresh(tab)
                if (current != navigation) return@launch
                returning = true
                autoAttempted = false
                loading = false
                lastChecked = SystemClock.elapsedRealtime()
                screen = Screen.FEED
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: LoginRequired) {
                if (current == navigation) expired()
            } catch (_: Exception) {
                // With cached entries the feed stays open and offers a retry.
                if (current == navigation) {
                    loading = false
                    error("Не удалось загрузить тренировки. Проверьте подключение и повторите.")
                }
            }
        }
    }

    fun expired() {
        returning = false
        if (!autoAttempted && autoSignIn()) return
        home("Сессия истекла. Войдите снова.")
    }
    fun retry() = if (retryLogin) login() else refresh()

    private fun open(target: Screen, url: String) {
        navigation++
        openedFromFeed = screen == Screen.FEED && target == Screen.WEB
        loading = true
        screen = target
        browser?.loadUrl(url)
    }

    internal var workoutOpen = false

    // Back in the app after a minute: the open tab gets its first page without leaving the feed.
    fun resume() {
        if (screen != Screen.FEED || workoutOpen || SystemClock.elapsedRealtime() - lastChecked < 60_000) return
        lastChecked = SystemClock.elapsedRealtime()
        live.refreshInBackground(live.tab, ::expired)
    }

    fun sample() {
        feeds = FeedStore.sample(owner.lifecycleScope, requireNotNull(FeedParser.parse(asset("sample.json"))))
        screen = Screen.SAMPLE
    }

    fun back() {
        if (screen == Screen.WEB && Navigation.backFromWeb(openedFromFeed) == Screen.CHECK) refresh() else home()
    }

    private fun home(text: String = "") {
        navigation++
        message = text
        loading = false
        feeds = live
        live.clear()
        screen = Screen.HOME
    }

    fun logout() {
        navigation++
        screen = Screen.SIGN_OUT
        returning = false
        Csrf.forget()
        owner.lifecycleScope.launch {
            live.forgetAll()
            Images.clear()
            runCatching { ActivityStore.clear() }.onFailure { Debug.log("Хранилище тренировок: ${Debug.failure(it)}") }
        }
        browser?.apply {
            stopLoading()
            clearHistory()
            clearCache(true)
        }
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            home()
        }
    }

    private fun error(text: String) {
        if (screen !in setOf(Screen.CHECK, Screen.LOGIN, Screen.WEB)) return
        retryLogin = screen == Screen.LOGIN
        loading = false
        message = text
        screen = Screen.ERROR
        navigation++
    }

    private fun fillEmail(view: WebView) {
        if (!Navigation.loginPage(view.url)) return
        val email = runCatching { accounts.read()?.email }.getOrNull() ?: return
        if (triedEmail || email.isEmpty()) return
        triedEmail = true
        val literal = Gson().toJson(email)
        view.evaluateJavascript("""
            (() => {
                if (location.origin !== '$ORIGIN' || location.pathname !== '/login') return;
                const field = [...document.querySelectorAll('input[type=email][name=email]')]
                    .find(el => el.getClientRects().length && !el.disabled);
                if (!field || field.value) return;
                Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, $literal);
                field.dispatchEvent(new Event('input', {bubbles:true}));
                field.dispatchEvent(new Event('change', {bubbles:true}));
            })()
        """.trimIndent(), null)
    }

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !Navigation.allowed(request.url.toString())

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (browser !== view) return
            val current = ++navigation
            loading = true
            view.postDelayed({
                if (current == navigation && loading && screen == Screen.CHECK) {
                    error("Strava долго не отвечает. Проверьте подключение к интернету.")
                }
            }, 30_000)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (browser !== view || url != view.url) return
            loading = false
            when (Navigation.finished(screen, url)) {
                Action.READ_FEED -> refresh()
                Action.RETURN_HOME -> expired()
                Action.FILL_EMAIL -> fillEmail(view)
                Action.GO_TO_FEED -> refresh()
                Action.SHOW_PAGE -> if (screen == Screen.CHECK) screen = Screen.WEB
                Action.IGNORE, Action.RETRY -> if (screen == Screen.CHECK) error("Не удалось проверить сессию Strava.")
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
            if (request.isForMainFrame && browser === view) {
                error("Не удалось открыть Strava. Проверьте подключение к интернету.")
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!request.isForMainFrame || browser !== view) return
            when (Navigation.httpError(screen, response.statusCode)) {
                Action.RETURN_HOME -> expired()
                Action.RETRY -> error("Strava вернула ошибку ${response.statusCode}. Попробуйте позже.")
                else -> Unit
            }
        }

    }
}
