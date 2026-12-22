package dev.stride.reader

import dev.stride.reader.map.climbed
import org.junit.Assert.*
import org.junit.Test

class RouteTest {
    // The map point drawn at this screen offset from the center, in dp.
    private fun Camera.under(dx: Double, dy: Double): Pair<Double, Double> {
        val (mx, my) = unturn(dx, dy)
        return Pair(x + mx / scale, y + my / scale)
    }

    @Test fun turningKeepsThePlaceUnderTheFingers() {
        val camera = Camera(.5, .4, 12.0, 30.0)
        val before = camera.under(80.0, -40.0)
        val after = camera.turn(80.0, -40.0, 47.0)
        assertEquals(77.0, after.bearing, 1e-9)
        val (x, y) = after.under(80.0, -40.0)
        assertEquals(before.first, x, 1e-12)
        assertEquals(before.second, y, 1e-12)
        assertEquals(350.0, Camera(.5, .5, 10.0, 20.0).turn(0.0, 0.0, -30.0).bearing, 1e-9)
    }

    @Test fun climbSoFarIgnoresJitterAndEndsAtTheProfileGain() {
        val data = parseProfile("""{"distance":[0,100,200,300,400],"time":[0,30,60,90,120],
            "altitude":[100,100.5,103,102,106]}""")!!
        val climb = climbed(data.altitude)
        assertEquals(listOf(0.0, 0.0, 2.0, 2.0, 5.0), climb.map { it.value })
        assertEquals(data.gain, climb.last().value.toInt())
    }

    @Test fun panFollowsTheFingerOnATurnedMap() {
        val camera = Camera(.5, .5, 12.0, 90.0)
        val place = camera.under(0.0, 0.0)
        // Dragging right by 100 dp brings the place that was at the center 100 dp to the right.
        val moved = camera.move(0.0, 0.0, 100.0, 0.0, 1.0)
        val (x, y) = moved.under(100.0, 0.0)
        assertEquals(place.first, x, 1e-12)
        assertEquals(place.second, y, 1e-12)
    }
}
