package dev.stride.reader

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class OpenScreensTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined + Job())
    private val run = Workout("700", "Автор", "Утро", "Бег", "Сегодня", listOf(Metric("Время", "30:00")), 3, 0, athleteId = "9")
    private val effort = SegmentEffort("5", 61.0, "700", "2026-12-21T07:00:00Z", range = 3..9,
        startInstant = Instant.parse("2026-12-21T07:00:00Z"))

    @After fun close() = scope.cancel()

    @Test fun valueLastsUntilItsInputsChange() {
        val screen = Retained(scope)
        val first = screen.get("a", listOf(1)) { Any() }
        assertSame(first, screen.get("a", listOf(1)) { Any() })
        assertNotSame(first, screen.get("b", listOf(1)) { Any() })
        assertNotSame(first, screen.get("a", listOf(2)) { Any() })
    }

    @Test fun loadDoesNotStartOverOnReturn() {
        val screen = Retained(scope)
        var starts = 0
        repeat(3) { screen.once("page", listOf(0)) { starts++ } }
        assertEquals(1, starts)
        screen.once("page", listOf(1)) { starts++ }
        assertEquals(2, starts)
    }

    @Test fun newInputsAndClosingCancelTheLoad() {
        val screen = Retained(scope)
        val cancelled = mutableListOf<Int>()
        fun load(input: Int) = screen.once("page", listOf(input)) {
            try {
                awaitCancellation()
            } finally {
                cancelled += input
            }
        }
        load(1)
        load(2)
        assertEquals(listOf(1), cancelled)
        screen.close()
        assertEquals(listOf(1, 2), cancelled)
        assertTrue(scope.isActive)
    }

    @Test fun failedLoadDoesNotStopTheOthers() {
        val quiet = CoroutineScope(scope.coroutineContext + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> })
        val screen = Retained(quiet)
        val gate = CompletableDeferred<Unit>()
        var done = false
        screen.once("good", emptyList()) { gate.await(); done = true }
        screen.once("bad", emptyList()) { error("сбой") }
        gate.complete(Unit)
        assertTrue(done)
    }

    @Test fun equalScreensAreSeparate() {
        data class Page(val id: Int)
        val screens = Screens(scope)
        val below = Page(1)
        val above = Page(1)
        val feed = screens.entry("feed")
        val first = screens.entry(below)
        val second = screens.entry(above)
        assertNotSame(first, second)
        assertEquals(listOf(second.id), screens.keep(listOf("feed", below)))
        assertFalse(second.retained.scope.isActive)
        assertSame(first, screens.entry(below))
        assertSame(feed, screens.entry("feed"))
    }

    @Test fun restoredIdsAreNotReused() {
        val screens = Screens(scope)
        val old = Any()
        screens.restore(old, "layer-7")
        assertEquals("layer-7", screens.entry(old).id)
        assertEquals("layer-8", screens.entry(Any()).id)
    }

    @Test fun reopenedPaneStartsFresh() {
        val panes = Panes(scope, "map")
        val first = panes.screens.entry("map").retained
        panes.open("edit")
        assertEquals(listOf("map", "edit"), panes.open)
        panes.close("map")
        panes.screens.keep(panes.open)
        assertFalse(first.scope.isActive)
        panes.open("map")
        assertNotSame(first, panes.screens.entry("map").retained)
    }

    private fun state(owner: String? = "9", demo: Boolean = false) = TimelineState(FeedStore(scope, null).apply {
        this[FeedType.FOLLOWING].feed = Feed(listOf(run.copy(title = "Свежий")), athlete = owner)
    }, demo, scope)

    private fun TimelineState.openAll() = apply {
        selected = run
        layers += listOf(
            Layer.Clubs, Layer.Club(ClubState(ClubSummary("77", "club", "Клуб", null), "9")),
            Layer.Athlete(Person("9", "Автор", null)), Layer.Detail(run, fromLink = true),
            Layer.Discussion(run), Layer.Likers(LikeSource.Activity("700"), false),
            Layer.Photos(emptyList(), 2, mapOf("a" to run)),
            Layer.Comparison("32", "Бег", listOf(effort), "9")
        )
    }

    @Test fun stackComesBackAfterTheProcessWasKilled() {
        val before = state().openAll()
        val text = requireNotNull(SavedScreens.write(before))
        val after = state()
        after.restore(requireNotNull(SavedScreens.read(text)))
        // The loaded feed has a newer copy.
        assertEquals("Свежий", after.selected?.title)
        assertEquals(before.layers.map { it::class }, after.layers.map { it::class })
        assertEquals(before.layers.map { before.screens.entry(it).id }, after.layers.map { after.screens.entry(it).id })
        assertTrue((after.layers[3] as Layer.Detail).fromLink)
        assertEquals("77", (after.layers[1] as Layer.Club).club.summary.id)
        val restored = (after.layers.last() as Layer.Comparison).attempts.single()
        assertEquals(effort, restored)
        assertEquals(effort.start, restored.start)
    }

    @Test fun segmentMapAndScreensAboveItAreRestored() {
        val before = state().openAll()
        before.layers.add(1, Layer.SegmentMap(SegmentCollection(SegmentTab.CREATED), segmentId = "45"))
        val saved = requireNotNull(SavedScreens.read(requireNotNull(SavedScreens.write(before))))
        val after = state()
        after.restore(saved)
        assertEquals(before.layers.map { it::class }, after.layers.map { it::class })
        val map = after.layers[1] as Layer.SegmentMap
        assertEquals(SegmentTab.CREATED, map.collection.tab)
        assertEquals("45", map.segmentId)
        assertTrue(map.restored)
    }

    @Test fun uploadedActivityOpensAboveTracksAndBackReturnsToTracks() {
        val timeline = state()
        timeline.layers += Layer.Tracks
        timeline.openCreatedActivity("701", "Новая", "Бег")
        val detail = timeline.layers.last() as Layer.Detail
        assertEquals("701", detail.workout.id)
        assertTrue(detail.workout.mine)
        assertNull(timeline.selected)
        val restored = state().apply {
            restore(requireNotNull(SavedScreens.read(requireNotNull(SavedScreens.write(timeline)))))
        }
        assertEquals("701", (restored.layers.last() as Layer.Detail).workout.id)
        restored.pop()
        assertSame(Layer.Tracks, restored.layers.single())
        timeline.pop()
        timeline.pop()
        timeline.openCreatedActivity("701", "Новая", "Бег")
        assertEquals("701", timeline.selected?.id)
        assertTrue(timeline.layers.isEmpty())
    }

    @Test fun stackOfAnotherAccountIsNotOpened() {
        val saved = requireNotNull(SavedScreens.read(requireNotNull(SavedScreens.write(state().openAll()))))
        for (owner in listOf("10", null)) {
            val after = state(owner)
            after.restore(saved)
            assertFalse(after.pinned)
        }
    }

    @Test fun nothingIsSavedForTheFeedOrTheSample() {
        assertNull(SavedScreens.write(state()))
        assertNull(SavedScreens.write(state(demo = true).openAll()))
    }

    @Test fun hugeOrForeignTextIsNotKept() {
        val before = state()
        before.layers += Layer.Clubs
        before.layers += Layer.Discussion(run.copy(description = "а".repeat(200_000)))
        val text = requireNotNull(SavedScreens.write(before))
        assertTrue(text.length < 1_000)
        val restored = state().apply { restore(requireNotNull(SavedScreens.read(text))) }
        assertEquals("700", restored.discussion?.id)
        assertEquals("Свежий", restored.discussion?.title)
        assertNotNull(SavedScreens.read(text))
        assertNull(SavedScreens.read("{\"schema\":1,\"layers\":[]}"))
        assertNull(SavedScreens.read("не json"))
    }
}
