package dev.stride.reader

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PageSectionsTest {
    private val start = Instant.parse("2026-12-01T05:10:11Z")

    @Test fun jsonFieldsOfAnotherTypeAreAbsent() {
        val o = JsonParser.parseString("""{"a":"5","b":5.0,"c":null,"d":{},"e":" x ","f":"true","g":[1,{"h":2}],"i":" "}""").asObj
        assertEquals(listOf(5, 5, null, null, null), listOf("a", "b", "c", "d", "e").map { o.int(it) })
        assertEquals("x", o.text("e"))
        assertEquals("", o.text("d"))
        assertNull(o.field("i"))
        assertEquals(true, o.flag("f"))
        assertNull(o.flag("a"))
        assertEquals(1, o.rows("g").size)
        assertNull(o.obj("g").obj("h").array("i"))
    }

    @Test fun startDoesNotDependOnTheOrderOfFields() {
        fun page(row: String) = listOf("""var x = {"list":[{"id":42}],"activity":{"run":$row}};""")
        for (row in listOf("""{"id":42,"athlete_id":7,"start_date":"2026-12-01T05:10:11Z"}""",
            """{"start_date":"2026-12-01T05:10:11Z","gear":{"id":1},"athlete_id":7,"id":42}""",
            """{"id": "42", "x": {"start_date":"2020-01-01T00:00:00Z"}, "start_date":"2026-12-01T05:10:11Z", "athlete_id":7}""")) {
            assertEquals(row, start, WorkoutHtml.start(page(row), "42"))
        }
        assertNull(WorkoutHtml.start(page("""{"id":421,"athlete_id":7,"start_date":"2026-12-01T05:10:11Z"}"""), "42"))
        assertNull(WorkoutHtml.start(page("""{"id":42,"start_date":"2026-12-01T05:10:11Z"}"""), "42"))
    }

    private fun page(vararg parts: String) =
        """<div class="activity-summary"><h1 class="activity-name">Утро</h1></div>""" + parts.joinToString("")
    private val stats = """<div class="activity-stats"><ul class="inline-stats"><li><strong>5.00 km</strong>
        <span class="label">Distance</span></li></ul></div>"""
    private val social = """<div data-react-class="ADPKudosAndComments" data-react-props='{"kudosCount":4,"ownerName":"Автор"}'></div>"""

    @Test fun aBrokenSectionLeavesTheOthers() {
        val item = Workout.ref("42").copy(kudos = 1)
        val good = WorkoutHtml.details(page(stats, social), item)
        assertEquals(emptyList<MarkupIssue>(), good.issues)
        val broken = WorkoutHtml.details(page(stats, social.replace("{", "[{"),
            "<script>pageView.segmentEfforts().reset({\"efforts\":[)</script><script>x.similarActivitiesData({oops)</script>"), item)
        assertEquals(1, broken.workout.kudos)
        assertEquals(good.workout.metrics, broken.workout.metrics)
        assertEquals("Утро", broken.workout.title)
        assertEquals(listOf("activity.matched", "activity.segments", "activity.social"), broken.issues.map { it.parser }.sorted())
    }

    @Test fun aPageWithoutTitleIsNotAnActivity() {
        assertThrows(IllegalArgumentException::class.java) { WorkoutHtml.details("<p>x</p>", Workout.ref("42")) }
    }

    @Test fun anEmptyNameKeepsTheActivityAndItsComments() {
        val html = page(stats, social).replace("Утро", " ")
        val unnamed = WorkoutHtml.details(html, Workout.ref("42"))
        assertEquals("Тренировка", unnamed.workout.title)
        assertEquals(4, unnamed.workout.kudos)
        assertEquals("Из ленты", WorkoutHtml.details(html, Workout.ref("42", title = "Из ленты")).workout.title)
    }

    // The same activity in the feed, in a list and on its page.
    @Test fun unitsGiveTheSameNumbersEverywhere() {
        fun of(distance: String, gain: String) = ActivityStats.of(listOf(Metric(MetricLabel.DISTANCE, siteUnits(distance)),
            Metric(MetricLabel.ELEVATION, siteUnits(gain))))
        for ((distance, gain) in listOf("10 km" to "123 m", "10km" to "123m", "10 км" to "123 м"))
            assertEquals(ActivityStats(10_000.0, elevationGainMeters = 123.0), of(distance, gain))
        val imperial = of("6.2 mi", "1,000 ft")
        assertEquals(6.2 * METERS_PER_MILE, imperial.distanceMeters!!, .01)
        assertEquals(304.8, imperial.elevationGainMeters!!, .01)
        assertEquals("5:00 /км, 5:00 /ми, 12 км/ч, 150 уд/мин, 3 min", siteUnits("5:00 /km, 5:00 /mi, 12 km/h, 150 bpm, 3 min"))
        assertTrue(siteUnits("Morning").contains("Morning"))
    }
}
