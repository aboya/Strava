package dev.stride.reader

import dev.stride.reader.record.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files

class RefactorTest {
    @Test fun diagnosticCoversTheSameCodeAsTheApp() = runBlocking {
        val result = refactorProbe(java.io.File(System.getProperty("java.io.tmpdir")))
        for (key in listOf("cacheIsolated", "race", "keptSportCode", "sharedEdit", "deleted",
            "keptConfirmedEdit", "staleAccountRejected", "stackRestored", "failedFitPreserved", "fitReplaced",
            "crcValid", "writeErrorRetained")) assertEquals(key, true, result[key])
        assertEquals(true, result["opensAboveTracks"])
        assertEquals(mapOf("posts" to 1, "polls" to 2, "completed" to true, "refreshes" to 1,
            "retryAvailable" to true, "staleRetryIgnored" to true), result["upload"])
        assertNull(result["reportedRace"])
        assertEquals(1234.0, result["distanceMeters"])
        assertEquals(listOf("training.row"), result["skipped"])
        assertEquals(listOf(302), result["acceptedEditCodes"])
        assertEquals("BIKE", result["interruptedSport"])
        assertEquals(3000L, result["interruptedMs"])
        assertEquals(4000L, result["resumedMs"])
    }

    @Test fun successfulWritesAndFinalizationDoNotHideDiskErrors() {
        val status = FitWriteStatus()
        assertNull(status.result(null))
        assertNotNull(status.attempt { throw java.io.IOException("disk") })
        val first = status.firstFailure
        assertNotNull(first)
        assertNull(status.attempt { })
        assertEquals(first, status.result(null))
        assertTrue(status.result("finalize")!!.contains("finalize"))
    }

    @Test fun replayUsesDelayedFilterInputsAndTheStopClock() {
        val lines = sequenceOf(
            """{"type":"session_start","sdkInt":36}""",
            """{"type":"loc","source":"gms_fused","phase":"RECORDING","lat":1,"lon":1,"accM":4,"tsMs":10010,"monoMs":10010,"locMonoAgeMs":10,"altM":56,"mslAltM":32}""",
            """{"type":"filter","sample":{"source":"gms_fused","tsMs":10001,"altM":33},"calc":{}}""",
            """{"type":"lifecycle","event":"stop","elapsedMs":5300}"""
        )
        val log = replayLog(lines, "auto")
        assertEquals(1, log.summary["matchedInputs"])
        assertEquals(10001L, log.records.single().timestampMs)
        assertEquals(33.0, log.records.single().altitudeMeters)
        assertEquals(5L, log.summary["timerSeconds"])
    }

    @Test fun shortPausesLongGapsAndRepeatedResume() {
        val file = Files.createTempFile("stride-timer", ".fit").toFile()
        val t = 1_700_000_000_000L
        try {
            RandomAccessFile(file, "rw").use { raf ->
                val w = FitWriter(raf.channel, WorkoutSport.WALK, t)
                w.writeTimerEvent(t + 3000, false)
                w.writeTimerEvent(t + 5000, true)
                w.writeTimerEvent(t + 65000, false)
                w.finalizeFile(t + 90000)
                val first = FitReader.read(raf.channel)
                assertEquals(63000L, first.timerMs)
                val resume = FitWriter(raf.channel, first.sport, t, first, t + 200000)
                resume.writeTimerEvent(t + 205000, false)
                val paused = FitReader.read(raf.channel)
                assertTrue(paused.crcValid)
                assertEquals(WorkoutSport.WALK, paused.sport)
                assertEquals(68000L, paused.timerMs)
            }
        } finally { file.delete() }
    }
}
