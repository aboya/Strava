package dev.stride.reader

import dev.stride.reader.activity.ActivityFacts
import dev.stride.reader.activity.ActivityStore
import dev.stride.reader.activity.MemoryActivityTable
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ActivityStoreTest {
    @Before fun fresh() = ActivityStore.use(MemoryActivityTable())
    @After fun reset() = ActivityStore.use(MemoryActivityTable())

    @Test fun oldReadsLoseOnlyToAnEditOfTheSameId() = runBlocking {
        val old = ActivityStore.request()
        val edit = listOf(ActivityFacts("1", true))
        ActivityStore.rememberFacts(old, edit, confirmedEdit = true)
        val rows = listOf(ActivityFacts("1", false), ActivityFacts("2", false))
        ActivityStore.rememberFacts(old, rows)
        assertEquals(true, ActivityStore.get("1")?.race)
        assertEquals(false, ActivityStore.get("2")?.race)
        ActivityStore.rememberFacts(ActivityStore.request(), rows)
        assertEquals(false, ActivityStore.get("1")?.race)
    }

    @Test fun clearedAccountRejectsInFlightFacts() = runBlocking {
        val old = ActivityStore.request()
        ActivityStore.clear()
        assertThrows(StaleSession::class.java) {
            runBlocking { ActivityStore.rememberFacts(old, listOf(ActivityFacts("1", true))) }
        }
        assertNull(ActivityStore.get("1"))
    }

    @Test fun unknownKeepsKnownAndExplicitFalseReplacesTrue() = runBlocking {
        val start = ActivityStore.changes.value
        assertEquals(2, ActivityStore.record(listOf(ActivityFacts("10", true), ActivityFacts("11")), now = 5_000))
        assertEquals(start + 1, ActivityStore.changes.value)
        // Seen again without tags: nothing changes and screens are not asked to read again.
        assertEquals(0, ActivityStore.record(listOf(ActivityFacts("10"), ActivityFacts("11")), now = 6_000))
        assertEquals(start + 1, ActivityStore.changes.value)
        assertEquals(true, ActivityStore.get("10")?.race)
        assertEquals(5_000L, ActivityStore.get("10")?.updated)
        assertNull(ActivityStore.get("11")?.race)
        assertEquals(1, ActivityStore.record(listOf(ActivityFacts("10", false)), now = 7_000))
        assertEquals(false to 7_000L, ActivityStore.get("10")!!.let { it.race to it.updated })
        assertEquals(start + 2, ActivityStore.changes.value)
    }

    @Test fun badIdsAreSkippedAndTheLastFactInABatchWins() = runBlocking {
        assertEquals(1, ActivityStore.record(listOf(ActivityFacts("../1", true), ActivityFacts("0", true),
            ActivityFacts("12", true), ActivityFacts("12", false), ActivityFacts("99999999999999999999", true))))
        assertEquals(mapOf("12" to false), ActivityStore.read(listOf("12", "13", "x")).mapValues { it.value.race })
        assertEquals(emptySet<String>(), ActivityStore.races(listOf("12")))
        ActivityStore.clear()
        assertNull(ActivityStore.get("12"))
    }

    @Test fun calendarMarksComeFromTheStoreById() = runBlocking {
        ActivityStore.record(listOf(ActivityFacts("21", true), ActivityFacts("22", false)))
        val day = java.time.LocalDate.of(2026, 3, 1)
        val year = CalendarYear(2026, mapOf(day to listOf(CalendarEntry("21", "A", "Run"),
            CalendarEntry("22", "Race", "Run"), CalendarEntry("23", "Гонка", "Run"))))
        val ids = year.days.values.flatten().map { it.id }
        assertEquals(listOf(true, false, false), year.marked(ActivityStore.races(ids)).days.getValue(day).map { it.race })
    }

    @Test fun feedTagsAreReadForPlainAndGroupEntries() {
        val feed = FeedParser.parse("""{"entries":[
            {"entity":"Activity","activity":{"id":"1","workoutType":"race","tagKeys":["race"]}},
            {"entity":"Activity","activity":{"id":"2","workoutType":null,"tagKeys":["commute"]}},
            {"entity":"Activity","activity":{"id":"3","tagKeys":["competition"]}},
            {"entity":"Activity","activity":{"id":"4"}},
            {"entity":"GroupActivity","rowData":{"activities":[
              {"activity_id":5,"athlete_id":1,"tag_keys":["race"]},
              {"activity_id":6,"athlete_id":2,"tag_keys":[]},
              {"activity_id":7,"athlete_id":3}]}}]}""")!!
        assertEquals(listOf(true, false, true, null, true, false, null), feed.workouts.map { it.race })
    }

    @Test fun activityPageReadsWorkoutTypeOnly() {
        fun page(text: String) = WorkoutHtml.race(listOf("other()", text))
        assertEquals(true, page("pageView.activity().set({ distance: 1.0, workout_type: 1, trainer: false })"))
        assertEquals(true, page("pageView.activity().set({ workout_type: 11 })"))
        assertEquals(false, page("pageView.activity().set({ workout_type: 0 })"))
        assertEquals(false, page("pageView.activity().set({ workout_type: 12 })"))
        // Efforts of the same page quote the key. They must not decide.
        assertNull(page("""{"workout_type":1} pageView.activity().set({ workout_type: null })"""))
    }

    @Test fun trainingRowsWithoutTagsAreUnknown() {
        val stats = TrainingPage.parse("""{"page":1,"perPage":20,"total":4,"models":[
            {"id":1,"selected_tag_type":1},{"id":2,"selected_tag_type":null,"tags":{"15":true}},
            {"id":3,"selected_tag_type":3,"tags":{"1":false,"15":false},"name":"Race"},{"id":4,"name":"Race"}]}""", 1).stats
        assertEquals(listOf(true, true, false, null), stats.map { it.race })
    }

    @Test fun editTagsDecideRace() {
        fun changes(vararg tags: String) = Changes("A", "", "", "everyone", null, tags.toSet(), "Run")
        assertTrue(changes("Race").race)
        assertTrue(changes("Workout", "Competition").race)
        assertFalse(changes("Workout").race)
        assertFalse(changes().race)
    }
}
