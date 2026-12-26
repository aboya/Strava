package dev.stride.reader

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import dev.stride.reader.record.CompassCorrection
import dev.stride.reader.record.CourseFix
import dev.stride.reader.record.FitCopies
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.RecorderDiagnostics
import dev.stride.reader.record.SmoothedPoint
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackSourceSelector
import dev.stride.reader.record.TrackObservation
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.applyCorrections
import dev.stride.reader.record.bendCorrections
import dev.stride.reader.record.compassCorrections
import dev.stride.reader.record.rawPosition
import dev.stride.reader.record.readAttitude
import dev.stride.reader.record.readGyroTurns
import dev.stride.reader.record.readTurns
import dev.stride.reader.record.smoothRecords
import kotlin.math.roundToInt

/**
 * What [compassCorrections] of a walk or [bendCorrections] of a run would do to the track of log N: where, how far the
 * points move and, against activity [peer] (a watch recording of the same run), whether they get closer. Changes no file
 * unless [source] is `send`: then the corrections of a run are written to its finished FIT file. With `copy` they go to
 * a duplicate of it, `…_fixed.fit`.
 */
internal suspend fun trackCompassProbe(context: Context, offset: Int, peer: String?, source: String?): Map<String, Any?> {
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
    val raw = replay.fixes.mapNotNull { rawPosition(it.fix) }
    val run = replay.sport == WorkoutSport.RUN
    val result = if (!run) compassCorrections(fused, accuracy, attitude, replay.sport)
        else bendCorrections(fused.map { TrackObservation(it.timeMs, it.lat, it.lon, 0.0) }, raw,
            FitStorage.openStream(context, imu).buffered(1 shl 16).use(::readGyroTurns))
    fun points(records: List<FitRecord>) = records.map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
    val smoothed = smoothRecords(replay.records, replay.sport, raw, turns)
    val before = points(smoothed)
    // The file keeps whole seconds, and the corrections of a run are made for them.
    val saved = if (run) smoothed.map { it.copy(timestampMs = it.timestampMs / 1000 * 1000) } else smoothed
    val after = applyCorrections(saved, result.corrections).zip(before) { r, b -> SmoothedPoint(b.timeMs, r.lat, r.lon) }
    val written = if (source in setOf("send", "copy")) writeCorrections(context, ref.displayName, result.corrections, copy = source == "copy") else null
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
        "written" to written,
        "distanceM" to mapOf("before" to length(before), "after" to length(after)),
        "before" to other?.let { compareTracks(before, it, startMs) },
        "after" to other?.let { compareTracks(after, it, startMs) }
    )
}

// Only positions and distances of the points inside the corrections change.
private fun writeCorrections(context: Context, logName: String, corrections: List<CompassCorrection>,
                             copy: Boolean): Map<String, Any?> {
    val original = FitStorage.listFiles(context, limit = 100).firstOrNull { FitStorage.findLogForFit(context, it.displayName)?.displayName == logName }
        ?: throw BadProbe("no_fit")
    val summary = FitStorage.openForAppend(context, original).use { FitReader.read(it.channel, original.displayName) }
    if (!summary.wasFinalized || summary.sport != WorkoutSport.RUN || corrections.isEmpty()) throw BadProbe("nothing_to_write")
    val ref = if (copy) duplicate(context, original) else original
    val check = FitCopies(context).finish(ref, summary.timerEvents.lastOrNull()?.timeMs ?: summary.records.last().timestampMs,
        summary.timerMs, smoothFrom = 0, expectedCount = summary.records.size) { it.correctPath(corrections) }
    val name = if (copy) rename(context, ref, original.displayName.removeSuffix(".fit") + "_fixed.fit") else ref.displayName
    return mapOf("fileName" to name, "records" to check.records.size, "crcValid" to check.crcValid,
        "distanceBeforeM" to summary.totalDistanceMeters.roundToInt(), "distanceAfterM" to check.totalDistanceMeters.roundToInt())
}

private fun duplicate(context: Context, original: FitFileRef): FitFileRef =
    FitStorage.createNew(context, WorkoutSport.RUN, System.currentTimeMillis()).use { to ->
        FitStorage.openStream(context, original).use { from ->
            val bytes = java.nio.ByteBuffer.wrap(from.readBytes())
            while (bytes.hasRemaining()) to.channel.write(bytes)
        }
        to.ref
    }

// A finished file has a new URI, it is found by its name. Returns the name the system gave.
private fun rename(context: Context, ref: FitFileRef, name: String): String {
    val uri = FitStorage.listFiles(context, limit = 100).first { it.displayName == ref.displayName }.uri ?: return ref.displayName
    val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name) }
    if (context.contentResolver.update(uri, values, null, null) != 1) throw BadProbe("rename")
    return name
}
