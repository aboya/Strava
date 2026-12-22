package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IdsTest {
    @Test fun idsAreCheckedWhenTheyAreMade() {
        assertEquals("https://www.strava.com/activities/18616189645", StravaClient.activity(ActivityId("18616189645")))
        assertEquals("73203205", AthleteId("73203205").toString())
        for (bad in listOf("", "0", "01", "12/../3", "1?x=2", "123456789012345678901")) {
            assertThrows(IllegalArgumentException::class.java) { ActivityId(bad) }
            assertThrows(IllegalArgumentException::class.java) { ClubId(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { Workout.ref("", mine = true).activityId }
    }
}
