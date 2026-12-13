package dev.stride.reader

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class WorkoutResultsTest {
    private val item = Workout("42", "Автор", "", "Бег", "", emptyList(), 0, 0)
    private val header = """<div class="activity-summary"><h1 class="activity-name">Бег</h1></div>"""
    private val map = "https://d3o5xota0a1fcr.cloudfront.net/v1/maps/example"

    @Test fun directLinkUsesActivityMapAndGearWithoutReplacingFeedMap() {
        val html = header + """
            <div class="gear-section">Shoes: <span>Trail &amp; Road</span></div>
            <script>pageView.staticMapUrl('$map')</script>
        """
        val page = WorkoutHtml.details(html, item)
        assertEquals(map, page.workout.mapUrl)
        assertEquals("Trail & Road", page.workout.gear)
        val selected = """<div class="activity-stats"><div class="gear">Shoes
            <div class="gear-name">Shoes: <span>Road 3</span></div></div></div>"""
        assertEquals("Road 3", WorkoutHtml.details(header + selected, item).workout.gear)
        assertEquals("feed", WorkoutHtml.details(html, item.copy(mapUrl = "feed")).workout.mapUrl)
        assertNull(WorkoutHtml.details(html.replace(".net/", ".net.example.org/"), item).workout.mapUrl)
        assertEquals("", WorkoutHtml.details(html.replace("Trail &amp; Road", "—"), item).workout.gear)
    }

    @Test fun parsesSegmentsWithRepeatedNamesFlagsAndUnitsFromOneJsonArgument() {
        val html = header + """
            <script>
            pageView.segmentEfforts().reset({"efforts":[
              {"name":"Park","distance":"1.00<abbr> km</abbr>","elapsed_time_raw":219,
               "avg_speed":"3:39<abbr> /km</abbr>","starred_by_current_athlete":true},
              {"name":"Park","entry_type":"kom","effort_rank":1,"elapsed_time_raw":198},
              {"name":"Hill","entry_type":"pr","effort_rank":2},
              {"name":"Hidden","hidden_by_athlete":true}],
              "hidden_efforts":[{"name":"Other"}]}, { parse: true })
            pageView.activity().set({shoes: []})
            </script>
        """
        val segments = WorkoutHtml.details(html, item).segments
        assertEquals(3, segments.size)
        assertTrue(segments.first().starred)
        assertEquals("1.00 km    3:39    3:39 /km", segments.first().values)
        val results = WorkoutResults(emptyList(), segments, 0)
        assertTrue(results.highlights.first().crown)
        assertEquals(2, results.achievements)
        assertTrue(WorkoutHtml.details(html.replace("reset({", "reset(!"), item).segments.isEmpty())
    }

    @Test fun numericRequestIdAndAllTimeMedals() {
        val request = JsonParser.parseString(ResultParser.request("9999999999")).asJsonObject
        assertTrue(request["id"].asJsonPrimitive.isNumber)
        assertEquals(9999999999L, request["id"].asLong)
        assertEquals(3, request["achievementEntityTypes"].asJsonArray.size())
        assertThrows(IllegalArgumentException::class.java) { ResultParser.request("42x") }
    }

    @Test fun joinsAwardsByIdAndKeepsTimeWhenDistanceIsMissing() {
        val best = ResultParser.best("""{"activities":[{
            "bestEfforts":[
                {"id":"11","value":70,"streamStartIndex":1,"streamEndIndex":2,
                 "bestEffortTypeData":{"displayText":"400m","value":100,"category":{"typeValue":"Distance"}}},
                {"id":"12","value":230,"streamStartIndex":1,"streamEndIndex":99,
                 "bestEffortTypeData":{"displayText":"1K","category":{"typeValue":"Distance"}}}],
            "achievements":[{"entityId":"12","achievementEntityType":"AllTimeBestEffortFirst"},
                            {"entityId":"11","achievementEntityType":"AllTimeBestEffortSecond"}],
            "streams":{"distance":[0,15,415]}}]}""")
        assertEquals(listOf(2, 1), best.map { it.rank })
        assertEquals("1:10    2:55 /km", best.first().values)
        assertEquals("3:50", best.last().values)
        assertEquals(2, WorkoutResults(best, emptyList(), 0).achievements)
    }
}
