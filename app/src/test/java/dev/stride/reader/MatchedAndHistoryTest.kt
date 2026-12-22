package dev.stride.reader

import dev.stride.reader.feed.FeedCache
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.segment.EffortHistoryItem
import dev.stride.reader.segment.EffortSelection
import dev.stride.reader.segment.formatDayMonth
import dev.stride.reader.segment.groupHistoryByYear
import dev.stride.reader.workout.efforts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class MatchedAndHistoryTest {
    @Test fun kudosAppliesOptimisticallyWithoutPendingAndRollsBackOnFailure() = runBlocking {
        val testScope = CoroutineScope(coroutineContext + Job())
        try {
            val workout = Workout("501", "Runner", "Morning", "Бег", "Сегодня", emptyList(),
                kudos = 4, comments = 0, canLike = true, liked = false, mine = false)
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val store = FeedStore(testScope, FeedCache(java.io.File(System.getProperty("java.io.tmpdir"), "stride-test-kudos")))
            val state = TimelineState(AccountSession(), store, demo = false, scope = testScope) { item, action ->
                calls++
                assertEquals(SocialAction.Kudos, action)
                assertFalse(item.liked)
                gate.await()
                item.copy(kudos = item.kudos + 1, liked = true, canLike = false)
            }
            fun shown() = state.shown(workout)

            // Tap like: color and counter update immediately, pending stays null (no spinner).
            state.social.submit(workout, SocialAction.Kudos)
            assertNull(state.social.pending)
            assertEquals(true, shown().liked)
            assertEquals(false, shown().canLike)
            assertEquals(5, shown().kudos)

            // Second tap before completion must not send a duplicate request.
            state.social.submit(workout, SocialAction.Kudos)
            yield()
            assertEquals(1, calls)
            assertNull(state.social.pending)

            gate.complete(Unit)
            yield()
            assertEquals(true, shown().liked)
            assertEquals(5, shown().kudos)
            assertNull(state.social.pending)

            // Failure rolls back optimistic kudos cleanly.
            val failing = workout.copy(id = "502", kudos = 2)
            val failGate = CompletableDeferred<Unit>()
            val failState = TimelineState(AccountSession(), store, demo = false, scope = testScope) { _, _ ->
                failGate.await()
                throw HttpFailure(500)
            }
            fun restored() = failState.shown(failing)
            failState.social.submit(failing, SocialAction.Kudos)
            assertNull(failState.social.pending)
            assertEquals(true, restored().liked)
            assertEquals(3, restored().kudos)

            failGate.complete(Unit)
            yield()
            yield()
            assertEquals(false, restored().liked)
            assertEquals(true, restored().canLike)
            assertEquals(2, restored().kudos)
        } finally {
            testScope.cancel()
        }
    }

    @Test fun timeoutParsingAndClientReconfiguration() {
        assertNull(parseTimeoutSeconds(""))
        assertNull(parseTimeoutSeconds("4"))
        assertNull(parseTimeoutSeconds("301"))
        assertNull(parseTimeoutSeconds("abc"))
        assertEquals(5, parseTimeoutSeconds("5"))
        assertEquals(60, parseTimeoutSeconds(" 60 "))
        assertEquals(300, parseTimeoutSeconds("300"))

        val previous = HttpTransport.timeoutSeconds
        try {
            HttpTransport.setTimeout(45)
            assertEquals(45, HttpTransport.timeoutSeconds)
            assertEquals(45_000, HttpTransport.profileHttp.readTimeoutMillis)
            assertEquals(90_000, HttpTransport.trophyHttp.readTimeoutMillis)

            HttpTransport.setTimeout(120)
            assertEquals(120, HttpTransport.timeoutSeconds)
            assertEquals(120_000, HttpTransport.profileHttp.readTimeoutMillis)
            assertEquals(120_000, HttpTransport.trophyHttp.readTimeoutMillis)

            HttpTransport.setTimeout(1)
            assertEquals(MIN_TIMEOUT_SECONDS, HttpTransport.timeoutSeconds)
            assertEquals(40_000, HttpTransport.profileHttp.readTimeoutMillis)
        } finally {
            HttpTransport.setTimeout(previous)
        }
    }

    @Test fun matchedRunsParserReadsEmbeddedPayloadAndSkipsNull() {
        val html = """
            <div class="activity-summary"><h1 class="activity-name">Run</h1></div>
            <script>
            pageView = new PageView(200, 'Run')
              .similarActivitiesData({"summary":{"effort_count":58,"average_speed":2.95,"min_average_speed":2.76,"max_average_speed":3.28},
                "trend":{"direction":1,"speeds":[2.85,2.95,3.04],"current_activity_index":2},
                "efforts":[
                  {"activity_id":190,"activity_name":"Older","start_date_local":1765440000,"moving_time":3982,"average_speed":2.9325,"trend_speed":2.91,"activity_values":{"values":{"relative_effort":15}}},
                  {"activity_id":200,"activity_name":"Today","start_date_local":1797584400,"moving_time":3837,"average_speed":3.0395,"trend_speed":2.99,"activity_values":{"values":{"relative_effort":13}}}
                ]});
            </script>
        """
        val item = Workout("200", "Me", "Run", "Бег", "", emptyList(), 0, 0, mine = true)
        val details = WorkoutHtml.details(html, item)
        val matched = requireNotNull(details.matched)
        assertEquals(58, matched.count)
        assertEquals(1, matched.trendDirection)
        assertEquals(listOf("200", "190"), matched.efforts.map { it.activityId })
        assertEquals(13, matched.efforts.first().relativeEffort)
        assertEquals("5:29 /km", matched.efforts.first().paceText)
        assertEquals("1:03:57", matched.efforts.first().timeText)
        assertEquals("200", matched.current("200")?.activityId)
        assertEquals("200", matched.fastest()?.activityId)

        assertNull(MatchedRuns.parse(listOf(".similarActivitiesData(null)")))
        assertNull(MatchedRuns.parse(listOf(""".similarActivitiesData({"efforts":[{"activity_id":1,"start_date_local":10,"moving_time":100,"average_speed":3.0}]})""")))
    }

    @Test fun effortSelectionLimitsCountAndPreservesListOrder() {
        val selection = EffortSelection(max = 5)
        val ids = listOf("a", "b", "c", "d", "e", "f")
        assertFalse(selection.active)
        assertFalse(selection.canCompare)

        selection.toggle("d")
        assertTrue(selection.active)
        assertFalse(selection.canCompare)

        selection.toggle("b")
        assertTrue(selection.canCompare)
        assertEquals(listOf("b", "d"), selection.ordered(ids) { it })

        listOf("f", "a", "e", "c").forEach(selection::toggle)
        // Only first 5 unique IDs fit; "c" is ignored once max=5 is reached.
        assertEquals(5, selection.ids.size)
        assertEquals(listOf("a", "b", "d", "e", "f"), selection.ordered(ids) { it })

        selection.toggle("b")
        assertEquals(4, selection.ids.size)
        selection.clear()
        assertFalse(selection.active)
        assertFalse(selection.canCompare)
    }

    @Test fun yearGroupingAndFullActivityTrace() {
        val sample = sampleMatchedRuns("1001")
        val groups = groupHistoryByYear(sample.efforts) { e ->
            EffortHistoryItem(e.activityId, e.start.year, formatDayMonth(e.start), e.paceSeconds, primaryMetric = e.paceText)
        }
        assertEquals(1, groups.size)
        assertEquals(2026, groups.single().first)
        assertEquals(sample.efforts.size, groups.single().second.size)

        val streams = parseProfile(
            """{"distance":[0,100,200,300],"time":[0,30,62,95],"altitude":[10,12,15,14],"heartrate":[140,145,150,155]}""",
            keepStreams = true
        )!!.streams!!
        val full = requireNotNull(streams.full())
        assertEquals(300.0, full.meters, 0.001)
        assertEquals(95.0, full.elapsed(1f)!!, 0.001)
    }

    @Test fun linkedNotificationCanOpenDetailAndDiscussionAndRefreshBoth() = runBlocking {
        val testScope = CoroutineScope(coroutineContext + Job())
        try {
            val store = FeedStore(testScope, null)
            val state = TimelineState(AccountSession(), store, demo = false, scope = testScope)
            val stub = Workout("888", "", "Тренировка", "", "", emptyList(), 0, 0)
            state.nav.openLinkedWorkout(stub, openComments = true)
            assertEquals(2, state.nav.layers.size)
            val detail = state.nav.layers[0] as Layer.Detail
            val discussion = state.nav.layers[1] as Layer.Discussion
            assertEquals("888", discussion.item.id)

            val comment = Comment("91", "Друг", null, "Отлично!", null, 1, false)
            val loaded = stub.copy(
                author = "Друг",
                title = "Вечерний бег",
                kudos = 7,
                comments = 1,
                commentsEnabled = true,
                canLike = true,
                thread = listOf(comment)
            )
            state.workouts.loaded(stub, loaded)
            assertEquals("Вечерний бег", state.shown(detail.item).title)
            assertEquals(listOf(comment), state.shown(detail.item).thread)
            assertEquals("Вечерний бег", state.shown(discussion.item).title)
            assertEquals(listOf(comment), state.shown(discussion.item).thread)
            assertTrue(state.shown(discussion.item).commentsEnabled)

            state.nav.pop()
            assertEquals(1, state.nav.layers.size)
            assertTrue(state.nav.layers.single() is Layer.Detail)
        } finally {
            testScope.cancel()
        }
    }
}
