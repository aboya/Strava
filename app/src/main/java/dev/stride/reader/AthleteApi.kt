package dev.stride.reader

import com.google.gson.JsonObject
import dev.stride.reader.activity.ActivityStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal object AthleteApi {
    suspend fun athleteHtml(person: Person) = StravaClient.request(person.url)

    private suspend fun <T> athleteData(person: Person, path: String, ajax: Boolean = false,
                                       client: OkHttpClient = StravaClient.profileHttp, parse: (String) -> T): T {
        val body = StravaClient.request(person.url + path, client = client) {
            desktop(english = true).from(if (path.isEmpty()) DASHBOARD else person.url)
            if (ajax) xhr(JS_ACCEPT)
            else header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        return withContext(Dispatchers.Default) { parse(body) }
    }

    suspend fun athlete(person: Person): AthleteOverview {
        val receipt = ActivityStore.request()
        return athleteData(person, "") { AthleteParser.overview(it, person.id) }
            .also { ActivityStore.remember(receipt, it.graph?.workouts.orEmpty() + it.photoWorkouts.values) }
    }

    internal fun followRequestBody(targetId: AthleteId, viewerId: AthleteId): String {
        return JsonObject().apply {
            addProperty("stm_source", "stm-source-follow-follows-index")
            add("follow", JsonObject().apply {
                addProperty("following_id", targetId.value.toLong())
                addProperty("follower_id", viewerId.value.toLong())
            })
        }.toString()
    }

    internal fun parseFollowResponse(body: String): FollowStatus {
        val json = com.google.gson.JsonParser.parseString(body).asJsonObject
        val followId = json.field("follow_id")?.trim()
            ?.takeIf(StravaIds::valid)
        val approved = json.flag("approved") ?: true
        return if (approved) FollowStatus.Following(followId) else FollowStatus.Requested(followId)
    }

    private fun Request.Builder.followHeaders(targetId: AthleteId, token: String) =
        desktop(english = true).xhr(JS_ACCEPT).csrf(token).from("$ORIGIN/athletes/$targetId", origin = true)

    suspend fun follow(targetId: AthleteId, viewerId: AthleteId): FollowStatus {
        val payload = followRequestBody(targetId, viewerId)
        val body = Csrf.withActions { form ->
            StravaClient.request("$ORIGIN/athletes/$viewerId/follows", client = StravaClient.profileHttp) {
                followHeaders(targetId, form.token)
                postJson(payload)
            }
        }
        return withContext(Dispatchers.Default) { parseFollowResponse(body) }
    }

    suspend fun unfollow(targetId: AthleteId, viewerId: AthleteId, followId: String) {
        StravaIds.check(followId)
        Csrf.withActions { form ->
            StravaClient.request("$ORIGIN/athletes/$viewerId/follows/$followId?stm_source=stm-source-follow-follows-index",
                client = StravaClient.profileHttp) {
                followHeaders(targetId, form.token)
                delete()
            }
        }
    }

    // Follows, or withdraws a follow or a pending request. Without a follow id the profile is read for it.
    suspend fun toggleFollow(person: Person, viewer: AthleteId, current: FollowStatus): FollowStatus {
        val target = AthleteId(person.id)
        if (current == FollowStatus.NotFollowing) return follow(target, viewer)
        val followId = current.followId ?: athlete(person).info.follow?.takeIf { it::class == current::class }?.followId
            ?: throw IllegalStateException("Missing followId")
        unfollow(target, viewer, followId)
        return FollowStatus.NotFollowing
    }

    suspend fun interval(person: Person, previous: Graph, choice: IntervalChoice): Graph {
        val receipt = ActivityStore.request()
        return athleteData(person, choice.path(previous.choice) + "&_=" + System.currentTimeMillis(), true) {
            AthleteParser.interval(it, person.id, previous, choice)
        }.also { ActivityStore.remember(receipt, it.workouts) }
    }

    suspend fun trophies(person: Person) =
        athleteData(person, "/trophy-case", client = StravaClient.trophyHttp, parse = AthleteTabs::trophies)

    private fun paging(page: Int) = if (page > 1) "&page=$page&page_uses_modern_javascript=true" else ""

    suspend fun connections(person: Person, type: Connections, page: Int) =
        athleteData(person, "/follows?type=${type.wire}" + paging(page), parse = AthleteTabs::people)

    suspend fun segments(person: Person, top: Boolean, sport: SegmentSport, page: Int) =
        athleteData(person, "/segments/leader?top_tens=$top" +
            (sport.code?.let { "&activity_types%5B%5D=$it" } ?: "") + paging(page), parse = AthleteTabs::segments)

    suspend fun stats(person: Person, year: Int?) = athleteData(person,
        "/profile_sidebar_comparison?hl=en-US" + (year?.let { "&ytd_year=$it" } ?: ""), true) { AthleteTabs.stats(it, year) }
}
