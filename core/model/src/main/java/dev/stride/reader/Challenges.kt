package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import java.util.Locale

enum class ChallengeSport(private val labelText: ModelText, val code: String) {
    ALL(ModelText.ALL, ""), RUN(ModelText.RUN, "sport_run"), RIDE(ModelText.CYCLING_SHORT, "sport_ride"),
    SWIM(ModelText.SWIM, "sport_swim"), WALK(ModelText.WALK, "sport_walk"),
    HIKE(ModelText.HIKES, "sport_hike"), WORKOUT(ModelText.WORKOUTS, "sport_workout");

    val label get() = localized(labelText)

    val url get() = "$ORIGIN/frontend/challenges" + if (this == ALL) "" else "?filters%5B%5D=$code"
}

enum class LeaderboardFilter { OVERALL, FOLLOWING, CLUB, COUNTRY }

enum class GenderFilter(val subCategory: String, private val labelText: ModelText) {
    ALL("overall", ModelText.ALL),
    MEN("men", ModelText.MEN),
    WOMEN("women", ModelText.WOMEN);

    val label get() = localized(labelText)

    fun next(): GenderFilter = entries[(ordinal + 1) % entries.size]
}

data class ChallengeClub(val id: String, val name: String)

data class ChallengeCountry(val iso3: String, val name: String)

data class ChallengeContext(
    val clubs: List<ChallengeClub>,
    val countryIso3: String?,
    val countryName: String?
)

data class LeaderboardEntry(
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

data class ChallengeLeaderboardPage(
    val showLeaderboard: Boolean,
    val dimension: String,
    val size: Int,
    val viewerPlace: Int?,
    val entries: List<LeaderboardEntry>,
    val hasMore: Boolean
)

data class GalleryChallenge(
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
            val cards = buildList {
                root["promotedChallenge"]?.takeIf { it.isJsonObject }?.let { add(it) }
                root.array("challenges")?.let { addAll(it) }
                root.obj("gallerySections")?.entrySet()?.forEach { (_, section) ->
                    if (section.isJsonObject) section.asJsonObject.array("challenges")?.let { addAll(it) }
                }
            }
            return cards.mapNotNull { entry ->
                val card = entry.asObj ?: return@mapNotNull null
                val id = card.text("id").toLongOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                val joined = card.text("joined").toBooleanStrictOrNull() ?: return@mapNotNull null
                fun detail(key: String) = card.obj("summaryBulletEntries")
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

object ChallengeParser {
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
        val athlete = Jsoup.parse(html).select("[data-react-props]")
            .firstNotNullOfOrNull { it.reactProps().obj("currentAthlete") }
            ?: return ChallengeContext(emptyList(), null, null)
        val clubs = athlete.obj("clubs")?.entrySet()?.map { (id, nameEl) ->
            ChallengeClub(id, nameEl.asText.orEmpty())
        }?.filter { it.id.isNotBlank() && it.name.isNotBlank() }.orEmpty()
        val countryName = athlete.text("country").ifBlank { null }
        val iso3 = countryName?.let(::countryIso3)
        return ChallengeContext(clubs, iso3, countryName)
    }

    private fun parseEntry(obj: JsonObject, viewerId: String?): LeaderboardEntry? {
        val athlete = obj.obj("athlete") ?: return null
        val athleteId = athlete.text("idStr").ifBlank { athlete.text("id") }
        if (athleteId.isBlank()) return null
        val place = obj.int("place") ?: obj.int("overallRank") ?: return null
        val overallRank = obj.int("overallRank") ?: place
        return LeaderboardEntry(
            place = place,
            overallRank = overallRank,
            athleteId = athleteId,
            name = athlete.text("name"),
            avatar = athlete.text("profile"),
            location = athlete.text("location"),
            dimensionValue = obj.text("dimensionValue"),
            value = obj.number("value") ?: 0.0,
            progressPercentage = obj.text("progressPercentage"),
            progressFraction = (obj.number("progressFraction") ?: 0.0).toFloat().coerceIn(0f, 1f),
            isCurrentAthlete = viewerId != null && viewerId == athleteId
        )
    }

    fun parseLeaderboard(body: String, pageSize: Int = 20): ChallengeLeaderboardPage {
        val root = JsonParser.parseString(body).asJsonObject
        val show = root.flag("showLeaderboard") ?: true
        val dimension = root.text("dimension")
        val size = root.int("size") ?: 0
        val viewerObj = root.obj("viewingAthletePublicEntry")
        val viewerId = viewerObj.obj("athlete")?.let {
            it.text("idStr").ifBlank { it.text("id") }
        }?.takeIf { it.isNotBlank() }
        val viewerPlace = viewerObj?.int("place") ?: viewerObj?.int("overallRank")
        val entries = root.array("entries")?.mapNotNull { el ->
            el.asObj?.let { parseEntry(it, viewerId) }
        }.orEmpty()
        val lastPlace = entries.lastOrNull()?.place ?: 0
        val hasMore = entries.size >= pageSize && (size <= 0 || lastPlace < size)
        return ChallengeLeaderboardPage(show, dimension, size, viewerPlace, entries, hasMore)
    }
}
