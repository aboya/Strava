package dev.stride.reader

import dev.stride.reader.record.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

/** A bike ride with a wheel sensor, from its packets to the distance of the track. The wheel makes 10 m/s, GPS shows 3% more. */
class WheelDistanceTest {
    private val gpsSpeed = 10.3
    private val meter = 1 / 111_194.9
    private var second = 0
    private var north = 0.0
    private var counter = 0L
    private val readings = SensorReadings({ 2_000 }) { 1_700_000_000_000L + second * 1_000L }
    private val filter = TrackFilter()
    private val total get() = filter.totalDistanceMeters()

    private fun packet() {
        val time = second * 1_024 and 0xFFFF
        val bytes = byteArrayOf(1, counter.toByte(), (counter shr 8).toByte(), (counter shr 16).toByte(), (counter shr 24).toByte(),
            time.toByte(), (time shr 8).toByte())
        readings.packet(UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb"), bytes)
    }

    // The packet of a second comes before its fix.
    private fun ride(seconds: Int, accuracy: Float = 5f, turns: Boolean = true,
                     fix: Boolean = true, packet: (Int) -> Boolean = { true }): List<FilterTrace> = (1..seconds).mapNotNull {
        second++
        north += gpsSpeed
        if (turns) counter += 5
        if (packet(second)) packet()
        if (!fix) return@mapNotNull null
        filter.offerWithTrace(GpsSample(1_700_000_000_000L + second * 1_000L, north * meter, 0.0, null, accuracy, gpsSpeed, 0f,
            TrackLogWriter.SOURCE_GMS_FUSED), WorkoutSport.BIKE, readings.take(), true)
    }

    @Test fun lostPacketsChangeNothing() {
        // The first step goes by GPS or by the wheel, both know it.
        ride(301)
        assertEquals(3_000.0, total, 0.5)
        ride(300) { it % 5 != 0 }
        ride(1)
        assertEquals(6_010.0, total, 0.5)
    }

    @Test fun rarePacketsAreNotCountedTwice() {
        ride(1)
        for (every in listOf(2, 3, 7)) {
            val before = total
            ride(every * 42) { it % every == 0 }
            ride(1)
            assertEquals("every $every s", every * 420.0 + 10, total - before, 0.5)
        }
    }

    @Test fun distanceNeverGoesBack() {
        val traces = ride(200) { it % 9 == 0 }
        val points = traces.mapNotNull { it.accepted }
        assertTrue(points.zipWithNext().all { (a, b) -> a.distanceMeters <= b.distanceMeters })
    }

    @Test fun lostLinkGoesByGpsAndTheWheelSettlesIt() {
        ride(61)
        ride(600) { false }
        // The distance does not wait for the sensor.
        assertEquals(600 + 600 * gpsSpeed, total, 1.0)
        // GPS was 180 m ahead, that is 18 s of the wheel.
        ride(30)
        assertEquals(6_900.0, total, 1.0)
    }

    @Test fun counterThatStartedOverKeepsTheGpsDistance() {
        ride(61)
        ride(100) { false }
        counter = 0
        ride(1)
        assertEquals(600 + 101 * gpsSpeed, total, 1.0)
        ride(50)
        assertEquals(600 + 101 * gpsSpeed + 500, total, 1.0)
    }

    @Test fun sensorFoundOnTheWayTakesOver() {
        ride(101) { false }
        assertEquals(100 * gpsSpeed, total, 0.5)
        ride(1)
        ride(100)
        assertEquals(101 * gpsSpeed + 1_000, total, 0.5)
    }

    @Test fun rejectedFixesLeaveTheirMetersToTheNextOne() {
        ride(61)
        assertTrue(ride(20, accuracy = 50f).none { it.accepted != null })
        ride(1)
        assertEquals(810.0, total, 0.5)
        // The same without any fixes.
        ride(20, fix = false)
        ride(1)
        assertEquals(1_020.0, total, 0.5)
    }

    @Test fun pauseAddsNothing() {
        for (linked in listOf(true, false)) {
            ride(61)
            val before = total
            ride(300, fix = false) { linked }
            readings.restart()
            // The first packet after the pause is late.
            ride(1) { false }
            assertEquals("linked $linked", before, total, 1e-9)
            ride(10)
            // Without a link the way to the first packet is unknown to the wheel.
            assertEquals("linked $linked", before + 100, total, if (linked) 10.5 else 21.0)
            assertTrue(total - before < 120)
        }
    }

    @Test fun wheelThatShowsNoTurnsDoesNotFreezeTheDistance() {
        ride(61)
        // The magnet moved away: packets come, the counter stands.
        ride(300, turns = false)
        assertEquals(600 + 300 * gpsSpeed, total, 1.0)
        ride(20)
        assertEquals(600 + 300 * gpsSpeed + 200, total, 1.0)
    }

    @Test fun runIgnoresTheWheel() {
        val run = TrackFilter()
        assertEquals(12.0, run.let {
            it.offerWithTrace(GpsSample(1_000L, 0.0, 0.0, null, 5f, 4.0, 0f, TrackLogWriter.SOURCE_GMS_FUSED), WorkoutSport.RUN, SensorSnapshot(), true)
            it.offerWithTrace(GpsSample(4_000L, 12 * meter, 0.0, null, 5f, 4.0, 0f, TrackLogWriter.SOURCE_GMS_FUSED), WorkoutSport.RUN,
                SensorSnapshot(bikeDistanceDeltaM = 99.0), true)
            it.totalDistanceMeters()
        }, 0.01)
    }
}
