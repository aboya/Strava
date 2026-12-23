package dev.stride.reader

import dev.stride.reader.record.CursorFollow
import dev.stride.reader.record.RecordingState
import dev.stride.reader.record.cursorAzimuth
import dev.stride.reader.record.recordRoute
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CursorFollowTest {
    private val a = MapPoint(.5, .5)
    private val b = MapPoint(.6, .6)
    private fun CursorFollow.at() = camera.value?.let { MapPoint(it.x, it.y) }

    @Test fun mapGoesWithTheCursorAndKeepsTheZoom() {
        val follow = CursorFollow()
        follow.moved(null)
        assertNull(follow.camera.value)
        follow.moved(a)
        assertEquals(16.5, follow.camera.value!!.zoom, 0.0)
        follow.camera.value = Camera(.1, .1, 14.0, 30.0)
        follow.moved(b)
        assertEquals(Camera(.6, .6, 14.0, 30.0), follow.camera.value)
        // A view of the whole region is useless for a run.
        follow.camera.value = Camera(.1, .1, 8.0)
        follow.moved(b)
        assertEquals(16.5, follow.camera.value!!.zoom, 0.0)
    }

    @Test fun gestureLetsTheMapGoForAWhile() = runBlocking {
        val follow = CursorFollow()
        follow.moved(a)
        follow.gesture()
        follow.moved(b)
        assertEquals(a, follow.at())
        val back = async(start = CoroutineStart.UNDISPATCHED) { follow.comeBack() }
        assertTrue(follow.away)
        back.cancel()
        // The button brings it back at once.
        follow.toggle(b)
        assertFalse(follow.away)
        assertEquals(b, follow.at())
    }

    @Test fun buttonTurnsFollowingOff() {
        val follow = CursorFollow()
        follow.moved(a)
        follow.toggle(a)
        assertFalse(follow.on)
        follow.moved(b)
        follow.gesture()
        assertEquals(0, follow.gestures)
        assertEquals(a, follow.at())
        follow.toggle(b)
        assertTrue(follow.on)
        assertEquals(b, follow.at())
    }

    @Test fun wholeTrackStaysInViewUntilThePauseIsOver() {
        val follow = CursorFollow()
        follow.fitted(hasTrack = true, a)
        assertTrue(follow.away)
        assertNull(follow.at())
        val short = CursorFollow()
        short.fitted(hasTrack = false, a)
        assertFalse(short.away)
        assertEquals(a, short.at())
    }

    @Test fun mapAndArrowBeforeTheFirstPoints() {
        assertEquals(listOf(listOf(a, b)), recordRoute(listOf(a, b), null).segments)
        assertEquals(2, recordRoute(listOf(a), b).segments.single().size)
        assertEquals(2, recordRoute(emptyList(), null).segments.single().size)
        val state = RecordingState(trackBearingDeg = 10f, compassAzimuthDeg = 200f)
        assertEquals(10f, state.cursorAzimuth)
        assertEquals(200f, state.copy(hasCompass = true).cursorAzimuth)
        assertEquals(10f, state.copy(hasCompass = true, compassAzimuthDeg = null).cursorAzimuth)
    }
}
