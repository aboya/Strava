package dev.stride.reader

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
}
