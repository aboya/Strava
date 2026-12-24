package dev.stride.reader

import dev.stride.reader.record.*
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FitCropTest {
    private val t = 1_700_000_000_000L

    private fun file(test: (java.io.File) -> Unit) {
        val file = Files.createTempFile("stride_crop", ".fit").toFile()
        try { test(file) } finally { file.delete() }
    }
    private fun read(file: java.io.File) = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }

    // 4 m/s to the north, 601 points over 2400 m (three kilometre laps).
    private fun record(second: Int, meters: Double) = FitRecord(t + second * 1_000L, meters / 111_195.0, 20.0, 10.0,
        meters, 4.0, 140)

    private fun writeRun(file: java.io.File) = RandomAccessFile(file, "rw").use { raf ->
        val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
        for (i in 0..600) writer.appendRecord(record(i, i * 4.0))
        writer.finalizeFile(t + 600_000, 600_000)
    }

    @Test fun cropKeepsTheRangeRebasesDistanceAndRecutsLaps() = file { file ->
        writeRun(file)
        val source = read(file)
        assertEquals(601, source.records.size)

        file { out ->
            RandomAccessFile(out, "rw").use { raf -> FitCrop.write(raf.channel, source, 100, 500) }
            val cropped = read(out)
            assertTrue(cropped.crcValid && cropped.wasFinalized)
            assertEquals(WorkoutSport.RUN, cropped.sport)
            // Points 100..500 inclusive.
            assertEquals(401, cropped.records.size)
            // Distance rebased to the first kept point (400 m) and ending 1600 m later.
            assertEquals(0.0, cropped.records.first().distanceMeters, 1e-6)
            assertEquals(1600.0, cropped.records.last().distanceMeters, 1e-6)
            assertEquals(1600.0, cropped.totalDistanceMeters, 1e-6)
            // 1600 m makes two kilometre laps of the kept 400 s.
            assertEquals(listOf(1000.0, 600.0), cropped.laps.map { it.meters })
            assertEquals(400_000L, cropped.timerMs)
            assertEquals(400_000L, cropped.laps.sumOf { it.timerMs })
            // The clock starts at the first kept point.
            assertEquals(source.records[100].timestampMs, cropped.startTimeMs)
        }
    }

    @Test fun pausesInsideTheRangeAreNotCounted() = file { file ->
        RandomAccessFile(file, "rw").use { raf ->
            val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
            for (i in 0..300) writer.appendRecord(record(i, i * 4.0))
            writer.writeTimerEvent(t + 300_000, start = false)
            writer.writeTimerEvent(t + 400_000, start = true)
            for (i in 401..725) writer.appendRecord(record(i, 1200 + (i - 400) * 4.0))
            // Killed after 725 s, continued at 800 s without a stop.
            writer.writeTimerEvent(t + 800_000, start = true)
            for (i in 801..900) writer.appendRecord(record(i, 2500 + (i - 800) * 4.0))
            writer.finalizeFile(t + 900_000, 725_000)
        }
        val source = read(file)
        fun crop(start: Int, end: Int): FitSummary {
            val out = Files.createTempFile("stride_crop", ".fit").toFile()
            return try {
                RandomAccessFile(out, "rw").use { FitCrop.write(it.channel, source, start, end) }
                read(out)
            } finally { out.delete() }
        }
        // 100..300 s, 400..725 s and 800..900 s.
        val all = crop(100, source.records.lastIndex)
        assertTrue(all.crcValid)
        assertEquals(625_000L, all.timerMs)
        assertEquals(625_000L, all.laps.sumOf { it.timerMs })
        // The range starts after the pause: 401..725 s.
        assertEquals(324_000L, crop(301, 625).timerMs)
        // The range ends before it.
        assertEquals(200_000L, crop(100, 300).timerMs)
    }

    @Test fun cropFinishReplacesTheFileInPlace() = file { file ->
        writeRun(file)
        val ref = FitFileRef(file.name, null, file, file.length(), t)
        val result = FitCopies().cropFinish(ref, 100, 500)
        assertEquals(401, result.records.size)
        assertEquals(1600.0, result.totalDistanceMeters, 1e-6)
        // The file on disk now holds the cropped track.
        val onDisk = read(file)
        assertTrue(onDisk.crcValid && onDisk.wasFinalized)
        assertEquals(401, onDisk.records.size)
    }
}
