package dev.stride.reader

import dev.stride.reader.record.BlePacketParser
import dev.stride.reader.record.ClimbCounter
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.MslAltitude
import dev.stride.reader.record.RecordingClock
import dev.stride.reader.record.RecordingPhase
import dev.stride.reader.record.SensorRole
import dev.stride.reader.record.StrydMetrics
import dev.stride.reader.record.TrackSourceSelector
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.RecordingNotificationContent
import dev.stride.reader.record.SensorReading
import dev.stride.reader.record.buildRecordingNotificationContent
import dev.stride.reader.record.searchedReadings
import dev.stride.reader.record.parseGpsPollSeconds
import dev.stride.reader.record.recordsTimerMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files

class FitAndSettingsTest {
    // The checksum is counted as the file grows; each change must leave it as if the file were read whole.
    @Test
    fun runningCrcFollowsAppendsCorrectionsAndResume() {
        val file = Files.createTempFile("stride_test", ".fit").toFile()
        val t0 = 1_700_000_000_000L
        fun record(i: Int, shift: Double = 0.0) =
            FitRecord(t0 + i * 1_000L, 10.0 + i * 1e-5 + shift, 20.0, 30.0, i * 3.0, 3.0, 140, 88, 240, 18)
        fun read() = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.RUN, t0)
                for (i in 0 until 900) {
                    writer.appendRecord(record(i))
                    if (i > 3) writer.updateRecordInPlace(i - 2, record(i - 2, 1e-6))
                    if (i == 500) writer.writeTimerEvent(t0 + 500_500, start = false)
                    if (i % 97 == 0) {
                        writer.flushHeaderAndCrc()
                        assertTrue("after $i", FitReader.read(raf.channel).crcValid)
                    }
                }
                // Far behind what is already counted, then a point that is not the one at this index.
                writer.updateRecordInPlace(3, record(3, 1e-3))
                writer.updateRecordInPlace(4, record(5, 1.0))
                writer.flushHeaderAndCrc()
                assertEquals(900, writer.recordCount)
            }
            val summary = read()
            assertTrue(summary.crcValid)
            assertEquals(10.00103, summary.records[3].lat, 1e-6)
            assertEquals(10.00004, summary.records[4].lat, 2e-6)
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, summary.sport, summary.startTimeMs, resumeFrom = summary)
                writer.updateRecordInPlace(899, record(899, 2e-6))
                for (i in 900 until 1_000) writer.appendRecord(record(i))
                writer.smoothTrack()
                writer.finalizeFile(t0 + 1_000_000)
            }
            val resumed = read()
            assertTrue(resumed.crcValid && resumed.wasFinalized)
            assertEquals(1_000, resumed.records.size)
        } finally {
            file.delete()
        }
    }

    @Test
    fun recordingClockCountsOnlyMovingTime() {
        var now = 50L
        val clock = RecordingClock { now }
        clock.start(1_000)
        now += 500
        assertEquals(1_500, clock.elapsedMs())
        assertEquals(1_500, clock.pause())
        now += 9_000
        assertEquals(1_500, clock.pause())
        clock.resume()
        clock.resume()
        now += 100
        assertEquals(1_600, clock.elapsedMs())
    }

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

    // A pod may connect late, drop out and come back after a resume; each record keeps its own size.
    @Test
    fun strydMetricsSurviveSmoothingAndResume() {
        val file = Files.createTempFile("stride_test", ".fit").toFile()
        val t0 = 1_700_000_000_000L
        val metrics = StrydMetrics(264, 7.2, 80, 11.375, 11, 47, -3, 45)
        fun record(i: Int, stryd: StrydMetrics?) =
            FitRecord(t0 + i * 1_000L, 10.0 + i * 1e-5, 20.0, 30.0, i * 3.0, 3.0, 140, 84, 271, 18, stryd = stryd)
        fun read() = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }
        val given = listOf(null, null, metrics, metrics.copy(groundTimeMs = null, oscillationCm = null), StrydMetrics(), null, metrics)
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.RUN, t0)
                repeat(2) { writer.appendRecord(record(it, given[it])) }
                val plain = file.readBytes()
                // Nothing of Stryd in a file without the pod.
                assertTrue(!String(plain, Charsets.ISO_8859_1).contains("Stryd"))
                for (i in 2..6) writer.appendRecord(record(i, given[i]))
                // A correction without the metrics must not change the size of the record.
                writer.updateRecordInPlace(2, record(2, null).copy(lat = 11.0))
                writer.updateRecordInPlace(1, record(1, metrics))
                writer.flushHeaderAndCrc()
            }
            val open = read()
            open.requireReadable()
            assertEquals(given, open.records.map { it.stryd })
            assertEquals(11.0, open.records[2].lat, 1e-6)
            assertEquals(List(7) { 84 }, open.records.map { it.cadence })
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, open.sport, open.startTimeMs, open, t0 + 10_000)
                for (i in 10..14) writer.appendRecord(record(i, metrics))
                writer.smoothTrack()
                writer.finalizeFile(t0 + 15_000)
            }
            val done = read()
            assertTrue(done.crcValid && done.wasFinalized)
            assertEquals(given + List(5) { metrics }, done.records.map { it.stryd })
            assertEquals(List(12) { 271 }, done.records.map { it.power })
        } finally {
            file.delete()
        }
    }

    @Test
    fun gpsPollSettingValidationAndNotificationFormatting() {
        assertEquals(1, parseGpsPollSeconds("1"))
        assertEquals(60, parseGpsPollSeconds("60"))
        assertNull(parseGpsPollSeconds("0"))
        assertNull(parseGpsPollSeconds("61"))
        assertNull(parseGpsPollSeconds("abc"))

        val notif = buildRecordingNotificationContent(
            phase = RecordingPhase.RECORDING,
            sport = WorkoutSport.BIKE,
            elapsedMs = 3_665_000L,
            distanceMeters = 12_340.0,
            heartRate = 148,
            power = 235,
            connectedSensors = setOf(SensorRole.HEART_RATE, SensorRole.BIKE_POWER_CADENCE),
            configuredSensors = setOf(SensorRole.HEART_RATE, SensorRole.BIKE_POWER_CADENCE, SensorRole.BIKE_SPEED)
        )
        // First line: sport · time · speed (cycling) · distance.
        assertEquals("Велосипед · 01:01:05 · 12.1 км/ч · 12.34 км", notif.title)
        // Second line: heart rate, power and sensor count.
        assertEquals("♥ 148 · ⚡ 235 Вт · датч. 2/3", notif.summaryText)
    }

    @Test
    fun notificationIconBlinksOnlyWhileItsSensorIsSearched() {
        fun content(connected: Set<SensorRole>, configured: Set<SensorRole>, off: Boolean, heart: Int? = null) =
            buildRecordingNotificationContent(RecordingPhase.RECORDING, WorkoutSport.RUN, 0L, 0.0, heart, null,
                connected, configured, off)
        fun hidden(content: RecordingNotificationContent) = content.chips.filter { it.hidden }.map { it.reading }
        val both = setOf(SensorRole.HEART_RATE, SensorRole.STRYD)

        val shown = content(emptySet(), both, off = false)
        val dark = content(emptySet(), both, off = true)
        assertEquals(emptyList<Any>(), hidden(shown))
        assertEquals(listOf(SensorReading.HEART_RATE, SensorReading.POWER), hidden(dark))
        // The texts are the same, only the icons go.
        assertEquals("♥ — · ⚡ — · датч. 0/2", shown.summaryText)
        assertEquals(shown.summaryText, dark.summaryText)
        // The found sensor stays, also before its first value.
        val found = content(setOf(SensorRole.HEART_RATE), both, off = true, heart = 150)
        assertEquals("♥ 150 · ⚡ — · датч. 1/2", found.summaryText)
        assertEquals(listOf(SensorReading.POWER), hidden(found))
        assertEquals(emptyList<Any>(), hidden(content(both, both, off = true)))
        // Without a paired sensor there is no icon.
        assertEquals("♥ — · датч. 1/1", content(setOf(SensorRole.HEART_RATE), setOf(SensorRole.HEART_RATE), off = true).summaryText)
        assertEquals("датч. 0/1", content(emptySet(), setOf(SensorRole.TEMPERATURE), off = true).summaryText)
        assertEquals("Датчики: нет", content(emptySet(), emptySet(), off = true).summaryText)
        // One of two power sensors is enough.
        assertEquals(emptySet<Any>(), searchedReadings(setOf(SensorRole.STRYD), setOf(SensorRole.STRYD, SensorRole.BIKE_POWER_CADENCE)))
    }

    @Test
    fun blePacketParsers() {
        assertEquals(156, BlePacketParser.parseHeartRate(byteArrayOf(0x00, 156.toByte())))
        assertNull(BlePacketParser.parseHeartRate(byteArrayOf(0x00, 0x00)))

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
    fun trackSourcePrefersFusedAndFallsBackToGps() {
        val selector = TrackSourceSelector(staleMs = 2_500L)
        // Raw GPS is used until fused delivers anything
        assertTrue(selector.accept("gps", 1_000L, 5f))
        assertTrue(selector.accept("gms_fused", 1_100L, 3f))
        assertEquals("gms_fused", selector.current)
        assertTrue(!selector.accept("gps", 2_000L, 5f))
        // Inaccurate fused fixes do not count; GPS takes over once fused is stale
        assertTrue(!selector.accept("gms_fused", 3_000L, 35f))
        assertTrue(!selector.accept("gps", 3_500L, 5f))
        assertTrue(selector.accept("gps", 3_700L, 5f))
        assertEquals("gps", selector.current)
        assertTrue(selector.accept("lm_fused", 4_000L, 4f))
        assertTrue(!selector.accept("gps", 4_500L, 5f))
    }

    @Test
    fun seaLevelAltitudeAndResumedTimer() {
        val seaLevel = MslAltitude()
        assertNull(seaLevel.resolve(55.0, null))
        assertEquals(31.0, seaLevel.resolve(55.0, 31.0)!!, 1e-9)
        assertEquals(45.0, seaLevel.resolve(69.0, null)!!, 1e-9)

        val t0 = 1_700_000_000_000L
        val records = listOf(0L, 1_000L, 2_000L, 800_000L, 801_000L).map {
            FitRecord(t0 + it, 10.0, 20.0, null, 0.0, 3.0)
        }
        // A log without timer events must not add ten seconds per long gap.
        assertEquals(3_000L, recordsTimerMs(records))

        // ±0.9 m GNSS jitter on flat ground adds nothing; a smooth 0.3 m-per-second climb counts in full
        val climb = ClimbCounter()
        repeat(100) { climb.add(if (it % 2 == 0) 20.9 else 19.1) }
        assertEquals(0.0, climb.ascentMeters, 1e-9)
        (0..100).forEach { climb.add(20.0 + it * 0.3) }
        assertEquals(27.3, climb.ascentMeters, 0.01) // last 1.8 m stay below the hysteresis
        assertEquals(0.0, climb.descentMeters, 1e-9)
    }
}
