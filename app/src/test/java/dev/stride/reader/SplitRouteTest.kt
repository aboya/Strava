package dev.stride.reader

import androidx.compose.ui.geometry.Offset
import dev.stride.reader.workout.splitRoute
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class SplitRouteTest {
    // Neighbours are 0.2 px apart, as on a long run shown whole.
    private val circle = List(3142) { i ->
        val a = 2 * PI * i / 3142
        Offset((200 + 100 * cos(a)).toFloat(), (200 + 100 * sin(a)).toFloat())
    }

    @Test fun denseTrackKeepsItsShape() {
        val split = splitRoute(circle, 1000..2000)
        assertEquals(1, split.kept.size)
        assertEquals(2, split.other.size)
        val drawn = (split.kept + split.other).flatten()
        assertTrue(circle.all { p -> drawn.any { (it - p).getDistance() < 1.1f } })
        // Still thinned.
        assertTrue(drawn.size < circle.size / 2)
        for (line in split.kept + split.other) for ((a, b) in line.zipWithNext()) assertTrue((a - b).getDistance() < 1.5f)
    }

    @Test fun partsMeetAndLostPositionsBreakTheLine() {
        val points = listOf(0f, 10f, 20f, null, 40f, 50f, 60f).map { x -> x?.let { Offset(it, 0f) } }
        val split = splitRoute(points, 1..4)
        fun xs(lines: List<List<Offset>>) = lines.map { line -> line.map { it.x } }
        assertEquals(listOf(listOf(0f, 10f, 20f), listOf(40f)), xs(split.kept))
        assertEquals(listOf(listOf(0f), listOf(40f, 50f, 60f)), xs(split.other))
        // The whole track is hidden.
        assertTrue(splitRoute(points, -1..-1).kept.isEmpty())
    }
}
