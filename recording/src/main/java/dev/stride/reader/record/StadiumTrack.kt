package dev.stride.reader.record

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** SEARCHING: no stadium yet. FITTING: found, its place still follows the points. FIXED: a whole lap has settled it. */
enum class StadiumStage { SEARCHING, FITTING, FIXED }

/**
 * What the lane has done to the track so far. [onLane] are index ranges of the points laid on it, [outsideM] is how
 * far outside of the chosen lane the runner really is. [mapped]: the lane lies around the stadium drawn on the map.
 */
data class StadiumStatus(val stage: StadiumStage, val laps: Double, val speedScale: Double, val outsideM: Double, val onLane: List<IntRange>,
                         val mapped: Boolean = false)

/**
 * Lays a run on the lane of a stadium while it is recorded. Works on the output of [LiveSmoother].
 *
 * The place and the direction of the stadium are not known. Once the last [SEARCH_LAPS] of a lap look like a part of
 * the lane, the stadium is found: the points before it, up to where the runner came to the lane, are laid on it too.
 * The runner may be in another lane than the chosen one: the stadium is put where it is by the lane they run in, and
 * the points go to the chosen one.
 * Until a whole lap is done the place is fitted again with every few points, then it stays for the rest of the run.
 *
 * The lane may be changed on the run, see [change]. The points from then on are on the new one at once.
 *
 * A point belongs to the lane while it is within [BORDER_M]; leaving takes [LEAVE_MS] beyond it, coming back
 * [RETURN_M] along the lane. Elsewhere the track is left as it was.
 *
 * Errors of the positions would become errors of the speed: moved along the lane, the points run ahead in one part of
 * a lap and fall behind in another. So the way along the lane is smoothed with the measured speed, that of the
 * footpod or the Doppler one, scaled to agree with the lane over the laps. The lane gives the distance, the speed
 * says how it is spread over the seconds.
 *
 * Errors of the positions also leave the whole stadium a little beside and turned. When the map shows it, see [putOn],
 * the lane is moved there as a whole. Everything is still computed where the positions are, only the result is moved,
 * so neither the distance nor the laps change.
 */
class StadiumTrack(private val loop: Loop, private val lane: Int) {
    constructor(lane: StadiumLane) : this(lane.type, lane.lane)

    // The stadium is put in its place by the first lane, and laps are counted along it.
    private val shape = loop.line(loop.outset(lane))

    /**
     * The points from [from] on are laid on [lane]. [shift] is how far out of the way run in the first part the
     * runner has moved: as the lanes are apart, or not at all when only a wrong choice was corrected.
     */
    private class Part(val from: Int, val lane: Int, val outset: Double, val shape: LoopLine, var shift: Double)
    private val parts = mutableListOf(Part(0, lane, loop.outset(lane), shape, 0.0))
    private fun part(i: Int) = parts.last { it.from <= i }
    private var raw: List<FitRecord> = emptyList()
    private val out = ArrayList<FitRecord>()
    private val on = ArrayList<Boolean>()
    // What the file has. Null: the record as it was appended.
    private val written = ArrayList<FitRecord?>()

    private var pose: Pose? = null
    private var fixed = false
    // Points of the continued file.
    private var given = 0
    // Points before it never change again.
    private var frozen = 0
    // Points before it are in the file as LiveSmoother left them for good.
    private var settled = 0
    private var triedAt = 0L
    // Along the lane as measured, and by the speed: over the frozen points.
    private var frozenLane = 0.0
    private var frozenSpeed = 0.0

    // Where the map shows the stadium, in the plane of [pose].
    private var drawn: Pose? = null
    private var moveAll = false

    @Volatile
    var status = StadiumStatus(StadiumStage.SEARCHING, 0.0, 1.0, 0.0, emptyList())
        private set

    /** Records of a continued file. They stay as they are, but show where the stadium is. */
    fun seed(records: List<FitRecord>) {
        for (r in records) {
            out.add(r)
            on.add(false)
            written.add(r)
        }
        given = records.size
        frozen = records.size
        settled = records.size
    }

    /** The runner is in another lane from the next point on. */
    fun change(to: Int) {
        if (to !in 1..loop.lanes || to == parts.last().lane) return
        val from = on.size
        if (parts.last().from == from) parts.removeAt(parts.lastIndex)
        val before = parts.lastOrNull()
        val outset = loop.outset(to)
        parts += Part(from, to, outset, loop.line(outset), if (before == null) 0.0 else before.shift + outset - before.outset)
    }

    /** Where the points have put the stadium, once that is settled. */
    val place: StadiumPlace? get() = pose?.takeIf { fixed }?.let { pose ->
        val line = (0 until 200).map { shape.place(it * shape.lap / 200) }
        StadiumPlace(pose.lat0 + pose.cy / METERS_PER_DEGREE, pose.lon0 + pose.cx / pose.mx, pose.angle,
            2 * line.maxOf { abs(it.first) }, 2 * line.maxOf { abs(it.second) })
    }

    /** The stadium is at [place] on the map: with the next points the whole track on the lane is moved there. */
    fun putOn(place: StadiumPlace) {
        val from = pose?.takeIf { fixed } ?: return
        drawn = Pose(from.lat0, from.lon0, (place.lon - from.lon0) * from.mx, (place.lat - from.lat0) * METERS_PER_DEGREE,
            from.angle + turn(from.angle, place.angle), from.outside)
        moveAll = true
    }

    // The points as the file and the screen get them. Those next to the lane move along less and less.
    private fun moved(): List<FitRecord> {
        val from = pose
        val to = drawn
        if (from == null || to == null) return out.toList()
        val far = IntArray(out.size) { FADE_POINTS }
        for (i in out.indices) far[i] = if (on[i]) 0 else if (i > 0) minOf(FADE_POINTS, far[i - 1] + 1) else FADE_POINTS
        for (i in out.indices.reversed()) if (i < out.lastIndex) far[i] = minOf(far[i], far[i + 1] + 1)
        return out.mapIndexed { i, r ->
            // The points of a continued file have been moved before.
            if (far[i] == FADE_POINTS || i < given) return@mapIndexed r
            val x = from.x(r)
            val y = from.y(r)
            val u = from.u(x, y)
            val v = from.v(x, y)
            val part = 1 - far[i].toDouble() / FADE_POINTS
            r.copy(lat = r.lat + part * (to.cy + u * to.s + v * to.c - y) / METERS_PER_DEGREE,
                lon = r.lon + part * (to.cx + u * to.c - v * to.s - x) / from.mx)
        }
    }

    /** Takes the smoothed track of the moment and gives it back with the points on the lane. */
    fun update(live: LiveSmoother.Result, last: Boolean = false): LiveSmoother.Result {
        raw = live.points
        if (raw.isEmpty()) return live
        while (on.size < raw.size) {
            out.add(raw[on.size])
            on.add(false)
            written.add(null)
        }
        live.finalized.lastOrNull()?.let { settled = maxOf(settled, it.first + 1) }

        val moved = fit(last)
        if (pose == null && !moved && status.stage == StadiumStage.SEARCHING && status.onLane.isEmpty()) return untouched(live)

        moveOver()
        classify()
        lay()
        report()
        val before = frozen
        if (last) freeze(raw.size)
        else if (fixed) {
            val until = raw.last().timestampMs - FREEZE_MS
            var next = frozen
            while (next < settled && raw[next].timestampMs <= until) next++
            freeze(next)
        }
        val points = moved()
        val changed = when {
            // The ends of the part next to the lane may have changed too.
            moveAll || last && drawn != null -> 0 until maxOf(settled, frozen)
            moved || last -> before until maxOf(settled, frozen)
            else -> live.finalized.map { it.first } + (before until frozen)
        }.distinct().filter { it in points.indices && differs(written[it], points[it]) }
        moveAll = false
        for (i in changed) written[i] = points[i]
        return LiveSmoother.Result(changed.map { it to points[it] }, points, points.last().distanceMeters)
    }

    // Nothing is known about a stadium: the track is only remembered.
    private fun untouched(live: LiveSmoother.Result): LiveSmoother.Result {
        for ((i, r) in live.finalized) if (i in written.indices) written[i] = r
        for (i in frozen until raw.size) out[i] = raw[i]
        return live
    }

    private fun differs(a: FitRecord?, b: FitRecord) = a == null || abs(a.distanceMeters - b.distanceMeters) > 0.005 ||
        abs(a.speedMps - b.speedMps) > 0.001 || abs(a.lat - b.lat) > 5e-8 || abs(a.lon - b.lon) > 5e-8

    // ---- Where the stadium is ----

    /**
     * The plane around ([lat0], [lon0]), the centre of the stadium in it and the direction of its straights. The way
     * run is [outside] m further out than the chosen lane.
     */
    private class Pose(val lat0: Double, val lon0: Double, val cx: Double, val cy: Double, val angle: Double, val outside: Double) {
        val mx = METERS_PER_DEGREE * cos(lat0 * PI / 180)
        val c = cos(angle)
        val s = sin(angle)
        fun x(r: FitRecord) = (r.lon - lon0) * mx
        fun y(r: FitRecord) = (r.lat - lat0) * METERS_PER_DEGREE
        fun u(x: Double, y: Double) = (x - cx) * c + (y - cy) * s
        fun v(x: Double, y: Double) = -(x - cx) * s + (y - cy) * c
        fun spot(r: FitRecord, shape: LoopLine) = x(r).let { x -> y(r).let { y -> shape.locate(u(x, y), v(x, y)) } }
    }

    // Of point [i] from the way run, not from the lane.
    private fun Pose.offset(i: Int, spot: LoopLine.Spot) = spot.offset - outside - part(i).shift
    private fun Pose.offset(i: Int) = offset(i, spot(raw[i], shape))

    /** True when the stadium was found, moved or given up. */
    private fun fit(last: Boolean): Boolean {
        if (fixed) return false
        val now = raw.last().timestampMs
        if (!last && now - triedAt < TRY_MS) return false
        triedAt = now
        val known = pose
        if (known == null) {
            pose = search() ?: return false
            return true
        }
        // Found, but the way did not go on along it: the search goes on too.
        if (status.onLane.isEmpty()) {
            pose = null
            return true
        }
        val points = raw.indices.filter { on[it] || it < given && abs(known.offset(it)) <= NEAR_M }
        if (points.size < 10) return false
        val better = refine(known, points)
        pose = better
        // Streets may look like a part of a stadium, but they do not go all the way around it. A real one left before
        // a whole lap is found again later, with the points of now.
        val stretches = status.onLane
        if (stretches.any { laps(it) >= 1 }) {
            if (fits(better, points)) fixed = true else pose = null
        } else if (stretches.isNotEmpty() && stretches.last().last < on.lastIndex - 1) pose = null
        return true
    }

    // Laps of the lanes that the points of a stretch are on.
    private fun laps(stretch: IntRange) = parts.withIndex().sumOf { (k, part) ->
        val from = maxOf(stretch.first, part.from - 1)
        val to = minOf(stretch.last, (parts.getOrNull(k + 1)?.from ?: raw.size) - 1)
        if (to > from) (out[to].distanceMeters - out[from].distanceMeters) / part.shape.lap else 0.0
    }

    // How far out of the first chosen one every lane is, and its line.
    private val lanes = (1..loop.lanes).map { loop.outset(it).let { o -> o - loop.outset(lane) to loop.line(o) } }

    // Whether the runner has moved with the last change of the lane, or has been there all the time.
    private fun moveOver() {
        val pose = pose ?: return
        val last = parts.last()
        val before = parts.getOrNull(parts.lastIndex - 1) ?: return
        val offsets = (maxOf(last.from, raw.size - 200) until raw.size).map { pose.spot(raw[it], shape).offset - pose.outside }
            .filter { abs(it) <= AWAY_M }
        if (offsets.size < 10) return
        last.shift = listOf(before.shift + last.outset - before.outset, before.shift)
            .minBy { shift -> offsets.map { abs(it - shift) }.sorted()[offsets.size / 2] }
    }

    private fun search(): Pose? {
        val points = ArrayList<Int>()
        val ways = ArrayList<Double>()
        var way = 0.0
        for (i in raw.indices.reversed()) {
            val r = raw[i]
            points.lastOrNull()?.let { raw[it] }?.let { next ->
                if (next.timestampMs - r.timestampMs > GAP_MS) return null
                way += GeoMath.distanceMeters(r.lat, r.lon, next.lat, next.lon)
            }
            points.add(i)
            ways.add(way)
            if (way >= SEARCH_LAPS * shape.lap) break
        }
        if (way < SEARCH_LAPS * shape.lap || points.size < 20) return null

        // The same distances laid along the lane from every start, both ways round, and turned to the points at best.
        val every = maxOf(1, points.size / 60)
        val few = points.indices.filter { it % every == 0 }
        val plane = Pose(raw[points[0]].lat, raw[points[0]].lon, 0.0, 0.0, 0.0, 0.0)
        val px = few.map { plane.x(raw[points[it]]) }
        val py = few.map { plane.y(raw[points[it]]) }
        val mx = px.average()
        val my = py.average()
        var best: Pose? = null
        var bestError = ROUGH_M * ROUGH_M
        // Half a lap further a stadium looks the same.
        val starts = 2 * STARTS / loop.turnsAlike
        for (tried in lanes) for (k in 0 until starts) for (direction in listOf(1.0, -1.0)) {
            val places = few.map { tried.second.place(k * tried.second.lap / loop.turnsAlike / starts + direction * ways[it]) }
            val mu = places.sumOf { it.first } / places.size
            val mv = places.sumOf { it.second } / places.size
            var dot = 0.0
            var cross = 0.0
            var spread = 0.0
            for (i in few.indices) {
                val u = places[i].first - mu
                val v = places[i].second - mv
                val x = px[i] - mx
                val y = py[i] - my
                dot += u * x + v * y
                cross += u * y - v * x
                spread += u * u + v * v + x * x + y * y
            }
            val error = (spread - 2 * hypot(dot, cross)) / few.size
            if (error >= bestError) continue
            bestError = error
            val angle = atan2(cross, dot)
            best = Pose(plane.lat0, plane.lon0, mx - mu * cos(angle) + mv * sin(angle), my - mu * sin(angle) - mv * cos(angle), angle, tried.first)
        }
        val from = best ?: return null
        // A lane changed on the way here is a move or a correction: whichever fits better.
        val moved = parts.map { it.shift }
        val found = listOf(moved, moved.map { 0.0 }).distinct().mapNotNull { shifts ->
            shift(shifts)
            val pose = refine(from, points)
            // All of the way, or the runner is just leaving.
            pose.takeIf { fits(it, points) && points.all { i -> abs(it.offset(i)) <= NEAR_M } && goesAround(it, points, way) }
                ?.let { Triple(it, shifts, points.map { i -> abs(it.offset(i)) }.average()) }
        }.minByOrNull { it.third }
        shift(found?.second ?: moved)
        return found?.first
    }

    private fun shift(shifts: List<Double>) = parts.forEachIndexed { k, part -> part.shift = shifts[k] }

    private fun fits(pose: Pose, points: List<Int>): Boolean {
        val offsets = points.map { abs(pose.offset(it)) }.sorted()
        return offsets[offsets.size / 2] <= MEDIAN_M && offsets[offsets.size * 9 / 10] <= MOST_M
    }

    private fun goesAround(pose: Pose, points: List<Int>, way: Double): Boolean {
        val run = loop.line(loop.outset(lane) + pose.outside)
        val places = points.map { pose.spot(raw[it], run).along }
        return abs(abs(places.zipWithNext(run::step).sum()) / way - 1) <= 0.12
    }

    /** Gauss–Newton on the distances from the line. Far points count for less. */
    private fun refine(from: Pose, points: List<Int>): Pose {
        var pose = from
        val every = maxOf(1, points.size / 200)
        repeat(10) {
            val m = Array(4) { DoubleArray(5) }
            for (i in points.indices step every) {
                val x = pose.x(raw[points[i]])
                val y = pose.y(raw[points[i]])
                val u = pose.u(x, y)
                val v = pose.v(x, y)
                val spot = shape.locate(u, v)
                val offset = pose.offset(points[i], spot)
                val weight = if (abs(offset) <= HUBER_M) 1.0 else HUBER_M / abs(offset)
                val row = doubleArrayOf(-(spot.nu * pose.c - spot.nv * pose.s), -(spot.nu * pose.s + spot.nv * pose.c),
                    spot.nu * v - spot.nv * u, -1.0)
                for (a in 0..3) {
                    for (b in 0..3) m[a][b] += weight * row[a] * row[b]
                    m[a][4] -= weight * row[a] * offset
                }
            }
            // While the points do not tell the lanes apart, the chosen one is right.
            val chosen = LANE_TRUST * m[3][3]
            m[3][3] += chosen
            m[3][4] -= chosen * pose.outside
            val step = solve(m) ?: return pose
            pose = Pose(pose.lat0, pose.lon0, pose.cx + step[0], pose.cy + step[1], pose.angle + step[2],
                (pose.outside + step[3]).coerceIn(lanes.first().first - EDGE_M, lanes.last().first + EDGE_M))
            if (hypot(step[0], step[1]) < 0.01 && abs(step[2]) < 1e-4) return pose
        }
        return pose
    }

    private fun solve(m: Array<DoubleArray>): DoubleArray? {
        for (c in 0..3) {
            val pivot = (c..3).maxBy { abs(m[it][c]) }
            if (abs(m[pivot][c]) < 1e-9) return null
            m[c] = m[pivot].also { m[pivot] = m[c] }
            for (r in 0..3) if (r != c) {
                val k = m[r][c] / m[c][c]
                for (j in c..4) m[r][j] -= k * m[c][j]
            }
        }
        return DoubleArray(4) { m[it][4] / m[it][it] }
    }

    // ---- Which points are on the lane ----

    private fun classify() {
        val pose = pose
        if (pose == null) {
            for (i in frozen until raw.size) on[i] = false
            return
        }
        var inside = frozen > 0 && on[frozen - 1]
        var farFrom = -1
        var nearFrom = -1
        var nearMeters = 0.0
        val offsets = HashMap<Int, Double>()
        for (i in frozen until raw.size) {
            val spot = pose.spot(raw[i], shape)
            val offset = abs(pose.offset(i, spot))
            offsets[i] = offset
            on[i] = inside
            if (inside) {
                if (offset <= BORDER_M) {
                    farFrom = -1
                    continue
                }
                if (farFrom < 0) farFrom = i
                if (offset <= AWAY_M && raw[i].timestampMs - raw[farFrom].timestampMs < LEAVE_MS) continue
                // Back to where the way left the lane.
                var leave = farFrom
                while (leave > frozen && offsets.getValue(leave - 1) > CLOSE_M) leave--
                for (k in leave..i) on[k] = false
                inside = false
                nearFrom = -1
                farFrom = -1
            } else if (offset <= NEAR_M && follows(pose, i, spot)) {
                if (nearFrom < 0) {
                    nearFrom = i
                    nearMeters = 0.0
                } else nearMeters += GeoMath.distanceMeters(raw[i - 1].lat, raw[i - 1].lon, raw[i].lat, raw[i].lon)
                if (nearMeters >= RETURN_M) {
                    for (k in nearFrom..i) on[k] = true
                    inside = true
                }
            } else nearFrom = -1
        }
    }

    private fun follows(pose: Pose, i: Int, spot: LoopLine.Spot): Boolean {
        val a = raw[maxOf(i - 1, 0)]
        val b = raw[minOf(i + 1, raw.lastIndex)]
        val dx = pose.x(b) - pose.x(a)
        val dy = pose.y(b) - pose.y(a)
        val length = hypot(dx, dy)
        if (length < 0.1) return true
        val du = dx * pose.c + dy * pose.s
        val dv = -dx * pose.s + dy * pose.c
        return abs(-du * spot.nv + dv * spot.nu) / length >= 0.8
    }

    // ---- The way along the lane ----

    // The way of the points of one stretch, unrolled, where on its lane each is, and the signed speed along it where
    // the direction is clear.
    private class Stretch(val from: Int, val ways: DoubleArray, val places: DoubleArray, val offsets: DoubleArray, val speeds: Array<Double?>)

    private fun lay() {
        // Enough of the frozen points to smooth the others as if all were there.
        var from = frozen
        while (from > 0 && raw[frozen.coerceAtMost(raw.lastIndex)].timestampMs - raw[from - 1].timestampMs <= CONTEXT_MS) from--
        val stretches = pose?.let { stretches(it, from) }.orEmpty()
        val scale = scale(stretches)

        val along = HashMap<Int, Double>()
        val place = HashMap<Int, Double>()
        val stretchOf = HashMap<Int, Int>()
        for ((number, stretch) in stretches.withIndex()) {
            val times = LongArray(stretch.ways.size) { raw[stretch.from + it].timestampMs }
            val end = stretch.from + times.size
            // Where the track comes to the lane or leaves it, it must meet the rest of the track.
            val sigmas = DoubleArray(times.size) { WAY_SIGMA_M }
            if (stretch.from > 0 && !on[stretch.from - 1]) sigmas[0] = JOINT_SIGMA_M
            if (end < on.size && !on[end]) sigmas[times.size - 1] = JOINT_SIGMA_M
            val smooth = smoothWay(times, stretch.ways, Array(times.size) { stretch.speeds[it]?.times(scale) }, sigmas)
            for (k in times.indices) {
                val i = stretch.from + k
                along[i] = smooth[k].first
                stretchOf[i] = number
                place[i] = stretch.places[k] + smooth[k].first - stretch.ways[k]
                if (i < frozen) continue
                val (lat, lon) = position(requireNotNull(pose), part(i).shape, place.getValue(i), stretch.offsets[k] * edge(i))
                out[i] = raw[i].copy(lat = lat, lon = lon, speedMps = abs(smooth[k].second))
            }
        }
        for (i in frozen until raw.size) {
            val point = if (i in along) out[i] else raw[i]
            if (i == 0) {
                out[0] = point.copy(distanceMeters = raw[0].distanceMeters)
                continue
            }
            val plain = (raw[i].distanceMeters - raw[i - 1].distanceMeters).coerceAtLeast(0.0)
            val a = along[i - 1]
            val b = along[i]
            val step = when {
                a == null || b == null -> plain
                // The point before is in the file already and may be a little beside the way of now.
                i == frozen && part(i) === part(i - 1) -> requireNotNull(pose).let { pose ->
                    val line = part(i).shape
                    abs(line.step(pose.spot(out[i - 1], line).along, place.getValue(i)))
                }
                stretchOf[i] == stretchOf[i - 1] -> abs(b - a)
                // A stop, or no reception for a while.
                plain > 0 && part(i) === part(i - 1) ->
                    maxOf(plain, abs(part(i).shape.step(place.getValue(i - 1), place.getValue(i))))
                plain > 0 -> plain
                else -> 0.0
            }
            out[i] = point.copy(distanceMeters = out[i - 1].distanceMeters + step)
        }
        this.scale = scale
    }

    private var scale = 1.0

    // The track comes to the lane and leaves it over a few points, not with a corner.
    private fun edge(i: Int): Double {
        for (k in 1..EDGE_POINTS) {
            if (i - k >= 0 && !on[i - k] || i + k < on.size && !on[i + k]) return 1 - k / (EDGE_POINTS + 1.0)
        }
        return 0.0
    }

    private fun position(pose: Pose, shape: LoopLine, along: Double, offset: Double): Pair<Double, Double> {
        val (u, v) = shape.place(along, offset)
        return pose.lat0 + (pose.cy + u * pose.s + v * pose.c) / METERS_PER_DEGREE to
            pose.lon0 + (pose.cx + u * pose.c - v * pose.s) / pose.mx
    }

    private fun stretches(pose: Pose, from: Int): List<Stretch> {
        val result = mutableListOf<Stretch>()
        var start = from
        while (start < raw.size) {
            if (!on[start]) {
                start++
                continue
            }
            var end = start + 1
            while (end < raw.size && on[end] && raw[end].timestampMs - raw[end - 1].timestampMs <= GAP_MS) end++
            val spots = (start until end).map { pose.spot(raw[it], part(it).shape) }
            val ways = DoubleArray(spots.size)
            for (k in 1 until spots.size) {
                val part = part(start + k)
                val before = if (part.from == start + k) pose.spot(raw[start + k - 1], part.shape) else spots[k - 1]
                ways[k] = ways[k - 1] + part.shape.step(before.along, spots[k].along)
            }
            val speeds = Array(spots.size) { k ->
                val a = maxOf(0, k - 5)
                val b = minOf(spots.lastIndex, k + 5)
                val speed = raw[start + k].speedMps
                val expected = speed * (raw[start + b].timestampMs - raw[start + a].timestampMs) / 1000.0
                val done = ways[b] - ways[a]
                // At a turn-around the speed does not say which way.
                if (speed < 0.5 || abs(done) < 0.4 * expected) null else if (done > 0) speed else -speed
            }
            result += Stretch(start, ways, DoubleArray(spots.size) { spots[it].along }, DoubleArray(spots.size) { spots[it].offset }, speeds)
            start = end
        }
        return result
    }

    // Lane and speed meters of the points from..until-1.
    private fun compared(stretches: List<Stretch>, from: Int, until: Int): Pair<Double, Double> {
        var byLane = 0.0
        var bySpeed = 0.0
        for (s in stretches) for (k in 1 until s.ways.size) {
            if (s.from + k !in from until until) continue
            val speed = s.speeds[k] ?: continue
            val direction = if (speed > 0) 1 else -1
            byLane += direction * (s.ways[k] - s.ways[k - 1])
            bySpeed += abs(speed) * (raw[s.from + k].timestampMs - raw[s.from + k - 1].timestampMs) / 1000.0
        }
        return byLane to bySpeed
    }

    private fun scale(stretches: List<Stretch>): Double {
        val (byLane, bySpeed) = compared(stretches, frozen, raw.size)
        // The ends of a short way are too uncertain to correct a sensor by it.
        if (frozenSpeed + bySpeed < SCALE_LAPS * shape.lap) return 1.0
        return ((frozenLane + byLane) / (frozenSpeed + bySpeed)).coerceIn(0.8, 1.25)
    }

    private fun freeze(until: Int) {
        if (until <= frozen) return
        pose?.let {
            // One point earlier: the first step needs its beginning.
            val (byLane, bySpeed) = compared(stretches(it, maxOf(frozen - 1, 0)), frozen, until)
            frozenLane += byLane
            frozenSpeed += bySpeed
        }
        frozen = until
    }

    private fun report() {
        val ranges = mutableListOf<IntRange>()
        var from = -1
        for (i in 0..on.size) {
            val inside = i < on.size && on[i]
            if (inside && from < 0) from = i
            if (!inside && from >= 0) {
                ranges += from until i
                from = -1
            }
        }
        val stage = if (fixed) StadiumStage.FIXED else if (pose != null) StadiumStage.FITTING else StadiumStage.SEARCHING
        val outside = pose?.let { parts.last().run { it.outside + shift - (outset - parts.first().outset) } } ?: 0.0
        status = StadiumStatus(stage, ranges.sumOf(::laps), scale, outside, ranges, drawn != null)
    }

    /**
     * The distances at which the laps end: once around the stadium, or [every] so many meters. Away from the stadium,
     * and without one, a lap is as long as the lane.
     *
     * On the lane the way is measured between the places on it, so an error of one point is taken back by the next
     * ones. Nothing adds up: a lap that fits the stadium ends at the same place from the first one to the last.
     */
    fun lapEnds(every: Double? = null): List<Double> {
        val pose = pose
        // The points of a continued file are on some lane already.
        val there = BooleanArray(out.size) {
            pose != null && (on[it] || it < given &&
                pose.spot(out[it], shape).offset in lanes.first().first - NEAR_M..lanes.last().first + NEAR_M)
        }
        val ends = mutableListOf<Double>()
        // Laps since the last end.
        var way = 0.0
        // Along the lane: where the runner is, how far they have been and which way they run.
        var place = 0.0
        var top = 0.0
        var direction = 1
        // The last point on the lane before the runner, or only the positions, went away from it.
        var left = -1
        // Laps are counted along one line, so another lane does not move their end. Meters are those of the lane.
        fun line(i: Int) = if (every == null) shape else part(i).shape
        fun step(from: Int, i: Int, pose: Pose, plain: Double): Double {
            val line = line(i)
            val short = line.step(pose.spot(out[from], line).along, pose.spot(out[i], line).along)
            // After a long gap the runner may be laps further at the same place.
            return short + line.lap * ((direction * plain - short) / line.lap).roundToInt()
        }
        // The last [meters] of the [step] to point [i] are new. [lap] is one lap in the same meters.
        fun run(meters: Double, step: Double, lap: Double, i: Int) {
            var rest = meters / lap
            while (rest > 0 && way + rest >= 1) {
                rest -= 1 - way
                way = 0.0
                ends += out[i].distanceMeters - (out[i].distanceMeters - out[i - 1].distanceMeters) * (rest * lap / step).coerceIn(0.0, 1.0)
            }
            way += rest
        }
        for (i in 1 until out.size) {
            val plain = out[i].distanceMeters - out[i - 1].distanceMeters
            if (pose == null || !there[i] || !there[i - 1]) {
                if (there[i - 1]) left = i - 1
                run(plain, plain, every ?: part(i).shape.lap, i)
                if (pose != null && there[i] && left >= 0) {
                    // Back where the runner would be had they stayed: bad positions, not a way of its own.
                    val away = out[i].distanceMeters - out[left].distanceMeters
                    val error = step(left, i, pose, away) * direction - away
                    if (away < shape.lap && abs(error) <= AWAY_ERROR_M) run(error, abs(error), every ?: shape.lap, i)
                }
                continue
            }
            if (i == 1 || !there[i - 2]) {
                var net = 0.0
                for (k in i..minOf(i + 30, out.lastIndex)) if (there[k]) net += step(k - 1, k, pose, 0.0) else break
                direction = if (net < 0) -1 else 1
                place = 0.0
                top = 0.0
            }
            val step = step(i - 1, i, pose, plain)
            place += step
            val ahead = (place - top) * direction
            // Less than TURN_M back is an error of the positions, more is a runner who has turned around.
            if (ahead in -TURN_M..0.0) continue
            if (ahead < 0) direction = -direction
            top = place
            run(abs(ahead), maxOf(abs(step), abs(ahead)), every ?: shape.lap, i)
        }
        return ends
    }

    companion object {
        private const val METERS_PER_DEGREE = 111_195.0
        // Any such part of a lap has at least a straight with most of both bends, or a bend with parts of both straights.
        private const val SEARCH_LAPS = 0.6
        private const val STARTS = 24
        private const val TRY_MS = 3_000L
        private const val GAP_MS = 10_000L
        private const val ROUGH_M = 9.0
        private const val HUBER_M = 3.0
        private const val MEDIAN_M = 2.5
        private const val MOST_M = 5.0
        private const val LANE_TRUST = 0.02
        // Beyond the first and the last lane, for the errors.
        private const val EDGE_M = 2.0

        // Phone positions are up to 10 m off for a while on the same runs as a watch.
        private const val BORDER_M = 12.0
        private const val AWAY_M = 25.0
        private const val CLOSE_M = 5.0
        private const val NEAR_M = 8.0
        private const val LEAVE_MS = 5_000L
        private const val RETURN_M = 30.0
        private const val EDGE_POINTS = 4
        private const val FADE_POINTS = 15

        private const val TURN_M = 15.0
        private const val AWAY_ERROR_M = 40.0

        private const val SCALE_LAPS = 0.5
        // Longer than leaving and coming back take, and than the smoothing remembers.
        private const val FREEZE_MS = 60_000L
        private const val CONTEXT_MS = 90_000L
    }
}

// Position errors last for tens of seconds, so each one counts for little.
private const val WAY_SIGMA_M = 12.0
private const val JOINT_SIGMA_M = 2.0
private const val SPEED_SIGMA_MPS = 0.3
private const val WAY_ACCEL = 0.3

/** Forward-backward (RTS) smoothing of a way along a line. Returns the way and the speed at every time. */
internal fun smoothWay(times: LongArray, ways: DoubleArray, speeds: Array<Double?>,
                       sigmas: DoubleArray = DoubleArray(times.size) { WAY_SIGMA_M }): List<Pair<Double, Double>> {
    val n = times.size
    if (n == 0) return emptyList()
    // Position, speed and their covariance: pp, pv, vv.
    val filtered = Array(n) { DoubleArray(5) }
    val predicted = Array(n) { DoubleArray(5) }
    var s = doubleArrayOf(ways[0], speeds.firstOrNull { it != null } ?: 0.0, sigmas[0] * sigmas[0], 0.0, 4.0)
    for (i in 0 until n) {
        if (i > 0) {
            val dt = (times[i] - times[i - 1]) / 1000.0
            val q = WAY_ACCEL * WAY_ACCEL
            s = doubleArrayOf(s[0] + dt * s[1], s[1], s[2] + 2 * dt * s[3] + dt * dt * s[4] + q * dt * dt * dt / 3,
                s[3] + dt * s[4] + q * dt * dt / 2, s[4] + q * dt)
        }
        predicted[i] = s
        val r = sigmas[i] * sigmas[i]
        val k = s[2] + r
        val y = ways[i] - s[0]
        s = doubleArrayOf(s[0] + s[2] / k * y, s[1] + s[3] / k * y, s[2] * r / k, s[3] * r / k, s[4] - s[3] * s[3] / k)
        speeds[i]?.let { speed ->
            val rv = SPEED_SIGMA_MPS * SPEED_SIGMA_MPS
            val kv = s[4] + rv
            val e = speed - s[1]
            s = doubleArrayOf(s[0] + s[3] / kv * e, s[1] + s[4] / kv * e, s[2] - s[3] * s[3] / kv, s[3] * rv / kv, s[4] * rv / kv)
        }
        filtered[i] = s
    }
    val result = arrayOfNulls<Pair<Double, Double>>(n)
    var p = s[0]
    var v = s[1]
    result[n - 1] = p to v
    for (i in n - 2 downTo 0) {
        val f = filtered[i]
        val next = predicted[i + 1]
        val dt = (times[i + 1] - times[i]) / 1000.0
        val det = next[2] * next[4] - next[3] * next[3]
        if (det > 0) {
            // C = P Fᵀ Pp⁻¹
            val a = f[2] + dt * f[3]
            val c = f[3] + dt * f[4]
            val dp = p - next[0]
            val dv = v - next[1]
            val x = (next[4] * dp - next[3] * dv) / det
            val z = (next[2] * dv - next[3] * dp) / det
            p = f[0] + a * x + f[3] * z
            v = f[1] + c * x + f[4] * z
        } else {
            p = f[0]
            v = f[1]
        }
        result[i] = p to v
    }
    return result.map { requireNotNull(it) }
}
