package dev.stride.reader

import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

internal data class FeedNotification(
    val title: String, val text: String, val date: String, val unread: Boolean,
    val category: String, val icon: String?, val activityId: String?, val athlete: Person?,
    val opensComments: Boolean = false
) {
    fun avatarProfile(ownerId: String?): Person? = athlete?.takeIf { ownerId != null && it.id != ownerId }
}

// Notification photos use /pictures/2/{athleteId}/… . Type 6 is a challenge badge.
private val avatarPath = Regex("""/pictures/(?:2|athletes)/([1-9][0-9]{0,19})/.+""")

private fun avatarId(icon: String?): String? {
    val url = icon?.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.port != 443 || url.host !in setOf("phoots.strava.com", "dgalywyr863hv.cloudfront.net")) return null
    return avatarPath.matchEntire(url.encodedPath)?.groupValues?.get(1)
}

private val activityLink = Regex("""/activities/([0-9]{1,20})/?""")
private val commentCategories = setOf("comment-created", "comment-mentioned", "reaction-received")
private val englishDate = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
private val englishTime = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val localDate = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.forLanguageTag("ru"))

// display_date is already in the athlete's time zone.
private fun notificationDate(value: String): String {
    val parts = value.split(" at ", limit = 2)
    if (parts.size != 2) return value
    return try {
        val day = when (parts[0]) {
            "Today" -> "Сегодня"
            "Yesterday" -> "Вчера"
            else -> LocalDate.parse(parts[0], englishDate).format(localDate)
        }
        "$day · " + LocalTime.parse(parts[1], englishTime)
    } catch (_: DateTimeParseException) {
        value
    }
}

// The web notification list is a single array, with HTML fragments in the message.
internal fun parseNotifications(body: String): List<FeedNotification> {
    val rows = JsonParser.parseString(body).asJsonArray
    val items = rows.mapNotNull { element ->
        val row = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        fun field(key: String) = row[key]?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        val title = Jsoup.parseBodyFragment(field("title")).text()
        val message = Jsoup.parseBodyFragment(field("text"))
        val text = message.text()
        if (title.isBlank() && text.isBlank()) return@mapNotNull null
        val rawLink = field("actionable_link").removePrefix(ORIGIN)
        val path = rawLink.substringBefore('?').substringBefore('#')
        val fragment = rawLink.substringAfter('#', "").takeIf { it.isNotEmpty() }
        val category = field("category")
        val icon = field("icon").ifBlank { null }
        val athlete = avatarId(icon)?.let { id ->
            val name = when (category) {
                "gave-kudos", "comment-created", "comment-mentioned", "reaction-received" -> message.selectFirst("strong")?.text()
                else -> null
            }
            Person(id, name.orEmpty().ifBlank { "Спортсмен" }, icon)
        }
        val activityId = activityLink.matchEntire(path)?.groupValues?.get(1)
        val opensComments = activityId != null && (fragment == "comments" || category in commentCategories)
        FeedNotification(title, text, notificationDate(field("display_date")), field("read") == "false",
            category, icon, activityId, athlete, opensComments)
    }
    require(rows.size() == 0 || items.isNotEmpty())
    return items
}
