package dev.stride.reader

import android.content.Context
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.SensorStore
import dev.stride.reader.record.TrackRecorder

internal fun recordProbe(context: Context): Map<String, Any?> {
    val state = TrackRecorder.state.value
    val files = FitStorage.listFiles(context, limit = 10)
    val latestSummary = files.firstOrNull()?.let { ref ->
        runCatching {
            FitStorage.openForAppend(context, ref).use { handle ->
                FitReader.read(handle.channel)
            }
        }.getOrNull()
    }
    val configuredSensors = SensorStore(context).all().map { it.role.name }
    return mapOf(
        "phase" to state.phase.name,
        "sport" to state.sport.name,
        "livePoints" to state.points.size,
        "distanceMeters" to state.distanceMeters,
        "elapsedMs" to state.elapsedMs,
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
                "records" to latestSummary?.records?.size,
                "totalDistanceMeters" to latestSummary?.totalDistanceMeters,
                "hasHeartRate" to (latestSummary?.records?.any { it.heartRate != null } == true),
                "hasCadence" to (latestSummary?.records?.any { it.cadence != null } == true),
                "hasPower" to (latestSummary?.records?.any { it.power != null } == true),
                "hasTemperature" to (latestSummary?.records?.any { it.temperatureC != null } == true)
            )
        }
    )
}
