package dev.stride.reader

import dev.stride.reader.record.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class SensorReadingsTest {
    private var time = 1_000_000L
    private val readings = SensorReadings({ 2_000 }) { time }
    private fun uuid(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun le16(value: Int) = intArrayOf(value and 0xFF, value shr 8 and 0xFF)
    private fun wheel(revs: Int, time1024: Int) = readings.packet(uuid("2a5b"),
        bytes(0x01, *le16(revs), *le16(revs shr 16), *le16(time1024)))
    private fun crank(revs: Int, time1024: Int) = readings.packet(uuid("2a5b"), bytes(0x02, *le16(revs), *le16(time1024)))
    private fun pulse(bpm: Int) = readings.packet(uuid("2a37"), bytes(0, bpm))

    @Test fun wheelGivesSpeedAndDistanceFromTwoPackets() {
        wheel(100, 1024)
        // One packet says nothing about speed.
        assertNull(readings.take().bikeSpeedMps)
        wheel(104, 2048)
        wheel(108, 3072)
        val taken = readings.take()
        assertEquals(8.0, taken.bikeSpeedMps!!, 1e-9)
        assertEquals(16.0, taken.bikeDistanceDeltaM!!, 1e-9)
        // The distance is given once, the speed stays while it is fresh.
        assertNull(readings.take().bikeDistanceDeltaM)
        assertEquals(8.0, readings.take().bikeSpeedMps!!, 1e-9)
        wheel(108, 3072)
        assertEquals(0.0, readings.take().bikeSpeedMps!!, 0.0)
    }

    @Test fun countersMayStartOver() {
        // The clock of the sensor runs over 64 s.
        wheel(10, 65_024)
        wheel(14, 512)
        assertEquals(8.0, readings.take().bikeSpeedMps!!, 1e-9)
        // A new battery: the counter fell back. No distance, and the next packet counts from there.
        wheel(0, 1536)
        assertNull(readings.take().bikeDistanceDeltaM)
        wheel(4, 2560)
        assertEquals(8.0, readings.take().bikeDistanceDeltaM!!, 1e-9)
        crank(65_535, 65_024)
        crank(1, 1_536)
        assertEquals(60, readings.take().cadence)
    }

    @Test fun impossibleJumpIsNotCounted() {
        wheel(0, 0)
        wheel(5_000, 1024)
        assertNull(readings.take().bikeDistanceDeltaM)
        assertNull(readings.take().bikeSpeedMps)
    }

    @Test fun longGapComesWithOnePacket() {
        wheel(0, 0)
        readings.take()
        // Ten minutes without a link at 8 m/s: the clock of the sensor went over 64 s nine times.
        time += 600_000
        wheel(2_400, 600 * 1024 and 0xFFFF)
        val taken = readings.take()
        assertEquals(4_800.0, taken.bikeDistanceDeltaM!!, 1e-9)
        assertEquals(8.0, taken.bikeSpeedMps!!, 1e-9)
        assertFalse(taken.wheelAnchored)
    }

    @Test fun wheelStartsAfterALongStop() {
        wheel(10, 0)
        repeat(65) {
            time += 1_000
            wheel(10, 0)
        }
        // The counter stood still: nothing from before is left to come.
        assertTrue(readings.take().wheelAnchored)
        assertFalse(readings.take().wheelAnchored)
        // 66 s after the last turn the clock shows 2 s.
        time += 1_000
        wheel(12, 2_048)
        val taken = readings.take()
        assertEquals(4.0, taken.bikeDistanceDeltaM!!, 1e-9)
        assertEquals(4.0 / 66, taken.bikeSpeedMps!!, 1e-9)
    }

    @Test fun newCounterIsAnnouncedOnce() {
        wheel(500, 0)
        assertTrue(readings.take().wheelAnchored)
        wheel(504, 1_024)
        assertFalse(readings.take().wheelAnchored)
        wheel(3, 2_048)
        with(readings.take()) {
            assertTrue(wheelAnchored)
            assertNull(bikeDistanceDeltaM)
        }
        // Forward, but too far for a second.
        wheel(900, 3_072)
        assertTrue(readings.take().wheelAnchored)
    }

    @Test fun pauseIsNotCounted() {
        wheel(0, 0)
        time += 1_000
        wheel(4, 1_024)
        readings.restart()
        time += 1_000
        wheel(8, 2_048)
        with(readings.take()) {
            assertTrue(wheelResumed)
            assertFalse(wheelAnchored)
            assertEquals(8.0, bikeDistanceDeltaM!!, 1e-9)
        }
        assertFalse(readings.take().wheelResumed)
        // The link was lost during the next pause.
        time += 60_000
        readings.restart()
        time += 1_000
        wheel(200, 63 * 1_024)
        with(readings.take()) {
            assertTrue(wheelResumed)
            assertTrue(wheelAnchored)
            assertNull(bikeDistanceDeltaM)
        }
    }

    @Test fun cadenceComesFromTheCrankOfEitherSensor() {
        crank(10, 0)
        crank(13, 2048)
        assertEquals(90, readings.take().cadence)
        // Coasting.
        crank(13, 2048)
        assertEquals(0, readings.take().cadence)
        val power = { revs: Int, at: Int -> readings.packet(uuid("2a63"), bytes(0x20, 0, *le16(250), *le16(revs), *le16(at))) }
        readings.clear()
        power(1, 0)
        power(2, 1024)
        assertEquals(250, readings.take().power)
        assertEquals(60, readings.take().cadence)
    }

    @Test fun silentSensorLosesItsValue() {
        pulse(140)
        time += 3_000
        readings.packet(uuid("2a53"), bytes(0, 0, 3, 88))
        time += 2_000
        assertEquals(emptyList<String>(), readings.expire())
        time += 1
        assertEquals(listOf("hr"), readings.expire())
        assertNull(readings.info.value.heartRate)
        assertEquals(88, readings.info.value.cadence)
        assertEquals(3.0, readings.info.value.runSpeedMps!!, 1e-9)
    }

    @Test fun lostLinkTakesOnlyItsOwnValues() {
        readings.connected(SensorRole.HEART_RATE)
        readings.connected(SensorRole.STRYD)
        pulse(150)
        readings.packet(uuid("2a53"), bytes(0, 0, 3, 88))
        readings.disconnected(SensorRole.STRYD)
        with(readings.info.value) {
            assertEquals(setOf(SensorRole.HEART_RATE), connectedRoles)
            assertEquals(150, heartRate)
            assertNull(cadence)
            assertNull(runSpeedMps)
        }
        readings.clear()
        assertEquals(BleConnectionInfo(), readings.info.value)
    }

    @Test fun brokenPacketsChangeNothing() {
        pulse(150)
        for (short in listOf("2a37", "2a5b", "2a63", "2a53", "2a6e", "2a1c")) {
            readings.packet(uuid(short), ByteArray(0))
            readings.packet(uuid(short), bytes(0xFF))
        }
        assertEquals(BleConnectionInfo(heartRate = 150), readings.info.value)
        // The sensor has no contact with the skin.
        pulse(0)
        assertEquals(150, readings.info.value.heartRate)
    }

    @Test fun temperatureOfBothServices() {
        readings.packet(uuid("2a6e"), bytes(*le16(-550 and 0xFFFF)))
        assertEquals(-5, readings.take().temperatureC)
        // 36.6 as mantissa 366 and exponent -1.
        readings.packet(uuid("2a1c"), bytes(0, *le16(366), 0, 0xFF))
        assertEquals(37, readings.take().temperatureC)
    }
}
