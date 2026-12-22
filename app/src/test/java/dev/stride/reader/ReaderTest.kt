package dev.stride.reader

import androidx.compose.ui.unit.dp
import dev.stride.reader.feed.filteredWorkouts
import dev.stride.reader.workout.DETAIL_MAP_HEIGHT
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReaderTest {
    private fun dashboard(feed: String, kind: String = "following") = """
        <!doctype html><html><head><script>window.example = 1</script></head>
        <body><script type="application/json" id="__NEXT_DATA__">
        {"props":{"pageProps":{"dashboardData":{"feedType":"$kind","feed":$feed}}}}
        </script></body></html>
    """

    @Test fun initialDashboardAndContinuation() {
        val example = File("src/main/assets/sample.json").readText()
        val first = FeedParser.parse(dashboard(example))!!
        assertEquals(FeedParser.parse(example), first)
        assertEquals(2, first.workouts.size)
        assertTrue(first.workouts.all { it.id == null })
        assertEquals("Велосипед", first.workouts.last().sport)
        val next = FeedParser.parse("""{"entries":[],"pagination":{"hasMore":false}}""")
        assertEquals(Feed(emptyList()), next)
    }

    @Test fun rejectUnexpectedDashboard() {
        val empty = """{"entries":[]}"""
        assertNull(FeedParser.parse(dashboard(empty, "my_activity")))
        assertNull(FeedParser.parse(dashboard(empty).substringBeforeLast("</script>")))
        assertNull(FeedParser.parse(dashboard("null")))
        assertNull(FeedParser.parse("<script>var entries = []</script>"))
    }

    @Test fun rawDashboardComments() {
        val html = dashboard("""{"entries":[{"entity":"Activity",
            "activity":{"kudosAndComments":{"comments":[{},{}]}}}],"pagination":{"hasMore":true}}""")
        val feed = FeedParser.parse(html)!!
        assertEquals(2, feed.workouts.single().comments)
        // Without cursorData there is nothing to continue from.
        assertFalse(feed.hasMore)
    }

    @Test fun capturedRun() {
        val feed = FeedParser.parse(File("src/main/assets/sample.json").readText())!!
        assertFalse(feed.hasMore)
        val run = feed.workouts.first()
        assertEquals("Бег", run.sport)
        assertEquals(listOf(
            Metric("Дистанция", "9.93 км"),
            Metric("Темп", "3:31 /км"),
            Metric("Время", "34 мин 56 с")
        ), run.metrics)
        assertNull(run.id)
    }

    @Test fun emptyIsDifferentFromUnavailable() {
        assertTrue(FeedParser.parse("""{"entries":[]}""")!!.workouts.isEmpty())
        assertNull(FeedParser.parse("""{"success":false}"""))
        assertNull(FeedParser.parse("null"))
        assertNull(FeedParser.parse("<html>login</html>"))
    }

    @Test fun skipIncompleteEntriesAndKeepLinksNumeric() {
        val feed = FeedParser.parse("""{"entries":[null,{"entity":"GroupActivity"},
            {"entity":"Activity","activity":null},
            {"entity":"Activity","activity":{"id":"../login","stats":null}},
            {"entity":"Activity","activity":{"id":"1234","athlete":{"athleteName":"Ada"},
              "kudosAndComments":{"kudosCount":2,"commentCount":7}}}]}""")!!
        assertFalse(feed.hasMore)
        assertEquals(2, feed.workouts.size)
        assertNull(feed.workouts.first().id)
        val workout = feed.workouts.last()
        assertEquals("1234", workout.id)
        assertEquals("Ada", workout.author)
        assertEquals(2, workout.kudos)
        assertEquals(7, workout.comments)
    }

    @Test fun groupEntryShowsEveryMember() {
        val feed = FeedParser.parse("""{"entries":[{"entity":"GroupActivity",
            "cursorData":{"updated_at":1700000000,"rank":null},
            "timeAndLocation":{"displayDate":"Сегодня"},
            "rowData":{"activities":[
              {"activity_id":11,"athlete_id":1,"athlete_name":"Вы","owned_by_current_athlete":true,"type":"Run"},
              {"activity_id":12,"athlete_id":2,"athlete_name":"Ада","owned_by_current_athlete":false,"name":"Вместе","type":"Run"}]},
            "kudosAndComments":{"12":{"kudosCount":3,"commentCount":1,"canKudo":true}},
            "photos":{"12":{"activityMap":{"url":"https://example.org/12.png"}}}}]}""")!!
        assertEquals(listOf("11", "12"), feed.workouts.map { it.id })
        val other = feed.workouts.last()
        assertEquals("2", other.athleteId)
        assertEquals("Ада", other.author)
        assertEquals("Вместе", other.title)
        assertEquals("Сегодня", other.date)
        assertEquals(3, other.kudos)
        assertTrue(other.canLike)
        assertEquals("https://example.org/12.png", other.mapUrl)
        assertFalse(other.mine)
        assertEquals(listOf(other), feed.filteredWorkouts("", setOf("2")))
        val mine = FeedParser.parse("""{"entries":[{"entity":"GroupActivity","rowData":{"activities":[
            {"activity_id":11,"athlete_id":1,"owned_by_current_athlete":true},
            {"activity_id":12,"athlete_id":2,"owned_by_current_athlete":false}]}}]}""", FeedType.MINE)!!
        assertEquals(listOf("11"), mine.workouts.map { it.id })
    }

    @Test fun loginAndOnboarding() {
        assertEquals(Action.FILL_EMAIL, Navigation.finished(Screen.LOGIN, LOGIN))
        assertEquals(Action.GO_TO_FEED, Navigation.finished(Screen.LOGIN, "$ORIGIN/onboarding/continue"))
        assertEquals(Action.SHOW_PAGE, Navigation.finished(Screen.CHECK, "$ORIGIN/onboarding/continue"))
        assertEquals(Action.READ_FEED, Navigation.finished(Screen.LOGIN, DASHBOARD))
    }

    @Test fun autoLoginAndExpiry() {
        assertEquals(Action.READ_FEED, Navigation.finished(Screen.CHECK, "$DASHBOARD/?x=1"))
        assertEquals(Action.RETURN_HOME, Navigation.finished(Screen.CHECK, "$LOGIN?redirect=dashboard"))
        assertEquals(Action.RETURN_HOME, Navigation.finished(Screen.CHECK, "$ORIGIN/"))
        assertEquals(Action.SHOW_PAGE, Navigation.finished(Screen.WEB, DASHBOARD))
        assertEquals(Action.IGNORE, Navigation.finished(Screen.ERROR, DASHBOARD))
    }

    @Test fun onlyStravaCanPresentLogin() {
        for (url in listOf("https://www.strava.com.fake.test/login", "http://www.strava.com/login",
            "https://example.com@www.strava.com/login", "file:///login", "https://www.strava.com:444/login")) {
            assertFalse(Navigation.allowed(url))
            assertEquals(Action.IGNORE, Navigation.finished(Screen.LOGIN, url))
        }
    }

    @Test fun temporaryFailurePreservesTheLogin() {
        assertEquals(Action.RETURN_HOME, Navigation.httpError(Screen.CHECK, 401))
        assertEquals(Action.SHOW_PAGE, Navigation.httpError(Screen.LOGIN, 401))
        assertEquals(Action.RETRY, Navigation.httpError(Screen.CHECK, 503))
        assertEquals(Action.RETRY, Navigation.httpError(Screen.CHECK, 429))
        assertEquals(Action.IGNORE, Navigation.httpError(Screen.SIGN_OUT, 401))
    }

    @Test fun webFallbackDoesNotReopenItselfOnBack() {
        assertEquals(Screen.HOME, Navigation.backFromWeb(openedFromFeed = false))
        assertEquals(Screen.CHECK, Navigation.backFromWeb(openedFromFeed = true))
    }

    @Test fun mainMenuMaxHeightFitsWithinVisibleViewport() {
        assertEquals(0.dp, mainMenuMaxHeight(0.dp))
        assertEquals(90.dp, mainMenuMaxHeight(90.dp))
        assertEquals(120.dp, mainMenuMaxHeight(200.dp))
        assertEquals(256.dp, mainMenuMaxHeight(360.dp))
        assertEquals(264.dp, mainMenuMaxHeight(360.dp, headerHeight = 48.dp))
        assertEquals(746.dp, mainMenuMaxHeight(850.dp))
    }

    @Test fun compactLandscapeMetricsScaleDownMediaAndMaps() {
        assertFalse(isCompactLandscape(width = 411.dp, height = 890.dp))
        assertFalse(isCompactLandscape(width = 1024.dp, height = 720.dp))
        assertTrue(isCompactLandscape(width = 850.dp, height = 390.dp))

        assertEquals(DETAIL_MAP_HEIGHT.dp, detailMapHeight(screenHeight = 890.dp, screenWidth = 411.dp))
        assertEquals((390 * 0.56f).dp, detailMapHeight(screenHeight = 390.dp, screenWidth = 850.dp))

        assertEquals(androidx.compose.ui.unit.Dp.Unspecified, mediaMaxHeight(screenHeight = 890.dp, screenWidth = 411.dp))
        assertEquals((390 * 0.44f).dp, mediaMaxHeight(screenHeight = 390.dp, screenWidth = 850.dp))
    }
}
