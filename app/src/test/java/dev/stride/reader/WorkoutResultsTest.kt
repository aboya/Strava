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
              {"name":"Hill","entry_type":"pr","effort_rank":2,"avg_watts":"215<abbr> W</abbr>"},
              {"name":"Hidden","hidden_by_athlete":true}],
              "hidden_efforts":[{"name":"Other"}]}, { parse: true })
            pageView.activity().set({shoes: []})
            </script>
        """
        val segments = WorkoutHtml.details(html, item).segments
        assertEquals(3, segments.size)
        assertTrue(segments.first().starred)
        assertEquals("215 Вт", segments.last().values)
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

    @Test fun segmentsPreferReportedMeasurementsAndFillGapsFromEachPass() {
        val rows = ResultParser.segments(listOf("""pageView.segmentEfforts().reset({"efforts":[
            {"id":1,"segment_id":42,"name":"Hill","elapsed_time_raw":20,"start_index":0,"end_index":2,
             "avg_hr_raw":142,"avg_watts_raw":285.5},
            {"id":2,"segment_id":42,"name":"Hill","elapsed_time_raw":30,"start_index":2,"end_index":4},
            {"id":3,"segment_id":42,"name":"Hill","elapsed_time_raw":30,"start_index":4,"end_index":7}
        ]}, {})"""))
        val streams = parseProfile("""{"distance":[0,50,100,150,200],"time":[0,10,20,30,50],
            "watts":[0,200,200,180,300],"heartrate":[0,120,120,130,160],
            "resting":[false,false,false,true,false]}""", keepStreams = true)!!.streams!!
        val results = WorkoutResults(emptyList(), rows.map { it.withMeasurements(streams) }, 0)
        assertEquals("0:20    142 bpm    286 Вт", results.highlights.first().values)
        assertEquals("0:30    160 bpm    300 Вт", results.segments[1].values)
        val trace = streams.section(rows[1].range)!!
        assertEquals(results.segments[1].watts, trace.watts)
        assertEquals(results.segments[1].pulse, trace.pulse)
        assertEquals("0:30", results.segments.last().values)
    }

    @Test fun bestEffortUsesTimeWeightedWattsOnlyInsideItsOwnRange() {
        val body = """{"activities":[{"bestEfforts":[
            {"value":60,"streamStartIndex":1,"streamEndIndex":4,
             "bestEffortTypeData":{"displayText":"400m","category":{"typeValue":"Distance"}}}],
            "streams":{"distance":[0,20,100,300,420,600],"time":[0,5,15,35,65,90],
            "power":[800,900,0,null,320,900]}}]}"""
        val best = ResultParser.best(body).single()
        assertEquals("1:00    2:30 /km    240 Вт", best.values)
        val missing = ResultParser.best(body.replace("[800,900,0,null,320,900]", "null")).single()
        assertEquals("1:00    2:30 /km", missing.values)
        val streams = parseProfile("""{"distance":[0,20,100,300,420,600],"time":[0,5,15,35,65,90],
            "watts_calc":[800,900,200,500,280,900],"resting":[false,false,false,true,false,false]}""",
            keepStreams = true)!!.streams!!
        assertEquals("1:00    2:30 /km    ≈ 260 Вт", missing.withMeasurements(streams).values)
        assertEquals(best, best.withMeasurements(streams))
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
