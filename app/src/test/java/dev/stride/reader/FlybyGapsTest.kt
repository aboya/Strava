package dev.stride.reader

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.stride.reader.workout.FlybyPlayback
import dev.stride.reader.workout.flybyLabelBounds
import dev.stride.reader.workout.flybyLabelDistance
import dev.stride.reader.workout.flybyMarkerBounds
import org.junit.Assert.*
import org.junit.Test

class FlybyGapsTest {
    @Test fun badgesUseAllEightDirectionsAndStayInsideTheMap() {
        val center = IntOffset(150, 150)
        val marker = IntRect(130, 130, 170, 170)
        val directions = (0..7).map { side ->
            val rect = flybyLabelBounds(center, 20, 44, 22, 300, 300, side, listOf(marker))!!
            assertFalse(rect.overlaps(marker))
            assertEquals(20.0, flybyLabelDistance(center, rect), .01)
            rect.center.x.compareTo(center.x) to rect.center.y.compareTo(center.y)
        }
        assertEquals(8, directions.distinct().size)
        val corner = flybyLabelBounds(IntOffset(298, 4), 20, 44, 22, 300, 300, 0,
            listOf(IntRect(278, -16, 318, 24)))!!
        assertTrue(corner.left >= 0 && corner.top >= 0 && corner.right <= 300 && corner.bottom <= 300)
    }

    @Test fun diagonalTimeAheadKeepsOneDpBetweenRoundedEdges() {
        val center = IntOffset(150, 150)
        val taken = flybyMarkerBounds(listOf(center), 17)
        val label = flybyLabelBounds(center, 17, 53, 20, 300, 300, 3, taken)!!
        assertTrue(label.center.x < center.x)
        assertEquals(167, label.top)
        assertTrue(center.x in label.left + 10..label.right - 10)
        assertEquals(1.0, flybyLabelDistance(center, label) - 16, .01)
    }

    @Test fun blockedBadgeSlidesJustEnoughToClearAnotherMarker() {
        val center = IntOffset(100, 100)
        val taken = listOf(IntRect(83, 83, 117, 117), IntRect(49, 80, 83, 120),
            IntRect(119, 80, 153, 120), IntRect(83, 49, 117, 83), IntRect(83, 86, 117, 120))
        val rect = flybyLabelBounds(center, 17, 52, 20, 200, 200, 0, taken)!!
        assertFalse(taken.any { it.overlaps(rect) })
        assertEquals(120, rect.top)
        assertEquals(20.0, flybyLabelDistance(center, rect), .01)
    }

    @Test fun clusteredBadgesAvoidEachOther() {
        val occupied = mutableListOf(IntRect(130, 130, 170, 170))
        repeat(8) {
            val rect = flybyLabelBounds(IntOffset(150, 150), 20, 44, 22, 300, 300, 0, occupied)!!
            assertFalse(occupied.any { it.overlaps(rect) })
            occupied.add(rect)
        }
    }

    private val times = (0..10).map { it * 10.0 }
    private fun track(stamps: List<Double> = times, refs: List<Double> = times,
                      points: (Int) -> Pair<Int, Int> = { it * 20 to 0 }): FlybyTrack {
        val path = stamps.indices.map { i ->
            val (east, north) = points(i)
            MapPoint(.5 + east / 40_075_017.0, .5 - north / 40_075_017.0, i)
        }
        return FlybyTrack(Route(listOf(path)), stamps, refs.zip(stamps, ::FlybyMatch))
    }

    @Test fun comparesPassageAtParticipantPositionAndKeepsSign() {
        val main = track()
        val behind = FlybyGaps(main, track(times.map { it + 8.0 }))
        assertEquals(-8, behind.ahead(37.5))
        val faster = FlybyGaps(main, track(times.map { it * .8 }))
        assertEquals(5, faster.ahead(20.0))
        assertEquals(0, faster.ahead(0.0))
        assertNull(faster.ahead(81.0))
    }

    @Test fun splitCourseOnlyShowsSharedPortions() {
        val all = track()
        val peer = track { i -> i * 20 to if (i in 3..6) 80 else 0 }
        val gaps = FlybyGaps(all, peer)
        assertEquals(0, gaps.ahead(15.0))
        assertNull(gaps.ahead(25.0))
        assertNull(gaps.ahead(50.0))
        assertEquals(0, gaps.ahead(76.0))
        val partial = FlybyTrack(peer.route, peer.times, peer.matches.drop(7))
        assertNull(FlybyGaps(all, partial).ahead(12.0))
        assertEquals(0, FlybyGaps(all, partial).ahead(80.0))
    }

    @Test fun timeAheadAt092526ResumesAfterAnEarlierUTurn() {
        val t = java.time.LocalTime.of(9, 25, 26).toSecondOfDay().toDouble()
        // Synthetic route with the relative passage times around the turn. An
        // isolated match at -2 s precedes the valid return starting at -4.2 s.
        val main = track(listOf(-150, -134, -44, -30, -27, -16, -6, 18, 34).map { t + it }) {
            listOf(24, -42, 8, -24, -36, -44, 0, 102, 173)[it] to 0
        }
        val fixes = listOf(-38, -18, -14, -10, -6, -2, 6, 14, 35).map { t + it }
        val route = track(fixes) { listOf(44, -26, -42, -24, -8, 8, 40, 73, 157)[it] to 3 }.route
        val offsets = listOf(-31.08, -14.0, -2.0, -8.17, -10.0, -4.2001, 21.2259, 38.88)
        val matches = main.times.filterNot { it == t - 16 }.zip(offsets) { ref, sec -> FlybyMatch(ref, t + sec) }
        val gaps = FlybyGaps(main, FlybyTrack(route, fixes, matches))
        assertNull(gaps.ahead(t - 8))
        assertEquals(-2, gaps.ahead(t - 4))
        assertEquals(-2, gaps.ahead(t))
        assertEquals(-3, gaps.ahead(t + 10))
    }

    @Test fun overlappingConfirmedPassagesAreAmbiguousOnlyDuringTheirOverlap() {
        val main = track(listOf(0.0, 20.0, 40.0, 60.0)) { listOf(0, 80, 40, 120)[it] to 0 }
        val peer = track(listOf(0.0, 10.0, 20.0, 30.0)) { it * 40 to 0 }
        val matches = main.times.zip(listOf(0.0, 20.0, 10.0, 30.0), ::FlybyMatch)
        val gaps = FlybyGaps(main, FlybyTrack(peer.route, peer.times, matches))
        assertEquals(0, gaps.ahead(5.0))
        assertNull(gaps.ahead(15.0))
        assertEquals(30, gaps.ahead(25.0))
    }

    @Test fun timeAheadAt100818MatchesStravaComparisonThroughoutDisplayedSecond() {
        // Relative comparison times on a synthetic straight path. The participant
        // takes 75.8 s to cover two adjacent reference fixes and keeps recording.
        val t = java.time.LocalTime.of(10, 8, 18).toSecondOfDay().toDouble()
        val main = track(listOf(t - 410, t - 370, t + 60)) { 114 * it to 0 }
        val samples = listOf(t - 73, t - 56, t - 17, t + 23)
        val path = track(samples) { listOf(-35, 0, 59, 119)[it] to 0 }.route
        val peer = FlybyTrack(path, samples, listOf(
            FlybyMatch(t - 410, t - 56.3), FlybyMatch(t - 370, t + 19.5)
        ))
        val gaps = FlybyGaps(main, peer)
        val player = FlybyPlayback(main.start, main.end)
        // At t the leader passed the same place 410 - 40 * 56.3 / 75.8 = 380.29 s earlier.
        for (frame in listOf(0.0, .5, .999)) {
            player.time = t + frame
            assertEquals(-380, gaps.ahead(player.clockSecond.toDouble()))
        }
        assertEquals(-380, gaps.ahead(t - 1))
        assertEquals(-381, gaps.ahead(t + 1))
        assertTrue((-8..8).all { gaps.ahead(t + it) != null })
    }

    @Test fun longComparisonIntervalWithContinuousGpsStillGivesTimeAhead() {
        val main = track(listOf(0.0, 40.0)) { 120 * it to 0 }
        val times = listOf(10.0, 48.0, 86.0)
        val path = track(times) { 60 * it to 0 }.route
        val matches = listOf(FlybyMatch(0.0, 10.0), FlybyMatch(40.0, 86.0))
        val peer = FlybyTrack(path, times, matches)
        assertEquals(-28, FlybyGaps(main, peer).ahead(48.0))
        val missing = track(listOf(10.0, 86.0)) { 120 * it to 0 }
        assertNull(FlybyGaps(main, FlybyTrack(missing.route, missing.times, matches)).ahead(48.0))
        val detour = track(times) { 60 * it to if (it == 1) 60 else 0 }
        assertNull(FlybyGaps(main, FlybyTrack(detour.route, times, matches)).ahead(48.0))
    }

    @Test fun noBridgeBetweenMissingReferenceRowsOrAtStops() {
        val all = track()
        val hole = FlybyTrack(all.route, times, all.matches.filter { it.reference != 50.0 })
        assertNull(FlybyGaps(all, hole).ahead(45.0))
        val stopped = track { i -> minOf(4, i) * 20 to 0 }
        assertEquals(0, FlybyGaps(all, stopped).ahead(25.0))
        assertNull(FlybyGaps(all, stopped).ahead(45.0))
        val longBreak = track(times.map { if (it >= 50) it + 180 else it })
        assertNull(FlybyGaps(all, longBreak).ahead(60.0))
    }

    @Test fun oppositeTrafficAndIsolatedCrossingsDoNotGiveTimes() {
        val main = track()
        assertNull(FlybyGaps(main, track { i -> (10 - i) * 20 to 0 }).ahead(50.0))
        assertNull(FlybyGaps(main, track { i -> 100 to (i - 5) * 20 }).ahead(50.0))
        assertNull(FlybyGaps(main, FlybyTrack(main.route, times)).ahead(50.0))
    }

    @Test fun doNotInterpolateAcrossMissingGpsOrLongRecordingPause() {
        val main = track()
        val points = main.route.segments.single()
        val split = FlybyTrack(Route(listOf(points.take(5), points.drop(5))), times, main.matches)
        assertNull(FlybyGaps(main, split).ahead(45.0))
        val paused = FlybyTrack(Route(listOf(listOf(points.first(), points.last().copy(index = 1)))),
            listOf(times.first(), times.last()), main.matches)
        assertNull(FlybyGaps(main, paused).ahead(45.0))
    }

    @Test fun leaderSelectionIsStableAndPrefersMainWhenRestored() {
        val main = track()
        val early = track(times.map { it - 70 })
        val long = track(times.map { it + 10 })
        assertSame(main, flybyLeader(main, listOf(long, main)))
        assertSame(long, flybyLeader(main, listOf(early, long)))
        assertNull(flybyLeader(main, emptyList()))
    }

    @Test fun readsFractionalComparisonsAndActivityForNavigation() {
        val peer = parseFlybyTrack("""{
          "stream":[{"time":2,"point":{"lat":0,"lng":0}},{"time":12,"point":{"lat":0,"lng":0.001}}],
          "compare":[{"time":2.25,"referenceTime":0},null,{"time":12,"referenceTime":10}]
        }""")
        assertEquals(FlybyMatch(0.0, 2.25), peer.matches.first())
        val entry = parseFlybyMatches("""{"activity":{"id":21,"athleteId":5,"name":"Центр","startTime":1700000000,
            "elapsedTime":450,"distance":1250,"activityType":"Run"},"athletes":{"5":{"firstName":"Н"}}}""","21").single()
        val workout = entry.workout(null, "4")
        assertEquals("21", workout.id)
        assertEquals("5", workout.athleteId)
        assertEquals("Центр", workout.title)
        assertEquals("Бег", workout.sport)
        assertEquals("7:30", workout.metrics.last().value)
        assertFalse(workout.mine)
    }
}
