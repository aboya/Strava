package dev.stride.reader

import android.content.Context
import com.google.gson.JsonParser
import dev.stride.reader.map.MapSettings
import dev.stride.reader.map.mapPictures
import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitStorage
import dev.stride.reader.record.FitSummary
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.LaneShape
import dev.stride.reader.record.LapRule
import dev.stride.reader.record.LiveSmoother
import dev.stride.reader.record.LoopLine
import dev.stride.reader.record.MapPictures
import dev.stride.reader.record.RecorderDiagnostics
import dev.stride.reader.record.StadiumLane
import dev.stride.reader.record.StadiumStage
import dev.stride.reader.record.StadiumStatus
import dev.stride.reader.record.StadiumTrack
import dev.stride.reader.record.StadiumType
import dev.stride.reader.record.TrackObservation
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.rawPosition
import dev.stride.reader.record.stadiumOnMap
import dev.stride.reader.record.turn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** `m400_1` is lane 1 of the 400 m stadium. */
internal fun stadiumLane(text: String?): StadiumLane = if (text == null) StadiumLane() else
    text.split('_').takeIf { it.size == 2 }?.let { (type, lane) -> StadiumLane.of(type.uppercase(), lane.toIntOrNull() ?: 0) }
        ?: throw BadProbe("lane")

/** `m400_1,4:600` goes over to lane 4 ten minutes after the start. Gives the second and the lane of every change. */
internal fun laneChanges(text: String?, first: StadiumLane): List<Pair<Long, StadiumLane>> = text.orEmpty().split(',').drop(1).map {
    val (lane, second) = it.split(':').takeIf { parts -> parts.size == 2 } ?: throw BadProbe("lane")
    (second.toLongOrNull() ?: throw BadProbe("lane")) to (StadiumLane.of(first.type.name, lane.toIntOrNull() ?: 0) ?: throw BadProbe("lane"))
}

/**
 * Lays the track of log N, of [activity], or of the FIT put into the cache ([fromFile]), on a lane point by point, as a recording does. Changes no file. The
 * speed is that of 5 s of distance, as Strava shows the pace. No coordinates in the answer.
 */
internal suspend fun stadiumProbe(context: Context, offset: Int, activity: String?, lane: StadiumLane,
                                  changes: List<Pair<Long, StadiumLane>>, all: Boolean = false, send: Boolean = false, fromFile: Boolean = false,
                                  mapName: String? = null): Map<String, Any?> {
    val sport: WorkoutSport
    val records: List<FitRecord>
    val raw: List<TrackObservation>
    if (fromFile) {
        val input = File(context.cacheDir, "stadium.fit")
        if (!input.exists()) throw BadProbe("fit_file")
        val summary = try {
            RandomAccessFile(input, "r").use { FitReader.read(it.channel) }
        } finally {
            input.delete()
        }
        sport = WorkoutSport.RUN
        // A watch has no position for the first seconds, but its distance already runs.
        records = summary.records.filter { it.hasPosition }.let { all -> all.map { it.copy(distanceMeters = it.distanceMeters - all[0].distanceMeters) } }
        raw = emptyList()
    } else if (activity != null) {
        sport = WorkoutSport.RUN
        records = activityRecords(activity)
        raw = emptyList()
    } else {
        RecorderDiagnostics.log?.requestFlush()
        val ref = FitStorage.listLogFiles(context, limit = (offset + 1).coerceAtLeast(10)).getOrNull(offset) ?: throw BadProbe("offset")
        val replay = FitStorage.useLogLines(context, ref) { replayLog(it, "auto") }
        sport = replay.sport
        records = replay.records
        raw = replay.fixes.mapNotNull { rawPosition(it.fix) }
    }
    if (records.isEmpty()) throw BadProbe("empty")
    if (records.any { !it.hasPosition }) throw BadProbe("no_positions")

    if (all) return bestStadium(sport, records, raw)
    val live = LiveSmoother(sport)
    val track = StadiumTrack(lane)
    val plain = records.toMutableList()
    val file = records.toMutableList()
    var foundAt: Int? = null
    var fixedAt: Int? = null
    val started = System.nanoTime()
    var slowest = 0L
    fun take(smoothed: LiveSmoother.Result, last: Boolean) {
        smoothed.finalized.forEach { (i, r) -> plain[i] = r }
        val from = System.nanoTime()
        track.update(smoothed, last).finalized.forEach { (i, r) -> file[i] = r }
        slowest = maxOf(slowest, System.nanoTime() - from)
    }
    val map = probeMap(context, mapName)
    var seen: Map<String, Any?>? = null
    val waiting = changes.sortedBy { it.first }.toMutableList()
    for ((i, r) in records.withIndex()) {
        while (waiting.isNotEmpty() && r.timestampMs - records.first().timestampMs >= waiting[0].first * 1000) track.change(waiting.removeAt(0).second.lane)
        live.append(r)
        take(live.advance(r.timestampMs, raw), last = false)
        if (foundAt == null && track.status.stage != StadiumStage.SEARCHING) foundAt = i
        if (fixedAt == null && track.status.stage == StadiumStage.FIXED) fixedAt = i
        val place = track.place
        if (place != null && seen == null && map != null) seen = try {
            val found = stadiumOnMap(place, map)
            found?.let(track::putOn)
            mapOf("found" to (found != null)) + if (found == null) emptyMap() else mapOf(
                "shiftM" to rounded(GeoMath.distanceMeters(place.lat, place.lon, found.lat, found.lon)),
                "turnDeg" to rounded(turn(place.angle, found.angle) * 180 / PI),
                "field" to found.field, "drawnM" to listOf(rounded(found.length), rounded(found.width)), "laneM" to listOf(rounded(place.length), rounded(place.width)))
        } catch (e: IOException) {
            mapOf("error" to (e.message ?: e.javaClass.simpleName))
        }
    }
    take(live.finish(raw), last = true)

    val start = records.first().timestampMs
    fun second(i: Int?) = i?.let { (records[it].timestampMs - start) / 1000 }
    val status = track.status
    // Seconds at which each lap was full.
    val laps = status.onLane.flatMap { range ->
        val base = file[range.first].distanceMeters
        (0..((file[range.last].distanceMeters - base) / lane.lapMeters).toInt()).mapNotNull { n ->
            range.firstOrNull { file[it].distanceMeters >= base + n * lane.lapMeters }?.let(::second)
        }.zipWithNext { a, b -> b - a }
    }
    fun speed(points: List<FitRecord>): Map<String, Any?> {
        val speeds = status.onLane.flatMap { range ->
            points.subList(range.first, range.last + 1).windowed(6)
                .filter { it.last().timestampMs - it.first().timestampMs <= 10_000 }
                .map { (it.last().distanceMeters - it.first().distanceMeters) * 1000 / (it.last().timestampMs - it.first().timestampMs) }
        }.sorted()
        if (speeds.isEmpty()) return emptyMap()
        val mean = speeds.average()
        return mapOf("mean" to rounded(mean), "deviation" to rounded(sqrt(speeds.sumOf { (it - mean) * (it - mean) } / speeds.size), 1000),
            "p5" to rounded(speeds[speeds.size / 20]), "p95" to rounded(speeds[speeds.size * 19 / 20]))
    }
    if (send) {
        val written = saveTrack(context, sport, file, LapRule(ends = track.lapEnds(TrackRecorder.state.value.autoLap.meters)))
        return mapOf("fileName" to written.first, "records" to written.second.records.size, "crcValid" to written.second.crcValid,
            "distanceM" to written.second.totalDistanceMeters.roundToInt(), "map" to seen, "lapM" to written.second.laps.map { rounded(it.meters, 10) },
            "lapSeconds" to written.second.laps.map { it.timerMs / 1000 })
    }
    val moved = plain.zip(file) { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sorted()
    return mapOf(
        "stadium" to lane.type.name, "lane" to lane.lane, "lapM" to rounded(lane.lapMeters),
        "map" to seen,
        "stage" to status.stage.name, "foundAtS" to second(foundAt), "fixedAtS" to second(fixedAt),
        "points" to records.size, "seconds" to second(records.lastIndex),
        "onLane" to status.onLane.map { mapOf("fromS" to second(it.first), "toS" to second(it.last)) },
        "laps" to rounded(status.laps), "lapSeconds" to laps.take(100),
        // As the file would be cut.
        "autoLapM" to (listOf(0.0) + track.lapEnds() + file.last().distanceMeters).zipWithNext { a, b -> rounded(b - a, 10) }.take(100),
        // The most the ends of whole laps are apart on the map.
        "lapEndsSpreadM" to lapEndsSpread(track.lapEnds(), file.takeIf { status.onLane.size == 1 }.orEmpty(),
            file[status.onLane.firstOrNull()?.first ?: 0].distanceMeters,
            file[status.onLane.lastOrNull()?.last ?: 0].distanceMeters)?.let { rounded(it, 10) },
        "speedScale" to rounded(status.speedScale, 1000), "outsideM" to rounded(status.outsideM, 10),
        "distanceM" to mapOf("before" to plain.last().distanceMeters.roundToInt(), "after" to file.last().distanceMeters.roundToInt()),
        "speedMps" to mapOf("before" to speed(plain), "after" to speed(file)),
        "movedM" to mapOf("p50" to rounded(moved[moved.size / 2], 10), "p90" to rounded(moved[moved.size * 9 / 10], 10), "max" to rounded(moved.last(), 10)),
        "slowestUpdateMs" to slowest / 1_000_000, "totalMs" to (System.nanoTime() - started) / 1_000_000
    )
}

// The map of the settings, or `mapy`, `base`, `none`.
private fun probeMap(context: Context, name: String?): MapPictures? = when (name) {
    null -> TrackRecorder.map
    "none" -> null
    "base" -> mapPictures { TileSource() }
    "mapy" -> TileSource(MapSettings(AccountStore(context, "mapy").read()).record?.password ?: throw BadProbe("no_key")).let { source -> mapPictures { source } }
    else -> throw BadProbe("map")
}

private fun lapEndsSpread(ends: List<Double>?, file: List<FitRecord>, from: Double, to: Double): Double? {
    val places = ends.orEmpty().filter { it in from..to }.mapNotNull { end ->
        val i = file.indexOfFirst { it.distanceMeters >= end }.takeIf { it > 0 } ?: return@mapNotNull null
        val share = (end - file[i - 1].distanceMeters) / (file[i].distanceMeters - file[i - 1].distanceMeters)
        file[i - 1].lat + (file[i].lat - file[i - 1].lat) * share to file[i - 1].lon + (file[i].lon - file[i - 1].lon) * share
    }
    return places.maxOfOrNull { a -> places.maxOf { b -> GeoMath.distanceMeters(a.first, a.second, b.first, b.second) } }
}

private fun rounded(value: Double, places: Int = 100) = (value * places).roundToInt() / places.toDouble()

// Every stadium with its first lane, the best first: how much of the run it holds and how far the points are from the
// way run. And the stadium the points themselves draw.
private suspend fun bestStadium(sport: WorkoutSport, records: List<FitRecord>, raw: List<TrackObservation>): Map<String, Any?> = coroutineScope {
    class Tried(val type: StadiumType, val status: StadiumStatus, val fit: Oval?)
    val tried = StadiumType.entries.map { type -> async(Dispatchers.Default) {
        val live = LiveSmoother(sport)
        val track = StadiumTrack(StadiumLane(type))
        for (r in records) {
            live.append(r)
            track.update(live.advance(r.timestampMs, raw))
        }
        track.update(live.finish(raw), last = true)
        val on = track.status.onLane.flatMap { records.subList(it.first, it.last + 1) }
        Tried(type, track.status, if (track.status.stage != StadiumStage.FIXED || on.size < 60) null
            else measured(on, type.straight, type.innerRadius + track.status.outsideM, free = false) { s, r -> LaneShape(s, r, r + type.bigRadius - type.innerRadius, type.turn, type.outset(1)) })
    } }.awaitAll().sortedWith(compareBy({ it.fit == null }, { it.fit?.p50 }))
    val on = tried.filter { it.fit != null }.maxByOrNull { t -> t.status.onLane.sumOf { it.last - it.first } }
        ?.status?.onLane?.flatMap { records.subList(it.first, it.last + 1) }
    mapOf(
        "stadiums" to tried.map {
            mapOf("stadium" to it.type.name, "stage" to it.status.stage.name, "laps" to rounded(it.status.laps), "stretches" to it.status.onLane.size,
                "pointsOn" to it.status.onLane.sumOf { r -> r.last - r.first + 1 }, "speedScale" to rounded(it.status.speedScale, 1000),
                "outsideM" to rounded(it.status.outsideM, 10), "wayM" to it.fit?.lap?.let(::rounded), "p50" to it.fit?.p50?.let(::rounded), "p90" to it.fit?.p90?.let(::rounded))
        },
        "measured" to on?.let { points ->
            listOf(30.0 to 25.0, 50.0 to 20.0, 80.0 to 30.0).map { (s, r) -> measured(points, s, r, free = true) { a, b -> LaneShape(a, b, b, 90.0, 0.0) } }
                .minBy { it.error }.let { mapOf("straightM" to rounded(it.straight), "radiusM" to rounded(it.radius), "lapM" to rounded(it.lap),
                    "p50" to rounded(it.p50), "p90" to rounded(it.p90)) }
        })
}

private class Oval(val straight: Double, val radius: Double, val lap: Double, val p50: Double, val p90: Double, val error: Double)

// Puts the oval on the points, and with [free] finds its straight and radius too.
private fun measured(records: List<FitRecord>, straight: Double, radius: Double, free: Boolean, line: (Double, Double) -> LoopLine): Oval {
    val lat = records.map { it.lat }.average()
    val lon = records.map { it.lon }.average()
    val mx = 111_195.0 * cos(lat * PI / 180)
    val points = records.filterIndexed { i, _ -> i % maxOf(1, records.size / 250) == 0 }.map { (it.lon - lon) * mx to (it.lat - lat) * 111_195.0 }
    fun offsets(p: DoubleArray): List<Double> {
        val shape = line(p[3], p[4])
        return points.map { (x, y) ->
            val dx = x - p[0]
            val dy = y - p[1]
            abs(shape.locate(dx * cos(p[2]) + dy * sin(p[2]), -dx * sin(p[2]) + dy * cos(p[2])).offset)
        }
    }
    fun error(p: DoubleArray) = if (p[3] < 1 || p[4] < 5) Double.MAX_VALUE else offsets(p).sumOf { if (it < 3) it * it else 6 * it - 9 }
    val xx = points.sumOf { it.first * it.first }
    val yy = points.sumOf { it.second * it.second }
    val xy = points.sumOf { it.first * it.second }
    val best = doubleArrayOf(0.0, 0.0, atan2(2 * xy, xx - yy) / 2, straight, radius)
    var least = error(best)
    val steps = doubleArrayOf(4.0, 4.0, 0.1, if (free) 8.0 else 0.0, if (free) 4.0 else 0.0)
    repeat(400) {
        var better = false
        for (k in best.indices) for (sign in listOf(1, -1)) if (steps[k] > 0) {
            val next = best.copyOf().also { it[k] += sign * steps[k] }
            error(next).let { if (it < least) { least = it; next.copyInto(best); better = true } }
        }
        if (!better) for (k in steps.indices) steps[k] /= 2
    }
    val sorted = offsets(best).sorted()
    return Oval(best[3], best[4], line(best[3], best[4]).lap, sorted[sorted.size / 2], sorted[sorted.size * 9 / 10], least)
}

// A new file among the tracks, as if it were recorded just now.
private fun saveTrack(context: Context, sport: WorkoutSport, points: List<FitRecord>, laps: LapRule): Pair<String, FitSummary> {
    val shift = System.currentTimeMillis() - points.last().timestampMs
    val start = points.first().timestampMs + shift
    return FitStorage.createNew(context, sport, start).use { handle ->
        val writer = FitWriter(handle.channel, sport, start, track = true)
        for (p in points) writer.appendRecord(p.copy(timestampMs = p.timestampMs + shift))
        writer.finalizeFile(points.last().timestampMs + shift, lapRule = laps)
        handle.ref.displayName to FitReader.read(handle.channel)
    }
}

private suspend fun activityRecords(activity: String): List<FitRecord> {
    val page = probeAccount.activities.details(Workout.ref(activity))
    val body = probeAccount.activities.streams(page.workout, page.streams, listOf("latlng", "time", "velocity_smooth", "heartrate", "altitude"))
    val json = JsonParser.parseString(body).asJsonObject
    val times = streamTimes(body)
    val places = json.getAsJsonArray("latlng") ?: throw BadProbe("no_positions")
    val speeds = json.get("velocity_smooth")?.takeIf { it.isJsonArray }?.asJsonArray
    fun number(name: String, i: Int) = json.get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.takeIf { i < it.size() }?.get(i)?.takeIf { !it.isJsonNull }?.asDouble
    var distance = 0.0
    val result = mutableListOf<FitRecord>()
    for (i in 0 until places.size()) {
        val pair = places[i].takeIf { it.isJsonArray }?.asJsonArray?.takeIf { it.size() >= 2 } ?: continue
        val lat = pair[0].asDouble
        val lon = pair[1].asDouble
        distance += result.lastOrNull()?.let { GeoMath.distanceMeters(it.lat, it.lon, lat, lon) } ?: 0.0
        val speed = speeds?.takeIf { i < it.size() }?.get(i)?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0
        result += FitRecord((times[i] * 1000).toLong(), lat, lon, number("altitude", i), distance, speed, number("heartrate", i)?.roundToInt())
    }
    return result
}
