package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

internal enum class ChallengeSport(val label: String, val code: String) {
    ALL("Все", ""), RUN("Бег", "sport_run"), RIDE("Вело", "sport_ride"),
    SWIM("Плавание", "sport_swim"), WALK("Ходьба", "sport_walk"),
    HIKE("Походы", "sport_hike"), WORKOUT("Тренировки", "sport_workout");

    val url get() = "$ORIGIN/frontend/challenges" + if (this == ALL) "" else "?filters%5B%5D=$code"
}

internal enum class LeaderboardFilter { OVERALL, FOLLOWING, CLUB, COUNTRY }

internal enum class GenderFilter(val subCategory: String, val label: String) {
    ALL("overall", "Все"),
    MEN("men", "Мужчины"),
    WOMEN("women", "Женщины");

    fun next(): GenderFilter = entries[(ordinal + 1) % entries.size]
}

internal data class ChallengeClub(val id: String, val name: String)

internal data class ChallengeCountry(val iso3: String, val name: String)

internal data class ChallengeContext(
    val clubs: List<ChallengeClub>,
    val countryIso3: String?,
    val countryName: String?
)

internal data class LeaderboardEntry(
    val place: Int,
    val overallRank: Int,
    val athleteId: String,
    val name: String,
    val avatar: String,
    val location: String,
    val dimensionValue: String,
    val value: Double,
    val progressPercentage: String,
    val progressFraction: Float,
    val isCurrentAthlete: Boolean
)

internal data class ChallengeLeaderboardPage(
    val showLeaderboard: Boolean,
    val dimension: String,
    val size: Int,
    val viewerPlace: Int?,
    val entries: List<LeaderboardEntry>,
    val hasMore: Boolean
)

internal data class GalleryChallenge(
    val id: Long,
    val name: String,
    val image: String,
    val goal: String,
    val dates: String,
    val reward: String,
    val joined: Boolean,
    val url: String = "$ORIGIN/challenges/$id"
) {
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
                val rawUrl = card.text("url")
                val url = when {
                    rawUrl.startsWith("http") -> rawUrl
                    rawUrl.startsWith("/") -> "$ORIGIN$rawUrl"
                    else -> "$ORIGIN/challenges/$id"
                }
                GalleryChallenge(id, card.text("name"), card.text("logoUrl").ifBlank { card.text("coverImageUrl") },
                    detail("goalDescription"), detail("duration"), detail("rewardDescription"), joined, url)
            }.distinctBy { it.id }
        }
    }
}

internal object ChallengeParser {
    private fun JsonObject.str(key: String): String =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    private fun JsonObject.intOrNull(key: String): Int? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()

    private fun JsonObject.doubleOrNull(key: String): Double? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull()

    fun allCountries(): List<ChallengeCountry> {
        val ru = Locale("ru")
        return Locale.getISOCountries().mapNotNull { iso2 ->
            val loc = Locale("", iso2)
            val iso3 = runCatching { loc.isO3Country }.getOrNull()?.takeIf { it.length == 3 } ?: return@mapNotNull null
            val display = loc.getDisplayCountry(ru).ifBlank { loc.getDisplayCountry(Locale.ENGLISH) }
            ChallengeCountry(iso3, display)
        }.distinctBy { it.iso3 }.sortedBy { it.name }
    }

    fun countryIso3(englishOrLocalName: String): String? {
        val target = englishOrLocalName.trim()
        if (target.isEmpty()) return null
        val ru = Locale("ru")
        for (iso2 in Locale.getISOCountries()) {
            val loc = Locale("", iso2)
            if (loc.getDisplayCountry(Locale.ENGLISH).equals(target, ignoreCase = true) ||
                loc.getDisplayCountry(ru).equals(target, ignoreCase = true) ||
                iso2.equals(target, ignoreCase = true)
            ) {
                return runCatching { loc.isO3Country }.getOrNull()?.takeIf { it.length == 3 }
            }
        }
        return when (target.lowercase(Locale.ENGLISH)) {
            "russia", "russian federation" -> "RUS"
            "united states", "usa" -> "USA"
            "united kingdom", "uk", "great britain" -> "GBR"
            "czech republic", "czechia" -> "CZE"
            "south korea", "korea" -> "KOR"
            else -> null
        }
    }

    fun parseContext(html: String): ChallengeContext {
        val match = Regex("""data-react-props=(["'])(.*?)\1""").findAll(html)
            .firstOrNull { it.groupValues[2].contains("currentAthlete") }
            ?: return ChallengeContext(emptyList(), null, null)
        val unescaped = org.jsoup.parser.Parser.unescapeEntities(match.groupValues[2], false)
        val root = JsonParser.parseString(unescaped).asJsonObject
        val athlete = root.getAsJsonObject("currentAthlete")
            ?: return ChallengeContext(emptyList(), null, null)
        val clubs = athlete.getAsJsonObject("clubs")?.entrySet()?.map { (id, nameEl) ->
            ChallengeClub(id, nameEl.takeIf { it.isJsonPrimitive }?.asString.orEmpty())
        }?.filter { it.id.isNotBlank() && it.name.isNotBlank() }.orEmpty()
        val countryName = athlete.str("country").ifBlank { null }
        val iso3 = countryName?.let(::countryIso3)
        return ChallengeContext(clubs, iso3, countryName)
    }

    private fun parseEntry(obj: JsonObject, viewerId: String?): LeaderboardEntry? {
        val athlete = obj.getAsJsonObject("athlete") ?: return null
        val athleteId = athlete.str("idStr").ifBlank { athlete.str("id") }
        if (athleteId.isBlank()) return null
        val place = obj.intOrNull("place") ?: obj.intOrNull("overallRank") ?: return null
        val overallRank = obj.intOrNull("overallRank") ?: place
        return LeaderboardEntry(
            place = place,
            overallRank = overallRank,
            athleteId = athleteId,
            name = athlete.str("name"),
            avatar = athlete.str("profile"),
            location = athlete.str("location"),
            dimensionValue = obj.str("dimensionValue"),
            value = obj.doubleOrNull("value") ?: 0.0,
            progressPercentage = obj.str("progressPercentage"),
            progressFraction = (obj.doubleOrNull("progressFraction") ?: 0.0).toFloat().coerceIn(0f, 1f),
            isCurrentAthlete = viewerId != null && viewerId == athleteId
        )
    }

    fun parseLeaderboard(body: String, pageSize: Int = 20): ChallengeLeaderboardPage {
        val root = JsonParser.parseString(body).asJsonObject
        val show = root["showLeaderboard"]?.takeIf { it.isJsonPrimitive }?.asBoolean ?: true
        val dimension = root.str("dimension")
        val size = root.intOrNull("size") ?: 0
        val viewerObj = root["viewingAthletePublicEntry"]?.takeIf { it.isJsonObject }?.asJsonObject
        val viewerId = viewerObj?.getAsJsonObject("athlete")?.let {
            it.str("idStr").ifBlank { it.str("id") }
        }?.takeIf { it.isNotBlank() }
        val viewerPlace = viewerObj?.intOrNull("place") ?: viewerObj?.intOrNull("overallRank")
        val entries = root.getAsJsonArray("entries")?.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let { parseEntry(it, viewerId) }
        }.orEmpty()
        val lastPlace = entries.lastOrNull()?.place ?: 0
        val hasMore = entries.size >= pageSize && (size <= 0 || lastPlace < size)
        return ChallengeLeaderboardPage(show, dimension, size, viewerPlace, entries, hasMore)
    }
}
