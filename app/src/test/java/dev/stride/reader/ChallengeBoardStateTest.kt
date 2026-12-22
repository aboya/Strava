package dev.stride.reader

import dev.stride.reader.challenge.ChallengeBoardState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChallengeBoardStateTest {
    private val challenge = GalleryChallenge(5, "", "", "", "", "", false)
    private val countries = listOf(ChallengeCountry("AAA", "A-land"), ChallengeCountry("BBB", "B-land"))

    private fun entry(id: String, place: Int) = LeaderboardEntry(place, place, id, "", "", "", "", 0.0, "", 0f, false)

    private fun page(vararg ids: String, more: Boolean) =
        ChallengeLeaderboardPage(true, "", 100, null, ids.mapIndexed { i, id -> entry(id, i + 1) }, more)

    internal class FakeBoard(
        var context: ChallengeContext? = ChallengeContext(emptyList(), null, null),
        val pages: (LeaderboardFilter, String?, String?, LeaderboardEntry?) -> ChallengeLeaderboardPage
    ) : ChallengeRequests {
        val calls = mutableListOf<String>()
        override suspend fun context(challenge: GalleryChallenge): ChallengeContext {
            calls += "context"
            return context ?: throw HttpFailure(503)
        }
        override suspend fun leaderboard(challenge: GalleryChallenge, filter: LeaderboardFilter, gender: GenderFilter,
                                         clubId: String?, countryIso3: String?, after: LeaderboardEntry?): ChallengeLeaderboardPage {
            calls += "board $filter $gender $clubId $countryIso3 ${after?.athleteId}"
            return pages(filter, clubId, countryIso3, after)
        }
    }

    @Test fun continuationSkipsRepeatsAndEndsOnAnEmptyAddition() = runBlocking {
        val api = FakeBoard { _, _, _, after ->
            when (after?.athleteId) {
                null -> page("1", "2", more = true)
                "2" -> page("2", "3", more = true)
                else -> page("3", more = true)
            }
        }
        val board = ChallengeBoardState(challenge, countries, api)
        board.load()
        board.board.more()
        assertEquals(listOf("1", "2", "3"), board.board.page?.entries?.map { it.athleteId })
        assertTrue(board.board.hasMore)
        board.board.more()
        assertFalse(board.board.hasMore)
        assertEquals("board OVERALL ALL null null 2", api.calls[1])
    }

    @Test fun clubBoardWithoutClubsIsEmptyWithoutARequest() = runBlocking {
        val api = FakeBoard { _, _, _, _ -> error("no request expected") }
        val board = ChallengeBoardState(challenge, countries, api)
        board.filter = LeaderboardFilter.CLUB
        board.load()
        assertEquals(emptyList<LeaderboardEntry>(), board.board.page?.entries)
        assertTrue(board.noClubsJoined)
        assertEquals(listOf("context"), api.calls)
    }

    @Test fun contextFailureIsTheFailureOfTheClubBoard() = runBlocking {
        val board = ChallengeBoardState(challenge, countries, FakeBoard(context = null) { _, _, _, _ -> page(more = false) })
        board.loadContext()
        assertEquals(503, board.context.failure?.status)
        board.filter = LeaderboardFilter.CLUB
        board.load()
        assertNull(board.board.page)
        assertEquals("HTTP 503", board.board.section.failure?.message)
    }

    @Test fun contextChoosesTheFirstClubAndTheViewerCountry() = runBlocking {
        val api = FakeBoard(ChallengeContext(listOf(ChallengeClub("7", "C")), "BBB", null)) { _, _, _, _ -> page("1", more = false) }
        val board = ChallengeBoardState(challenge, countries, api)
        board.loadContext()
        assertEquals("7", board.club?.id)
        assertEquals("B-land", board.country?.name)
        board.filter = LeaderboardFilter.COUNTRY
        board.load()
        assertEquals("board COUNTRY ALL 7 BBB null", api.calls.last())
    }

    @Test fun countryBoardFallsBackToTheFirstCountry() = runBlocking {
        val api = FakeBoard { _, _, _, _ -> page(more = false) }
        val board = ChallengeBoardState(challenge, countries, api)
        board.filter = LeaderboardFilter.COUNTRY
        board.load()
        assertEquals("AAA", board.country?.iso3)
        assertEquals("board COUNTRY ALL null AAA null", api.calls.last())
    }
}
