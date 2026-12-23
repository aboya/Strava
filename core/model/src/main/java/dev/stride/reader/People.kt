package dev.stride.reader

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val numericId = Regex("[0-9]{1,20}")


// `following` is known only from kudos and reaction lists. Comment authors omit it.
data class Person(
    val id: String, val name: String, val avatar: String?, val location: String = "",
    val following: Boolean? = null, val private: Boolean = false
) {
    init { require(id.matches(numericId)) }

    val url get() = "$ORIGIN/athletes/$id"

    companion object {
        fun parse(element: JsonElement?): Person? {
            val data = element.asObj ?: return null
            val id = data.text("id").takeIf { it.matches(numericId) } ?: return null
            val name = data.text("name").ifBlank { data.text("athlete_name") }.ifBlank { return null }
            return Person(id, name, data.text("avatar_url").ifBlank { null }, data.text("location"),
                data.text("is_following").takeIf { it.isNotEmpty() }?.let { it == "true" },
                data.text("is_private") == "true")
        }
    }
}

// Observed in flows_comments_feed_likes_photos: GET /feed/activity/{id}/kudos returns
// {"athletes":[...]} and GET /comments/{id}/reactions returns {"athletes":[...],"reaction_count":n}.
sealed interface LikeSource {
    val path: String

    data class Activity(val id: String) : LikeSource {
        init { require(id.matches(numericId)) }
        override val path get() = "/feed/activity/$id/kudos"
    }

    data class Reply(val id: String) : LikeSource {
        init { require(id.matches(numericId)) }
        override val path get() = "/comments/$id/reactions"
    }
}

fun parseLikers(body: String): List<Person> =
    JsonParser.parseString(body).asJsonObject.array("athletes")
        ?.mapNotNull { Person.parse(it) }?.distinctBy { it.id }.orEmpty()

internal data class RichText(val text: String, val mentions: List<IntRange> = emptyList())

// The feed sends mentions as <a class="mention"> inside the string. Responses to new
// comments send an array of parts; the dumps show only "raw_token" parts.
internal fun commentText(message: JsonElement): RichText {
    val text = StringBuilder()
    val mentions = mutableListOf<IntRange>()
    fun add(part: String, mention: Boolean) {
        if (part.isEmpty()) return
        if (mention) mentions += text.length until text.length + part.length
        text.append(part)
    }
    if (message.isJsonArray) {
        for (item in message.asJsonArray) {
            val data = item.asObj
            // Not text(): spaces at the edges separate the parts.
            val part = data?.get("text")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            add(part, data.text("type").contains("mention"))
        }
    } else if (message.isJsonPrimitive) {
        fun walk(node: org.jsoup.nodes.Node) {
            when {
                node is TextNode -> add(node.wholeText, false)
                node is Element && node.tagName() == "br" -> add("\n", false)
                node is Element && node.tagName() == "a" && node.hasClass("mention") -> add(node.text(), true)
                else -> node.childNodes().forEach(::walk)
            }
        }
        walk(Jsoup.parseBodyFragment(message.asString).body())
    }
    val trimmed = text.toString().trimEnd()
    return RichText(trimmed, mentions.filter { it.last < trimmed.length })
}

internal fun commentTime(raw: String): Instant? {
    val value = if (raw.contains('<')) Jsoup.parseBodyFragment(raw).selectFirst("time[datetime]")?.attr("datetime")
        else raw
    return value?.let { runCatching { Instant.parse(it) }.getOrNull() }
}

fun quantity(n: Long, one: String, few: String, many: String): String {
    val tail = (n % 100).toInt()
    val word = when {
        tail % 10 == 1 && tail != 11 -> one
        tail % 10 in 2..4 && tail !in 12..14 -> few
        else -> many
    }
    return "$n $word"
}

fun ago(time: Instant, now: Instant = Instant.now()): String {
    val seconds = Duration.between(time, now).seconds.coerceAtLeast(0)
    return when {
        seconds < 60 -> localized(ModelText.JUST_NOW)
        seconds < 3600 -> quantity(seconds / 60, localized(ModelText.MINUTE_ONE), localized(ModelText.MINUTE_FEW), localized(ModelText.MINUTE_MANY)) + localized(ModelText.AGO)
        seconds < 86400 -> quantity(seconds / 3600, localized(ModelText.HOUR_ONE), localized(ModelText.HOUR_FEW), localized(ModelText.HOUR_MANY)) + localized(ModelText.AGO)
        seconds < 7 * 86400 -> quantity(seconds / 86400, localized(ModelText.DAY_ONE), localized(ModelText.DAY_FEW), localized(ModelText.DAY_MANY)) + localized(ModelText.AGO)
        else -> DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru"))
            .withZone(ZoneId.systemDefault()).format(time)
    }
}

sealed interface FollowStatus {
    // The relationship to delete when the follow or the request is withdrawn.
    val followId: String? get() = null
    data object NotFollowing : FollowStatus
    data class Following(override val followId: String?) : FollowStatus
    data class Requested(override val followId: String?) : FollowStatus
}

data class AthletePage(
    val name: String? = null, val avatar: String? = null, val location: String? = null,
    val bio: String? = null, val followers: Int? = null, val following: Int? = null,
    val follow: FollowStatus? = null, val requiresApproval: Boolean = false
) {
    val empty get() = name == null && avatar == null && location == null && bio == null &&
        followers == null && following == null && follow == null
}

fun parseAthletePage(html: String, id: String): AthletePage {
    return parseAthletePage(Jsoup.parse(html), id)
}

fun parseAthletePage(page: Element, id: String): AthletePage {
    require(id.matches(numericId))
    fun meta(property: String) = page.selectFirst("meta[property=$property][content]")?.attr("content")
        ?.trim()?.ifBlank { null }
    fun count(type: String) = page.select("a[href*=/athletes/$id/follows?type=$type]").firstNotNullOfOrNull {
        Regex("""\d[\d,.\s]*""").find(it.text())?.value?.filter(Char::isDigit)?.toIntOrNull()
    }
    val heading = page.selectFirst(".profile-heading")
    val action = heading?.selectFirst(".follow-action") ?: page.selectFirst(".follow-action")
    val button = action?.selectFirst("button[data-state], button.follow, button.unfollow, button[data-follow]")
    val state = button?.attr("data-state")?.trim().orEmpty()
    val followId = button?.attr("data-follow")?.trim()?.takeIf { it.matches(numericId) }
    val requiresApproval = action?.attr("data-requires-approval") == "true" || state == "follow_with_approval"
    val follow = if (button == null) null else when {
        state.startsWith("unfollow") || button.hasClass("unfollow") -> FollowStatus.Following(followId)
        state == "cancel" || state == "pending" || state == "requested" -> FollowStatus.Requested(followId)
        state.startsWith("follow") || button.hasClass("follow") -> FollowStatus.NotFollowing
        else -> null
    }
    return AthletePage(
        name = heading?.selectFirst(".athlete-name")?.text()?.ifBlank { null }
            ?: meta("og:title")?.substringBefore(" | ")?.ifBlank { null },
        avatar = heading?.selectFirst("[data-react-class=AvatarWrapper]")?.reactProps().text("src").ifBlank { null }
            ?: meta("og:image")?.takeIf { it.contains("/athletes/$id/") },
        location = heading?.selectFirst(".location")?.text()?.ifBlank { null },
        bio = heading?.selectFirst(".description-content")?.text()?.ifBlank { null },
        followers = count("followers"),
        following = count("following"),
        follow = follow,
        requiresApproval = requiresApproval
    )
}

val demoPeople = listOf(
    Person("1", "Максим Соколов", null, "Москва", following = true),
    Person("2", "Ира Ким", null, "Санкт-Петербург", following = true),
    Person("3", "Анна Орлова", null, "Казань", following = false)
)
