package dev.stride.reader

import dev.stride.reader.record.FitFileHandle
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.ImuKind
import dev.stride.reader.record.ImuLog
import dev.stride.reader.record.summarizeImuLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

class ImuLogTest {
    private fun open(file: File): ImuLog {
        val raf = RandomAccessFile(file, "rw")
        return ImuLog(FitFileHandle(FitFileRef(file.name, null, file, file.length(), 0L), raf.channel, raf))
    }

    private fun summary(file: File) = file.inputStream().buffered().use(::summarizeImuLog)

    @Suppress("UNCHECKED_CAST")
    private fun sensor(summary: Map<String, Any?>, key: String) =
        (summary["sensors"] as Map<String, Map<String, Any?>>).getValue(key)

    private fun withFile(block: (File) -> Unit) {
        val file = Files.createTempFile("stride_imu", ".imu").toFile()
        try {
            block(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun samplesSurviveTheRoundTrip() = withFile { file ->
        val t0 = 900_000_000_000_000L // ten days of uptime
        val log = open(file)
        log.sync(t0, 1_700_000_000_000L)
        // 10 s at 200 Hz: more than one buffer.
        for (i in 0..2_000) log.add(ImuKind.GYRO, 3, t0 + i * 5_000_000L, 0f, 3f, if (i == 700) 4f else 0f)
        for (i in 0..250) log.add(ImuKind.BARO, -1, t0 + i * 40_000_000L, 1000f + i, 0f, 0f)
        log.sync(t0 + 10_000_000_000L, 1_700_000_010_002L)
        log.close()
        log.add(ImuKind.GYRO, 3, t0, 9f, 9f, 9f)
        assertEquals(2_252L, log.samples)
        assertEquals((1 + 2 + 2_252) * 20L, file.length())
        assertEquals(file.length(), log.bytesWritten)

        val result = summary(file)
        assertEquals(2, result["syncs"])
        assertEquals(2L, result["clockDriftMs"])
        assertEquals(0, result["tailBytes"])
        val gyro = sensor(result, "gyro")
        assertEquals(2_001L, gyro["samples"])
        assertEquals(200.0, gyro["rateHz"])
        assertEquals(5.0, gyro["maxGapMs"])
        assertEquals(5f, gyro["peak"])
        assertEquals(mapOf("3" to 2_001L), gyro["accuracy"])
        val baro = sensor(result, "baro")
        assertEquals(25.0, baro["rateHz"])
        assertEquals(1000f, baro["min"])
        assertEquals(1250f, baro["max"])
        assertEquals(mapOf("-1" to 251L), baro["accuracy"])
    }

    @Test
    fun resumedLogContinuesAfterTheLastWholeRecord() = withFile { file ->
        open(file).apply { add(ImuKind.ACC, 3, 1_000L, 0f, 0f, 9.8f); close() }
        file.appendBytes(ByteArray(7) { 1 })
        assertEquals(7, summary(file)["tailBytes"])
        open(file).apply { add(ImuKind.ACC, 3, 5_000_001_000L, 0f, 0f, 9.8f); close() }
        assertEquals(60L, file.length())
        val result = summary(file)
        assertEquals(0, result["tailBytes"])
        assertEquals(2L, sensor(result, "acc")["samples"])
        assertEquals(1, sensor(result, "acc")["gapsOver1s"])
    }

    @Test
    fun anotherFileIsRefused() = withFile { file ->
        file.writeBytes(ByteArray(40))
        assertThrows(IllegalArgumentException::class.java) { summary(file) }
    }

    @Test
    fun sensorFileIsNamedAfterTheTrack() {
        assertEquals("Stride_run_1.imu", FitStorage.logFileNameFor("Stride_run_1.fit", FitStorage.IMU_EXT))
    }
}
