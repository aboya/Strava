package dev.stride.reader

import dev.stride.reader.club.ClubsState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClubsStateTest {
    private fun club(id: String, joined: Boolean = false) = ClubSummary(id, "", "Club $id", null, canJoin = !joined, joined = joined)

    private class FakeClubs(val athlete: String? = "9") : ClubsRequests {
        val calls = mutableListOf<String>()
        var joinFails = false
        override suspend fun myClubs() = listOf(ClubSummary("1", "", "", null, joined = true)).also { calls += "mine" }
        override suspend fun search(text: String, countryQuery: String, sport: ClubSport, page: Int): ClubSearchPage {
            calls += "search $text $countryQuery ${sport.code} $page"
            return if (page == 1) ClubSearchPage(listOf(ClubSummary("2", "", "", null, canJoin = true), ClubSummary("3", "", "", null)), 2)
            else ClubSearchPage(listOf(ClubSummary("3", "", "", null), ClubSummary("4", "", "", null)), null)
        }
        override suspend fun join(clubId: ClubId) {
            calls += "join $clubId"
            if (joinFails) throw HttpFailure(422)
        }
        override suspend fun leave(clubId: ClubId, athleteId: AthleteId) {
            calls += "leave $clubId $athleteId"
        }
        override suspend fun detail(clubPath: String, fallbackId: String) =
            ClubDetail(fallbackId, "", "", null, null, "", "", "", "", "", true, false, athlete)
    }

    @Test fun searchKeepsItsQueryWhileTheFieldsChange() = runBlocking {
        val api = FakeClubs()
        val clubs = ClubsState({ null }, api)
        clubs.text = "run"
        clubs.sport = ClubSport.entries.last()
        clubs.search()
        clubs.text = "typing"
        clubs.results.refresh()
        clubs.results.more()
        assertEquals(listOf("2", "3", "4"), clubs.results.page?.clubs?.map { it.id })
        assertTrue(api.calls.all { !it.contains("typing") })
        assertEquals(2, api.calls.count { it.startsWith("search run") })
    }

    @Test fun joinMarksTheResultAndAsksMyClubsAgain() = runBlocking {
        val clubs = ClubsState({ null }, FakeClubs())
        clubs.search()
        clubs.results.refresh()
        clubs.loadMine()
        val version = clubs.mine.version
        assertEquals("Вы вступили в клуб", clubs.join(club("2")))
        assertEquals(true, clubs.results.page?.clubs?.first()?.joined)
        assertNull(clubs.mine.value)
        assertEquals(version + 1, clubs.mine.version)
        assertNull(clubs.pending)
    }

    @Test fun failedJoinSaysWhy() = runBlocking {
        val clubs = ClubsState({ null }, FakeClubs().apply { joinFails = true })
        assertEquals("Не удалось вступить в клуб (HTTP 422)", clubs.join(club("2")))
    }

    @Test fun leaveFindsTheProfileOrSaysItIsUnknown() = runBlocking {
        val api = FakeClubs()
        val clubs = ClubsState({ null }, api)
        clubs.loadMine()
        assertEquals("Вы покинули клуб", clubs.leave(club("1", joined = true)))
        assertEquals("leave 1 9", api.calls.last())
        assertEquals(emptyList<ClubSummary>(), clubs.mine.value)

        val unknown = ClubsState({ null }, FakeClubs(athlete = null))
        assertEquals("Не определён ID профиля", unknown.leave(club("1", joined = true)))
        val owner = FakeClubs(athlete = null)
        assertEquals("Вы покинули клуб", ClubsState({ "5" }, owner).leave(club("1")))
        assertEquals("leave 1 5", owner.calls.last())
    }
}
