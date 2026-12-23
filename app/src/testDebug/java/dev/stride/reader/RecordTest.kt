package dev.stride.reader

import dev.stride.reader.record.BleDiagnosticEvent
import dev.stride.reader.record.FitFileHandle
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.GpsSample
import dev.stride.reader.record.ImuIntervalTracker
import dev.stride.reader.record.SensorRole
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.TrackFilter
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackProjection
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.workout.ChartBar
import dev.stride.reader.workout.ChartView
import dev.stride.reader.workout.defaultChartView
import dev.stride.reader.record.computeRunSplits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files

class RecordTest {
    @Test
    fun projectionKeepsPointsOfUnchangedRecords() {
        val projection = TrackProjection()
        val records = List(5) { FitRecord(it * 1_000L, 10.0 + it, 20.0, null, 0.0, 0.0, null, null, null, null) }
        val before = projection.of(records)
        val moved = records.take(3) + records[3].copy(lat = 40.0) + records.drop(4) + records[0].copy(lat = 50.0)
        val after = projection.of(moved)
        assertEquals(moved.map { geoPoint(it.lat, it.lon) }, after)
        assertTrue(listOf(0, 1, 2, 4).all { before[it] === after[it] })
        assertEquals(2, projection.of(records.take(2)).size)
    }

    @Test
    fun shortWorkoutChartDefaultsToLineInsteadOfSingleFlatBar() {
        val singleBar = mapOf(
            ChartView.KILOMETERS to listOf(ChartBar(0.0, 572.6, 87.0)),
            ChartView.LINE to emptyList()
        )
        assertEquals(ChartView.LINE, defaultChartView(singleBar, hasLinePoints = true))

        val multiBar = mapOf(
            ChartView.KILOMETERS to listOf(ChartBar(0.0, 1000.0, 120.0), ChartBar(1000.0, 1500.0, 135.0)),
            ChartView.LINE to emptyList()
        )
        assertEquals(ChartView.KILOMETERS, defaultChartView(multiBar, hasLinePoints = true))
    }

    @Test
    fun trackLogWriterSerializesSafelyAndProbeSummarizesWithoutCoordinates() {
        assertEquals("Stride_run_2026-12-19.jsonl", FitStorage.logFileNameFor("Stride_run_2026-12-19.fit"))
        val tempFile = Files.createTempFile("stride_log_test", ".jsonl").toFile()
        try {
            val t0 = 1_700_000_000_000L
            val raf = RandomAccessFile(tempFile, "rw")
            val handle = FitFileHandle(
                ref = FitFileRef(tempFile.name, null, tempFile, 0L, t0),
                channel = raf.channel,
                closeable = raf
            )
            val logger = TrackLogWriter(handle)
            val tracker = ImuIntervalTracker()
            tracker.recordLinearAccel(2.4f, triggered = true)
            tracker.recordAccel(1.5f, triggered = true)
            tracker.recordGyro(0.8f)
            tracker.recordBaro(1011.2f)
            val imu = tracker.snapshotAndReset()

            logger.enqueue("session_start", mapOf("sport" to "RUN", "gpsPollMs" to 1000L, "gmsAvailable" to true), t0)
            logger.enqueue("gps_source_status", mapOf("source" to "gps", "isPrimary" to true, "status" to "started"), t0)
            logger.enqueue("gps_source_status", mapOf("source" to "gms_fused", "isPrimary" to false, "status" to "started"), t0)
            logger.enqueue(
                "loc",
                mapOf(
                    "source" to "gps",
                    "isPrimary" to true,
                    "phase" to "RECORDING",
                    "lat" to 55.751234,
                    "lon" to 37.612345,
                    "accM" to 4.5f,
                    "nanCheck" to Double.NaN
                ),
                t0 + 100L
            )
            logger.enqueue(
                "loc",
                mapOf(
                    "source" to "gms_fused",
                    "isPrimary" to false,
                    "phase" to "RECORDING",
                    "lat" to 55.751240,
                    "lon" to 37.612350,
                    "accM" to 6.0f
                ),
                t0 + 150L
            )

            val filter = TrackFilter()
            val s1 = GpsSample(t0 + 100L, 55.751234, 37.612345, 140.0, 4.5f, 3.2, 10f)
            val snap = SensorSnapshot(heartRate = 150)
            val tr1 = filter.offerWithTrace(s1, WorkoutSport.RUN, snap, accelMoving = true)
            logger.logFilter(s1, WorkoutSport.RUN, 1000L, true, 50L, imu, snap, tr1)

            val s2 = GpsSample(t0 + 1100L, 55.751234, 37.612345, 140.0, 45.0f, 3.2, 10f)
            val tr2 = filter.offerWithTrace(s2, WorkoutSport.RUN, snap, accelMoving = true)
            logger.logFilter(s2, WorkoutSport.RUN, 1000L, true, 50L, null, snap, tr2)

            logger.enqueue("sensor", mapOf("kind" to "lin_acc", "x" to 0.5f, "y" to 0.4f, "z" to 2.1f, "mag" to 2.19f), t0 + 200L)
            logger.logGnssStatus(24, 16, 32.5f, 41.0f, mapOf("GPS" to mapOf("seen" to 10, "used" to 8)), t0 + 300L)
            logger.logBleEvent(BleDiagnosticEvent.Packet(t0 + 400L, SensorRole.HEART_RATE, "2a37", "0096", mapOf("hr" to 150)))
            logger.logBleEvent(BleDiagnosticEvent.Connection(t0 + 410L, SensorRole.STRYD, "SUBSCRIBED", 0, "aa19"))
            logger.logBleEvent(BleDiagnosticEvent.Packet(t0 + 420L, SensorRole.STRYD, "aa19", "32",
                mapOf("header" to 50, "humidity" to 60.0, "tempC" to 12.5)))
            logger.logBleEvent(BleDiagnosticEvent.Packet(t0 + 2420L, SensorRole.STRYD, "aa19", "32",
                mapOf("header" to 50, "humidity" to 62.0, "tempC" to 11.5)))

            logger.closeAndFlush()

            val lines = tempFile.readLines().filter { it.isNotBlank() }
            assertEquals(13, lines.size)
            assertTrue(lines.any { it.contains("\"nanCheck\"") }.not())
            assertTrue(lines.any { it.contains("\"source\":\"gms_fused\"") })

            val summary = summarizeTrackLogLines(lines.asSequence(), tempFile.name, tempFile.length(), index = 0, fileCount = 1)
            assertEquals(0, summary["parseErrors"])
            assertEquals(13, summary["lineCount"])

            val stryd = summary["stryd"] as Map<*, *>
            assertEquals(mapOf("SUBSCRIBED aa19 status=0" to 1), stryd["links"])
            assertEquals(mapOf("50" to 2), stryd["packetsByHeader"])
            assertEquals(2L, stryd["seconds"])
            assertEquals(mapOf("first" to 60.0, "last" to 62.0, "min" to 60.0, "max" to 62.0, "avg" to 61.0),
                (stryd["values"] as Map<*, *>)["humidity"])

            @Suppress("UNCHECKED_CAST")
            val gpsSources = summary["gpsSources"] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val fixCounts = gpsSources["fixCounts"] as Map<String, Int>
            assertEquals(1, fixCounts["gps"])
            assertEquals(1, fixCounts["gms_fused"])

            @Suppress("UNCHECKED_CAST")
            val filterSummary = summary["filterSummary"] as Map<String, Any?>
            assertEquals(1, filterSummary["accepted"])
            assertEquals(1, filterSummary["rejected"])
            @Suppress("UNCHECKED_CAST")
            val reasons = filterSummary["reasons"] as Map<String, Int>
            assertEquals(1, reasons["first_fix"])
            assertEquals(1, reasons["bad_accuracy"])

            // Probe summary must never leak exact lat/lon coordinates
            val summaryJson = com.google.gson.Gson().toJson(summary)
            assertTrue(!summaryJson.contains("55.751234"))
            assertTrue(!summaryJson.contains("37.612345"))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun replayPicksFusedFeedAndHidesCoordinates() {
        val t0 = 1_700_000_000_000L
        val mono0 = 5_000_000L
        val lines = mutableListOf("""{"tsMs":$t0,"monoMs":$mono0,"type":"session_start","sport":"RUN","gpsPollMs":1000,"sdkInt":36}""")
        for (sec in 0 until 60) {
            val lat = 10.0 + sec * 0.00003
            val noise = if (sec % 2 == 0) 0.00003 else -0.00003
            val ts = t0 + sec * 1_000L
            val mono = mono0 + sec * 1_000L
            // Fused goes silent for 6 s in the middle; GPS must fill the gap
            if (sec !in 30..35) {
                lines += """{"tsMs":${ts + 30},"monoMs":${mono + 30},"type":"loc","source":"gms_fused","phase":"RECORDING","lat":$lat,"lon":20.0,"accM":3.0,"altM":56.0,"speedMps":3.3,"locMonoAgeMs":30}"""
            }
            lines += """{"tsMs":${ts + 120},"monoMs":${mono + 120},"type":"loc","source":"gps","phase":"RECORDING","lat":${lat + noise},"lon":20.0,"accM":8.0,"altM":55.0,"mslAltM":31.0,"speedMps":3.3,"locMonoAgeMs":120}"""
            lines += """{"tsMs":$ts,"monoMs":$mono,"type":"sensor","kind":"acc","x":0.1}"""
        }
        val auto = replayTrackLog(lines.asSequence(), "auto")
        @Suppress("UNCHECKED_CAST")
        val taken = auto["takenCounts"] as Map<String, Int>
        assertEquals(54, taken["gms_fused"])
        assertTrue((taken["gps"] ?: 0) in 3..5)
        assertEquals(2, auto["sourceSwitches"])
        assertEquals(24, auto["geoidSeparationM"])
        @Suppress("UNCHECKED_CAST")
        val deviation = auto["deviationFromFusedM"] as Map<String, Any?>
        assertTrue((deviation["p50"] as Double) < 0.5)

        val gps = replayTrackLog(lines.asSequence(), "gps")
        @Suppress("UNCHECKED_CAST")
        assertEquals(mapOf("gps" to 60), gps["takenCounts"] as Map<String, Int>)
        assertNotNull(gps["deviationFromFusedM"])

        val json = com.google.gson.Gson().toJson(auto)
        assertTrue(!json.contains("10.0003"))
        assertTrue(!json.contains("\"lat\""))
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
