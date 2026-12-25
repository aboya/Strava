package dev.stride.reader

import android.content.Context
import dev.stride.reader.record.FitCopies
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.FitSummary
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.record.lapAreas
import dev.stride.reader.record.lapPath
import dev.stride.reader.record.profile
import java.io.File
import kotlin.math.roundToInt

// The zoom to a lap with a panel of twelve rows on a map of 412 x 780 dp, as the screen counts it.
private fun lapZoom(path: List<Pair<Double, Double>>, open: Boolean): Map<String, Any>? {
    if (path.size < 2) return null
    val points = path.map { (lat, lon) -> geoPoint(lat, lon) }
    val areas = lapAreas(open, 194.0, 402.0, 80.0)
    val camera = Route(listOf(points)).fitBeside(412.0, 780.0, areas)
    val xs = points.map { (it.x - camera.x) * camera.scale + 206 }
    val ys = points.map { (it.y - camera.y) * camera.scale + 390 }
    val area = areas.indexOfFirst {
        xs.min() >= it.left - 1 && xs.max() <= 413 - it.right && ys.min() >= it.top - 1 && ys.max() <= 781 - it.bottom
    }
    return mapOf("zoom" to (camera.zoom * 100).roundToInt() / 100.0, "area" to area,
        "widthDp" to (xs.max() - xs.min()).roundToInt(), "heightDp" to (ys.max() - ys.min()).roundToInt())
}

// The charts of the screen: how many points each has and its range.
private fun FitSummary.chartReport(): Map<String, Any?>? = profile()?.let { profile ->
    fun series(points: List<Point>) = if (points.size < 2) null else mapOf("points" to points.size,
        "min" to points.minOf { it.value }, "max" to points.maxOf { it.value }, "endM" to points.last().meters.roundToInt())
    mapOf("distanceM" to profile.distance.roundToInt(), "movingS" to profile.moving.roundToInt(),
        "power" to series(profile.power), "heart" to series(profile.heart), "pace" to series(profile.pace),
        "height" to series(profile.altitude))
}

private fun FitSummary.lapReport() = mapOf(
    "timerMs" to timerMs,
    "lapsTimerMs" to laps.sumOf { it.timerMs },
    "distanceM" to totalDistanceMeters.roundToInt(),
    "laps" to laps.map { lap ->
        val path = lapPath(records, lap)
        mapOf("timerMs" to lap.timerMs, "meters" to lap.meters, "heartRate" to lap.heartRate,
            "elapsedMs" to lap.endMs - lap.startMs, "pathPoints" to path.size,
            "pathM" to path.zipWithNext { a, b -> GeoMath.distanceMeters(a.first, a.second, b.first, b.second) }.sum().roundToInt(),
            "zoomOpen" to lapZoom(path, true), "zoomClosed" to lapZoom(path, false))
    }
)

/** The laps of a recorded file, and those the writer would cut now. With [send] the file gets them; its points stay. */
internal suspend fun trackLapsProbe(context: Context, offset: Int, send: Boolean): Map<String, Any?> {
    val ref = FitStorage.listFiles(context, limit = offset + 1).getOrNull(offset) ?: throw BadProbe("offset")
    val summary = FitStorage.openForAppend(context, ref).use { FitReader.read(it.channel, ref.displayName) }
    summary.requireReadable()
    if (summary.records.isEmpty()) throw BadProbe("no_records")
    fun recut(copies: FitCopies, target: FitFileRef) = copies.finish(target,
        summary.timerEvents.lastOrNull()?.timeMs ?: summary.records.last().timestampMs, summary.timerMs,
        smoothFrom = 0, expectedCount = summary.records.size) {}
    if (send) {
        if (!summary.wasFinalized || TrackRecorder.uses(context, ref)) throw BadProbe("not_finalized")
        val written = recut(FitCopies(context), ref)
        return mapOf("fileName" to ref.displayName, "written" to true, "crcValid" to written.crcValid,
            "samePoints" to (written.records.map { it.copy(fileOffset = 0) } == summary.records.map { it.copy(fileOffset = 0) }),
            "file" to written.lapReport())
    }
    val copy = File.createTempFile("laps", ".fit", context.cacheDir)
    val recut = try {
        FitStorage.openStream(context, ref).use { input -> copy.outputStream().use { input.copyTo(it) } }
        recut(FitCopies(), FitFileRef(copy.name, null, copy, copy.length(), ref.modifiedMs))
    } finally {
        copy.delete()
    }
    return mapOf("fileName" to ref.displayName, "sport" to summary.sport.name, "finalized" to summary.wasFinalized,
        "charts" to summary.chartReport(), "file" to summary.lapReport(), "recut" to recut.lapReport())
}
