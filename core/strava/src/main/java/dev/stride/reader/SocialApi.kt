package dev.stride.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Kudos, comments, likers and notifications of the dashboard.
class SocialApi(private val client: StravaClient) {
    suspend fun submit(item: Workout, action: SocialAction): Workout {
        val body = client.csrf.withActions { form ->
            client.request(ORIGIN + action.path(item)) { form.prepare(this, action) }
        }
        return action.confirmed(item, body)
    }

    // Reads add the session token when one is known, like the dashboard does.
    private suspend fun read(path: String) = client.request(ORIGIN + path) {
        client.csrf.known?.read(this) ?: xhr("application/json")
    }

    suspend fun notifications(): List<FeedNotification> {
        val body = read("/frontend/athlete/notifications")
        return withContext(Dispatchers.Default) { parseNotifications(body) }
    }

    suspend fun markNotificationsRead() {
        client.csrf.withActions { form ->
            client.request("$ORIGIN/frontend/athlete/notifications/mark_all_read") { form.post(this) }
        }
    }

    suspend fun likers(source: LikeSource): List<Person> {
        val body = read(source.path)
        return withContext(Dispatchers.Default) { parseLikers(body) }
    }
}

class RouteApi(private val client: StravaClient) {
    suspend fun gpx(id: String): RouteGpx {
        StravaIds.check(id)
        val body = client.request("$ORIGIN/routes/$id/export_gpx", client = HttpTransport.profileHttp) {
            desktop().from("$ORIGIN/routes/$id")
        }
        return withContext(Dispatchers.Default) { RouteGpx(body) }
    }

    suspend fun saved(filter: RouteFilter, after: String): RouteListPage {
        val body = client.csrf.withActions { form ->
            client.request("$ORIGIN/api/next/data/routes/my-routes") {
                form.read(this)
                desktop().from("$ORIGIN/athlete/routes", origin = true)
                postJson(filter.body(after))
            }
        }
        return withContext(Dispatchers.Default) { parseSavedRoutes(body) }
    }
}
