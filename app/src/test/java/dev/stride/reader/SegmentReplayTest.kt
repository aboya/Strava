package dev.stride.reader

import dev.stride.reader.segment.attemptGap
import org.junit.Assert.*
import org.junit.Test

class SegmentReplayTest {
    // Samples every 10 m. The effort covers samples 2..12, 100 m, at seconds per sample.
    private fun body(step: Double, privacy: Int? = null): String {
        val n = 15
        val time = (0 until n).joinToString(",") { (it * step).toString() }
        val distance = (0 until n).joinToString(",") { (it * 10.0).toString() }
        val latlng = (0 until n).joinToString(",") { "[34.0,${33.0 + it * .0001}]" }
        val hidden = (0 until n).joinToString(",") { (it == privacy).toString() }
        return """{"time":[$time],"distance":[$distance],"latlng":[$latlng],"privacy":[$hidden]}"""
    }

    @Test fun attemptCountsFromItsOwnStart() {
        val path = attemptPath(body(3.0), 2..12)
        assertEquals(0.0, path.track.start, 0.0)
        assertEquals(30.0, path.track.end, 1e-9)
        assertEquals(100.0, path.meters, 1e-9)
        assertEquals(11, path.track.route.segments.single().size)
        assertEquals(.5, path.fraction(15.0)!!, 1e-9)
        assertNull(path.fraction(31.0))
        assertEquals(15.0, path.reached(.5)!!, 1e-9)
        // Points are numbered for FlybyTrack, which looks times up by index.
        assertNotNull(path.track.at(15.0))
    }

    @Test fun timeAheadComparesTheSameSecondFromEachStart() {
        val fast = attemptPath(body(3.0), 2..12)
        val slow = attemptPath(body(4.0), 2..12)
        // After 12 s the slow attempt has covered 30 m. The fast one passed there at 9 s.
        assertEquals(-3, attemptGap(fast, slow)(12.0))
        // The fast attempt at 12 s is at 40 m. The slow one reaches it at 16 s.
        assertEquals(4, attemptGap(slow, fast)(12.0))
        assertEquals(0, attemptGap(fast, fast)(12.0))
        // After its finish an attempt has no gap.
        assertNull(attemptGap(slow, fast)(35.0))
    }

    @Test fun privacyGapSplitsTheTrackButNotTheClock() {
        val path = attemptPath(body(3.0, privacy = 7), 2..12)
        assertEquals(listOf(5, 5), path.track.route.segments.map { it.size })
        assertEquals(.5, path.fraction(15.0)!!, 1e-9)
        assertNull(path.track.at(15.0))
    }

    @Test fun badRangesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { attemptPath(body(3.0), 2..40) }
        assertThrows(IllegalArgumentException::class.java) { attemptPath(body(3.0), 5..5) }
    }
}
