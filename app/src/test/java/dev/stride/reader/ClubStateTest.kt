package dev.stride.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClubStateTest {
    private fun entry(id: String, meters: Double, name: String) =
        ClubLeaderboardEntry(1, id, name, null, meters, 0.0, null, 0.0, 1, 60, 3.0)

    internal open class FakeClub : ClubRequests {
        val calls = mutableListOf<String>()
        var adminFails = false
        var leaderboardFails = false
        var secondPostsFail = false
        override suspend fun detail(clubPath: String, fallbackId: String) = ClubDetail("77", clubPath, "Club", null, null,
            "", "Run", "", "", "", true, false, "9").also { calls += "detail $clubPath" }
        override suspend fun adminStatus(clubId: String): Boolean {
            calls += "admin $clubId"
            if (adminFails) throw HttpFailure(500)
            return true
        }
        override suspend fun leaderboard(clubId: String, lastWeek: Boolean, sortBy: String?, perPage: Int?): List<ClubLeaderboardEntry> {
            calls += "leaderboard $clubId $lastWeek"
            if (leaderboardFails) throw MarkupError("club.leaderboard", "JsonSyntaxException")
            return emptyList()
        }
        override suspend fun recentActivities(clubId: String, cursor: Cursor?) = Feed(emptyList())
        override suspend fun posts(clubId: String, cursor: Cursor?, athleteId: String?): ClubPostsPage {
            calls += "posts $clubId ${cursor?.before} $athleteId"
            return when (cursor) {
                null -> ClubPostsPage(listOf(ClubPostTestData.a, ClubPostTestData.b), Cursor("9", 50, null))
                else -> if (secondPostsFail) throw java.net.SocketTimeoutException()
                    else ClubPostsPage(listOf(ClubPostTestData.b, ClubPostTestData.c), null)
            }
        }
        override suspend fun kudoPost(postId: String, clubId: String) {
            calls += "kudo $postId $clubId"
        }
    }

    internal object ClubPostTestData {
        fun make(id: String) = ClubPost(id, authorId = null, authorName = "A", authorAvatar = null, date = "", body = "",
            photos = emptyList(), kudos = 1, comments = 0, announcement = false, canKudo = true)
        val a = make("1")
        val b = make("2")
        val c = make("3")
    }

    private val summary = ClubSummary("77", "runners", "Runners", null)

    @Test fun detailThenAdminUseTheLoadedId() = runBlocking {
        val api = FakeClub()
        val club = ClubState(summary, ownerId = "5", api = api)
        club.loadDetail { error("not expired") }
        assertEquals(listOf("detail runners", "admin 77"), api.calls)
        assertTrue(club.isAdmin)
        assertEquals("9", club.athleteId)

        // Without an admin answer the page still shows and the create button stays hidden.
        val quiet = ClubState(summary, "5", FakeClub().apply { adminFails = true })
        quiet.loadDetail { }
        assertFalse(quiet.isAdmin)
        assertNull(quiet.detail.failure)
    }

    @Test fun failuresKeepTheirReason() = runBlocking {
        val club = ClubState(summary, null, FakeClub().apply { leaderboardFails = true })
        assertFalse(club.loadLeaderboard { })
        assertEquals(FailureKind.MARKUP, club.leaderboard.failure?.kind)
        assertEquals("club.leaderboard", club.leaderboard.failure?.parser)
        assertEquals("Strava изменила страницу (club.leaderboard)", club.leaderboard.failure?.message)
    }

    @Test fun expiredLoginGoesToTheCallbackNotToTheSection() = runBlocking {
        val club = ClubState(summary, null, object : FakeClub() {
            override suspend fun leaderboard(clubId: String, lastWeek: Boolean, sortBy: String?, perPage: Int?): List<ClubLeaderboardEntry> =
                throw LoginRequired()
        })
        var expired = 0
        club.loadLeaderboard { expired++ }
        assertEquals(1, expired)
        assertNull(club.leaderboard.failure)
    }

    @Test fun postsPageOnceWithoutDuplicatesAndStopAfterFailedPage() = runBlocking {
        val api = FakeClub()
        val club = ClubState(summary, "5", api)
        club.posts.refresh { }
        assertTrue(club.posts.hasMore)
        club.posts.more { }
        assertEquals(listOf("1", "2", "3"), club.posts.page?.posts?.map { it.id })
        assertFalse(club.posts.hasMore)
        assertEquals("posts 77 null 5", api.calls.first { it.startsWith("posts") })

        val failing = ClubState(summary, "5", FakeClub().apply { secondPostsFail = true })
        failing.posts.refresh { }
        failing.posts.more { }
        assertEquals(FailureKind.NETWORK, failing.posts.moreFailure?.kind)
        // A failed continuation is not asked again until the user taps retry.
        assertFalse(failing.posts.canLoadMore)
        failing.posts.retryMore()
        assertTrue(failing.posts.canLoadMore)
        assertEquals(2, failing.posts.page?.posts?.size)
    }

    @Test fun kudoUpdatesThePostOnce() = runBlocking {
        val api = FakeClub()
        val club = ClubState(summary, null, api)
        club.posts.refresh { }
        val updated = club.kudo(club.posts.page!!.posts.first(), {})
        assertEquals(2, updated?.kudos)
        assertTrue(club.posts.page!!.posts.first().liked)
        assertNull(club.kudo(updated!!, {}))
        assertEquals(1, api.calls.count { it.startsWith("kudo") })
        club.removePost("1")
        assertEquals(listOf("2"), club.posts.page?.posts?.map { it.id })
    }

    @Test fun leaderboardSortsAndWeekSwitchClears() = runBlocking {
        val club = ClubState(summary, null, FakeClub())
        club.leaderboard.value = listOf(entry("1", 5.0, "b"), entry("2", 9.0, "a"))
        assertEquals(listOf("2", "1"), club.sortedLeaderboard?.map { it.athleteId })
        club.sortBy(ClubLeaderboardSort.NAME)
        assertTrue(club.ascending)
        assertEquals(listOf("2", "1"), club.sortedLeaderboard?.map { it.athleteId })
        club.sortBy(ClubLeaderboardSort.NAME)
        assertEquals(listOf("1", "2"), club.sortedLeaderboard?.map { it.athleteId })
        val version = club.leaderboard.version
        club.toggleWeek()
        assertTrue(club.lastWeek)
        assertNull(club.leaderboard.value)
        assertEquals(version + 1, club.leaderboard.version)
    }
}
