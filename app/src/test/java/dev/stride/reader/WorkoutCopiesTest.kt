package dev.stride.reader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

// One activity open in several places at once: each change must reach all of them.
class WorkoutCopiesTest {
    private val run = Workout("700", "Автор", "Утро", "Бег", "Сегодня", emptyList(), 3, 0, canLike = true, athleteId = "9")
    private val other = run.copy(id = "701", title = "Другая")

    private class Club(val feed: Feed) : ClubStateTest.FakeClub() {
        override suspend fun recentActivities(clubId: String, cursor: Cursor?) = feed
    }

    private inner class Views(val state: TimelineState) {
        val athlete = Layer.Athlete(Person("9", "Автор", null))
        val club = ClubState(ClubSummary("77", "club", "Клуб", null), "9", Club(Feed(listOf(run, other))))
        val photos = Layer.Photos(emptyList(), 0, mapOf("a" to run))
        val detail = Layer.Detail(run)
        val discussion = Layer.Discussion(run)

        suspend fun open() = apply {
            state.store[FeedType.FOLLOWING].feed = Feed(listOf(run, other))
            state.training.results.append(TrainingPage(listOf(run, other), 2, null))
            state.selected = run
            club.recent.refresh {}
            athlete.graph = Graph(IntervalChoice(LocalDate.of(2026, 12, 21), 0, Span.WEEK, GraphMetric.DISTANCE),
                emptyList(), emptyList(), listOf(run, other))
            athlete.photoWorkouts = mapOf("a" to run, "b" to other)
            state.layers += listOf(Layer.Club(club), athlete, detail, discussion, photos)
        }

        fun lists() = listOf(state.store[FeedType.FOLLOWING].feed!!.workouts, state.training.results.rows.toList(),
            club.recent.page!!.workouts, athlete.graph!!.workouts, athlete.photoWorkouts.values.toList())
        fun copies() = lists().map { list -> list.single { it.id == "700" } } +
            listOf(state.selected!!, detail.workout, discussion.workout, photos.workouts.getValue("a"))
    }

    private fun check(send: suspend (Workout, SocialAction) -> Workout = { item, _ -> item },
                      block: suspend Views.() -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            Views(TimelineState(FeedStore(scope, null), demo = false, scope, send)).open().block()
        } finally {
            scope.cancel()
        }
    }

    @Test fun editReachesEveryCopy() = check {
        val changes = Changes("Старт", "", "", "everyone", null, setOf("Race"), "Run")
        state.edited(run, run.copy(title = "Старт", race = changes.race), changes)
        copies().forEach { assertEquals("Старт" to true, it.title to it.race) }
        assertTrue(lists().all { list -> list.single { it.id == "701" } == other })
    }

    @Test fun rejectedKudoIsTakenBackEverywhere() = check({ _, _ -> throw HttpFailure(500) }) {
        state.submit(run, SocialAction.Kudos)
        copies().forEach { assertEquals(4 to true, it.kudos to it.liked) }
        repeat(3) { yield() }
        copies().forEach { assertEquals(run, it) }
    }

    @Test fun aPageWithoutAFieldKeepsWhatIsKnown() = check {
        val known = run.copy(race = true, device = "Часы", description = "Парк", mapUrl = "map")
        state.replace(run) { known }
        state.applyPageDetails(known, Workout.ref("700").copy(kudos = 5))
        copies().forEach { assertEquals(known.copy(kudos = 5, canLike = false), it) }
    }

    @Test fun oneMutationUpdatesRetainedDetailsAndLateResponses() = check {
        val oldPage = ActivityPage(run, editable = true)
        val late = Feed(listOf(run.copy(position = Position(500, 33))))
        var mutations = 0
        state.replace(run) { mutations++; it.copy(kudos = it.kudos + 1) }
        assertEquals(1, mutations)
        val changes = Changes("Вечер", "", "", "only_me", null, setOf("Race"), "Ride")
        state.edited(run, run.copy(title = "Вечер", sport = "Велосипед", race = true), changes)
        assertEquals(Sport.RIDE, state.workouts.current(oldPage.workout)!!.kind)
        val card = state.workouts.project(late).workouts.single()
        assertEquals(4, card.kudos)
        assertEquals("Вечер", card.title)
        assertEquals(Position(500, 33), card.position)
        state.remove(run)
        assertTrue(state.workouts.project(late).workouts.isEmpty())
        assertNull(state.workouts.current(oldPage.workout))
    }

    @Test fun anOlderResponseCannotUndoAChangeButTheNextRefreshUpdatesCounters() = check {
        val repo = state.workouts
        val pending = repo.revision
        state.applyPageDetails(run, run.copy(gear = "Shoes", kudos = 7))
        assertEquals(7, repo.received(Feed(listOf(run)), pending).workouts.single().kudos)
        val fresh = run.copy(title = "Evening", kudos = 10)
        repo.received(Feed(listOf(fresh)), repo.revision)
        assertEquals(fresh.copy(gear = "Shoes"), repo.current(run))
    }

    @Test fun deletionLeavesNoCopyAndClosesOnlyItsScreens() = check {
        state.remove(run)
        state.close(detail)
        assertTrue(lists().all { it == listOf(other) })
        assertNull(state.selected)
        assertEquals(1, state.training.results.total)
        assertEquals(2, state.layers.size)
        assertTrue(state.layers.first() is Layer.Club && state.layers.last() === athlete)
    }
}
