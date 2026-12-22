package dev.stride.reader

import dev.stride.reader.segment.SegmentBoard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SegmentTest {
    @Test fun repeatedAttemptsCarryDifferentIndicesAndOptionalMeasurements() {
        val script = """pageView.segmentEfforts().reset({"efforts":[
          {"id":"101","segment_id":42,"display_name":"Hill","distance":"1.00<abbr> km</abbr>",
           "elapsed_time_raw":242,"start_index":0,"end_index":4,"avg_hr_raw":141.8,"avg_watts_raw":320.3,
           "avg_grade":"5<abbr>%</abbr>","elev_gain":"50<abbr> m</abbr>","static_map_url":"map"},
          {"id":"102","segment_id":42,"name":"Hill","elapsed_time":"4:11","start_index":10,"end_index":14,
           "avg_watts":"<abbr> W</abbr>","avg_hr":"—"}],
          "achievements":[{"segment_effort":{"id":101,"start_date_local":"2026-02-01T10:10:00Z"}}]}, {})"""
        val rows = ResultParser.segments(listOf(script), "7:35 AM on Sunday, February 1, 2026").map { it.segment!! }
        assertEquals(2, rows.size)
        assertEquals("42", rows[0].id)
        assertEquals("map", rows[0].map)
        assertEquals("50 m", rows[0].gain)
        assertEquals("5%", rows[0].grade)
        assertEquals(0..4, rows[0].effort.range)
        assertEquals(10, rows[0].effort.start?.hour)
        assertEquals("4:02 /km, 142 bpm, 320 W", rows[0].effort.stats())
        assertEquals(10..14, rows[1].effort.range)
        assertEquals(7, rows[1].effort.start?.hour)
        assertNull(rows[1].effort.watts)
        assertNull(rows[1].effort.pulse)
    }

    @Test fun onlyVisiblePartOfTheSelectedTrackIsShown() {
        val route = Route.parse("""{"latlng":[[0,0],[1,1],[2,2],[3,3],[4,4],[5,5],[6,6]],
            "privacy":[0,0,0,1,0,0,0]}""")!!
        assertEquals(listOf(listOf(1,2),listOf(4,5)), route.section(1..5)!!.segments.map { it.map { p -> p.index } })
        assertNull(route.section(2..4))
    }

    @Test fun chartResetsTimeAndDistanceAndExcludesOutsideSamples() {
        val data = parseProfile("""{"distance":[0,100,150,200,300],"time":[0,22,32,52,80],
            "altitude":[55,75,80,85,110],"heartrate":[95,120,140,155,190],"watts":[800,110,200,320,500]}""",
            keepStreams = true)!!.streams!!
        val trace = data.section(1..3)!!
        assertEquals(100.0, trace.meters, 0.001)
        assertEquals(10.0, trace.elapsed(.5f)!!, 0.001)
        assertEquals(30.0, trace.elapsed(1f)!!, 0.001)
        assertEquals(150, trace.pulse)
        assertEquals(280, trace.watts)
        assertEquals(10.0, trace.grade(50.0)!!, 0.001)
        assertEquals(200.0, trace.pace.first().value, 0.001)
        assertEquals(400.0, trace.pace.last().value, 0.001)
        assertNull(data.section(2..8))
        assertNull(data.section(3..3))
    }

    @Test fun timeGapTracksChangesOfLeadAcrossDifferentGpsLengthsAndSamplePositions() {
        fun trace(distance: List<Double>, time: List<Double>) = SegmentStreams(
            distance, time, emptyList(), emptyList(), emptyList(), false
        ).section(distance.indices)!!
        val current = trace(listOf(0.0, 25.0, 100.0), listOf(0.0, 8.0, 44.0))
        val previous = trace(listOf(0.0, 51.0, 102.0), listOf(0.0, 18.0, 40.0))
        val gap = current.timeGap(previous)
        assertEquals(listOf(Point(0.0, 0.0), Point(25.0, -1.0), Point(50.0, 2.0), Point(100.0, 4.0)), gap)
        assertEquals(3.0, gap.interpolate(75.0)!!, 0.001)
        assertTrue(current.timeGap(current).all { it.value == 0.0 })
        assertTrue(current.timeGap(trace(listOf(0.0, 50.0, 100.0), listOf(0.0, 20.0))).isEmpty())
    }

    @Test fun leaderboardReadsClickableTargetsAndChecksServerFilter() {
        val json = """{"filter":"overall","gender":"F","top_results_count":11,"per_page":10,
            "top_results":[{"rank":1,"id":"845","activity_id":919,"athlete_id":22,"display_name":"A &amp; B",
            "start_date_local":"Oct 1, 2026","start_date_local_raw":"2026-10-01T10:15:00Z",
            "elapsed_time":"23:01","avg_speed":"5:03<abbr> /km</abbr>",
            "photo":"https://example.test/a","avg_heart_rate":"158","avg_watts":"344<abbr> W</abbr>"}]}"""
        val page = SegmentPage.parse(json, null, BoardFilter.WOMEN, 1)
        val row = page.rows.single()
        assertTrue(page.more)
        assertFalse(SegmentPage.parse(json, null, BoardFilter.WOMEN, 2).more)
        assertEquals("919", row.activityId)
        assertEquals("22", row.person?.id)
        assertEquals("A & B", row.person?.name)
        assertNotNull(row.person?.avatar)
        assertEquals(10, row.start?.monthValue)
        assertEquals(15, row.start?.minute)
        assertEquals("5:03 /km, 158 bpm, 344 W", row.stats())
        assertThrows(IllegalArgumentException::class.java) { SegmentPage.parse(json, null, BoardFilter.MINE, 1) }
        assertThrows(IllegalArgumentException::class.java) { SegmentPage.parse(json, null, BoardFilter.MEN, 1) }
        assertTrue(BoardFilter.MINE.url("42", 2).contains("filter_type=my_results"))
        assertTrue(BoardFilter.ALL.url("42", 1).contains("gender=overall"))
        assertTrue(BoardFilter.MEN.url("42", 1).contains("gender=male"))
        assertThrows(IllegalArgumentException::class.java) { BoardFilter.ALL.url("42/3", 1) }
    }

    @Test fun historySortedByDatePreservesRepeatedAttemptsAndIgnoresFutureRecord() {
        val current = SegmentEffort("10", 310.0, "7", "2026-10-04", range = 40..49)
        val data = listOf(current.copy(id = "7", seconds = 320.0, activityId = "3", date = "Feb 4, 2026"),
            current.copy(id = "11", seconds = 280.0, range = 60..69),
            current.copy(id = "9", seconds = 300.0, range = 30..39),
            current.copy(id = "12", seconds = 240.0, activityId = "17", date = "2026-11-02"),
            current.copy(watts = 222))
        val rows = personalResults(data, current, true)
        assertEquals(listOf("12", "11", "10", "9", "7"), rows.map { it.id })
        assertEquals(222, rows[2].watts)
        assertEquals("9", previousBest(rows, current)?.id)
        assertNull(previousBest(rows, rows.last()))
        assertTrue(personalResults(emptyList(), current, false).isEmpty())
    }

    @Test fun repeatedServerPageStopsWithoutDuplicateRows() = runBlocking {
        val board = SegmentBoard()
        val row = SegmentEffort("42", 300.0)
        board.load(true) { SegmentPage(listOf(row), true, 42) }
        assertFalse(board.failed)
        assertTrue(board.incomplete)
        assertEquals(1, board.rows.size)
    }

    @Test fun pageMetadataIncludesCanonicalRouteAndRecord() {
        val html = """<script id="__NEXT_DATA__">{"props":{"pageProps":{
          "segmentId":"1","viewingAthlete":{"id":"55"},"starCount":3,"athleteEffortCount":15,
          "measurements":{"distance":2345,"elevGain":123.4,"avgGrade":4.04},
          "streams":{"location":[[0,0],[1,1],[2,2]]},
          "athletePrEffort":{"id":"5","temporality":{"startDateLocal":"2026-02-01T10:00:00Z"},
            "activity":{"id":700},"timing":{"elapsedTime":600}}
        }}}</script>"""
        val segment = sampleSegments().first().segment!!
        val page = SegmentOverview.parse(html, segment)
        assertEquals(3, page.route?.segments?.single()?.size)
        assertEquals("2.35 km", page.segment.distance)
        assertEquals("123 m", page.segment.gain)
        assertEquals("4.0%", page.segment.grade)
        assertEquals(15, page.count)
        assertEquals("700", page.record?.activityId)
        assertEquals("10:00", page.record?.time)
        assertEquals("55", page.viewer)
        assertThrows(IllegalArgumentException::class.java) { SegmentOverview.parse(html, segment.copy(id = "2")) }
    }

    @Test fun fullBoardHasNumericSpeedAndDifferentAthleteAndActivityIds() {
        val body = """{"filter":{"filterType":"all"},"genderFilter":"male","totalCount":1,
          "leaderboard":[{"effortId":11,"athleteIdStr":"22","activityIdStr":"33","rank":1,
          "startDateLocal":"2026-10-01T07:15:00","displayName":"A B","avgSpeed":4.0,
          "avgHr":150,"avgWatts":null,"elapsedTime":500,"avatar":"https://example.test/a"}]}"""
        val page = SegmentPage.parse(body, 2000.0, BoardFilter.MEN, 1)
        val attempt = page.rows.single()
        assertFalse(page.more)
        assertEquals("11", attempt.id)
        assertEquals("22", attempt.person?.id)
        assertEquals("33", attempt.activityId)
        assertEquals("4:10 /km, 150 bpm", attempt.stats())
        assertThrows(IllegalArgumentException::class.java) { SegmentPage.parse(body, 2000.0, BoardFilter.MINE, 1) }
    }

    @Test fun personalPagesResumeAfterFailureWithoutLosingLoadedAttempts() = runBlocking {
        val board = SegmentBoard()
        board.load(true) { page ->
            if (page == 2) throw java.io.IOException()
            SegmentPage(listOf(SegmentEffort("1", 210.0)), true, 2)
        }
        assertTrue(board.failed)
        assertEquals(2, board.page)
        board.load(true) { SegmentPage(listOf(SegmentEffort("2", 240.0)), false, 2) }
        assertEquals(listOf("1", "2"), board.rows.map { it.id })
        assertFalse(board.failed)
        assertFalse(board.more)
    }
}
