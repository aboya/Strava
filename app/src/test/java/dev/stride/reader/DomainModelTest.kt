package dev.stride.reader

import dev.stride.reader.map.sportName
import dev.stride.reader.workout.hasEfforts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainModelTest {
    @Test fun sportsComeFromOneList() {
        assertEquals(Sport.labels.size, Sport.entries.map { it.code }.distinct().size)
        assertEquals(Sport.labels.size, Sport.entries.map { it.label }.distinct().size)
        assertEquals("Бег", Sport.label("Run"))
        assertEquals("Kitesurf2", Sport.label("Kitesurf2"))
        assertEquals("Тренировка", Sport.label(null))
        // A cached workout may hold the code from before the label existed.
        assertEquals(Sport.VIRTUAL_RUN, Sport.of("VirtualRun"))
        assertEquals(Sport.VIRTUAL_RUN, Sport.of("Виртуальный бег"))
        assertNull(Sport.of("Вело"))
        assertTrue(routeSports.keys.all { Sport.fromCode(it) != null })
        assertEquals("Гравийник", routeSports["GravelRide"])
        assertEquals("Велотренажёр", GearLabels.sportName("VirtualRide"))
    }

    @Test fun checksUseTheKindNotTheLabel() {
        fun workout(sport: String) = Workout.ref("1").copy(sport = sport)
        assertTrue(workout("Виртуальный бег").hasEfforts)
        assertTrue(workout("VirtualRun").hasEfforts)
        assertFalse(workout("Поход").hasEfforts)
        assertTrue(workout("Поход").kind!!.onFoot)
        assertEquals(R.drawable.ic_ride, sportIcon("Горный велосипед"))
        assertEquals(R.drawable.ic_run, sportIcon("Трейл"))
        assertEquals(R.drawable.ic_sport, sportIcon("Каяк"))
        assertTrue("grade_adjusted_distance" in dev.stride.reader.activity.ActivityApi.streamTypes(workout("Трейл")))
        assertTrue("watts_calc" in dev.stride.reader.activity.ActivityApi.streamTypes(workout("Гравийник")))
    }

    @Test fun statsReadNumbersOnce() {
        val stats = ActivityStats.of(listOf(
            Metric(MetricLabel.DISTANCE, "10,25 км"), Metric(MetricLabel.MOVING, "1:02:03"),
            Metric(MetricLabel.ELEVATION, "1,234 м"), Metric(MetricLabel.CALORIES, "812")
        ), elapsed = 4000)
        assertEquals(10250.0, stats.distanceMeters!!, 0.01)
        assertEquals(3723, stats.movingSeconds)
        assertEquals(4000, stats.elapsedSeconds)
        assertEquals(1234.0, stats.elevationGainMeters!!, 0.01)
        assertEquals(812, stats.calories)
        assertEquals(850.0, ActivityStats.meters("850 м")!!, 0.01)
        assertEquals(1609.344, ActivityStats.meters("1 mi")!!, 0.001)
        assertNull(ActivityStats.meters("10 парсек"))
        assertNull(ActivityStats.of(listOf(Metric("Distance", "10 км"))).distanceMeters)
        assertEquals(MetricLabel.MOVING, MetricLabel.site["Moving Time"])
    }

    @Test fun pageFillsTheCardButKeepsLocalKudosAndComments() {
        val opened = Workout.ref("7").copy(author = "A", kudos = 3, comments = 1, canLike = true)
        val liked = opened.copy(liked = true, canLike = false, kudos = 4)
        val page = Workout.ref("7").copy(author = "", title = "Run", kudos = 3, comments = 2, canLike = true,
            metrics = listOf(Metric(MetricLabel.DISTANCE, "5 км")), race = true, mine = true)
        val merged = liked.withPage(opened, page)
        assertEquals("A", merged.author)
        assertEquals("Run", merged.title)
        assertTrue(merged.liked)
        assertFalse(merged.canLike)
        assertEquals(4, merged.kudos)
        assertEquals(2, merged.comments)
        assertEquals(true, merged.race)
        assertEquals(5000.0, merged.stats.distanceMeters!!, 0.1)
    }
}
