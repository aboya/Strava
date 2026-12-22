package dev.stride.reader

import dev.stride.reader.workout.FlybyPlayback
import org.junit.Assert.*
import org.junit.Test

class FlybyTest {
    private val reference = """{"id":11,"athleteId":1,"distance":1609.344}"""

    @Test fun mainAppearsOnceAndDifferentActivitiesByOneAthleteAreKept() {
        val entries = parseFlybyMatches("""{
            "activity":$reference,
            "athletes":{"1":{"firstName":"А"},"2":{"firstName":"Б"}},
            "matches":[
              {"otherActivity":{"id":21,"athleteId":2},"correlation":{"correlation":0,"closestDistance":33,"spatialCorrelation":0.65}},
              {"otherActivity":{"id":22,"athleteId":2},"correlation":{"correlation":0.6,"closestDistance":1}},
              {"otherActivity":{"id":"../","athleteId":3}},
              {"otherActivity":$reference}
            ]}""", "11")
        assertEquals(listOf("11", "22", "21"), entries.map { it.id })
        assertEquals(1609.344, entries.first().meters!!, .001)
        assertFalse(entries[1].crossing)
        assertTrue(entries[2].crossing)
        assertEquals("Б", entries[2].name)
        assertEquals(.65, entries[2].spatial!!, .001)
    }

    @Test fun soloActivityDoesNotNeedMatches() {
        val json = """{"activity":$reference}"""
        assertEquals("11", parseFlybyMatches(json, "11").single().id)
        assertThrows(IllegalArgumentException::class.java) { parseFlybyMatches(json, "12") }
    }

    private fun point(t: Int, lon: Int) = """{"time":${1700000000L + t},"point":{"lat":0,"lng":$lon}}"""
    private fun track(vararg rows: String) = parseFlybyTrack("""{"stream":[${rows.joinToString()}]}""")

    @Test fun absoluteTimePreservesStaggeredStartsAndSubsecondMotion() {
        val a = track(point(0, 0), point(10, 10))
        val b = track(point(3, 0), point(7, 8))
        assertNull(b.at(a.start))
        assertNull(b.at(a.end))
        assertEquals(0.0, b.at(b.start)!!.longitude, 1e-8)
        assertEquals(8.0, b.at(b.end)!!.longitude, 1e-8)
        assertEquals(4.5, a.at(a.start + 4.5)!!.longitude, 1e-8)
        assertEquals(3.0, b.at(a.start + 4.5)!!.longitude, 1e-8)
    }

    @Test fun missingPositionsSplitTheRouteAndDoNotDrawAcrossGaps() {
        val route = track(point(0, 179), point(1, -179), point(1, 25), "null", point(3, -178), point(6, -172))
        assertEquals(2, route.route.segments.size)
        assertNull(route.at(route.start + 2))
        assertEquals(1.0, route.at(route.start + .5)!!.x, 1e-8)
        assertThrows(IllegalArgumentException::class.java) { track(point(5, 0)) }
    }

    @Test fun playerHonorsPauseSeekSpeedFinishAndReplay() {
        val player = FlybyPlayback(100.0, 200.0)
        player.toggle()
        player.advance(.5)
        assertEquals(115.0, player.time, .001)
        player.seeking = true
        player.time = 150.0
        player.advance(4.0)
        assertEquals(150.0, player.time, .001)
        player.seeking = false
        player.speedIndex = 0
        player.advance(1.0)
        player.toggle()
        player.advance(40.0)
        assertEquals(151.0, player.time, .001)
        player.toggle()
        player.advance(100.0)
        assertEquals(player.end, player.time, .001)
        assertFalse(player.playing)
        player.toggle()
        assertTrue(player.playing)
        assertEquals(player.start, player.time, .001)
    }

    @Test fun recordingDeviceCanComeFromDetailsOutsideFeed() {
        val html = """<div class="activity-summary"><h1 class="activity-name">Бег</h1></div>
            <div class="device-section"><div class="device spans8">Часы</div></div>"""
        val item = Workout("11", "А", "", "Бег", "", emptyList(), 0, 0)
        assertEquals("Часы", WorkoutHtml.details(html, item).workout.device)
    }
}
