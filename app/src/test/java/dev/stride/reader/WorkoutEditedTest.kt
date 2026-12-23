package dev.stride.reader

import dev.stride.reader.workout.edited
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkoutEditedTest {
    private val run = Workout("1", "", "Old", "Бег", "", emptyList(), 0, 0, sportCode = "Run", gear = "Pair")
    private fun changes(sport: String) = Changes(" New ", "Text", "", "everyone", null, emptySet(), sport, shoeId = null)

    @Test fun shoesStayUntilAnotherPairOrSportIsChosen() {
        assertEquals("New", run.edited(changes("Run"), null, false).title)
        assertEquals("Pair", run.edited(changes("Run"), null, false).gear)
        assertEquals("Other", run.edited(changes("Run"), "Other", false).gear)
        assertEquals("", run.edited(changes("Run"), "", false).gear)
        assertEquals("", run.edited(changes("Ride"), null, false).gear)
        assertEquals("Ride", run.edited(changes("Ride"), null, false).sportCode)
    }
}
