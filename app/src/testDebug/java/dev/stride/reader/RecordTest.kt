package dev.stride.reader

import dev.stride.reader.record.BlePacketParser
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GpsSample
import dev.stride.reader.record.RecordingPhase
import dev.stride.reader.record.SensorRole
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.TrackFilter
import dev.stride.reader.record.TrackUploadParser
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.buildRecordingNotificationContent
import dev.stride.reader.record.computeRunSplits
import dev.stride.reader.record.parseGpsPollSeconds
import okio.Buffer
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

        // Accuracy > 25m is rejected
        val badAcc = filter.offer(
            GpsSample(t0, 55.75, 37.61, 140.0, 30f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertNull(badAcc.first)

        // First valid fix accepted (12m accuracy under trees is acceptable)
        val first = filter.offer(
            GpsSample(t0, 55.7500, 37.6100, 140.0, 12f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 150, power = 300, runSpeedMps = 3.5),
            accelMoving = true
        )
        assertNotNull(first.first)
        assertEquals(3.5, first.first!!.speedMps, 0.01)

        // < 1.5m jitter rejected
        val tooClose = filter.offer(
            GpsSample(t0 + 1_000, 55.750005, 37.6100, 140.0, 5f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertNull(tooClose.first)

        // Stationary low-speed rejected
        val stationary = filter.offer(
            GpsSample(t0 + 5_000, 55.75003, 37.6100, 140.0, 5f, 0.2, 0f),
            WorkoutSport.WALK,
            SensorSnapshot(),
            accelMoving = false
        )
        assertNull(stationary.first)

        // 1-second running fix with 950ms clock jitter & ~3.3m move is accepted
        val oneSec = filter.offer(
            GpsSample(t0 + 950, 55.75003, 37.6100, 140.0, 5f, 3.3, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 152),
            accelMoving = true
        )
        assertNotNull(oneSec.first)

        // Smooth road cycling (accelMoving = false) at 6 m/s is still recorded every second
        val smoothBike = filter.offer(
            GpsSample(t0 + 2_000, 55.750085, 37.6100, 140.0, 5f, 6.0, 0f),
            WorkoutSport.BIKE,
            SensorSnapshot(heartRate = 140),
            accelMoving = false
        )
        assertNotNull(smoothBike.first)

        // Feed > 30s of points to trigger spline correction
        var splineUpdatesCount = 0
        for (sec in 3..39 step 2) {
            val lat = 55.75010 + sec * 0.00004
            val lon = 37.6100 + (if (sec % 4 == 0) 0.00002 else 0.0)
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
    fun walkStationaryHairballAndWarmupSpikeRejected() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L

        assertNotNull(
            filter.offer(
                GpsSample(t0, 55.75000, 37.61000, 140.0, 8f, 0.85, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )

        // Warm-up jump 7.5m in 1s while GPS speed is only 0.86 m/s must be rejected
        assertNull(
            filter.offer(
                GpsSample(t0 + 1_000L, 55.750068, 37.61000, 140.0, 8f, 0.86, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )

        // Walk forward steadily for 6 seconds at ~1.4 m/s
        var walkCount = 0
        for (sec in 2..7) {
            val lat = 55.75000 + sec * 0.000013 // ~1.44 m/s
            val res = filter.offer(
                GpsSample(t0 + sec * 1_000L, lat, 37.61000, 140.0, 6f, 1.44, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
            if (res != null) walkCount++
        }
        assertTrue("Expected clean walk points", walkCount >= 2)
        val countBeforeStop = filter.currentPoints().size
        val lastPt = filter.currentPoints().last()

        // Stand still for 30s with phone in hand (accelMoving = true) while GPS drifts slowly
        assertNull(
            filter.offer(
                GpsSample(lastPt.timestampMs + 10_000L, lastPt.lat + 0.000025, lastPt.lon, 140.0, 8f, 0.21, 240f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )
        assertNull(
            filter.offer(
                GpsSample(lastPt.timestampMs + 20_000L, lastPt.lat + 0.000032, lastPt.lon + 0.00002, 140.0, 9f, 0.18, 250f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )
        // Single noisy Doppler spike while standing still without sustained movement
        assertNull(
            filter.offer(
                GpsSample(lastPt.timestampMs + 30_000L, lastPt.lat + 0.000020, lastPt.lon - 0.00002, 140.0, 9f, 1.53, 250f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )
        assertEquals(countBeforeStop, filter.currentPoints().size)

        // Resume walking steadily: should resume recording within a few seconds
        var resumedCount = 0
        for (sec in 1..5) {
            val res = filter.offer(
                GpsSample(lastPt.timestampMs + (30 + sec) * 1_000L, lastPt.lat + sec * 0.000014, lastPt.lon, 140.0, 6f, 1.5, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
            if (res != null) resumedCount++
        }
        assertTrue("Expected walk recording to resume after standing still", resumedCount >= 1)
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
            cadence = 88,
            power = 235,
            temperatureC = 18,
            connectedSensors = setOf(SensorRole.HEART_RATE, SensorRole.BIKE_POWER_CADENCE),
            configuredSensors = setOf(SensorRole.HEART_RATE, SensorRole.BIKE_POWER_CADENCE, SensorRole.BIKE_SPEED)
        )
        assertEquals("Запись · Велосипед", notif.title)
        assertTrue(notif.summaryText.contains("01:01:05"))
        assertTrue(notif.summaryText.contains("12.34 км"))
        assertTrue(notif.summaryText.contains("♥ 148"))
        assertTrue(notif.summaryText.contains("2/3"))
        assertTrue(notif.expandedText.contains("Пульс 148"))
        assertTrue(notif.expandedText.contains("Мощность 235 Вт / 88 об"))
        assertTrue(notif.expandedText.contains("Велоскорость (поиск)"))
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

    @Test
    fun trackUploadCsrfMultipartAndResponses() {
        val html = """
            <html><head>
              <meta name="csrf-param" content="authenticity_token" />
              <meta name="csrf-token" content="token-abc-123" />
            </head><body>
              <form action="/upload/files" method="POST">
                <input name="authenticity_token" type="hidden" value="form-fallback-token" />
              </form>
            </body></html>
        """.trimIndent()
        assertEquals("token-abc-123", TrackUploadParser.parseCsrfToken(html))

        val formOnlyHtml = """
            <html><body>
              <form action="/upload/files" method="POST">
                <input name="authenticity_token" type="hidden" value="form-fallback-token" />
              </form>
            </body></html>
        """.trimIndent()
        assertEquals("form-fallback-token", TrackUploadParser.parseCsrfToken(formOnlyHtml))

        val payload = byteArrayOf(0x0E, 0x10, 0x2E, 0x46, 0x49, 0x54)
        val body = TrackUploadParser.buildUploadBody("token-abc-123", "sample.fit", payload)
        val buf = Buffer()
        body.writeTo(buf)
        val rawBody = buf.readUtf8()
        assertTrue(rawBody.contains("name=\"_method\""))
        assertTrue(rawBody.contains("name=\"authenticity_token\""))
        assertTrue(rawBody.contains("token-abc-123"))
        assertTrue(rawBody.contains("name=\"files[]\"; filename=\"sample.fit\""))
        assertTrue(rawBody.contains("Content-Type: application/octet-stream"))

        val initialJson = """[{"id":1001,"id_str":"1001","name":null,"progress":0,"workflow":"new","start_date":null,"error":null}]"""
        val initial = TrackUploadParser.parseUploadResponse(initialJson)
        assertEquals("1001", initial.uploadId)
        assertEquals("new", initial.workflow)
        assertEquals(0, initial.progress)
        assertNull(initial.activity)

        val successJson = """
            [{"id":1001,"id_str":"1001","workflow":"success","progress":100,
              "activity":{"id":9002,"id_str":"9002","name":"Morning Run","type":"Run","display_type":"Run",
              "activity_url":"https://www.strava.com/activities/9002"}}]
        """.trimIndent()
        val done = TrackUploadParser.parseProgressResponse(successJson)
        assertEquals("success", done.workflow)
        assertEquals(100, done.progress)
        assertNotNull(done.activity)
        assertEquals("9002", done.activity!!.activityId)
        assertEquals("Morning Run", done.activity!!.activityName)
        assertEquals("Run", done.activity!!.activityType)

        val dupJson = """
            [{"id":1001,"id_str":"1001","workflow":"error","progress":100,
              "error":"Duplicate of existing activity","duplicate_name":"Old Run",
              "duplicate_url":"https://www.strava.com/activities/123"}]
        """.trimIndent()
        val dup = TrackUploadParser.parseProgressResponse(dupJson)
        assertEquals("error", dup.workflow)
        assertEquals("Duplicate of existing activity (Old Run)", TrackUploadParser.formatFailure(dup))

        val emptyJson = """[{"id":1001,"id_str":"1001","workflow":"empty","progress":100}]"""
        val empty = TrackUploadParser.parseProgressResponse(emptyJson)
        assertEquals("Файл трека пустой", TrackUploadParser.formatFailure(empty))
    }
}
