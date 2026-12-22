package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal interface ChallengeRequests {
    suspend fun context(challenge: GalleryChallenge): ChallengeContext
    suspend fun leaderboard(challenge: GalleryChallenge, filter: LeaderboardFilter, gender: GenderFilter,
                            clubId: String?, countryIso3: String?, after: LeaderboardEntry?): ChallengeLeaderboardPage
}

// The next page continues after the last athlete. An empty page ends the list even when the site says more.
internal fun mergeBoard(loaded: ChallengeLeaderboardPage, more: ChallengeLeaderboardPage): ChallengeLeaderboardPage {
    val seen = loaded.entries.mapTo(HashSet()) { it.athleteId }
    val added = more.entries.filter { it.athleteId !in seen }
    return loaded.copy(entries = loaded.entries + added, hasMore = more.hasMore && added.isNotEmpty())
}

private val noClubs = ChallengeLeaderboardPage(true, "", 0, null, emptyList(), false)

/** The leaderboard of one challenge with its filters, for the screen and the challenge probe. */
internal class ChallengeBoardState(
    val challenge: GalleryChallenge,
    private val countries: List<ChallengeCountry> = ChallengeParser.allCountries(),
    private val api: ChallengeRequests = ChallengeApi
) {
    var filter by mutableStateOf(LeaderboardFilter.OVERALL)
    var gender by mutableStateOf(GenderFilter.ALL)
    var club by mutableStateOf<ChallengeClub?>(null)
    var country by mutableStateOf<ChallengeCountry?>(null)
    // Clubs of the viewer and their country. Without it the overall and following boards still work.
    val context = Section<ChallengeContext>()

    // Changing any of these asks the first page again.
    val key get() = listOf(filter, gender, club?.id, country?.iso3)

    val board = Pager<LeaderboardEntry, ChallengeLeaderboardPage>(
        first = { firstPage() },
        next = { after -> api.leaderboard(challenge, filter, gender, club?.id, country?.iso3, after) },
        cursor = { page -> page.entries.lastOrNull()?.takeIf { page.hasMore } },
        merge = ::mergeBoard
    )

    val noClubsJoined get() = filter == LeaderboardFilter.CLUB && context.value?.clubs?.isEmpty() == true

    private fun apply(loaded: ChallengeContext) {
        context.value = loaded
        if (club == null) club = loaded.clubs.firstOrNull()
        if (country == null) country = loaded.countryIso3?.let { iso ->
            countries.firstOrNull { it.iso3 == iso } ?: ChallengeCountry(iso, loaded.countryName ?: iso)
        }
    }

    suspend fun loadContext(expired: () -> Unit) {
        if (context.value != null) return
        context.load(expired) { api.context(challenge) }
        context.value?.let(::apply)
    }

    // Club and country boards need the context first. A failure there is the failure of the board.
    private suspend fun firstPage(): ChallengeLeaderboardPage {
        val needsContext = filter == LeaderboardFilter.CLUB && club == null || filter == LeaderboardFilter.COUNTRY && country == null
        if (needsContext && context.value == null) apply(api.context(challenge))
        if (filter == LeaderboardFilter.CLUB && club == null) return noClubs
        if (filter == LeaderboardFilter.COUNTRY && country == null) country = countries.firstOrNull()
        return api.leaderboard(challenge, filter, gender, club?.id, country?.iso3, null)
    }

    suspend fun load(expired: () -> Unit) {
        board.section.value = null
        board.refresh(expired)
    }
}
