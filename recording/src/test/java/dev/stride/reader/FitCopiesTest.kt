package dev.stride.reader

import dev.stride.reader.record.*
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class FitCopiesTest {
    private val t = 1_700_000_000_000L
    private fun sample(test: (FitFileRef) -> Unit) {
        val dir = Files.createTempDirectory("fit-check").toFile()
        val file = dir.resolve("Stride_run_test.fit")
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.RUN, t)
                for (i in 0..5) writer.appendRecord(FitRecord(t + i * 1000, i * .00001, 0.0, null, i * 1.1, 1.1))
            }
            test(FitFileRef(file.name, null, file, file.length(), t))
            assertEquals(listOf(file.name), dir.list()?.toList())
        } finally {
            dir.listFiles()?.forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun failureHalfwayThroughSmoothingKeepsOriginalBytes() = sample { ref ->
        val original = ref.file!!.readBytes()
        assertThrows(IOException::class.java) {
            FitCopies().finish(ref, t + 6000, 6000, 0, 6) { writer ->
                writer.updateRecordInPlace(2, FitRecord(t + 2000, .1, .2, null, 2.0, 1.0))
                throw IOException("disk")
            }
        }
        assertArrayEquals(original, ref.file.readBytes())
    }

    @Test fun interruptedAndUnsupportedInputAreDistinguished() = sample { ref ->
        val file = ref.file!!
        val original = file.readBytes()
        file.writeBytes(original.copyOf(original.size - 5))
        fun status() = RandomAccessFile(file, "r").use { FitReader.read(it.channel).status }
        assertEquals(FitReadStatus.TRUNCATED, status())
        val bad = original.copyOf().apply { this[14] = 0x80.toByte() }
        file.writeBytes(bad)
        assertEquals(FitReadStatus.UNSUPPORTED, status())
        assertThrows(IllegalStateException::class.java) { FitCopies().resume(ref, t + 10000) }
        assertArrayEquals(bad, file.readBytes())
        file.writeBytes(original.apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        assertEquals(FitReadStatus.CORRUPT, status())
        assertThrows(IllegalStateException::class.java) { FitCopies().resume(ref, t + 10000) }
    }

    @Test fun onlySuccessfulStopRetiresSourceAndRawContinuation() = sample { ref ->
        val copies = FitCopies()
        val first = copies.finish(ref, t + 6000, 6000, 0, 6)
        val original = ref.file!!.readBytes()
        val resumed = copies.resume(ref, t + 9000)
        val raw = resumed.handle.ref
        resumed.handle.use {
            for (i in 10..14) resumed.writer.appendRecord(FitRecord(t + i * 1000, i * .00001, 0.0, null, i * 1.1, 1.1))
        }
        assertArrayEquals(original, ref.file.readBytes())
        assertThrows(IllegalStateException::class.java) { copies.finish(raw, t + 15000, 12000, 6, 12, ref) }
        assertArrayEquals(original, ref.file.readBytes())
        assertTrue(raw.file!!.isFile)
        val result = copies.finish(raw, t + 15000, 12000, resumed.writer.smoothFrom, 11, ref)
        assertFalse(raw.file.exists())
        assertEquals(first.records, result.records.take(6))
        assertEquals(12000L, result.timerMs)
        assertTrue(result.crcValid && result.wasFinalized)
    }
}
