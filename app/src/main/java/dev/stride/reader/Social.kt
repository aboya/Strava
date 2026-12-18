package dev.stride.reader

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.time.Instant

data class Challenge(val text: String, val image: String, val subtitle: String, val url: String)

data class Comment(
    val id: String, val author: String, val avatar: String?,
    val text: String, val posted: Instant?, val likes: Int, val liked: Boolean,
    val athlete: Person? = null, val mentions: List<IntRange> = emptyList(),
    val deletable: Boolean = false
) {
    companion object {
        fun parse(element: JsonElement): Comment? {
            fun JsonObject?.field(key: String) = this?.get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val data = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val id = data.field("comment_id").takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: return null
            val message = commentText(data.get("comment") ?: return null)
            if (message.text.isBlank()) return null
            val author = data["athlete"]?.takeIf { it.isJsonObject }?.asJsonObject
            val reactions = data["reactions_summary"]?.takeIf { it.isJsonObject }?.asJsonObject
            return Comment(id, author.field("name").ifBlank { author.field("athlete_name").ifBlank { "Спортсмен" } },
                author.field("avatar_url").ifBlank { null }, message.text, commentTime(data.field("timestamp")),
                reactions.field("reaction_count").toIntOrNull() ?: 0, reactions.field("has_reacted") == "true",
                Person.parse(author), message.mentions, data.field("deletable") == "true")
        }
    }
}

internal sealed interface SocialAction {
    data object Kudos : SocialAction
    data class Write(val text: String) : SocialAction
    data class React(val id: String) : SocialAction

    data class Delete(val id: String) : SocialAction {
        init { require(id.matches(Regex("[1-9][0-9]{0,19}"))) }

        fun removeFrom(item: Workout): Workout {
            require(item.thread.any { it.id == id && it.deletable })
            return item.copy(thread = item.thread.filterNot { it.id == id }, comments = (item.comments - 1).coerceAtLeast(0))
        }
    }

    fun path(item: Workout): String {
        require(item.id?.matches(Regex("[0-9]{1,20}")) == true)
        return when (this) {
            Kudos -> {
                require(item.canLike && !item.mine && !item.liked)
                "/feed/activity/${item.id}/kudo"
            }
            is Write -> {
                require(item.commentsEnabled && text.isNotBlank())
                "/feed/activity/${item.id}/comment"
            }
            is Delete -> {
                require(item.thread.any { it.id == id && it.deletable })
                "/feed/comment"
            }
            is React -> {
                require(id.matches(Regex("[0-9]{1,20}")) && item.thread.any { it.id == id && !it.liked })
                "/comments/$id/reactions"
            }
        }
    }

    fun confirmed(item: Workout, body: String): Workout {
        val json = JsonParser.parseString(body).asJsonObject
        if (this is Write) return item.withComment(requireNotNull(Comment.parse(json)))
        if (this is Delete) {
            check(json["id"]?.asString == id)
            return removeFrom(item)
        }
        check(json["success"]?.asString == "true")
        return when (this) {
            Kudos -> item.copy(kudos = item.kudos + 1, liked = true, canLike = false)
            is React -> item.copy(thread = item.thread.map {
                if (it.id == id) it.copy(likes = it.likes + 1, liked = true) else it
            })
            is Write, is Delete -> error("Unexpected action")
        }
    }
}

internal fun Workout.withComment(comment: Comment): Workout =
    if (thread.any { it.id == comment.id }) this
    else copy(comments = comments + 1, thread = thread + comment)

// Form metadata belongs to the currently displayed dashboard and stays in memory.
class FeedActions private constructor(private val csrf: String) {
    internal val token get() = csrf
    companion object {
        internal fun fromPage(html: String): FeedActions? =
            Jsoup.parse(html.substringBefore("</head>"))
                .selectFirst("meta[name=csrf][content], meta[name=csrf-token][content]")
                ?.attr("content")?.takeIf { it.isNotBlank() }?.let { FeedActions(it) }
    }

    internal fun read(builder: Request.Builder) {
        builder.header("Accept", "application/json, text/plain, */*").header("Referer", DASHBOARD)
            .header("X-Requested-With", "XMLHttpRequest").header("X-CSRF-Token", csrf)
    }

    internal fun post(builder: Request.Builder) {
        read(builder)
        builder.header("Origin", ORIGIN).post(ByteArray(0).toRequestBody())
    }

    internal fun prepare(builder: Request.Builder, action: SocialAction) {
        builder.header("Accept", "application/json, text/plain, */*").header("Origin", ORIGIN).header("Referer", DASHBOARD)
            .header("X-Requested-With", "XMLHttpRequest").header("X-CSRF-Token", csrf)
        if (action is SocialAction.Delete) {
            builder.delete("""{"id":${action.id}}""".toRequestBody("application/json".toMediaType()))
            return
        }
        val body = if (action is SocialAction.Write) {
            JsonObject().apply { addProperty("comment", action.text.trim()) }.toString()
                .toRequestBody("application/json".toMediaType())
        } else ByteArray(0).toRequestBody()
        builder.post(body)
    }
}
