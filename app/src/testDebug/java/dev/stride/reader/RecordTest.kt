package dev.stride.reader

import dev.stride.reader.record.BlePacketParser
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GpsSample
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.TrackFilter
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.computeRunSplits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files

class RecordTest {
    @Test
    fun fitWriteReadAndResumeRoundTrip() {
        val tempFile = Files.createTempFile("stride_test", ".fit").toFile()
        try {
            val t0 = 1_700_000_000_000L
            RandomAccessFile(tempFile, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.BIKE, t0)
                writer.appendRecord(FitRecord(t0, 55.751, 37.618, 150.0, 0.0, 8.5, 142, 88, 240, 18))
                writer.appendRecord(FitRecord(t0 + 2_000, 55.7515, 37.6185, 152.0, 62.0, 9.0, 148, 90, 265, 18))
                writer.updateRecordInPlace(
                    0,
                    FitRecord(t0, 55.75105, 37.61805, 150.0, 0.0, 8.5, 142, 88, 240, 18)
                )
                writer.finalizeFile(t0 + 3_000)
            }

            val summary1 = RandomAccessFile(tempFile, "r").use { raf ->
                FitReader.read(raf.channel)
            }
            assertTrue(summary1.crcValid)
            assertTrue(summary1.wasFinalized)
            assertEquals(WorkoutSport.BIKE, summary1.sport)
            assertEquals(2, summary1.records.size)
            assertEquals(142, summary1.records[0].heartRate)
            assertEquals(88, summary1.records[0].cadence)
            assertEquals(240, summary1.records[0].power)
            assertEquals(18, summary1.records[0].temperatureC)
            assertEquals(55.75105, summary1.records[0].lat, 0.0001)

            // Resume & append to the finalized file
            RandomAccessFile(tempFile, "rw").use { raf ->
                val writer2 = FitWriter(raf.channel, summary1.sport, summary1.startTimeMs, resumeFrom = summary1)
                writer2.appendRecord(FitRecord(t0 + 5_000, 55.7520, 37.6190, 153.0, 120.0, 9.2, 151, 91, 270, 19))
                writer2.finalizeFile(t0 + 6_000)
            }

            val summary2 = RandomAccessFile(tempFile, "r").use { raf ->
                FitReader.read(raf.channel)
            }
            assertTrue(summary2.crcValid)
            assertEquals(3, summary2.records.size)
            assertEquals(120.0, summary2.totalDistanceMeters, 0.1)
            assertEquals(270, summary2.records[2].power)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun trackFilterAccuracyDistanceSpeedAndSpline() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L

        // Accuracy >= 10m is rejected
        val badAcc = filter.offer(
            GpsSample(t0, 55.75, 37.61, 140.0, 12f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertNull(badAcc.first)

        // First valid fix accepted
        val first = filter.offer(
            GpsSample(t0, 55.7500, 37.6100, 140.0, 5f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 150, power = 300, runSpeedMps = 3.5),
            accelMoving = true
        )
        assertNotNull(first.first)
        assertEquals(3.5, first.first!!.speedMps, 0.01)

        // < 10m displacement rejected
        val tooClose = filter.offer(
            GpsSample(t0 + 1_000, 55.75003, 37.6100, 140.0, 5f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertNull(tooClose.first)

        // Stationary low-speed rejected
        val stationary = filter.offer(
            GpsSample(t0 + 5_000, 55.75015, 37.6100, 140.0, 5f, 0.2, 0f),
            WorkoutSport.WALK,
            SensorSnapshot(),
            accelMoving = false
        )
        assertNull(stationary.first)

        // Feed > 30s of points >= 10m apart to trigger spline correction
        var splineUpdatesCount = 0
        for (sec in 3..39 step 3) {
            val lat = 55.7500 + sec * 0.00012
            val lon = 37.6100 + (if (sec % 6 == 0) 0.00003 else 0.0)
            val (_, updates) = filter.offer(
                GpsSample(t0 + sec * 1_000L, lat, lon, 140.0, 4f, 4.0, 0f),
                WorkoutSport.RUN,
                SensorSnapshot(runSpeedMps = 4.2),
                accelMoving = true
            )
            splineUpdatesCount += updates.size
        }
        assertTrue("Expected spline updates after 30s", splineUpdatesCount > 0)
    }

    @Test
    fun sportSpeedAndDistancePriority() {
        val filterBike = TrackFilter()
        val (speedBike, distBike) = filterBike.resolveSpeedAndDistance(
            WorkoutSport.BIKE,
            gpsDeltaM = 12.0,
            dtSeconds = 2.0,
            rawGpsSpeed = 6.0,
            sensors = SensorSnapshot(bikeSpeedMps = 8.2, bikeDistanceDeltaM = 16.4)
        )
        assertEquals(8.2, speedBike, 0.01)
        assertEquals(16.4, distBike, 0.01)

        val filterRun = TrackFilter()
        val (speedRun, distRun) = filterRun.resolveSpeedAndDistance(
            WorkoutSport.RUN,
            gpsDeltaM = 12.0,
            dtSeconds = 3.0,
            rawGpsSpeed = 4.0,
            sensors = SensorSnapshot(runSpeedMps = 4.5, bikeDistanceDeltaM = 99.0)
        )
        assertEquals(4.5, speedRun, 0.01)
        assertEquals(12.0, distRun, 0.01)
    }

    @Test
    fun blePacketParsers() {
        assertEquals(156, BlePacketParser.parseHeartRate(byteArrayOf(0x00, 156.toByte())))

        val power = BlePacketParser.parseCyclingPower(byteArrayOf(0x00, 0x00, 0xFA.toByte(), 0x00))
        assertNotNull(power)
        assertEquals(250, power!!.watts)

        val rsc = BlePacketParser.parseRsc(byteArrayOf(0x00, 0x00, 0x03, 174.toByte()))
        assertNotNull(rsc)
        assertEquals(3.0, rsc!!.speedMps, 0.01)
        assertEquals(174, rsc.cadenceSpm)

        // 23.45 C = 2345 = 0x0929
        assertEquals(23, BlePacketParser.parseEnvTemperatureC(byteArrayOf(0x29, 0x09)))
    }

    @Test
    fun runSplitsComputation() {
        val t0 = 1_700_000_000_000L
        val records = listOf(
            FitRecord(t0, 55.75, 37.61, 140.0, 0.0, 3.33),
            FitRecord(t0 + 150_000L, 55.754, 37.61, 140.0, 500.0, 3.33),
            FitRecord(t0 + 300_000L, 55.759, 37.61, 140.0, 1000.0, 3.33),
            FitRecord(t0 + 620_000L, 55.768, 37.61, 140.0, 2000.0, 3.125),
            FitRecord(t0 + 700_000L, 55.770, 37.61, 140.0, 2250.0, 3.125)
        )
        val splits = computeRunSplits(records)
        assertEquals(3, splits.size)
        assertEquals(1 to 300_000L, splits[0].lap to splits[0].durationMs)
        assertEquals(2 to 320_000L, splits[1].lap to splits[1].durationMs)
        assertEquals(3 to 80_000L, splits[2].lap to splits[2].durationMs)
    }
}
