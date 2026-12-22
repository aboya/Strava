package dev.stride.reader

import dev.stride.reader.record.BleDiagnosticEvent
import dev.stride.reader.record.BlePacketParser
import dev.stride.reader.record.ClimbCounter
import dev.stride.reader.record.FitFileHandle
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GpsSample
import dev.stride.reader.record.ImuIntervalTracker
import dev.stride.reader.record.MslAltitude
import dev.stride.reader.record.RecordingClock
import dev.stride.reader.record.RecordingPhase
import dev.stride.reader.record.SensorRole
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.TrackFilter
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackProjection
import dev.stride.reader.record.TrackSourceSelector
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.buildRecordingNotificationContent
import dev.stride.reader.record.computeRunSplits
import dev.stride.reader.record.parseGpsPollSeconds
import dev.stride.reader.record.recordsTimerMs
import dev.stride.reader.upload.TrackUploadParser
import dev.stride.reader.upload.UploadFile
import dev.stride.reader.workout.ChartBar
import dev.stride.reader.workout.ChartView
import dev.stride.reader.workout.defaultChartView
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files

class RecordTest {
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
        val body = TrackUploadParser.buildUploadBody("token-abc-123", UploadFile("1", "sample.fit", payload.size.toLong()) { payload.inputStream() })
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

    @Test
    fun filterTraceCapturesDecisionsAndSplineUpdates() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L

        val badAcc = filter.offerWithTrace(
            GpsSample(t0, 55.75, 37.61, 140.0, 35f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertEquals("REJECTED", badAcc.decision)
        assertEquals("bad_accuracy", badAcc.reason)
        assertNull(badAcc.accepted)

        val first = filter.offerWithTrace(
            GpsSample(t0, 55.7500, 37.6100, 140.0, 6f, 3.2, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 145),
            accelMoving = true
        )
        assertEquals("ACCEPTED_FIRST", first.decision)
        assertEquals("first_fix", first.reason)
        assertNotNull(first.accepted)

        val tooSoon = filter.offerWithTrace(
            GpsSample(t0 + 200L, 55.75005, 37.6100, 140.0, 5f, 3.2, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true,
            pollIntervalMs = 1_000L
        )
        assertEquals("REJECTED", tooSoon.decision)
        assertEquals("min_gap", tooSoon.reason)

        val spike = filter.offerWithTrace(
            GpsSample(t0 + 1_000L, 55.7520, 37.6100, 140.0, 5f, 3.2, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertEquals("REJECTED", spike.decision)
        assertEquals("max_sport_speed", spike.reason)

        val stationaryAccel = filter.offerWithTrace(
            GpsSample(t0 + 2_000L, 55.75004, 37.6100, 140.0, 5f, 0.9, 0f),
            WorkoutSport.WALK,
            SensorSnapshot(),
            accelMoving = false
        )
        assertEquals("REJECTED", stationaryAccel.decision)
        assertEquals("accel_stationary", stationaryAccel.reason)

        val ok = filter.offerWithTrace(
            GpsSample(t0 + 3_000L, 55.75010, 37.6100, 140.0, 4f, 3.6, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 152),
            accelMoving = true
        )
        assertEquals("ACCEPTED", ok.decision)
        assertEquals("accepted", ok.reason)
        assertNotNull(ok.accepted)
        assertTrue((ok.gpsDeltaM ?: 0.0) > 3.0)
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

            logger.closeAndFlush()

            val lines = tempFile.readLines().filter { it.isNotBlank() }
            assertEquals(10, lines.size)
            assertTrue(lines.any { it.contains("\"nanCheck\"") }.not())
            assertTrue(lines.any { it.contains("\"source\":\"gms_fused\"") })

            val summary = summarizeTrackLogLines(lines.asSequence(), tempFile.name, tempFile.length(), index = 0, fileCount = 1)
            assertEquals(0, summary["parseErrors"])
            assertEquals(10, summary["lineCount"])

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
    fun fusedFixesAreRecordedAsIsWithoutSplineRewrites() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L
        var splineUpdates = 0
        for (sec in 0..45) {
            // Slight zigzag that the EMA and spline would pull towards the centre line
            val lat = 10.0 + sec * 0.00003
            val lon = 20.0 + if (sec % 2 == 0) 0.00002 else 0.0
            val trace = filter.offerWithTrace(
                GpsSample(t0 + sec * 1_000L, lat, lon, 30.0, 3f, 3.3, 0f, source = "gms_fused"),
                WorkoutSport.RUN,
                SensorSnapshot(),
                accelMoving = true
            )
            splineUpdates += trace.splineUpdates.size
            assertNotNull(trace.accepted)
            assertEquals(lat, trace.accepted!!.lat, 1e-12)
            assertEquals(lon, trace.accepted!!.lon, 1e-12)
        }
        assertEquals(0, splineUpdates)

        // Raw GPS after fused is smoothed again, and the spline only touches the raw tail
        val last = filter.currentPoints().last()
        var rawSpline = 0
        for (sec in 1..12) {
            val trace = filter.offerWithTrace(
                GpsSample(last.timestampMs + sec * 1_000L, last.lat + sec * 0.00003, last.lon, 30.0, 8f, 3.3, 0f),
                WorkoutSport.RUN,
                SensorSnapshot(),
                accelMoving = true
            )
            rawSpline += trace.splineAdjustments.size
            trace.splineAdjustments.forEach { assertTrue(it.index > filter.currentPoints().size - 13) }
        }
        assertTrue(rawSpline > 0)
    }

    @Test
    fun outlierAnchorIsReplacedAfterThreeConsistentFixes() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L
        // Cold-start fix 50 m off the road
        assertNotNull(
            filter.offerWithTrace(
                GpsSample(t0, 10.00045, 20.0, 30.0, 15f, 3.0, 0f), WorkoutSport.RUN, SensorSnapshot(), accelMoving = true
            ).accepted
        )
        val reasons = (1..4).map { sec ->
            filter.offerWithTrace(
                GpsSample(t0 + sec * 1_000L, 10.0 + sec * 0.00003, 20.0, 30.0, 5f, 3.3, 0f),
                WorkoutSport.RUN,
                SensorSnapshot(),
                accelMoving = true
            ).reason
        }
        assertEquals(listOf("max_sport_speed", "max_sport_speed", "reanchor", "accepted"), reasons)
        // The jump is counted at running speed, not as the 40 m teleport
        assertTrue(filter.totalDistanceMeters() < 15.0)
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
}
