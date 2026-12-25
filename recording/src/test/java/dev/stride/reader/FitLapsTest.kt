package dev.stride.reader

import dev.stride.reader.record.*
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FitLapsTest {
    private val t = 1_700_000_000_000L

    private fun file(test: (java.io.File) -> Unit) {
        val file = Files.createTempFile("stride_laps", ".fit").toFile()
        try { test(file) } finally { file.delete() }
    }
    private fun read(file: java.io.File) = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }

    // 4 m/s to the north, the heart rate grows by 10 every kilometer.
    private fun record(second: Int, meters: Double) = FitRecord(t + second * 1_000L, meters / 111_195.0, 20.0, 10.0,
        meters, 4.0, 140 + (meters / 1000).toInt() * 10)

    @Test fun runIsCutByKilometerWithoutThePause() = file { file ->
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
            for (i in 0..300) writer.appendRecord(record(i, i * 4.0))
            writer.writeTimerEvent(t + 300_000, start = false)
            writer.writeTimerEvent(t + 400_000, start = true)
            for (i in 401..725) writer.appendRecord(record(i, 1200 + (i - 400) * 4.0))
            writer.finalizeFile(t + 725_000, 625_000)
        }
        val result = read(file)
        assertTrue(result.crcValid && result.wasFinalized)
        assertEquals(listOf(250_000L, 250_000L, 125_000L), result.laps.map { it.timerMs })
        assertEquals(listOf(250_000L, 350_000L, 125_000L), result.laps.map { it.endMs - it.startMs })
        assertEquals(listOf(1000.0, 1000.0, 500.0), result.laps.map { it.meters })
        assertEquals(listOf(140, 150, 160), result.laps.map { it.heartRate })
        assertEquals(result.timerMs, result.laps.sumOf { it.timerMs })
        val path = lapPath(result.records, result.laps[1])
        assertEquals(1000 / 111_195.0, path.first().first, 1e-6)
        assertEquals(2000 / 111_195.0, path.last().first, 1e-6)
        // A continued run is cut anew, not after the old laps.
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, result.sport, result.startTimeMs, result, t + 800_000)
            for (i in 801..925) writer.appendRecord(record(i, 2500 + (i - 800) * 4.0))
            writer.finalizeFile(t + 925_000, 750_000)
        }
        // The run ends right at the third kilometer: no empty lap after it.
        val longer = read(file)
        assertTrue(longer.crcValid)
        assertEquals(listOf(250_000L, 250_000L, 250_000L), longer.laps.map { it.timerMs })
    }

    // The circles of a stadium stay when the file is continued as it is, written again or cropped.
    @Test fun lapsOfAStadiumEndWhereTheyAreTold() = file { file ->
        fun write(rule: LapRule) = RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0)
            val writer = FitWriter(raf.channel, WorkoutSport.RUN, t, track = true)
            for (i in 0..400) writer.appendRecord(record(i, i * 4.0))
            writer.finalizeFile(t + 400_000, 400_000, rule)
        }
        write(LapRule(ends = listOf(150.0, 550.0, 990.0)))
        val result = read(file)
        assertEquals(listOf(150.0, 400.0, 440.0, 610.0), result.laps.map { it.meters })
        assertEquals(400_000L, result.laps.sumOf { it.timerMs })
        val again = FitCopies().finish(FitFileRef(file.name, null, file, file.length(), t), t + 400_000, 400_000, 0, 401) {}
        assertEquals(result.laps.map { it.meters }, again.laps.map { it.meters })
        val cropped = FitCopies().cropFinish(FitFileRef(file.name, null, file, file.length(), t), 50, 300)
        assertEquals(listOf(350.0, 440.0, 210.0), cropped.laps.map { it.meters })
        write(LapRule(1600.0))
        assertEquals(listOf(1600.0), read(file).laps.map { it.meters })
        write(LapRule(ends = emptyList()))
        assertEquals(listOf(1600.0), read(file).laps.map { it.meters })
    }

    @Test fun chartsSkipThePauseAndAbsentSensors() = file { file ->
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
            for (i in 0..300) writer.appendRecord(record(i, i * 4.0))
            writer.writeTimerEvent(t + 300_000, start = false)
            writer.writeTimerEvent(t + 400_000, start = true)
            for (i in 401..725) writer.appendRecord(record(i, 1200 + (i - 400) * 4.0))
            writer.finalizeFile(t + 725_000, 625_000)
        }
        val summary = read(file)
        val profile = requireNotNull(summary.profile())
        assertEquals(2500.0, profile.distance, 0.01)
        assertEquals(625.0, profile.moving, 0.01)
        assertTrue(profile.pace.size > 1 && profile.pace.all { it.value in 249.0..251.0 })
        assertEquals(140.0, profile.heart.first().value, 0.0)
        assertEquals(160.0, profile.heart.last().value, 0.0)
        assertTrue(profile.altitude.size > 1)
        assertTrue(profile.power.isEmpty())
        // The map finds the place of the cursor by the index of a record.
        assertEquals(summary.records[400].distanceMeters, requireNotNull(profile.streams).meters(400)!!, 0.0)
        assertNull(summary.copy(records = summary.records.map { it.copy(distanceMeters = 0.0) }).profile())
    }

    @Test fun crossingBetweenRarePointsIsInterpolated() = file { file ->
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
            for ((second, meters) in listOf(0 to 0.0, 200 to 800.0, 600 to 2400.0)) writer.appendRecord(record(second, meters))
            writer.finalizeFile(t + 600_000, 600_000)
        }
        assertEquals(listOf(250_000L, 250_000L, 100_000L), read(file).laps.map { it.timerMs })
    }

    // The copy is finished as at a stop: the laps follow the smoothed distance.
    @Test fun lapsAreCutAfterSmoothing() = file { file ->
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
            // A zigzag of 2 m, which smoothing shortens.
            var meters = 0.0
            var last: FitRecord? = null
            for (i in 0..600) {
                val point = record(i, i * 4.0).copy(lon = 20.0 + if (i % 2 == 0) 0.00001 else -0.00001)
                meters += last?.let { GeoMath.distanceMeters(it.lat, it.lon, point.lat, point.lon) } ?: 0.0
                last = point
                writer.appendRecord(point.copy(distanceMeters = meters))
            }
        }
        val raw = read(file)
        val result = FitCopies().finish(FitFileRef(file.name, null, file, file.length(), t), t + 600_000, 600_000, 0, 601)
        assertTrue(raw.totalDistanceMeters - result.totalDistanceMeters > 50)
        assertEquals(3, result.laps.size)
        assertEquals(250_000.0, result.laps[0].timerMs.toDouble(), 3_000.0)
        assertEquals(result.totalDistanceMeters, result.laps.sumOf { it.meters }, 0.05)
        assertEquals(600_000L, result.laps.sumOf { it.timerMs })
    }

    @Test fun rideStaysOneLap() = file { file ->
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, WorkoutSport.BIKE, t)
            for (i in 0..600) writer.appendRecord(record(i, i * 4.0))
            writer.finalizeFile(t + 600_000, 600_000)
        }
        assertEquals(listOf(2400.0), read(file).laps.map { it.meters })
    }

    @Test fun recordingInProgressKeepsItsFiles() {
        fun ref(name: String) = FitFileRef(name, null, java.io.File(name), 0, t)
        val active = ActiveRecording(SavedFile.of(ref("work.fit")), listOf(SavedFile.of(ref("first.fit"))), WorkoutSport.RUN,
            RecordingStage.PAUSED, t)
        assertTrue(active.uses(ref("work.fit")) && active.uses(ref("first.fit")))
        assertFalse(active.uses(ref("other.fit")))
    }
}
