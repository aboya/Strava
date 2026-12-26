package dev.stride.reader

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.club.sorted
import dev.stride.reader.record.ClimbCounter
import dev.stride.reader.record.FitFileHandle
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.ImuLog
import dev.stride.reader.record.ImuLogger
import dev.stride.reader.record.LocationFix
import dev.stride.reader.record.RecorderDiagnostics
import dev.stride.reader.record.RecordingMarker
import dev.stride.reader.record.RecordingNotification
import dev.stride.reader.record.searchedReadings
import dev.stride.reader.record.RecordingPhase
import dev.stride.reader.record.RecordingPipeline
import dev.stride.reader.record.SensorRole
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.StrydMetrics
import dev.stride.reader.record.SensorStore
import dev.stride.reader.record.StadiumLane
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.record.TrackRecorderService
import dev.stride.reader.record.TrackSourceSelector
import dev.stride.reader.record.WalkTrace
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.recordsTimerMs
import dev.stride.reader.record.recoveryOf
import dev.stride.reader.record.summarizeImuLog
import dev.stride.reader.record.uploadFile
import dev.stride.reader.upload.TrackUploadParser
import dev.stride.reader.upload.TrackUploadState
import dev.stride.reader.workout.points
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import kotlin.math.roundToInt

internal fun recordProbe(context: Context): Map<String, Any?> {
    val state = TrackRecorder.state.value
    val sensorStore = SensorStore(context)
    val files = FitStorage.listFiles(context, limit = 10)
    val logFiles = FitStorage.listLogFiles(context, limit = 10)
    val latestSummary = files.firstOrNull()?.let { ref ->
        runCatching {
            FitStorage.openForAppend(context, ref).use { handle ->
                FitReader.read(handle.channel, ref.displayName)
            }
        }.getOrNull()
    }
    val configuredSensors = sensorStore.all().map { it.role.name }
    val notification = context.getSystemService(NotificationManager::class.java)
        ?.activeNotifications
        ?.firstOrNull { it.id == RecordingNotification.NOTIF_ID }?.notification
    val notificationActive = notification != null
    val recs = latestSummary?.records.orEmpty()
    val hrs = recs.mapNotNull { it.heartRate }
    val intervalsSec = recs.zipWithNext { a, b -> (b.timestampMs - a.timestampMs).coerceAtLeast(0L) / 1000.0 }
    val gmsAvailable = RecorderDiagnostics.gmsAvailable ?: runCatching {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }.getOrDefault(false)
    val activeLog = RecorderDiagnostics.log?.snapshotStats()
    return mapOf(
        "phase" to state.phase.name,
        "hasRecordingError" to (state.error != null),
        "fitTimerMs" to latestSummary?.timerMs,
        "fitSport" to latestSummary?.sport?.name,
        "fitTimerEvents" to latestSummary?.timerEvents?.size,
        "sport" to state.sport.name,
        "gps" to state.gps,
        "mode" to state.mode.name,
        "autoLap" to state.autoLap.name,
        "stadium" to mapOf("type" to state.stadium.type.name, "lane" to state.stadium.lane, "lapM" to state.stadium.lapMeters) +
            RecorderDiagnostics.stadium()?.let { mapOf("stage" to it.stage.name, "laps" to it.laps, "speedScale" to it.speedScale, "outsideM" to it.outsideM, "mapped" to it.mapped,
                "onLane" to it.onLane.size) }.orEmpty(),
        "gpsPollSeconds" to sensorStore.gpsPollSeconds(),
        "fullTracking" to mapOf("setting" to sensorStore.fullTracking(), "requested" to RecorderDiagnostics.fullTracking,
            "chip" to RecorderDiagnostics.chipFullTracking),
        // What another process would continue from, and what it would do if the app were on the screen.
        "active" to RecordingMarker.of(context).read()?.let {
            mapOf("file" to it.file.name, "replaces" to it.replaces.map { file -> file.name }, "sport" to it.sport.name,
                "stage" to it.stage.name, "aliveAgoMs" to System.currentTimeMillis() - it.aliveMs, "attempts" to it.attempts, "indoor" to it.indoor,
                "stadium" to it.stadium?.let { lane -> "${lane.type.name}_${lane.lane}" },
                "recovery" to recoveryOf(it, System.currentTimeMillis(), location = true).name)
        },
        "continueNotification" to (context.getSystemService(NotificationManager::class.java)
            ?.activeNotifications?.any { it.id == RecordingNotification.ASK_ID } == true),
        "serviceRunning" to RecorderDiagnostics.serviceRunning,
        "notificationActive" to notificationActive,
        "notificationIcon" to notification?.smallIcon?.let { context.resources.getResourceEntryName(it.resId) },
        "notificationText" to RecorderDiagnostics.notificationSummary,
        // Their icons blink: they come and go in notificationHidden.
        "notificationSearching" to searchedReadings(state.connectedSensors, sensorStore.all().map { it.role }.toSet()).map { it.name },
        "notificationHidden" to RecorderDiagnostics.notificationHidden,
        "notificationExpanded" to notification?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
        "primaryGpsSource" to RecorderDiagnostics.primaryGpsSource,
        "secondaryGpsSource" to RecorderDiagnostics.secondaryGpsSource,
        "trackSource" to RecorderDiagnostics.trackSource,
        "gmsAvailable" to gmsAvailable,
        "livePoints" to state.points.size,
        "distanceMeters" to state.distanceMeters,
        "elapsedMs" to state.elapsedMs,
        "heartRate" to state.heartRate,
        "cadence" to state.cadence,
        "power" to state.power,
        "temperatureC" to state.temperatureC,
        "hasCompass" to state.hasCompass,
        "configuredSensors" to configuredSensors,
        "connectedSensors" to state.connectedSensors.map { it.name },
        "fileCount" to files.size,
        "logFileCount" to logFiles.size,
        "activeLog" to activeLog?.let {
            mapOf(
                "fileName" to it.fileName,
                "lineCount" to it.lineCount,
                "bytesWritten" to it.bytesWritten,
                "rawGpsFixes" to it.rawGpsFixes,
                "gmsFusedFixes" to it.gmsFusedFixes,
                "otherLocFixes" to it.otherLocFixes,
                "filterAccepted" to it.filterAccepted,
                "filterRejected" to it.filterRejected,
                "blePackets" to it.blePackets,
                "gnssUpdates" to it.gnssUpdates,
                "lastError" to it.lastError
            )
        },
        "activeImu" to RecorderDiagnostics.imuLog?.let {
            mapOf("fileName" to it.fileName, "samples" to it.samples, "bytesWritten" to it.bytesWritten, "lastError" to it.lastError)
        },
        "latestLogFile" to logFiles.firstOrNull()?.let { ref ->
            mapOf(
                "name" to ref.displayName,
                "sizeBytes" to ref.sizeBytes
            )
        },
        "latestFile" to files.firstOrNull()?.let { ref ->
            mapOf(
                "name" to ref.displayName,
                "sizeBytes" to ref.sizeBytes,
                "crcValid" to latestSummary?.crcValid,
                "readStatus" to latestSummary?.status?.name,
                "wasFinalized" to latestSummary?.wasFinalized,
                "sport" to latestSummary?.sport?.name,
                "records" to recs.size,
                "indoor" to latestSummary?.indoor,
                "positions" to recs.count { it.hasPosition },
                "totalDistanceMeters" to latestSummary?.totalDistanceMeters,
                "avgIntervalSec" to if (intervalsSec.isNotEmpty()) (intervalsSec.average() * 100.0).roundToInt() / 100.0 else null,
                "maxIntervalSec" to intervalsSec.maxOrNull(),
                "hasHeartRate" to hrs.isNotEmpty(),
                "minHeartRate" to hrs.minOrNull(),
                "maxHeartRate" to hrs.maxOrNull(),
                "avgHeartRate" to if (hrs.isNotEmpty()) hrs.average().roundToInt() else null,
                "distinctHeartRates" to hrs.distinct().size,
                "hasCadence" to recs.any { it.cadence != null },
                "hasPower" to recs.any { it.power != null },
                "hasTemperature" to recs.any { it.temperatureC != null },
                "minTemperatureC" to recs.mapNotNull { it.temperatureC }.minOrNull(),
                "maxTemperatureC" to recs.mapNotNull { it.temperatureC }.maxOrNull(),
                "stryd" to strydReport(recs)
            )
        }
    )
}

internal suspend fun uploadTrackProbe(context: Context, offset: Int, source: String?): Map<String, Any?> {
    val send = when (source) {
        null -> false
        "send" -> true
        else -> throw BadProbe("source")
    }
    val files = FitStorage.listFiles(context, limit = (offset + 1).coerceAtLeast(10))
    val ref = files.getOrNull(offset) ?: throw BadProbe("offset")
    val file = ref.uploadFile(context)
    return if (!send) {
        val csrf = probeAccount.activities.fetchUploadCsrf()
        val body = TrackUploadParser.buildUploadBody(csrf, file)
        mapOf(
            "mode" to "draft",
            "index" to offset,
            "fileCount" to files.size,
            "fileSizeBytes" to file.size,
            "hasCsrf" to csrf.isNotBlank(),
            "multipartBytes" to body.contentLength()
        )
    } else {
        val result = requireNotNull(TrackUploadState(probeAccount.activities).upload(file))
        mapOf(
            "mode" to "send",
            "index" to offset,
            "fileSizeBytes" to file.size,
            "uploadId" to result.uploadId,
            "activityId" to result.activityId,
            "activityType" to result.activityType
        )
    }
}

/** The fields of Stryd in a FIT file: how many records have each one and its lowest, middle and highest value. */
internal fun strydReport(records: List<FitRecord>): Map<String, Any?>? {
    val metrics = records.mapNotNull { it.stryd }
    if (metrics.isEmpty()) return null
    fun values(name: String, get: (StrydMetrics) -> Number?) = name to metrics.mapNotNull { get(it)?.toDouble() }.sorted()
        .let { if (it.isEmpty()) null else mapOf("records" to it.size, "min" to it.first(), "median" to it[it.size / 2], "max" to it.last()) }
    return mapOf("records" to metrics.size, values("groundTimeMs") { it.groundTimeMs }, values("oscillationCm") { it.oscillationCm },
        values("formWatts") { it.formWatts }, values("stiffness") { it.stiffness }, values("airWatts") { it.airWatts },
        values("humidity") { it.humidity }, values("temperatureC") { it.temperatureC }, values("impact") { it.impact })
}

private const val STRYD_CHAR = "aa19"

/** What the own channel of a Stryd pod brought, see docs/stryd.md. */
private class StrydSummary {
    private class Range(val first: Double) {
        var last = first; var min = first; var max = first; var sum = 0.0; var count = 0
        fun add(value: Double) { last = value; min = minOf(min, value); max = maxOf(max, value); sum += value; count++ }
        fun report() = mapOf("first" to first, "last" to last, "min" to min, "max" to max,
            "avg" to (sum / count * 100.0).roundToInt() / 100.0)
    }

    private val headers = sortedMapOf<Int, Int>()
    private val values = LinkedHashMap<String, Range>()
    private val samples = LinkedHashMap<Int, String>()
    private val links = LinkedHashMap<String, Int>()
    private var characteristics: List<String>? = null
    private var firstMs: Long? = null
    private var lastMs: Long? = null

    fun link(event: JsonObject) {
        val state = event.get("state")?.asString ?: return
        val detail = event.get("detail")?.takeIf { !it.isJsonNull }?.asString
        if (state == "CHARACTERISTICS") characteristics = detail?.split(",")
        val name = if (state == "SUBSCRIBED") "$state $detail status=${event.get("gattStatus")}" else state
        links[name] = (links[name] ?: 0) + 1
    }

    fun packet(event: JsonObject, tsMs: Long?) {
        val parsed = event.getAsJsonObject("parsed") ?: return
        val header = parsed.get("header")?.asInt ?: return
        headers[header] = (headers[header] ?: 0) + 1
        event.get("hex")?.asString?.let { samples[header] = it }
        if (parsed.size() < 2) return
        if (firstMs == null) firstMs = tsMs
        lastMs = tsMs
        for ((key, value) in parsed.entrySet()) {
            if (key == "header" || value.isJsonNull) continue
            values.getOrPut(key) { Range(value.asDouble) }.add(value.asDouble)
        }
    }

    fun report() = mapOf("links" to links, "characteristics" to characteristics, "packetsByHeader" to headers.mapKeys { "${it.key}" },
        "lastHexByHeader" to samples.mapKeys { "${it.key}" },
        "seconds" to firstMs?.let { first -> lastMs?.let { (it - first) / 1000 } },
        "values" to values.mapValues { it.value.report() })
}

internal fun summarizeTrackLogLines(lines: Sequence<String>, fileName: String, sizeBytes: Long, index: Int, fileCount: Int): Map<String, Any?> {
    val eventCounts = LinkedHashMap<String, Int>()
    val sourceCounts = LinkedHashMap<String, Int>()
    val sourceAccSum = LinkedHashMap<String, Double>()
    val sourceAccCount = LinkedHashMap<String, Int>()
    val sourceStatuses = mutableListOf<Map<String, Any?>>()
    val filterReasons = LinkedHashMap<String, Int>()
    var filterAccepted = 0
    var filterRejected = 0
    var splinePasses = 0
    var splinePointsUpdated = 0
    val sensorCounts = LinkedHashMap<String, Int>()
    var linAccMax: Double? = null
    var accDevMax: Double? = null
    var gyroMax: Double? = null
    var baroMin: Double? = null
    var baroMax: Double? = null
    var gnssMinSv: Int? = null
    var gnssMaxSv: Int? = null
    var gnssMinUsed: Int? = null
    var gnssMaxUsed: Int? = null
    var blePackets = 0
    var bleConnections = 0
    var bleStale = 0
    val bleRoles = LinkedHashSet<String>()
    var lineCount = 0
    var parseErrors = 0
    val stryd = StrydSummary()
    var trackSourceSwitches = 0
    var imuStart: Map<String, Any?>? = null
    var firstTsMs: Long? = null
    var sessionMeta: Map<String, Any?>? = null
    val recentFilter = ArrayDeque<Map<String, Any?>>(12)

    for (line in lines) {
        lineCount++
        val obj = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
        if (obj == null) {
            parseErrors++
            continue
        }
        val tsMs = obj.get("tsMs")?.asLong
        if (firstTsMs == null && tsMs != null) firstTsMs = tsMs
        val type = obj.get("type")?.asString ?: "unknown"
        eventCounts[type] = (eventCounts[type] ?: 0) + 1

        when (type) {
            "session_start", "session_resume" -> {
                val hw = obj.getAsJsonObject("hardwareSensors")?.entrySet()?.associate { (k, v) ->
                    k to !v.isJsonNull
                }
                sessionMeta = mapOf(
                    "event" to type,
                    "sport" to obj.get("sport")?.asString,
                    "gpsPollMs" to obj.get("gpsPollMs")?.asLong,
                    "gmsAvailable" to obj.get("gmsAvailable")?.asBoolean,
                    "allProviders" to obj.getAsJsonArray("allProviders")?.map { it.asString },
                    "enabledProviders" to obj.getAsJsonArray("enabledProviders")?.map { it.asString },
                    "hardwareSensors" to hw
                )
            }
            "gps_source_status" -> {
                sourceStatuses.add(
                    mapOf(
                        "source" to obj.get("source")?.asString,
                        "provider" to obj.get("provider")?.asString,
                        "isPrimary" to obj.get("isPrimary")?.asBoolean,
                        "status" to obj.get("status")?.asString,
                        "detail" to obj.get("detail")?.asString
                    )
                )
            }
            "loc" -> {
                val src = obj.get("source")?.asString ?: "unknown"
                sourceCounts[src] = (sourceCounts[src] ?: 0) + 1
                obj.get("accM")?.takeIf { !it.isJsonNull }?.asDouble?.let { acc ->
                    sourceAccSum[src] = (sourceAccSum[src] ?: 0.0) + acc
                    sourceAccCount[src] = (sourceAccCount[src] ?: 0) + 1
                }
            }
            "filter" -> {
                val decision = obj.get("decision")?.asString ?: ""
                val reason = obj.get("reason")?.asString ?: "unknown"
                if (decision.startsWith("ACCEPTED")) filterAccepted++ else filterRejected++
                filterReasons[reason] = (filterReasons[reason] ?: 0) + 1
                obj.get("splineCount")?.takeIf { !it.isJsonNull }?.asInt?.let { sc ->
                    if (sc > 0) {
                        splinePasses++
                        splinePointsUpdated += sc
                    }
                }
                val calc = obj.getAsJsonObject("calc")
                val sample = obj.getAsJsonObject("sample")
                if (recentFilter.size >= 10) recentFilter.removeFirst()
                recentFilter.addLast(
                    mapOf(
                        "relMs" to if (tsMs != null && firstTsMs != null) tsMs - firstTsMs else null,
                        "decision" to decision,
                        "reason" to reason,
                        "accM" to sample?.get("accM")?.takeIf { !it.isJsonNull }?.asDouble,
                        "gpsSpeedMps" to sample?.get("gpsSpeedMps")?.takeIf { !it.isJsonNull }?.asDouble,
                        "accelMoving" to obj.get("accelMoving")?.takeIf { !it.isJsonNull }?.asBoolean,
                        "rawDeltaM" to calc?.get("rawDeltaM")?.takeIf { !it.isJsonNull }?.asDouble,
                        "rawGeoSpeed" to calc?.get("rawGeoSpeed")?.takeIf { !it.isJsonNull }?.asDouble,
                        "gpsDeltaM" to calc?.get("gpsDeltaM")?.takeIf { !it.isJsonNull }?.asDouble,
                        "movingStreak" to calc?.get("movingStreak")?.takeIf { !it.isJsonNull }?.asInt
                    )
                )
            }
            "sensor" -> {
                val kind = obj.get("kind")?.asString ?: "unknown"
                sensorCounts[kind] = (sensorCounts[kind] ?: 0) + 1
                when (kind) {
                    "lin_acc" -> {
                        val m = obj.get("maxMagSinceLast")?.takeIf { !it.isJsonNull }?.asDouble
                            ?: obj.get("mag")?.takeIf { !it.isJsonNull }?.asDouble
                        if (m != null && (linAccMax == null || m > linAccMax)) linAccMax = m
                    }
                    "acc" -> {
                        val d = obj.get("maxDevSinceLast")?.takeIf { !it.isJsonNull }?.asDouble
                            ?: obj.get("devFromG")?.takeIf { !it.isJsonNull }?.asDouble
                        if (d != null && (accDevMax == null || d > accDevMax)) accDevMax = d
                    }
                    "gyro" -> {
                        val m = obj.get("maxMagSinceLast")?.takeIf { !it.isJsonNull }?.asDouble
                            ?: obj.get("mag")?.takeIf { !it.isJsonNull }?.asDouble
                        if (m != null && (gyroMax == null || m > gyroMax)) gyroMax = m
                    }
                    "baro" -> {
                        val p = obj.get("hpa")?.takeIf { !it.isJsonNull }?.asDouble
                        if (p != null) {
                            if (baroMin == null || p < baroMin) baroMin = p
                            if (baroMax == null || p > baroMax) baroMax = p
                        }
                    }
                }
            }
            "gnss" -> {
                val sv = obj.get("svCount")?.takeIf { !it.isJsonNull }?.asInt
                val used = obj.get("usedInFix")?.takeIf { !it.isJsonNull }?.asInt
                if (sv != null) {
                    if (gnssMinSv == null || sv < gnssMinSv) gnssMinSv = sv
                    if (gnssMaxSv == null || sv > gnssMaxSv) gnssMaxSv = sv
                }
                if (used != null) {
                    if (gnssMinUsed == null || used < gnssMinUsed) gnssMinUsed = used
                    if (gnssMaxUsed == null || used > gnssMaxUsed) gnssMaxUsed = used
                }
            }
            "ble_pkt" -> {
                blePackets++
                obj.get("role")?.asString?.let { bleRoles.add(it) }
                if (obj.get("uuid")?.asString == STRYD_CHAR) stryd.packet(obj, tsMs)
            }
            "ble_conn" -> {
                bleConnections++
                obj.get("role")?.asString?.let { bleRoles.add(it) }
                if (obj.get("role")?.asString == SensorRole.STRYD.name) stryd.link(obj)
            }
            "ble_stale" -> bleStale++
            "track_source" -> trackSourceSwitches++
            "imu_start" -> imuStart = mapOf(
                "started" to obj.getAsJsonObject("sensors")?.entrySet()?.associate { (k, v) ->
                    k to (v.asJsonObject.get("started")?.asBoolean == true)
                },
                "available" to obj.getAsJsonArray("available")?.map { it.asString }
            )
        }
    }

    val gpsAvgAcc = sourceAccCount.mapValues { (src, cnt) ->
        if (cnt > 0) ((sourceAccSum[src] ?: 0.0) / cnt * 100.0).roundToInt() / 100.0 else null
    }

    return mapOf(
        "index" to index,
        "fileCount" to fileCount,
        "fileName" to fileName,
        "sizeBytes" to sizeBytes,
        "lineCount" to lineCount,
        "parseErrors" to parseErrors,
        "session" to sessionMeta,
        "imuStart" to imuStart,
        "eventCounts" to eventCounts,
        "gpsSources" to mapOf(
            "fixCounts" to sourceCounts,
            "avgAccuracyM" to gpsAvgAcc,
            "statuses" to sourceStatuses,
            "trackSourceSwitches" to trackSourceSwitches
        ),
        "filterSummary" to mapOf(
            "accepted" to filterAccepted,
            "rejected" to filterRejected,
            "reasons" to filterReasons,
            "splinePasses" to splinePasses,
            "splinePointsUpdated" to splinePointsUpdated
        ),
        "sensorSummary" to mapOf(
            "counts" to sensorCounts,
            "linAccMax" to linAccMax,
            "accDevMax" to accDevMax,
            "gyroMax" to gyroMax,
            "baroMinHpa" to baroMin,
            "baroMaxHpa" to baroMax
        ),
        "gnssSummary" to mapOf(
            "minSvCount" to gnssMinSv,
            "maxSvCount" to gnssMaxSv,
            "minUsedInFix" to gnssMinUsed,
            "maxUsedInFix" to gnssMaxUsed
        ),
        "bleSummary" to mapOf(
            "packets" to blePackets,
            "connections" to bleConnections,
            "staleEvents" to bleStale,
            "roles" to bleRoles.toList()
        ),
        "stryd" to stryd.report(),
        "recentDecisions" to recentFilter.toList()
    )
}

internal fun recordLogProbe(context: Context, offset: Int): Map<String, Any?> {
    RecorderDiagnostics.imuLog?.flush()
    RecorderDiagnostics.log?.requestFlush()
    val files = FitStorage.listLogFiles(context, limit = (offset + 1).coerceAtLeast(10))
    val ref = files.getOrNull(offset) ?: throw BadProbe("offset")
    val summary = FitStorage.useLogLines(context, ref) { lines ->
        summarizeTrackLogLines(
            lines = lines,
            fileName = ref.displayName,
            sizeBytes = ref.sizeBytes,
            index = offset,
            fileCount = files.size
        )
    }
    val imu = FitStorage.findImuForLog(context, ref.displayName)?.let {
        mapOf("fileName" to it.displayName, "sizeBytes" to it.sizeBytes) + imuReport { FitStorage.openStream(context, it) }
    }
    return summary + ("imu" to imu)
}

private fun imuReport(open: () -> InputStream): Map<String, Any?> = try {
    open().buffered(1 shl 16).use(::summarizeImuLog)
} catch (e: Exception) {
    mapOf("error" to (e.message ?: e.javaClass.simpleName))
}

/** Runs the sensor logger of a recording for a few seconds into a temporary file and reads the file back. */
internal suspend fun imuCheckProbe(context: Context): Map<String, Any?> {
    val file = File.createTempFile("imu_check", FitStorage.IMU_EXT, context.cacheDir)
    try {
        val raf = RandomAccessFile(file, "rw")
        val log = ImuLog(FitFileHandle(FitFileRef(file.name, null, file, 0L, 0L), raf.channel, raf))
        val logger = ImuLogger(context) { log }
        val started = logger.start()
        try {
            delay(IMU_CHECK_MS)
        } finally {
            logger.stop()
            log.close()
        }
        return mapOf(
            "registered" to started["sensors"],
            "samples" to log.samples,
            "sizeBytes" to file.length(),
            "mbPerHour" to (file.length() * (3_600_000.0 / IMU_CHECK_MS) / 1e6).roundToInt(),
            "writeError" to log.lastError,
            "imu" to imuReport { file.inputStream() }
        )
    } finally {
        file.delete()
    }
}

private const val IMU_CHECK_MS = 5_000L

private class FixPoint(val timestampMs: Long, val lat: Double, val lon: Double)

/** Distance from each point to the fused feed at the same moment (linear interpolation, gaps up to 3 s). */
private fun deviationFromFused(points: List<FixPoint>, fused: List<FixPoint>): Map<String, Any?>? {
    if (fused.size < 2) return null
    val deviations = points.mapNotNull { p ->
        var hi = fused.binarySearchBy(p.timestampMs) { it.timestampMs }
        if (hi >= 0) return@mapNotNull GeoMath.distanceMeters(p.lat, p.lon, fused[hi].lat, fused[hi].lon)
        hi = -hi - 1
        if (hi <= 0 || hi >= fused.size) return@mapNotNull null
        val a = fused[hi - 1]
        val b = fused[hi]
        if (b.timestampMs - a.timestampMs > 3_000L) return@mapNotNull null
        val f = (p.timestampMs - a.timestampMs).toDouble() / (b.timestampMs - a.timestampMs)
        GeoMath.distanceMeters(p.lat, p.lon, a.lat + f * (b.lat - a.lat), a.lon + f * (b.lon - a.lon))
    }.sorted()
    if (deviations.isEmpty()) return null
    fun pick(q: Double) = (deviations[((deviations.size - 1) * q).roundToInt()] * 10.0).roundToInt() / 10.0
    return mapOf("points" to deviations.size, "p50" to pick(0.5), "p90" to pick(0.9), "max" to pick(1.0))
}

private fun ascentMeters(altitudes: List<Double?>): Int =
    ClimbCounter().also { climb -> altitudes.forEach(climb::add) }.ascentMeters.roundToInt()

private fun JsonObject?.num(key: String): Double? = this?.get(key)?.takeIf { !it.isJsonNull }?.asDouble

/**
 * Replays a raw track log through the [RecordingPipeline] of the recording service: source choice, sea-level
 * altitude and the track filter, in the same order and with the same inputs.
 * [mode] is `auto` (the service's source choice), `gps` or `fused`. Accelerometer state and footpod speed
 * come from the logged filter rows. Returns counters and deviations from the fused feed, never coordinates.
 */
internal fun replayTrackLog(lines: Sequence<String>, mode: String): Map<String, Any?> = replayLog(lines, mode).summary

// A recording-phase fix of the log with the accuracy of its Doppler speed and bearing, for the smoother.
internal class LoggedFix(val fix: LocationFix, val speedAccMps: Double?, val bearingAccDeg: Double?)

internal class LogReplay(val summary: Map<String, Any?>, val records: List<dev.stride.reader.record.FitRecord>, val fixes: List<LoggedFix>,
                         val sport: WorkoutSport)

internal fun replayLog(lines: Sequence<String>, mode: String): LogReplay {
    val logged = mutableListOf<LoggedFix>()
    var sport = WorkoutSport.RUN
    var pollMs = 1_000L
    var sdkInt = 0
    // Filter rows arrive after their location, sometimes after several more fixes.
    data class Sample(val gps: dev.stride.reader.record.GpsSample, val sport: WorkoutSport, val poll: Long)
    data class Inputs(val sensors: SensorSnapshot, val moving: Boolean?, val altitude: Double?)
    val samples = mutableListOf<Sample>()
    val inputs = mutableMapOf<Pair<String, Long>, Inputs>()
    var stoppedTimerMs: Long? = null
    var originalDistance: Double? = null
    val original = mutableListOf<FixPoint>()
    val originalAltitudes = mutableListOf<Double?>()
    val fused = mutableListOf<FixPoint>()
    // Created at the first fix, when the log has told which Android version recorded it.
    var pipeline: RecordingPipeline? = null
    val fixCounts = LinkedHashMap<String, Int>()
    val takenCounts = LinkedHashMap<String, Int>()
    val reasons = LinkedHashMap<String, Int>()
    var switches = 0
    var splinePoints = 0
    var parseErrors = 0
    var wheelM = 0.0
    var wheelFixes = 0
    var wheelAnchors = 0

    for (line in lines) {
        if (line.contains("\"type\":\"sensor\"") || line.contains("\"type\":\"ble_pkt\"")) continue
        val obj = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
        if (obj == null) {
            parseErrors++
            continue
        }
        when (obj.get("type")?.asString) {
            "session_start", "session_resume" -> {
                obj.get("sport")?.asString?.let { s -> WorkoutSport.entries.find { it.name == s } }?.let { sport = it }
                obj.num("gpsPollMs")?.let { pollMs = it.toLong() }
                obj.num("sdkInt")?.let { sdkInt = it.toInt() }
                stoppedTimerMs = null
            }
            "lifecycle" -> when (obj.field("event")) {
                "stop" -> stoppedTimerMs = obj.num("elapsedMs")?.toLong()
                "resume" -> stoppedTimerMs = null
                "reload_settings" -> obj.num("gpsPollMs")?.let { pollMs = it.toLong() }
            }
            "filter" -> {
                val sample = obj.obj("sample")
                val sensors = obj.obj("sensors")
                val source = sample.field("source")
                val time = sample.num("tsMs")?.toLong()
                if (time != null && source != null) {
                    val wheelDelta = sensors.num("bikeDistDeltaM")
                    // Logs before 2026-12-22 have no such field: the counter is taken as new at its first meters.
                    val anchored = sensors.flag("wheelAnchored") ?: (wheelDelta != null && wheelFixes == 0)
                    if (wheelDelta != null) {
                        wheelFixes++
                        wheelM += wheelDelta
                    }
                    if (anchored) wheelAnchors++
                    inputs[source to time] = Inputs(SensorSnapshot(
                        bikeSpeedMps = sensors.num("bikeSpeedMps"),
                        bikeDistanceDeltaM = wheelDelta,
                        runSpeedMps = sensors.num("runSpeedMps"),
                        wheelAnchored = anchored,
                        wheelResumed = sensors.flag("wheelResumed") ?: false
                    ), obj.flag("accelMoving"), sample.num("altM"))
                }
                obj.getAsJsonObject("calc").num("totalDistM")?.let { originalDistance = it }
                val record = obj.getAsJsonObject("record")
                val lat = record.num("lat")
                val lon = record.num("lon")
                val ts = obj.getAsJsonObject("sample").num("tsMs")
                if (lat != null && lon != null && ts != null) {
                    original.add(FixPoint(ts.toLong(), lat, lon))
                    originalAltitudes.add(record.num("altM"))
                }
            }
            "loc" -> {
                val source = obj.get("source")?.asString ?: continue
                val fix = LocationFix(
                    source = source,
                    lat = obj.num("lat") ?: continue,
                    lon = obj.num("lon") ?: continue,
                    accuracyMeters = obj.num("accM")?.toFloat() ?: LocationFix.UNKNOWN_ACCURACY,
                    wallMs = obj.num("tsMs")?.toLong() ?: continue,
                    monoMs = obj.num("monoMs")?.toLong() ?: continue,
                    ageMs = LocationFix.clampAge(obj.num("locMonoAgeMs")?.toLong()),
                    altitudeMeters = obj.num("altM"),
                    mslAltitudeMeters = obj.num("mslAltM"),
                    speedMps = obj.num("speedMps"),
                    bearingDeg = obj.num("bearingDeg")?.toFloat()
                )
                val replay = pipeline ?: RecordingPipeline(RecordingPipeline.mslSupported(sdkInt)).also { pipeline = it }
                // The service chooses the source before it looks at the phase, so paused fixes move the selector too.
                val force: ((String) -> Boolean)? = when (mode) {
                    "gps" -> { s -> s == TrackLogWriter.SOURCE_GPS }
                    "fused" -> TrackSourceSelector::isFused
                    else -> null
                }
                if (obj.get("phase")?.asString != RecordingPhase.RECORDING.name) {
                    replay.select(fix, force)
                    continue
                }
                fixCounts[source] = (fixCounts[source] ?: 0) + 1
                logged.add(LoggedFix(fix, obj.num("speedAccMps"), obj.num("bearingAccDeg")))
                if (TrackSourceSelector.isFused(source)) fused.add(FixPoint(fix.fixWallMs, fix.lat, fix.lon))
                val decision = replay.select(fix, force)
                if (force == null && decision.previous != null && decision.switched(source)) switches++
                if (!decision.taken) continue
                takenCounts[source] = (takenCounts[source] ?: 0) + 1
                samples += Sample(replay.sample(fix), sport, pollMs)
            }
        }
    }

    val replay = pipeline ?: RecordingPipeline(RecordingPipeline.mslSupported(sdkInt))
    val fromLocations = ClimbCounter()
    var matchedInputs = 0
    var loggedAltitudeInputs = 0
    for ((gps, kind, poll) in samples) {
        // loc subtracts two truncated millisecond clocks. The service truncates their difference,
        // so the filter timestamp can be one millisecond later for the same fix.
        val exact = inputs.remove(gps.source to gps.timestampMs)
        val input = exact ?: inputs.remove(gps.source to gps.timestampMs + 1L)
        if (input != null) matchedInputs++
        // Android can resolve MSL asynchronously with its offline model. Replay its input to the
        // filter, retaining an independent ascent computed only from location fixes for comparison.
        val altitude = input?.altitude?.also { loggedAltitudeInputs++ } ?: gps.altitudeMeters
        val sample = gps.copy(timestampMs = if (exact == null && input != null) gps.timestampMs + 1L else gps.timestampMs,
            altitudeMeters = altitude)
        val trace = replay.offer(sample, kind, input?.sensors ?: SensorSnapshot(), input?.moving, poll)
        if (trace.accepted != null) fromLocations.add(gps.altitudeMeters)
        reasons[trace.reason] = (reasons[trace.reason] ?: 0) + 1
        splinePoints += trace.splineAdjustments.size
    }
    val filter = replay.filter
    val seaLevel = pipeline?.seaLevel
    val replayed = filter.currentPoints()
    val fusedSorted = fused.sortedBy { it.timestampMs }
    val summary = mapOf(
        "mode" to mode,
        "sport" to sport.name,
        "parseErrors" to parseErrors,
        "fixCounts" to fixCounts,
        "takenCounts" to takenCounts,
        "sourceSwitches" to switches,
        "reasons" to reasons,
        "splinePointsUpdated" to splinePoints,
        "records" to replayed.size,
        "distanceM" to filter.totalDistanceMeters().roundToInt(),
        "wheel" to mapOf("distanceM" to wheelM.roundToInt(), "fixes" to wheelFixes, "anchors" to wheelAnchors),
        "timerSeconds" to (stoppedTimerMs ?: recordsTimerMs(replayed)) / 1000L,
        "timerSource" to if (stoppedTimerMs == null) "estimated" else "stop",
        "ascentM" to ascentMeters(replayed.map { it.altitudeMeters }),
        "ascentFromLocationsM" to fromLocations.ascentMeters.roundToInt(),
        "matchedInputs" to matchedInputs,
        "loggedAltitudeInputs" to loggedAltitudeInputs,
        "altitudeRecords" to replayed.count { it.altitudeMeters != null },
        "geoidSeparationM" to seaLevel?.geoidSeparationM?.roundToInt(),
        "deviationFromFusedM" to deviationFromFused(replayed.map { FixPoint(it.timestampMs, it.lat, it.lon) }, fusedSorted),
        "original" to mapOf(
            "records" to original.size,
            "distanceM" to originalDistance?.roundToInt(),
            "ascentM" to ascentMeters(originalAltitudes),
            "deviationFromFusedM" to deviationFromFused(original, fusedSorted)
        )
    )
    return LogReplay(summary, replayed, logged, sport)
}

internal fun recordReplayProbe(context: Context, offset: Int, source: String?): Map<String, Any?> {
    val mode = source ?: "auto"
    if (mode !in setOf("auto", "gps", "fused")) throw BadProbe("source")
    RecorderDiagnostics.log?.requestFlush()
    val files = FitStorage.listLogFiles(context, limit = (offset + 1).coerceAtLeast(10))
    val ref = files.getOrNull(offset) ?: throw BadProbe("offset")
    val result = FitStorage.useLogLines(context, ref) { replayTrackLog(it, mode) }
    return mapOf("index" to offset, "fileName" to ref.displayName) + result
}

private const val PROBE_RUN = "probe_recording"

/**
 * A real recording from the shell, to check what happens when its process is killed. Only a recording started here
 * can be stopped or discarded here, and discard deletes only its own files.
 */
internal suspend fun recordRunProbe(context: Context, action: String?, lane: StadiumLane? = null): Map<String, Any?> {
    val prefs = context.getSharedPreferences(PROBE_RUN, Context.MODE_PRIVATE)
    val phase = TrackRecorder.state.value.phase
    val own = prefs.getString("name", null)
    val marker = RecordingMarker.of(context)
    suspend fun awaitPhase(idle: Boolean) = withTimeoutOrNull(15_000) {
        TrackRecorder.state.first { (it.phase == RecordingPhase.IDLE) == idle }
    }
    fun isOwn(name: String) = own != null && name.startsWith(own.removeSuffix(".fit"))
    val active = marker.read()
    val ownActive = active != null && isOwn(active.file.name)
    when (action) {
        null -> Unit
        "start", "run", "indoor" -> {
            if (phase != RecordingPhase.IDLE || active != null) throw BadProbe("recording")
            if (own != null) throw BadProbe("discard_first")
            withContext(Dispatchers.Main) { TrackRecorder.start(context,
                if (lane != null || action == "run") WorkoutSport.RUN else WorkoutSport.WALK, gps = action != "indoor", lane = lane) }
            awaitPhase(idle = false)
            val name = TrackRecorder.state.value.currentFile?.displayName ?: throw BadProbe("not_started")
            prefs.edit().putString("name", name).commit()
        }
        "pause", "resume", "stop", "last", "lane" -> {
            if (!ownActive) throw BadProbe("not_own_recording")
            withContext(Dispatchers.Main) {
                when (action) {
                    "pause" -> TrackRecorder.pause(context)
                    "resume" -> TrackRecorder.resume(context)
                    "last" -> TrackRecorder.resumeLast(context)
                    "lane" -> TrackRecorder.setStadium(context, lane ?: throw BadProbe("lane"))
                    else -> TrackRecorder.stop(context)
                }
            }
            if (action == "stop") awaitPhase(idle = true) else delay(1500)
        }
        "resumefile" -> {
            if (own == null) throw BadProbe("start_first")
            if (phase != RecordingPhase.IDLE || active != null) throw BadProbe("recording")
            val ref = FitStorage.listFiles(context).firstOrNull { isOwn(it.displayName) } ?: throw BadProbe("no_own_file")
            withContext(Dispatchers.Main) { TrackRecorder.resumeFile(context, ref) }
            awaitPhase(idle = false)
        }
        "discard" -> {
            if (own == null) throw BadProbe("nothing_to_discard")
            if (phase != RecordingPhase.IDLE) throw BadProbe("stop_first")
            if (ownActive) marker.clear()
            val files = FitStorage.listFiles(context) + FitStorage.listLogFiles(context) +
                listOfNotNull(FitStorage.findLogForFit(context, own)?.let { FitStorage.findImuForLog(context, it.displayName) })
            for (ref in files) if (isOwn(ref.displayName)) {
                ref.file?.delete() ?: ref.uri?.let { context.contentResolver.delete(it, null, null) }
            }
            context.getSystemService(NotificationManager::class.java)?.cancel(RecordingNotification.ASK_ID)
            prefs.edit().clear().commit()
            TrackRecorder.refreshLastFile(context)
        }
        else -> throw BadProbe("source")
    }
    val left = FitStorage.listFiles(context).filter { isOwn(it.displayName) }.map { it.displayName }
    // Only while the recording is not finished.
    val trace = own?.let { FitStorage.findWalkTrace(context, it) }
        ?.let { ref -> FitStorage.openStream(context, ref).use { WalkTrace.counts(it) } }
    return mapOf("ownFiles" to if (action == "discard") emptyList() else left, "pid" to android.os.Process.myPid(), "trace" to trace) +
        recordProbe(context).filterKeys { it in setOf("phase", "gps", "mode", "autoLap", "stadium", "primaryGpsSource", "latestFile", "active", "continueNotification", "serviceRunning",
            "notificationActive", "notificationIcon", "livePoints", "elapsedMs", "distanceMeters", "hasRecordingError", "fitTimerMs", "fitTimerEvents", "trackSource") }
}
