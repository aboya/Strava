package dev.stride.reader

import dev.stride.reader.record.*
import kotlin.math.hypot
import org.junit.Assert.*
import org.junit.Test

/** The curves of the stadiums alone. How a run is laid on them: [StadiumTrackTest]. */
class StadiumShapeTest {
    @Test fun lanesHaveTheirPublishedLengths() {
        val standard = (1..9).map { StadiumLane(StadiumType.M400, it).lapMeters }
        listOf(400.0, 407.04, 414.70, 422.37, 430.03, 437.70, 445.37, 453.03, 460.70).zip(standard) { a, b -> assertEquals(a, b, 0.01) }
        assertEquals(200.0, StadiumLane(StadiumType.M200, 1).lapMeters, 0.01)
        assertEquals(223.0, StadiumLane(StadiumType.M200, 4).lapMeters, 0.01)
        assertNull(StadiumLane.of("M200", 7))
        assertNull(StadiumLane.of("M999", 1))
    }

    @Test fun everyStadiumIsAsLongAsItsName() {
        for (type in StadiumType.entries) {
            val name = if (type.length == 333) 333.33 else type.length.toDouble()
            assertEquals(type.name, name, StadiumLane(type).lapMeters, 0.03)
            // The line is closed and without corners.
            val shape = LaneShape(StadiumLane(type, type.lanes))
            val points = (0..5000).map { shape.place(shape.lap * it / 5000) }
            assertEquals(type.name, shape.lap, points.zipWithNext { a, b -> hypot(b.first - a.first, b.second - a.second) }.sum(), 0.01)
        }
        // The segment of a double bend track, as World Athletics publishes it.
        val far = (0..5000).maxOf { LaneShape(StadiumType.M400D51, 0.0).run { place(lap * it / 5000).first } }
        assertEquals(79.997 / 2 + 35.058, far, 0.01)
    }

    @Test fun aPlaceOfTheLaneIsFoundAgain() {
        for (lane in StadiumType.entries.map { StadiumLane(it, it.lanes) }) {
            val shape = LaneShape(lane)
            for (k in 0 until 100) for (offset in listOf(-3.0, 0.0, 5.0)) {
                val along = shape.lap * k / 100
                val (u, v) = shape.place(along, offset)
                val spot = shape.locate(u, v)
                assertEquals(0.0, shape.step(along, spot.along), 1e-6)
                assertEquals(offset, spot.offset, 1e-6)
            }
        }
    }
}
