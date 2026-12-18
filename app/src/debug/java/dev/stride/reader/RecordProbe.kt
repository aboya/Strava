package dev.stride.reader

import android.app.NotificationManager
import android.content.Context
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.SensorStore
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.record.TrackRecorderService
import dev.stride.reader.record.TrackUploadParser
import kotlin.math.roundToInt

internal fun recordProbe(context: Context): Map<String, Any?> {
    val state = TrackRecorder.state.value
    val sensorStore = SensorStore(context)
    val files = FitStorage.listFiles(context, limit = 10)
    val latestSummary = files.firstOrNull()?.let { ref ->
        runCatching {
            FitStorage.openForAppend(context, ref).use { handle ->
                FitReader.read(handle.channel)
            }
        }.getOrNull()
    }
    val configuredSensors = sensorStore.all().map { it.role.name }
    val notificationActive = context.getSystemService(NotificationManager::class.java)
        ?.activeNotifications
        ?.any { it.id == TrackRecorderService.NOTIF_ID } == true
    val recs = latestSummary?.records.orEmpty()
    val hrs = recs.mapNotNull { it.heartRate }
    val intervalsSec = recs.zipWithNext { a, b -> (b.timestampMs - a.timestampMs).coerceAtLeast(0L) / 1000.0 }
    return mapOf(
        "phase" to state.phase.name,
        "sport" to state.sport.name,
        "gpsPollSeconds" to sensorStore.gpsPollSeconds(),
        "serviceRunning" to TrackRecorder.serviceRunning,
        "notificationActive" to notificationActive,
        "notificationText" to TrackRecorder.lastNotificationSummary,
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
        "latestFile" to files.firstOrNull()?.let { ref ->
            mapOf(
                "name" to ref.displayName,
                "sizeBytes" to ref.sizeBytes,
                "crcValid" to latestSummary?.crcValid,
                "wasFinalized" to latestSummary?.wasFinalized,
                "sport" to latestSummary?.sport?.name,
                "records" to recs.size,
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
                "hasTemperature" to recs.any { it.temperatureC != null }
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
    val bytes = FitStorage.readBytes(context, ref)
    return if (!send) {
        val csrf = ActivityApi.fetchUploadCsrf()
        val body = TrackUploadParser.buildUploadBody(csrf, ref.displayName, bytes)
        mapOf(
            "mode" to "draft",
            "index" to offset,
            "fileCount" to files.size,
            "fileSizeBytes" to bytes.size,
            "hasCsrf" to csrf.isNotBlank(),
            "multipartBytes" to body.contentLength()
        )
    } else {
        val result = ActivityApi.uploadFitTrack(ref.displayName, bytes)
        mapOf(
            "mode" to "send",
            "index" to offset,
            "fileSizeBytes" to bytes.size,
            "uploadId" to result.uploadId,
            "activityId" to result.activityId,
            "activityType" to result.activityType
        )
    }
}
