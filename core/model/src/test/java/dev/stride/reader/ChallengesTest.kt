package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChallengesTest {
    @Test
    fun parsesGalleryChallengeWithUrl() {
        val json = """
            {
              "loggedIn": true,
              "challenges": [
                {
                  "id": 10185,
                  "url": "https://www.strava.com/challenges/December-10K-challenge-2026",
                  "name": "December 10K Challenge",
                  "logoUrl": "https://example.com/logo.png",
                  "joined": true,
                  "summaryBulletEntries": {
                    "goalDescription": {"title": "Complete a 10 km run"},
                    "duration": {"title": "Dec 1 to Dec 31"},
                    "rewardDescription": {"title": "Digital badge"}
                  }
                }
              ]
            }
        """.trimIndent()
        val list = GalleryChallenge.parse(json)
        assertEquals(1, list.size)
        assertEquals(10185L, list[0].id)
        assertEquals("https://www.strava.com/challenges/December-10K-challenge-2026", list[0].url)
        assertTrue(list[0].joined)
    }

    @Test
    fun parsesChallengeContextFromHtml() {
        val html = """
            <html><body>
            <div data-react-class="ChallengePage" data-react-props="{&quot;challengeId&quot;:10185,&quot;currentAthlete&quot;:{&quot;id&quot;:42,&quot;country&quot;:&quot;Cyprus&quot;,&quot;clubs&quot;:{&quot;56204&quot;:&quot;Club A&quot;,&quot;102551&quot;:&quot;Club B&quot;}}}"></div>
            </body></html>
        """.trimIndent()
        val ctx = ChallengeParser.parseContext(html)
        assertEquals("CYP", ctx.countryIso3)
        assertEquals(2, ctx.clubs.size)
        assertEquals("56204", ctx.clubs[0].id)
        assertEquals("Club A", ctx.clubs[0].name)
    }

    @Test
    fun parsesLeaderboardAndViewerRank() {
        val json = """
            {
              "showLeaderboard": true,
              "dimension": "distance",
              "size": 331659,
              "viewingAthletePublicEntry": {
                "overallRank": 1640,
                "place": 12,
                "athlete": {"id": 999, "idStr": "999", "name": "Viewer"}
              },
              "entries": [
                {
                  "overallRank": 1,
                  "place": 1,
                  "athlete": {"id": 101, "idStr": "101", "name": "Runner One", "profile": "https://img/1.jpg", "location": "City"},
                  "dimensionValue": "120.5 km",
                  "value": 120500.0,
                  "progressFraction": 1.0,
                  "progressPercentage": "120%"
                },
                {
                  "overallRank": 1640,
                  "place": 12,
                  "athlete": {"id": 999, "idStr": "999", "name": "Viewer", "profile": "", "location": ""},
                  "dimensionValue": "40.0 km",
                  "value": 40000.0,
                  "progressFraction": 0.4,
                  "progressPercentage": "40%"
                }
              ]
            }
        """.trimIndent()
        val page = ChallengeParser.parseLeaderboard(json, pageSize = 20)
        assertTrue(page.showLeaderboard)
        assertEquals(331659, page.size)
        assertEquals(12, page.viewerPlace)
        assertEquals(2, page.entries.size)
        assertFalse(page.hasMore)
        assertFalse(page.entries[0].isCurrentAthlete)
        assertTrue(page.entries[1].isCurrentAthlete)
        assertEquals("120%", page.entries[0].progressPercentage)
        assertEquals("120.5 km", page.entries[0].dimensionValue)
    }

    @Test
    fun genderFilterCyclesThreeStates() {
        assertEquals(GenderFilter.MEN, GenderFilter.ALL.next())
        assertEquals(GenderFilter.WOMEN, GenderFilter.MEN.next())
        assertEquals(GenderFilter.ALL, GenderFilter.WOMEN.next())
    }

    @Test
    fun countryIso3MapsCommonCountries() {
        assertEquals("CYP", ChallengeParser.countryIso3("Cyprus"))
        assertEquals("USA", ChallengeParser.countryIso3("United States"))
        assertNull(ChallengeParser.countryIso3("Atlantis"))
    }
}
