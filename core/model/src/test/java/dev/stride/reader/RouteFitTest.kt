package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class RouteFitTest {
    private val beside = MapInsets(210.0, 90.0, 66.0, 16.0)
    private val above = MapInsets(16.0, 90.0, 66.0, 418.0)

    // Screen position in dp from the upper left corner, as the map draws it.
    private fun Camera.screen(p: MapPoint): Pair<Double, Double> {
        val a = Math.toRadians(bearing)
        val dx = (p.x - x) * scale
        val dy = (p.y - y) * scale
        return Pair(dx * cos(a) - dy * sin(a) + 206, dx * sin(a) + dy * cos(a) + 390)
    }

    private fun check(route: Route, area: MapInsets, bearing: Double) {
        val camera = route.fitBeside(412.0, 780.0, listOf(beside, above), bearing)
        assertEquals(bearing, camera.bearing, 0.0)
        val points = route.segments.flatten().map { camera.screen(it) }
        val left = points.minOf { it.first } - area.left
        val right = 412 - area.right - points.maxOf { it.first }
        val top = points.minOf { it.second } - area.top
        val bottom = 780 - area.bottom - points.maxOf { it.second }
        // Centered in the area and touching two of its sides.
        assertEquals(left, right, 1e-3)
        assertEquals(top, bottom, 1e-3)
        assertEquals(0.0, minOf(left, top), 1e-3)
        assertTrue(maxOf(left, top) >= -1e-3)
    }

    private fun line(dx: Double, dy: Double) =
        Route(listOf(listOf(MapPoint(.6, .3), MapPoint(.6 + dx / 2, .3 + dy / 3), MapPoint(.6 + dx, .3 + dy))))

    @Test fun aTallPieceGoesBesideThePanelAndAWideOneAboveIt() {
        check(line(2e-6, 2e-5), beside, 0.0)
        check(line(2e-5, 2e-6), above, 0.0)
    }

    @Test fun aTurnedMapKeepsItsBearing() {
        check(line(2e-5, 2e-6), beside, 90.0)
        check(line(2e-6, 2e-5), above, 270.0)
    }

    @Test fun aTinyPieceIsNotMagnifiedBeyondTheLimit() {
        assertEquals(18.0, line(1e-12, 0.0).fitBeside(412.0, 780.0, listOf(beside)).zoom, 0.0)
    }
}
