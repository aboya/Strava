package dev.stride.reader

import dev.stride.reader.record.*
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.asinh
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** The maps here are painted by the test, as tiles of a flat colour with a border. */
class StadiumMapTest {
    private val lat = 41.0
    private val lon = 29.0
    private val mx = 111_195.0 * cos(lat * PI / 180)

    /** [colour] of the place (x east, y north in meters from [lat], [lon]). */
    private fun map(side: Int, colour: (Double, Double) -> Int) = MapPictures { tile ->
        val world = 1 shl tile.z
        MapPicture(side, side, IntArray(side * side) { i ->
            val px = tile.x + (i % side + 0.5) / side
            val py = tile.y + (i / side + 0.5) / side
            val la = atan(sinh(PI * (1 - 2 * py / world))) * 180 / PI
            colour((px / world * 360 - 180 - lon) * mx, (la - lat) * 111_195.0)
        })
    }

    private fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b
    private val ground = rgb(236, 236, 224)
    private val border = rgb(172, 190, 130)
    private val field = rgb(218, 230, 190)
    private val paint = rgb(120, 120, 120)

    // Turned by [angle], its centre at (3, -4).
    private fun drawn(line: LoopLine, angle: Double, colour: (Double, Double, Double) -> Int?): (Double, Double) -> Int = { x, y ->
        val dx = x - 3
        val dy = y + 4
        val u = dx * cos(angle) + dy * sin(angle)
        val v = -dx * sin(angle) + dy * cos(angle)
        val offset = line.locate(u, v).offset
        colour(offset, u, v) ?: if (offset < -0.4) field else if (offset < 0.4) border else ground
    }

    private fun near(type: StadiumType, angle: Double) = type.line(type.outset(2)).let { line ->
        val places = (0 until 200).map { line.place(it * line.lap / 200) }
        StadiumPlace(lat, lon, angle, 2 * places.maxOf { it.first }, 2 * places.maxOf { it.second })
    }

    private fun check(where: String, angle: Double, found: StadiumPlace?) {
        requireNotNull(found) { where }
        assertEquals(where, 3.0, (found.lon - lon) * mx, 0.3)
        assertEquals(where, -4.0, (found.lat - lat) * 111_195.0, 0.3)
        assertEquals(where, 0.0, turn(angle, found.angle), 0.004)
    }

    @Test fun everyStadiumIsFoundOnBothKindsOfTiles() = runBlocking {
        for ((k, type) in StadiumType.entries.withIndex()) {
            val angle = k * 0.4
            // The other end of the stadium is as good.
            check(type.name, angle, stadiumOnMap(near(type, angle + PI + 0.08), map(if (k % 2 == 0) 256 else 512, drawn(type.line(0.0), angle) { _, _, _ -> null })))
        }
    }

    // Wherever the pixels happen to lie.
    @Test fun aCoarseMapIsEnoughAtAnyPlace() {
        val line = StadiumType.M200.line(0.0)
        for (meters in listOf(0.25, 0.45, 0.6)) for (k in 0 until 20) {
            val angle = if (k < 10) 0.0 else k * 0.1
            val x = 200 + k * 0.1
            val y = 200 + k * 0.37
            val side = 420
            val picture = MapPicture(side, side, IntArray(side * side) { i ->
                val dx = (i % side + 0.5 - x) * meters
                val dy = (y - i / side - 0.5) * meters
                if (line.locate(dx * cos(angle) + dy * sin(angle), -dx * sin(angle) + dy * cos(angle)).offset < 0) field else ground
            })
            val found = drawnStadium(picture, meters, x, y, near(StadiumType.M200, angle))
            requireNotNull(found) { "$meters $k" }
            assertEquals(x, found.x, 0.5)
            assertEquals(y, found.y, 0.5)
            assertEquals(0.0, turn(angle, found.angle), 0.004)
            assertEquals(78.8, found.length, 0.5)
            assertEquals(36.0, found.width, 0.5)
        }
    }

    // The whole track with the field, its name on it and the shading of a hill.
    @Test fun aRingWithAFieldAndAnUnevenColourIsFoundToo() = runBlocking {
        val random = Random(4)
        val map = map(512, drawn(StadiumType.M400.line(0.0), 0.3) { offset, u, v ->
            when {
                abs(u) < 12 && abs(v) < 3 && random.nextInt(3) == 0 -> paint
                abs(u) < 50 && abs(v) < 33 -> field
                offset < 9 -> (u / 20).toInt().let { rgb(200 + it, 120 + it, 100 + it) }
                else -> null
            }
        })
        check("ring", 0.3, stadiumOnMap(near(StadiumType.M400, 0.25), map))
    }

    @Test fun aFieldInsideOfTheLaneShowsTheDirectionToo() = runBlocking {
        suspend fun field(type: StadiumType, angle: Double, length: Double, width: Double, side: Int = 512) =
            stadiumOnMap(near(type, angle + 0.07), map(side, drawn(type.line(0.0), angle) { _, u, v -> if (abs(u) < length / 2 && abs(v) < width / 2) field else ground }))
        for (side in listOf(256, 512)) for (k in 0 until 8) {
            for ((type, size) in listOf(StadiumType.M400 to (105.0 to 68.0), StadiumType.M200 to (60.0 to 28.0), StadiumType.M200S60 to (65.0 to 22.0))) {
                val found = field(type, k * 0.4, size.first, size.second, side)
                check("$type $k", k * 0.4, found)
                assertTrue(requireNotNull(found).field)
                assertEquals(size.first, found.length, 1.0)
                assertEquals(size.second, found.width, 1.0)
            }
        }
        assertNull("one of several", field(StadiumType.M400, 0.3, 40.0, 20.0))
        assertNull("across", field(StadiumType.M400, 0.3, 45.0, 90.0))
        assertNull("over the lane", field(StadiumType.M400, 0.3, 150.0, 80.0))
    }

    // A field that is not in the middle: the stadium around it knows better.
    @Test fun anOvalIsBetterThanTheFieldInIt() = runBlocking {
        val found = stadiumOnMap(near(StadiumType.M400, 0.3), map(512, drawn(StadiumType.M400.line(0.0), 0.3) { _, u, v ->
            if (abs(u - 5) < 50 && abs(v - 1) < 32) paint else null }))
        check("oval", 0.3, found)
        assertFalse(requireNotNull(found).field)
    }

    @Test fun nothingElseIsTakenForAStadium() = runBlocking {
        val near = near(StadiumType.M200, 0.0)
        fun box(length: Double, width: Double) = map(512) { x, y -> if (abs(x) < length / 2 && abs(y) < width / 2) field else ground }
        assertNull("plain", stadiumOnMap(near, map(256) { _, _ -> ground }))
        assertNull("pitch", stadiumOnMap(near, box(80.0, 36.0)))
        assertNull("road", stadiumOnMap(near, box(900.0, 12.0)))
        assertNull("circle", stadiumOnMap(near, map(512) { x, y -> if (hypot(x, y) < 25) field else ground }))
        val angle = 0.5
        assertNull("turned", stadiumOnMap(near, map(512, drawn(StadiumType.M200.line(0.0), angle) { _, _, _ -> null })))
        assertNull("far", stadiumOnMap(near.copy(lat = lat + 0.0002), map(512, drawn(StadiumType.M200.line(0.0), 0.0) { _, _, _ -> null })))
    }
}
