package dev.stride.reader

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import com.google.gson.Gson
import dev.stride.reader.feed.FeedStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Keeps the session while the Activity is recreated, as after a change of theme or language.
class SessionModel(app: Application) : AndroidViewModel(app) {
    val session = Session(app)
    override fun onCleared() = session.close()
}

class Session(private val app: Context) {
    private val graph = AppGraph.of(app)
    // The website needs the window: reCAPTCHA and the login page.
    private var activity: Activity? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var started = false
    val accounts = AccountStore(app)
    var hasPassword by mutableStateOf(false)
        private set
    private val preferences = app.getSharedPreferences("navigation", Activity.MODE_PRIVATE)
    private var returning: Boolean
        get() = preferences.getBoolean("checkDashboard", false)
        set(value) { preferences.edit { putBoolean("checkDashboard", value) } }
    // The session came from the saved password, so the same account can be signed in again unnoticed.
    private var savedLogin: Boolean
        get() = preferences.getBoolean("savedLogin", false)
        set(value) { preferences.edit { putBoolean("savedLogin", value) } }

    var screen by mutableStateOf(if (returning) Screen.CHECK else Screen.HOME)
        private set
    var message by mutableStateOf("")
        private set
    private var account = graph.account
    private val live get() = account.feeds
    private var watching = watch()
    private var timelineScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    // What is open above the feed. It stays until the next sign-in or sign-out.
    internal var timeline by mutableStateOf(TimelineState(account, live, demo = false, timelineScope))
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
        graph.signIn.provider = ::signInAgain
    }

    fun attach(owner: Activity) {
        activity = owner
    }

    // The next Activity may be attached already.
    fun detach(owner: Activity) {
        if (activity === owner) activity = null
    }

    // The next session may have registered its own login already.
    fun close() {
        if (graph.signIn.provider == ::signInAgain) graph.signIn.provider = null
        scope.cancel()
    }

    // Any request may find out that Strava does not accept the session any more.
    private fun watch(): Job {
        val known = account.expired.value
        return scope.launch {
            account.expired.collect { if (it > known && (screen == Screen.FEED || screen == Screen.CHECK)) expired() }
        }
    }

    private fun renewAccount() {
        watching.cancel()
        account = graph.renewAccount()
        watching = watch()
    }

    // The sample brings its own offline store.
    private fun show(store: FeedStore) {
        timelineScope.cancel()
        timelineScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        timeline = TimelineState(account, store, store.offline, timelineScope)
    }

    private fun asset(name: String) = app.assets.open(name).bufferedReader().use { it.readText() }

    @SuppressLint("SetJavaScriptEnabled")
    fun createBrowser(): WebView {
        WebView.setWebContentsDebuggingEnabled(false)
        val view = WebView(activity ?: app)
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
        if (started) return
        started = true
        if (screen == Screen.CHECK) refresh(instant = true) else if (screen == Screen.HOME) autoSignIn()
    }

    // Прямой вход без участия пользователя: токен reCAPTCHA из скрытого WebView,
    // сам вход — на OkHttp, cookie остаются в хранилище приложения.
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
        scope.launch {
            val result = try {
                signIn(account, sameAccount = false)
            } finally {
                autoSigningIn = false
            }
            if (screen != Screen.AUTH) return@launch
            when (result) {
                StravaLogin.Result.SUCCESS -> {
                    returning = true
                    refresh(instant = false)
                }
                StravaLogin.Result.NEEDS_MANUAL -> login()
                StravaLogin.Result.FAILED ->
                    home(localized(R.string.auto_sign_in_failed))
            }
        }
        return true
    }

    private suspend fun signIn(account: Account, sameAccount: Boolean): StravaLogin.Result {
        val minter = RecaptchaMinter(activity ?: return StravaLogin.Result.FAILED)
        return try {
            StravaLogin(minter, graph.cookies.store).signIn(account, sameAccount).also {
                if (it == StravaLogin.Result.SUCCESS) savedLogin = true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Debug.log("Вход: ${Debug.failure(e)}")
            StravaLogin.Result.FAILED
        } finally {
            withContext(NonCancellable) { minter.release() }
        }
    }

    // Behind an open screen, when Strava stops accepting the session. See SignIn.
    private suspend fun signInAgain(): Boolean = withContext(Dispatchers.Main) {
        if (autoSigningIn || !savedLogin) return@withContext false
        val account = optional("Сохранённый вход") { accounts.read() } ?: return@withContext false
        val done = signIn(account, sameAccount = true) == StravaLogin.Result.SUCCESS
        // Do not try the same password once more from expired().
        if (!done) autoAttempted = true
        done
    }

    fun accountChanged(deleted: Boolean) {
        savedLogin = false
        if (deleted) {
            hasPassword = false
            logout()
            return
        }
        if (screen == Screen.FEED) return
        // Только что сохранили логин и пароль — пробуем войти сразу, не дожидаясь перезапуска.
        autoAttempted = false
        if (!autoSignIn()) {
            if (screen == Screen.LOGIN) login() else home(localized(R.string.settings_saved_sign_in))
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
                Toast.makeText(app, localized(R.string.check_email_and_password), Toast.LENGTH_SHORT).show()
            }
        }
    }

    // The first page of the subscriptions also checks the session. On a start with a live session the
    // cached feed shows at once and the check runs behind it. After a sign-in the cache waits for the
    // check, because a different account may have signed in. The own activities and the week follow
    // on their own and hold nothing up.
    fun refresh(instant: Boolean = false) {
        val current = ++navigation
        if (!instant) renewAccount()
        show(live)
        screen = Screen.CHECK
        loading = true
        timeline.nav.tab = Tab.FOLLOWING
        scope.launch {
            val tab = live[FeedType.FOLLOWING]
            if (instant && live.restore(FeedType.FOLLOWING) && current == navigation) screen = Screen.FEED
            if (current != navigation) return@launch
            if (instant) refreshOwn(current)
            try {
                live.refresh(tab)
                if (current != navigation) return@launch
                returning = true
                autoAttempted = false
                loading = false
                lastChecked = SystemClock.elapsedRealtime()
                screen = Screen.FEED
                if (!instant) refreshOwn(current)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LoginRequired) {
                // The account has told watch().
            } catch (_: Exception) {
                // With cached entries the feed stays open and offers a retry.
                if (current == navigation) {
                    loading = false
                    error(localized(R.string.feed_load_failed))
                }
            }
        }
    }

    private fun refreshOwn(current: Int) {
        scope.launch {
            live.restore(FeedType.MINE)
            if (current == navigation) live.refreshInBackground(live[FeedType.MINE])
        }
    }

    fun expired() {
        returning = false
        if (!autoAttempted && autoSignIn()) return
        home(localized(R.string.session_expired))
    }
    fun retry() = if (retryLogin) login() else refresh()

    private fun open(target: Screen, url: String) {
        navigation++
        openedFromFeed = screen == Screen.FEED && target == Screen.WEB
        loading = true
        screen = target
        browser?.loadUrl(url)
    }

    // Back in the app after a minute: the open tab gets its first page without leaving the feed.
    fun resume() {
        if (screen != Screen.FEED || timeline.nav.pinned || SystemClock.elapsedRealtime() - lastChecked < 60_000) return
        lastChecked = SystemClock.elapsedRealtime()
        live.refreshInBackground(timeline.nav.feed)
    }

    fun sample() {
        show(FeedStore.sample(scope, requireNotNull(FeedParser.parse(asset("sample.json")))))
        screen = Screen.SAMPLE
    }

    fun back() {
        if (screen == Screen.WEB && Navigation.backFromWeb(openedFromFeed) == Screen.CHECK) refresh() else home()
    }

    private fun home(text: String = "") {
        navigation++
        message = text
        loading = false
        renewAccount()
        show(live)
        screen = Screen.HOME
    }

    fun logout() {
        navigation++
        screen = Screen.SIGN_OUT
        returning = false
        savedLogin = false
        val left = account
        graph.cookies.store.clear()
        scope.launch {
            Images.clear()
            runCatching { left.forget() }.onFailure { Debug.log("Данные аккаунта: ${Debug.failure(it)}") }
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

    // The login page is done: the session moves from the WebView into the app's own cookie store.
    private fun signedIn() {
        if (!graph.cookies.importWebView()) return error(localized(R.string.session_check_failed))
        savedLogin = false
        refresh()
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
                    error(localized(R.string.strava_slow))
                }
            }, 30_000)
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (browser !== view || url != view.url) return
            loading = false
            when (Navigation.finished(screen, url)) {
                Action.READ_FEED -> signedIn()
                Action.RETURN_HOME -> expired()
                Action.FILL_EMAIL -> fillEmail(view)
                Action.GO_TO_FEED -> signedIn()
                Action.SHOW_PAGE -> if (screen == Screen.CHECK) screen = Screen.WEB
                Action.IGNORE, Action.RETRY -> if (screen == Screen.CHECK) error(localized(R.string.session_check_failed))
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
            if (request.isForMainFrame && browser === view) {
                error(localized(R.string.strava_open_failed))
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (!request.isForMainFrame || browser !== view) return
            when (Navigation.httpError(screen, response.statusCode)) {
                Action.RETURN_HOME -> expired()
                Action.RETRY -> error(localized(R.string.strava_error, response.statusCode))
                else -> Unit
            }
        }

    }
}
