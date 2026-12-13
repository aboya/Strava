package dev.stride.reader

import java.net.URI

const val ORIGIN = "https://www.strava.com"
const val DASHBOARD = "$ORIGIN/dashboard"
const val LOGIN = "$ORIGIN/login"

enum class Screen { HOME, SAMPLE, CHECK, AUTH, LOGIN, FEED, WEB, ERROR, SIGN_OUT }
enum class Action { READ_FEED, RETURN_HOME, FILL_EMAIL, GO_TO_FEED, SHOW_PAGE, RETRY, IGNORE }

object Navigation {
    private fun trusted(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf {
        it.scheme == "https" && it.host in setOf("www.strava.com", "strava.com") &&
            it.rawUserInfo == null && it.port in listOf(-1, 443)
    }

    fun allowed(url: String) = trusted(url) != null

    fun loginPage(url: String?): Boolean {
        val uri = url?.let(::trusted) ?: return false
        return uri.host == "www.strava.com" && uri.rawPath == "/login"
    }

    fun httpError(screen: Screen, status: Int): Action = when {
        screen !in setOf(Screen.LOGIN, Screen.CHECK, Screen.WEB) -> Action.IGNORE
        status == 401 && screen != Screen.LOGIN -> Action.RETURN_HOME
        status >= 500 || status == 429 -> Action.RETRY
        else -> Action.SHOW_PAGE
    }

    fun backFromWeb(openedFromFeed: Boolean) = if (openedFromFeed) Screen.CHECK else Screen.HOME

    fun finished(screen: Screen, url: String): Action {
        val uri = trusted(url) ?: return Action.IGNORE
        val path = uri.path.trimEnd('/')
        if (screen !in setOf(Screen.LOGIN, Screen.CHECK, Screen.WEB)) return Action.IGNORE
        if (path == "/login" || path.isEmpty()) {
            return if (screen == Screen.LOGIN) Action.FILL_EMAIL else Action.RETURN_HOME
        }
        if (screen == Screen.WEB) return Action.SHOW_PAGE
        if (path == "/dashboard" && uri.host == "www.strava.com") return Action.READ_FEED
        if (path == "/onboarding/continue" && screen == Screen.LOGIN) return Action.GO_TO_FEED
        return Action.SHOW_PAGE
    }
}
