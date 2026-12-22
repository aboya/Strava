package dev.stride.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ClubProbeTest {
    @Test fun clubProbeReadsTheStateOfTheScreen() = runBlocking {
        val report = clubProbe("77", ClubStateTest.FakeClub())
        assertEquals("77", report["id"])
        assertEquals(true, report["isAdmin"])
        assertEquals(2, report["postsCount"])
        assertEquals(true, report["postsHasMore"])
        assertEquals(3, report["postsAfterMore"])
        assertNull(report["postsError"])
        assertEquals(0, report["thisWeekCount"])
    }

    @Test fun clubProbeNamesFailures() = runBlocking {
        val report = clubProbe("77", ClubStateTest.FakeClub().apply { leaderboardFails = true; secondPostsFail = true })
        assertEquals(mapOf("kind" to "markup", "status" to null, "parser" to "club.leaderboard", "reason" to "JsonSyntaxException"),
            report["thisWeekError"])
        assertEquals("network", (report["postsError"] as Map<*, *>)["kind"])
    }

    @Test fun expiredLoginEndsTheProbe() {
        val api = object : ClubStateTest.FakeClub() {
            override suspend fun detail(clubPath: String, fallbackId: String): ClubDetail = throw LoginRequired()
        }
        assertThrows(LoginRequired::class.java) { runBlocking { clubProbe("77", api) } }
    }
}
