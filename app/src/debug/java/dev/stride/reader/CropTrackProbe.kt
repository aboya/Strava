package dev.stride.reader

import android.content.Context
import dev.stride.reader.record.FitCrop
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.FitSummary
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.workout.splitRoute
import androidx.compose.ui.geometry.Offset
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToInt

private fun FitSummary.cropReport() = mapOf(
    "records" to records.size,
    "distanceM" to totalDistanceMeters.roundToInt(),
    "timerMs" to timerMs,
    "ascentM" to totalAscentMeters.roundToInt(),
    "laps" to laps.size,
    "crcValid" to crcValid,
    "firstDistanceM" to (records.firstOrNull()?.distanceMeters ?: 0.0).roundToInt(),
    "lastDistanceM" to (records.lastOrNull()?.distanceMeters ?: 0.0).roundToInt()
)

// How far the line of the crop form passes from a point of the track, in pixels of a map 1080 x 780.
private fun FitSummary.drawnGapPx(keep: IntRange): Double? {
    val placed = records.map { if (it.hasPosition) geoPoint(it.lat, it.lon) else null }
    val known = placed.filterNotNull()
    if (known.size < 2) return null
    val left = known.minOf { it.x }
    val top = known.minOf { it.y }
    val scale = minOf(1080 / (known.maxOf { it.x } - left).coerceAtLeast(1e-12), 780 / (known.maxOf { it.y } - top).coerceAtLeast(1e-12))
    val points = placed.map { p -> p?.let { Offset(((it.x - left) * scale).toFloat(), ((it.y - top) * scale).toFloat()) } }
    val drawn = splitRoute(points, keep).let { it.kept + it.other }.flatten()
    val gap = points.filterNotNull().maxOf { p -> drawn.minOf { (it - p).getDistance() } }
    return (gap * 100).roundToInt() / 100.0
}

/**
 * Crops a finished track to its points [start]..[end], the way the crop screen does. Without [send] it writes the
 * cropped file to a throwaway copy and reports both tracks; with [send] it replaces the real file. Default range
 * drops a tenth from each end. Coordinates are not returned.
 */
internal suspend fun cropTrackProbe(context: Context, offset: Int, start: Int?, end: Int?, send: Boolean): Map<String, Any?> {
    val ref = FitStorage.listFiles(context, limit = offset + 1).getOrNull(offset) ?: throw BadProbe("offset")
    val summary = FitStorage.openForAppend(context, ref).use { FitReader.read(it.channel, ref.displayName) }
    summary.requireReadable()
    val n = summary.records.size
    if (n < 3) throw BadProbe("too_short")
    val s = (start ?: n / 10).coerceIn(0, n - 2)
    val e = (end ?: n - 1 - n / 10).coerceIn(s + 1, n - 1)
    val expectedDistM = (summary.records[e].distanceMeters - summary.records[s].distanceMeters).roundToInt()

    if (send) {
        if (!summary.wasFinalized || TrackRecorder.uses(context, ref)) throw BadProbe("not_finalized")
        val written = TrackRecorder.crop(context, ref, s, e)
        return mapOf("fileName" to ref.displayName, "sent" to true, "start" to s, "end" to e,
            "expectedDistanceM" to expectedDistM, "cropped" to written.cropReport())
    }

    val copy = File.createTempFile("crop", ".fit", context.cacheDir)
    try {
        val cropped = RandomAccessFile(copy, "rw").use { raf ->
            FitCrop.write(raf.channel, summary, s, e)
            FitReader.read(raf.channel)
        }
        cropped.requireReadable()
        return mapOf(
            "fileName" to ref.displayName, "sport" to summary.sport.name, "finalized" to summary.wasFinalized,
            "start" to s, "end" to e, "keptCount" to (e - s + 1), "expectedDistanceM" to expectedDistM,
            "drawnGapPx" to summary.drawnGapPx(s..e), "original" to summary.cropReport(), "cropped" to cropped.cropReport()
        )
    } finally {
        copy.delete()
    }
}
