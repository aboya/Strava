package dev.stride.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object ChallengeApi : ChallengeRequests {
    private suspend fun gallery(url: String, post: Boolean = false): String = Csrf.withActions { form ->
        StravaClient.request(url) {
            form.read(this)
            desktop().from("$ORIGIN/challenges", origin = post)
            if (post) postEmpty()
        }
    }

    suspend fun challenges(sport: ChallengeSport): List<GalleryChallenge> {
        val body = gallery(sport.url)
        return withContext(Dispatchers.Default) { GalleryChallenge.parse(body) }
    }

    suspend fun toggle(card: GalleryChallenge) {
        check(gallery(card.actionUrl, post = true).isBlank())
    }

    override suspend fun context(challenge: GalleryChallenge): ChallengeContext {
        val html = StravaClient.request(challenge.url) { desktop().from("$ORIGIN/challenges") }
        return withContext(Dispatchers.Default) { ChallengeParser.parseContext(html) }
    }

    override suspend fun leaderboard(
        challenge: GalleryChallenge,
        filter: LeaderboardFilter,
        gender: GenderFilter,
        clubId: String?,
        countryIso3: String?,
        after: LeaderboardEntry?
    ): ChallengeLeaderboardPage {
        val base = "$ORIGIN/frontend/challenges/${challenge.id}/leaderboard"
        val query = buildString {
            when (filter) {
                LeaderboardFilter.OVERALL -> append("?category=gender&sub_category=${gender.subCategory}")
                LeaderboardFilter.FOLLOWING -> append("?category=following")
                LeaderboardFilter.CLUB -> append("?category=club&sub_category=${requireNotNull(clubId)}")
                LeaderboardFilter.COUNTRY -> append("?category=country&sub_category=${requireNotNull(countryIso3)}")
            }
            append("&limit=20")
            if (after != null) {
                append("&after_athlete_id=${after.athleteId}&after_rank=${after.place}&after_value=${after.value}")
            }
        }
        val body = Csrf.withActions { form ->
            StravaClient.request(base + query) {
                form.read(this)
                desktop().from(challenge.url).xhr()
            }
        }
        return withContext(Dispatchers.Default) { ChallengeParser.parseLeaderboard(body) }
    }
}
