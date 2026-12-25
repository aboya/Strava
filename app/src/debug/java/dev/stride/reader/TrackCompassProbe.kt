package dev.stride.reader

import android.content.Context
import dev.stride.reader.record.CourseFix
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.RecorderDiagnostics
import dev.stride.reader.record.SmoothedPoint
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackSourceSelector
import dev.stride.reader.record.applyCorrections
import dev.stride.reader.record.compassCorrections
import dev.stride.reader.record.rawPosition
import dev.stride.reader.record.readAttitude
import dev.stride.reader.record.readTurns
import dev.stride.reader.record.smoothRecords
import kotlin.math.roundToInt

/**
 * What [compassCorrections] would do to the track of log N: where, how far the points move and, against activity
 * [peer] (a watch recording of the same run), whether they get closer. Changes no file.
 */
internal suspend fun trackCompassProbe(context: Context, offset: Int, peer: String?): Map<String, Any?> {
    RecorderDiagnostics.log?.requestFlush()
    val ref = FitStorage.listLogFiles(context, limit = (offset + 1).coerceAtLeast(10)).getOrNull(offset) ?: throw BadProbe("offset")
    val imu = FitStorage.findImuForLog(context, ref.displayName) ?: throw BadProbe("no_imu")
    val replay = FitStorage.useLogLines(context, ref) { replayLog(it, "auto") }
    if (replay.records.isEmpty()) throw BadProbe("empty")
    if (replay.records.any { !it.hasPosition }) throw BadProbe("no_positions")
    val attitude = FitStorage.openStream(context, imu).buffered(1 shl 16).use(::readAttitude)
    val turns = FitStorage.openStream(context, imu).buffered(1 shl 16).use(::readTurns)
    val fused = replay.fixes.map { it.fix }.filter { TrackSourceSelector.isFused(it.source) }
        .map { CourseFix(it.fixWallMs, it.lat, it.lon, it.speedMps, it.bearingDeg?.toDouble()) }
    val accuracy = replay.fixes.map { it.fix }.filter { it.source == TrackLogWriter.SOURCE_GPS }
        .map { it.fixWallMs to it.accuracyMeters.toDouble() }
    val result = compassCorrections(fused, accuracy, attitude, replay.sport)

    val raw = replay.fixes.mapNotNull { rawPosition(it.fix) }
    fun points(records: List<FitRecord>) = records.map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
    val smoothed = smoothRecords(replay.records, replay.sport, raw, turns)
    val before = points(smoothed)
    val after = points(applyCorrections(smoothed, result.corrections))
    val startMs = before.first().timeMs
    val other = peer?.let { peerTrack(it).sortedBy { p -> p.timeMs } }
    if (other != null && other.size < 2) throw BadProbe("empty")
    fun length(points: List<SmoothedPoint>) =
        points.zipWithNext { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sum().roundToInt()
    fun pick(sorted: List<Double>, q: Double) =
        sorted.getOrNull(((sorted.size - 1) * q).roundToInt())?.let { (it * 10).roundToInt() / 10.0 }

    return mapOf(
        "index" to offset,
        "fileName" to ref.displayName,
        "sport" to replay.sport.name,
        "stretches" to result.stretches,
        "refusals" to result.refusals,
        "corrections" to result.corrections.map { c ->
            fun inside(points: List<SmoothedPoint>) = points.filter { it.timeMs in c.fromMs..c.toMs }
            val moved = inside(before).zip(inside(after)) { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sorted()
            fun cross(points: List<SmoothedPoint>) = other?.let { compareTracks(inside(points), it, startMs)["crossM"] }
            mapOf(
                "atS" to (c.fromMs - startMs) / 1000,
                "seconds" to (c.toMs - c.fromMs) / 1000,
                "movedM" to mapOf("p50" to pick(moved, .5), "max" to pick(moved, 1.0)),
                "crossBeforeM" to cross(before),
                "crossAfterM" to cross(after)
            )
        },
        "distanceM" to mapOf("before" to length(before), "after" to length(after)),
        "before" to other?.let { compareTracks(before, it, startMs) },
        "after" to other?.let { compareTracks(after, it, startMs) }
    )
}
