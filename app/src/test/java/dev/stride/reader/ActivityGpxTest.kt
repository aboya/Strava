package dev.stride.reader

import org.junit.Assert.*
import org.junit.Test
import java.io.StringWriter
import java.time.Instant

class ActivityGpxTest {
    private val body = """{"latlng":[[34.1,33.1],[34.1001,33.1001],[34.1002,33.1002],[34.1003,33.1003],[34.1004,33.1004]],
        "privacy":[false,false,true,false,false],"time":[0,1.5,3,4,6]}"""

    @Test fun startComesOnlyFromThisActivityRow() {
        val script = """{"activity":{"run":{"id":42,"athlete_id":7,"name":"Morning","upload_id":9,""" +
            """"start_date":"2026-12-01T05:10:11Z","has_heartrate":true}}}"""
        assertEquals(Instant.parse("2026-12-01T05:10:11Z"), WorkoutHtml.start(listOf("x", script), "42"))
        assertNull(WorkoutHtml.start(listOf(script), "43"))
        assertNull(WorkoutHtml.start(listOf(script), null))
        // A date inside a nested object belongs to another record.
        assertNull(WorkoutHtml.start(listOf(script.replace("\"start_date\"", "\"x\":{\"start_date\"").replace("}}}", "}}}}")), "42"))
    }

    @Test fun everyVisiblePointKeepsItsSampleTime() {
        val gpx = activityTrack(body, Instant.parse("2026-12-01T05:10:11Z"), GpxClock.PAGE)
        assertEquals(GpxClock.PAGE, gpx.clock)
        // The privacy sample splits the track and has no point.
        assertEquals(listOf(2, 2), gpx.track.lines.map { it.size })
        val xml = StringWriter().also { writeGpx(it, "Run", gpx.track) }.toString()
        val times = Regex("<time>([^<]+)</time>").findAll(xml).map { it.groupValues[1] }.toList()
        assertEquals(listOf("2026-12-01T05:10:11Z", "2026-12-01T05:10:12.500Z", "2026-12-01T05:10:15Z",
            "2026-12-01T05:10:17Z"), times)
        assertEquals(4, RouteGpx(xml).points)
    }

    @Test fun withoutAStartTheTrackIsRelative() {
        val gpx = activityTrack(body, null, GpxClock.FLYBY)
        assertEquals(GpxClock.RELATIVE, gpx.clock)
        assertEquals("1970-01-01T00:00:00Z", gpx.track.times!!.getValue(0))
    }

    @Test fun aSegmentEffortGivesTheStart() {
        val times = streamTimes(body)
        val effort = SegmentEffort("1", 3.0, range = 3..4, startInstant = Instant.parse("2026-12-01T05:10:15Z"))
        val undated = SegmentEffort("2", 3.0, range = 0..1)
        assertEquals(Instant.parse("2026-12-01T05:10:11Z"), segmentStart(listOf(undated, effort), times))
        assertNull(segmentStart(listOf(undated), times))
        assertNull(segmentStart(listOf(effort.copy(range = 9..10)), times))
    }

    @Test fun timeGoingBackRejectsTheTrack() {
        assertThrows(IllegalArgumentException::class.java) {
            activityTrack(body.replace("[0,1.5,3,4,6]", "[0,1.5,3,4,2]"), null, GpxClock.RELATIVE)
        }
    }
}
