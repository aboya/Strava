package dev.stride.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Kudos, comments, likers and notifications of the dashboard.
internal object SocialApi {
    suspend fun submit(item: Workout, action: SocialAction): Workout {
        val body = Csrf.withActions { form ->
            StravaClient.request(ORIGIN + action.path(item)) { form.prepare(this, action) }
        }
        return action.confirmed(item, body)
    }

    // Reads add the session token when one is known, like the dashboard does.
    private suspend fun read(path: String) = StravaClient.request(ORIGIN + path) {
        Csrf.known?.read(this) ?: xhr("application/json")
    }

    suspend fun notifications(): List<FeedNotification> {
        val body = read("/frontend/athlete/notifications")
        return withContext(Dispatchers.Default) { parseNotifications(body) }
    }

    suspend fun markNotificationsRead() {
        Csrf.withActions { form ->
            StravaClient.request("$ORIGIN/frontend/athlete/notifications/mark_all_read") { form.post(this) }
        }
    }

    suspend fun likers(source: LikeSource): List<Person> {
        val body = read(source.path)
        return withContext(Dispatchers.Default) { parseLikers(body) }
    }
}

internal object RouteApi {
    suspend fun gpx(id: String): RouteGpx {
        StravaIds.check(id)
        val body = StravaClient.request("$ORIGIN/routes/$id/export_gpx", client = StravaClient.profileHttp) {
            desktop().from("$ORIGIN/routes/$id")
        }
        return withContext(Dispatchers.Default) { RouteGpx(body) }
    }

    suspend fun saved(filter: RouteFilter, after: String): RouteListPage {
        val body = Csrf.withActions { form ->
            StravaClient.request("$ORIGIN/api/next/data/routes/my-routes") {
                form.read(this)
                desktop().from("$ORIGIN/athlete/routes", origin = true)
                postJson(filter.body(after))
            }
        }
        return withContext(Dispatchers.Default) { parseSavedRoutes(body) }
    }
}
