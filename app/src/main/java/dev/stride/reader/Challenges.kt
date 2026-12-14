package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser

internal enum class ChallengeSport(val label: String, val code: String) {
    ALL("Все", ""), RUN("Бег", "sport_run"), RIDE("Вело", "sport_ride"),
    SWIM("Плавание", "sport_swim"), WALK("Ходьба", "sport_walk"),
    HIKE("Походы", "sport_hike"), WORKOUT("Тренировки", "sport_workout");

    val url get() = "$ORIGIN/frontend/challenges" + if (this == ALL) "" else "?filters%5B%5D=$code"
}

internal data class GalleryChallenge(val id: Long, val name: String, val image: String, val goal: String,
                              val dates: String, val reward: String, val joined: Boolean) {
    val actionUrl get() = "$ORIGIN/frontend/challenges/$id/" + if (joined) "leave" else "join"

    companion object {
        fun parse(body: String): List<GalleryChallenge> {
            val root = JsonParser.parseString(body).asJsonObject
            if (root["loggedIn"]?.asBoolean == false) throw LoginRequired()
            require(root["challenges"]?.isJsonArray == true || root["gallerySections"]?.isJsonObject == true)
            fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            val cards = buildList {
                root["promotedChallenge"]?.takeIf { it.isJsonObject }?.let { add(it) }
                root.getAsJsonArray("challenges")?.let { addAll(it) }
                root.getAsJsonObject("gallerySections")?.entrySet()?.forEach { (_, section) ->
                    if (section.isJsonObject) section.asJsonObject.getAsJsonArray("challenges")?.let { addAll(it) }
                }
            }
            return cards.mapNotNull { entry ->
                val card = entry.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val id = card.text("id").toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val joined = card.text("joined").toBooleanStrictOrNull() ?: return@mapNotNull null
                fun detail(key: String) = card.getAsJsonObject("summaryBulletEntries")
                    ?.getAsJsonObject(key)?.text("title").orEmpty()
                GalleryChallenge(id, card.text("name"), card.text("logoUrl").ifBlank { card.text("coverImageUrl") },
                    detail("goalDescription"), detail("duration"), detail("rewardDescription"), joined)
            }.distinctBy { it.id }
        }
    }
}
