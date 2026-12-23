package dev.stride.reader

import dev.stride.reader.record.*
import org.junit.Assert.*
import org.junit.Test

/** Whole pieces of a workout through the filter: what is recorded and how long the track is. */
class TrackFilterScenariosTest {
    private val meter = 1 / 111_194.9
    private var second = 0
    private var north = 0.0

    private fun TrackFilter.go(seconds: Int, speed: Double, sport: WorkoutSport, step: Int = 1, fused: Boolean = true, pollMs: Long = 1_000,
                               moving: Boolean? = true, sensors: SensorSnapshot = SensorSnapshot(), east: (Int) -> Double = { 0.0 }): List<FilterTrace> =
        (1..seconds step step).map {
            second += step
            north += speed * step
            offerWithTrace(GpsSample(1_700_000_000_000L + second * 1_000L, north * meter, east(second) * meter, null, 5f, speed, 0f,
                if (fused) TrackLogWriter.SOURCE_GMS_FUSED else TrackLogWriter.SOURCE_GPS), sport, sensors, moving, pollMs)
        }

    @Test fun steadyMovementKeepsItsLength() {
        for ((sport, speed) in listOf(WorkoutSport.WALK to 1.4, WorkoutSport.RUN to 3.3, WorkoutSport.BIKE to 9.0)) {
            second = 0
            north = 0.0
            val filter = TrackFilter()
            filter.go(300, speed, sport)
            // Not more than one unfinished step is missing at the end.
            assertEquals("$sport", speed * 299, filter.totalDistanceMeters(), 4.0)
            assertTrue(filter.currentPoints().zipWithNext().all { (a, b) -> a.timestampMs < b.timestampMs && a.distanceMeters < b.distanceMeters })
        }
    }

    @Test fun trafficLightAddsNoDistance() {
        val filter = TrackFilter()
        filter.go(60, 3.3, WorkoutSport.RUN)
        val before = filter.totalDistanceMeters()
        // The position drifts by a couple of meters, the phone in the hand moves a little.
        val stop = filter.go(60, 0.0, WorkoutSport.RUN) { if (it % 7 == 0) 2.0 else 0.0 }
        assertTrue(stop.none { it.accepted != null })
        assertEquals(before, filter.totalDistanceMeters(), 0.0)
        assertEquals(0.0, filter.smoothedSpeedMps(), 1e-9)
        val after = filter.go(10, 3.3, WorkoutSport.RUN)
        assertTrue(after.take(3).any { it.accepted != null })
        assertEquals(before + 33, filter.totalDistanceMeters(), 4.0)
    }

    @Test fun rarePollingDropsTheFixesInBetween() {
        val filter = TrackFilter()
        val traces = filter.go(100, 3.3, WorkoutSport.RUN, pollMs = 5_000)
        assertEquals(20, traces.count { it.accepted != null })
        assertTrue(traces.filter { it.accepted == null }.all { it.reason == "min_gap" })
        assertEquals(3.3 * 95, filter.totalDistanceMeters(), 0.5)
    }

    @Test fun tunnelIsCrossedInAStraightLine() {
        val filter = TrackFilter()
        filter.go(30, 3.3, WorkoutSport.RUN)
        // No fixes for a minute.
        filter.go(60, 3.3, WorkoutSport.RUN, step = 60)
        filter.go(30, 3.3, WorkoutSport.RUN)
        assertEquals(3.3 * 119, filter.totalDistanceMeters(), 4.0)
    }

    @Test fun jumpOfOneFixIsIgnored() {
        val filter = TrackFilter()
        val traces = filter.go(60, 3.3, WorkoutSport.RUN) { if (it == 30) 80.0 else 0.0 }
        assertEquals("max_sport_speed", traces[29].reason)
        assertEquals(1, traces.count { it.accepted == null })
        assertEquals(3.3 * 59, filter.totalDistanceMeters(), 0.5)
        assertTrue(filter.currentPoints().all { it.lon == 0.0 })
    }

    @Test fun oscillationAroundOneSpotIsNotAWalk() {
        val filter = TrackFilter()
        filter.go(20, 1.4, WorkoutSport.WALK)
        val count = filter.currentPoints().size
        // The position jumps 4 m aside and back while the receiver claims a slow walk.
        val traces = filter.go(30, 0.0, WorkoutSport.WALK, moving = null) { if (it % 2 == 0) 4.0 else 0.0 }
        assertTrue("${filter.currentPoints().size - count}", filter.currentPoints().size - count <= 1)
        assertTrue(traces.all { it.accepted != null || it.decision == "REJECTED" })
    }

    @Test fun rawGpsZigzagIsSmoothed() {
        fun sideways(fused: Boolean): Double {
            second = 0
            north = 0.0
            val filter = TrackFilter()
            filter.go(120, 3.3, WorkoutSport.RUN, fused = fused) { if (it % 2 == 0) 1.5 else -1.5 }
            return filter.currentPoints().drop(40).dropLast(5).map { kotlin.math.abs(it.lon / meter) }.average()
        }
        assertEquals(1.5, sideways(fused = true), 0.01)
        assertTrue(sideways(fused = false) < 0.8)
    }

    @Test fun continuedTrackKeepsCounting() {
        val first = TrackFilter()
        first.go(60, 3.3, WorkoutSport.RUN)
        val second = TrackFilter(first.currentPoints(), first.totalDistanceMeters())
        second.go(60, 3.3, WorkoutSport.RUN)
        assertEquals(3.3 * 119, second.totalDistanceMeters(), 1.0)
        assertEquals(120, second.currentPoints().size)
    }

    @Test fun sensorValuesStayWithTheirPoint() {
        val filter = TrackFilter()
        filter.go(5, 3.3, WorkoutSport.RUN, sensors = SensorSnapshot(heartRate = 120, runSpeedMps = 3.0))
        filter.go(5, 3.3, WorkoutSport.RUN, sensors = SensorSnapshot(heartRate = 160, power = 280, cadence = 90, temperatureC = 21))
        val points = filter.currentPoints()
        assertEquals(List(5) { 120 } + List(5) { 160 }, points.map { it.heartRate })
        assertEquals(3.0, points[4].speedMps, 0.0)
        assertEquals(listOf(280, 90, 21), points.last().let { listOf(it.power, it.cadence, it.temperatureC) })
        // A pod on the shoe says nothing about pedalling.
        val pod = SensorSnapshot(stryd = StrydMetrics(groundTimeMs = 260))
        assertEquals(260, TrackFilter().apply { go(5, 3.3, WorkoutSport.RUN, sensors = pod) }.currentPoints().last().stryd?.groundTimeMs)
        assertTrue(TrackFilter().apply { go(5, 3.3, WorkoutSport.BIKE, sensors = pod) }.currentPoints().all { it.stryd == null })
    }
}
