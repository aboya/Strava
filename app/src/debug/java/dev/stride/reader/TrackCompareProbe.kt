package dev.stride.reader

import android.content.Context
import com.google.gson.JsonParser
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.club.sorted
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.RecorderDiagnostics
import dev.stride.reader.record.SmoothedPoint
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackObservation
import dev.stride.reader.record.TrackSmoother
import dev.stride.reader.record.TrackSourceSelector
import dev.stride.reader.record.rawPosition
import dev.stride.reader.record.readTurns
import dev.stride.reader.record.smoothRecords
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal class PeerPoint(val timeMs: Long, val lat: Double, val lon: Double)

// Positions of another activity with their UTC times, e.g. the same run recorded by a watch.
internal suspend fun peerTrack(activity: String): List<PeerPoint> {
    val page = probeAccount.activities.details(Workout.ref(activity))
    val body = probeAccount.activities.streams(page.workout, page.streams, listOf("latlng", "time"))
    val times = streamTimes(body)
    val start = page.start ?: segmentStart(page.segments.mapNotNull { it.segment?.effort }, times)
        ?: probeAccount.activities.flybyStart(activity) ?: throw BadProbe("peer_start")
    val coords = JsonParser.parseString(body).asJsonObject.getAsJsonArray("latlng")
    return coords.mapIndexedNotNull { i, c ->
        val pair = c.takeIf { it.isJsonArray }?.asJsonArray?.takeIf { it.size() >= 2 } ?: return@mapIndexedNotNull null
        PeerPoint(start.toEpochMilli() + (times[i] * 1000).roundToLong(), pair[0].asDouble, pair[1].asDouble)
    }
}

private fun pick(sorted: List<Double>, q: Double) =
    if (sorted.isEmpty()) null else (sorted[((sorted.size - 1) * q).roundToInt()] * 10).roundToInt() / 10.0

// Total heading change along the path sampled every 5 m, per km: wiggles raise it, straight lines do not.
internal fun turning(path: List<Pair<Double, Double>>, step: Double = 5.0): Int {
    val samples = mutableListOf(path.firstOrNull() ?: return 0)
    var left = step
    for ((a, b) in path.zipWithNext()) {
        var ax = a.first; var ay = a.second
        var len = hypot(b.first - ax, b.second - ay)
        while (len >= left) {
            val f = left / len
            ax += (b.first - ax) * f; ay += (b.second - ay) * f
            samples.add(ax to ay)
            len -= left
            left = step
        }
        left -= len
    }
    val headings = samples.zipWithNext { a, b -> kotlin.math.atan2(b.first - a.first, b.second - a.second) * 180 / PI }
    val total = headings.zipWithNext { a, b -> kotlin.math.abs((b - a + 540) % 360 - 180) }.sum()
    val km = (samples.size - 1) * step / 1000
    return if (km > 0) (total / km).roundToInt() else 0
}

/**
 * How far a track runs from the peer track: `crossM` is the distance to the nearest peer segment within
 * 30 s (what the map shows), `sameTimeM` to the peer position at the same moment. Stretches longer than
 * 2 s further than 8 m are `excursions`, with seconds from [startMs]. Only metres and seconds, no positions.
 */
internal fun compareTracks(points: List<SmoothedPoint>, peer: List<PeerPoint>, startMs: Long): Map<String, Any?> {
    val lat0 = peer.first().lat
    val mx = 111_195.0 * cos(lat0 * PI / 180)
    fun x(lon: Double) = (lon - peer.first().lon) * mx
    fun y(lat: Double) = (lat - lat0) * 111_195.0
    val px = peer.map { x(it.lon) }
    val py = peer.map { y(it.lat) }
    val inside = points.filter { it.timeMs in peer.first().timeMs..peer.last().timeMs }
    val cross = mutableListOf<Double>()
    val same = mutableListOf<Double>()
    for (p in inside) {
        val qx = x(p.lon)
        val qy = y(p.lat)
        var lo = peer.binarySearchBy(p.timeMs - 30_000) { it.timeMs }.let { if (it < 0) -it - 1 else it }
        var best = Double.MAX_VALUE
        while (lo + 1 < peer.size && peer[lo].timeMs <= p.timeMs + 30_000) {
            val ax = px[lo]; val ay = py[lo]; val bx = px[lo + 1]; val by = py[lo + 1]
            val len2 = (bx - ax) * (bx - ax) + (by - ay) * (by - ay)
            val f = if (len2 == 0.0) 0.0 else (((qx - ax) * (bx - ax) + (qy - ay) * (by - ay)) / len2).coerceIn(0.0, 1.0)
            best = minOf(best, hypot(qx - ax - f * (bx - ax), qy - ay - f * (by - ay)))
            lo++
        }
        cross.add(best)
        val hi = peer.binarySearchBy(p.timeMs) { it.timeMs }.let { if (it < 0) -it - 1 else it }
        if (hi in 1 until peer.size && peer[hi].timeMs - peer[hi - 1].timeMs <= 3_000) {
            val f = (p.timeMs - peer[hi - 1].timeMs).toDouble() / (peer[hi].timeMs - peer[hi - 1].timeMs)
            same.add(hypot(qx - (px[hi - 1] + f * (px[hi] - px[hi - 1])), qy - (py[hi - 1] + f * (py[hi] - py[hi - 1]))))
        }
    }
    val excursions = mutableListOf<Map<String, Any>>()
    var from = -1
    for (i in 0..cross.size) {
        val far = i < cross.size && cross[i] > 8.0
        if (far && from < 0) from = i
        if (!far && from >= 0) {
            val seconds = (inside[i - 1].timeMs - inside[from].timeMs) / 1000
            if (seconds >= 2) excursions.add(mapOf("atS" to (inside[from].timeMs - startMs) / 1000, "seconds" to seconds,
                "maxM" to ((cross.subList(from, i).max() * 10).roundToInt() / 10.0)))
            from = -1
        }
    }
    val length = inside.zipWithNext { a, b -> hypot(x(b.lon) - x(a.lon), y(b.lat) - y(a.lat)) }.sum()
    val sortedCross = cross.sorted()
    val sortedSame = same.sorted()
    return mapOf(
        "points" to inside.size,
        "distanceM" to length.roundToInt(),
        "turnDegPerKm" to turning(inside.map { x(it.lon) to y(it.lat) }),
        "crossM" to mapOf("p50" to pick(sortedCross, .5), "p90" to pick(sortedCross, .9), "max" to pick(sortedCross, 1.0),
            "over5" to cross.count { it > 5 }, "over10" to cross.count { it > 10 }),
        "sameTimeM" to mapOf("p50" to pick(sortedSame, .5), "p90" to pick(sortedSame, .9)),
        "excursions" to excursions.sortedByDescending { it["maxM"] as Double }.take(12)
    )
}

// Logs before 2026-12-22 have no sensor file.
private fun logTurns(context: Context, logName: String) = FitStorage.findImuForLog(context, logName)?.let { imu ->
    FitStorage.openStream(context, imu).buffered(1 shl 16).use(::readTurns)
}

/**
 * The track of log N against activity [peer] (a watch recording of the same run): the recorded track and
 * smoothing variants over the same moments, each with [compareTracks].
 */
internal suspend fun trackCompareProbe(context: Context, offset: Int, peer: String): Map<String, Any?> {
    RecorderDiagnostics.log?.requestFlush()
    val files = FitStorage.listLogFiles(context, limit = (offset + 1).coerceAtLeast(10))
    val ref = files.getOrNull(offset) ?: throw BadProbe("offset")
    val replay = FitStorage.useLogLines(context, ref) { replayLog(it, "auto") }
    val other = peerTrack(peer).sortedBy { it.timeMs }
    if (other.size < 2 || replay.records.isEmpty()) throw BadProbe("empty")
    val records = replay.records
    val times = records.map { it.timestampMs }
    val startMs = times.first()
    val fused = replay.fixes.filter { TrackSourceSelector.isFused(it.fix.source) }
    val gps = replay.fixes.filter { it.fix.source == TrackLogWriter.SOURCE_GPS }

    fun fusedObs(sigma: Double) = fused.map { TrackObservation(it.fix.fixWallMs, it.fix.lat, it.fix.lon, sigma) }
    fun gpsObs(doppler: Boolean) = gps.map {
        val f = it.fix
        val speed = f.speedMps
        val sigma = if (doppler && speed != null && speed >= 1.0 && it.speedAccMps != null && it.bearingAccDeg != null)
            hypot(it.speedAccMps, speed * it.bearingAccDeg * PI / 180) else null
        TrackObservation(f.fixWallMs, f.lat, f.lon, f.accuracyMeters.toDouble().coerceAtLeast(2.0), speed,
            f.bearingDeg?.toDouble(), sigma)
    }
    fun smooth(obs: List<TrackObservation>, accel: Double) = TrackSmoother(accel).smooth(obs, times)

    fun records(sigma: Double) = records.map { TrackObservation(it.timestampMs, it.lat, it.lon, sigma) }
    val variants = linkedMapOf<String, List<SmoothedPoint>>("recorded" to records.map { SmoothedPoint(it.timestampMs, it.lat, it.lon) })
    for (sigma in listOf(3.0, 5.0, 8.0)) for (accel in listOf(0.5, 1.0, 2.0))
        variants["records_s${sigma.toInt()}_q$accel"] = smooth(records(sigma), accel)
    variants["fused_s6_q1.0"] = smooth(fusedObs(6.0), 1.0)
    variants["gpsDoppler_q1.5"] = smooth(gpsObs(true), 1.5)
    // What the app writes at stop, the same without the turns of the phone and also without the raw fixes.
    val raw = replay.fixes.mapNotNull { rawPosition(it.fix) }
    val turns = logTurns(context, ref.displayName)
    variants["applied"] = smoothRecords(records, replay.sport, raw, turns).map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
    variants["applied_noTurns"] = smoothRecords(records, replay.sport, raw).map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
    variants["applied_noGps"] = smoothRecords(records, replay.sport).map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
    // Fed point by point as a recording does; finalized live, no stop pass. Should match "applied".
    variants["live"] = liveSmoothed(replay.sport, records, raw, turns)
    val peerInside = other.filter { it.timeMs in startMs..times.last() }
    val peerLength = peerInside.zipWithNext { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sum()
    return mapOf(
        "index" to offset,
        "fileName" to ref.displayName,
        "records" to records.size,
        "turnSamples" to turns?.size,
        "gpsFixes" to gps.size,
        "fusedFixes" to fused.size,
        "peerPoints" to other.size,
        "peerOverlapPoints" to peerInside.size,
        "peerOverlapDistanceM" to peerLength.roundToInt(),
        "peerTurnDegPerKm" to turning(peerInside.map { p ->
            ((p.lon - peerInside.first().lon) * 111_195.0 * cos(p.lat * PI / 180)) to ((p.lat - peerInside.first().lat) * 111_195.0) }),
        "variants" to variants.mapValues { (_, points) -> compareTracks(points, other, startMs) },
        // Direct proof that the live smoother reproduces the stop pass: distance between the two tracks per point.
        "liveVsApplied" to deviation(variants["live"]!!, variants["applied"]!!),
        "liveDistanceM" to pathLength(variants["live"]!!).roundToInt(),
        "appliedDistanceM" to pathLength(variants["applied"]!!).roundToInt()
    )
}

/** Feeds [records] through [LiveSmoother] one at a time, as the recorder does, and returns the finalized track. */
internal fun liveSmoothed(sport: dev.stride.reader.record.WorkoutSport, records: List<dev.stride.reader.record.FitRecord>,
                          raw: List<TrackObservation>, turns: dev.stride.reader.record.TurnTrack?): List<SmoothedPoint> {
    val live = dev.stride.reader.record.LiveSmoother(sport)
    val out = arrayOfNulls<SmoothedPoint>(records.size)
    fun take(result: dev.stride.reader.record.LiveSmoother.Result) =
        result.finalized.forEach { (i, r) -> out[i] = SmoothedPoint(r.timestampMs, r.lat, r.lon) }
    for (r in records) {
        live.append(r)
        take(live.advance(r.timestampMs, raw, turns))
    }
    take(live.finish(raw, turns))
    return out.mapIndexed { i, p -> p ?: SmoothedPoint(records[i].timestampMs, records[i].lat, records[i].lon) }
}

private fun pathLength(points: List<SmoothedPoint>) =
    points.zipWithNext { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sum()

private fun deviation(a: List<SmoothedPoint>, b: List<SmoothedPoint>): Map<String, Any?> {
    val d = a.indices.map { GeoMath.distanceMeters(a[it].lat, a[it].lon, b[it].lat, b[it].lon) }.sorted()
    return mapOf("p50" to pick(d, 0.5), "p90" to pick(d, 0.9), "max" to pick(d, 1.0))
}

/**
 * The smoothing that the service applies when a recording stops, for FIT file N finished before it existed or changed.
 * With the raw log beside the file it starts from the points and raw fixes of the log, so the result is the same as
 * at a stop and does not depend on earlier smoothing (`fromLog`). Without a log it smooths what the file has.
 * Without send only reports the distance before and after and how far points move. With send rewrites
 * the file: the same records with smoothed positions and distance, then the lap and session again.
 */
internal fun trackSmoothProbe(context: Context, offset: Int, send: Boolean): Map<String, Any?> {
    val ref = FitStorage.listFiles(context, limit = (offset + 1).coerceAtLeast(10)).getOrNull(offset) ?: throw BadProbe("offset")
    val summary = FitStorage.openForAppend(context, ref).use { FitReader.read(it.channel, ref.displayName) }
    if (!summary.wasFinalized || summary.records.isEmpty()) throw BadProbe("not_finalized")
    summary.requireReadable()
    if (summary.indoor) throw BadProbe("no_positions")
    val log = FitStorage.findLogForFit(context, ref.displayName)
    val replay = log?.let { FitStorage.useLogLines(context, log) { replayLog(it, "auto") } }
        ?.takeIf { r -> r.records.size == summary.records.size &&
            r.records.zip(summary.records).all { (a, b) -> a.timestampMs - b.timestampMs in -1L..1_000L } }
    val smoothed = if (replay == null) smoothRecords(summary.records, summary.sport)
        else smoothRecords(replay.records, summary.sport, replay.fixes.mapNotNull { rawPosition(it.fix) },
            logTurns(context, log.displayName))
            .zip(summary.records) { s, r -> r.copy(lat = s.lat, lon = s.lon, distanceMeters = s.distanceMeters) }
    val moved = summary.records.zip(smoothed) { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sorted()
    val check = if (send) dev.stride.reader.record.FitCopies(context).finish(ref,
        summary.timerEvents.lastOrNull()?.timeMs ?: smoothed.last().timestampMs, summary.timerMs,
        smoothFrom = 0, expectedCount = summary.records.size) { writer ->
        smoothed.forEachIndexed { i, r -> writer.updateRecordInPlace(i, r) }
    } else null
    return mapOf(
        "fileName" to ref.displayName,
        "fromLog" to (replay != null),
        "records" to summary.records.size,
        "distanceBeforeM" to summary.totalDistanceMeters.roundToInt(),
        "distanceAfterM" to smoothed.last().distanceMeters.roundToInt(),
        "movedM" to mapOf("p50" to pick(moved, .5), "p90" to pick(moved, .9), "max" to pick(moved, 1.0)),
        "written" to send,
        "writtenRecords" to check?.records?.size,
        "writtenDistanceM" to check?.totalDistanceMeters?.roundToInt(),
        "crcValid" to check?.crcValid
    )
}
