package dev.stride.reader

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import dev.stride.reader.activity.ActivityStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.asRequestBody

class ClubApi(private val client: StravaClient, private val facts: ActivityStore) : ClubRequests, ClubsRequests, ClubPostRequests {
    private suspend fun html(url: String, referer: String? = null) = client.request(url) {
        desktop()
        referer?.let { from(it) }
    }

    override suspend fun myClubs(): List<ClubSummary> {
        val html = html("$ORIGIN/clubs/search")
        return withContext(Dispatchers.Default) { ClubParser.myClubs(html) }
    }

    override suspend fun search(text: String, countryQuery: String, sport: ClubSport, page: Int): ClubSearchPage {
        val resolved = if (countryQuery.isNotBlank()) {
            val mapUrl = "$ORIGIN/api/v3/map-search".toHttpUrl().newBuilder()
                .addQueryParameter("q", countryQuery.trim())
                .addQueryParameter("limit", "1")
                .build().toString()
            val mapJson = optional("Поиск страны") { client.request(mapUrl) }
            mapJson?.let { ClubParser.mapSearch(it) }
        } else null
        val url = "$ORIGIN/clubs/search".toHttpUrl().newBuilder().apply {
            addQueryParameter("utf8", "✓")
            addQueryParameter("text", text.trim())
            if (countryQuery.isNotBlank()) {
                val loc = resolved?.location?.ifBlank { countryQuery.trim() } ?: countryQuery.trim()
                val country = resolved?.country?.ifBlank { countryQuery.trim() } ?: countryQuery.trim()
                addQueryParameter("location", loc)
                addQueryParameter("[country]", country)
                addQueryParameter("[state]", resolved?.state.orEmpty())
                addQueryParameter("[city]", resolved?.city.orEmpty())
                addQueryParameter("[lat_lng]", resolved?.latLng.orEmpty())
            }
            addQueryParameter("sport_type", sport.code)
            if (page > 1) addQueryParameter("page", page.toString())
        }.build().toString()
        val html = html(url, "$ORIGIN/clubs/search")
        return withContext(Dispatchers.Default) { ClubParser.search(html) }
    }

    // Membership forms post the page token as authenticity_token.
    private suspend fun membership(url: String, clubId: ClubId, method: String) = client.csrf.withActions { form ->
        val body = FormBody.Builder()
            .add("_method", method)
            .add("authenticity_token", form.token)
            .build()
        // The club page, by its id or by its short name.
        client.submit(url) {
            from("$ORIGIN/clubs/$clubId", origin = true)
            post(body)
        }.moved("club.membership") { it.pathSegments.size == 2 && it.pathSegments[0] == "clubs" }
    }

    override suspend fun join(clubId: ClubId) {
        membership("$ORIGIN/clubs/$clubId/members", clubId, "create")
    }

    override suspend fun leave(clubId: ClubId, athleteId: AthleteId) {
        membership("$ORIGIN/clubs/$clubId/members/$athleteId", clubId, "delete")
    }

    override suspend fun detail(clubPath: String, fallbackId: String): ClubDetail {
        val html = html("$ORIGIN/clubs/$clubPath")
        return withContext(Dispatchers.Default) { ClubParser.detail(html, fallbackId, clubPath) }
    }

    override suspend fun leaderboard(
        clubId: String,
        lastWeek: Boolean,
        sortBy: String?,
        perPage: Int?
    ): List<ClubLeaderboardEntry> {
        val url = "$ORIGIN/clubs/$clubId/leaderboard".toHttpUrl().newBuilder().apply {
            if (lastWeek) addQueryParameter("week_offset", "1")
            if (perPage != null) addQueryParameter("per_page", perPage.toString())
            if (sortBy != null) addQueryParameter("sort_by", sortBy)
        }.build().toString()
        val json = client.request(url) {
            xhr("text/javascript, application/javascript, */*").from("$ORIGIN/clubs/$clubId")
        }
        return withContext(Dispatchers.Default) { ClubParser.leaderboard(json) }
    }

    override suspend fun recentActivities(clubId: String, cursor: Cursor?): Feed {
        val receipt = facts.request()
        val url = if (cursor == null) {
            "$ORIGIN/clubs/$clubId/recent_activity"
        } else {
            "$DASHBOARD/feed".toHttpUrl().newBuilder()
                .addQueryParameter("feed_type", "club")
                .addQueryParameter("athlete_id", cursor.athlete)
                .addQueryParameter("before", cursor.before.toString())
                .apply { cursor.rank?.let { addQueryParameter("cursor", it.toString()) } }
                .build().toString()
        }
        val body = html(url, "$ORIGIN/clubs/$clubId/recent_activity")
        return withContext(Dispatchers.Default) { ClubParser.recentActivities(body, clubId) }
            .also { facts.remember(receipt, it.workouts) }
    }

    override suspend fun posts(clubId: String, cursor: Cursor?, athleteId: String?): ClubPostsPage {
        val url = if (cursor == null) {
            "$ORIGIN/clubs/$clubId/discussion"
        } else {
            "$ORIGIN/clubs/$clubId/post_feed".toHttpUrl().newBuilder()
                .addQueryParameter("feed_type", "club_posts")
                .addQueryParameter("athlete_id", athleteId ?: cursor.athlete)
                .addQueryParameter("club_id", clubId)
                .addQueryParameter("before", cursor.before.toString())
                .apply { cursor.rank?.let { addQueryParameter("cursor", it.toString()) } }
                .build().toString()
        }
        val body = client.request(url) {
            desktop().from("$ORIGIN/clubs/$clubId/discussion")
            if (cursor != null) xhr()
        }
        return withContext(Dispatchers.Default) { ClubParser.posts(body, clubId) }
    }

    override suspend fun adminStatus(clubId: String): Boolean {
        val body = JsonObject().apply { addProperty("clubId", clubId) }.toString()
        val resp = client.csrf.withActions { form ->
            client.request("$ORIGIN/api/next/data/clubs/waivers/check-admin-status") {
                form.read(this)
                desktop().from("$ORIGIN/clubs/$clubId/discussion", origin = true)
                postJson(body)
            }
        }
        return withContext(Dispatchers.Default) { ClubParser.adminStatus(resp) }
    }

    suspend fun mentionableEntities(parentType: String? = null, parentId: String? = null): List<MentionEntity> {
        val url = "$ORIGIN/athlete/mentionable_entities".toHttpUrl().newBuilder().apply {
            if (parentType != null && parentId != null) {
                addQueryParameter("parent_type", parentType)
                addQueryParameter("parent_id", parentId)
                addQueryParameter("surface_type", "comment")
            }
        }.build().toString()
        val json = client.request(url) { xhr() }
        return withContext(Dispatchers.Default) { ClubParser.mentions(json) }
    }

    override suspend fun postDetail(clubId: String, post: ClubPost): ClubPost {
        val html = html("$ORIGIN/clubs/$clubId/posts/${post.id}")
        return withContext(Dispatchers.Default) { ClubParser.postDetail(html, post) }
    }

    // JSON writes of the discussion. referer is the page the website sends them from.
    private suspend fun write(url: String, referer: String, method: okhttp3.Request.Builder.() -> Unit) =
        client.csrf.withActions { form ->
            client.request(url) {
                from(referer, origin = true).xhr().csrf(form.token)
                method()
            }
        }

    override suspend fun createPost(
        clubId: String,
        clubName: String,
        clubAvatar: String?,
        title: String,
        body: String,
        photo: java.io.File?,
        athleteId: String?
    ) {
        val photoUuid = if (photo != null) {
            val uid = java.util.UUID.randomUUID().toString().replace("-", "").take(11)
            val aid = athleteId ?: detail(clubId).athleteId ?: throw IllegalStateException("No athleteId")
            val meta = JsonObject().apply {
                addProperty("athlete_id", aid)
                addProperty("uuid", uid)
                addProperty("taken_at", System.currentTimeMillis())
                addProperty("media_type", 1)
            }.toString()
            val metaResp = write("$ORIGIN/photos/metadata", "$ORIGIN/clubs/$clubId/posts/new") {
                header("Accept", "application/json")
                putJson(meta)
            }
            val target = UploadTarget.parse(metaResp, 1)
            client.upload(target, photo.asRequestBody(target.contentType))
            uid
        } else null

        val payload = JsonObject().apply {
            addProperty("text", body.trim())
            addProperty("title", title.trim())
            add("author", JsonObject().apply {
                addProperty("id", clubId)
                addProperty("type", "Club")
                addProperty("name", clubName)
                addProperty("profileImageUrl", clubAvatar.orEmpty())
            })
            add("photos", JsonObject().apply {
                if (photoUuid != null) {
                    add(photoUuid, JsonObject().apply {
                        addProperty("media_type", 1)
                        addProperty("rank", 1)
                        addProperty("caption", "")
                    })
                }
            })
            addProperty("allow_comments", true)
            add("shared_contents", JsonArray())
            if (photoUuid != null) addProperty("default_photo_id", photoUuid)
            addProperty("announcement", true)
        }.toString()

        write("$ORIGIN/clubs/$clubId/posts", "$ORIGIN/clubs/$clubId/posts/new") { postJson(payload) }
    }

    override suspend fun deletePost(postId: String, clubId: String) {
        write("$ORIGIN/posts/$postId", "$ORIGIN/clubs/$clubId/posts/$postId") { delete() }
    }

    override suspend fun kudoPost(postId: String, clubId: String) {
        write("$ORIGIN/feed/post/$postId/kudo", "$ORIGIN/clubs/$clubId/discussion") { postEmpty() }
    }

    override suspend fun commentPost(postId: String, clubId: String, text: String): Comment {
        val body = JsonObject().apply { addProperty("comment", text) }.toString()
        val resp = write("$ORIGIN/feed/post/$postId/comment", "$ORIGIN/clubs/$clubId/posts/$postId") { postJson(body) }
        return withContext(Dispatchers.Default) {
            requireNotNull(Comment.parse(com.google.gson.JsonParser.parseString(resp)))
        }
    }

    override suspend fun deleteComment(commentId: String, clubId: String) {
        val body = JsonObject().apply { addProperty("id", commentId.toLong()) }.toString()
        write("$ORIGIN/feed/comment", "$ORIGIN/clubs/$clubId/discussion") { deleteJson(body) }
    }
}
