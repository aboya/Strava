package dev.stride.reader

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

// The original activity always has priority. Keep its replacement stable while seeking.
internal fun flybyLeader(main: FlybyTrack, selected: List<FlybyTrack>): FlybyTrack? {
    if (main in selected) return main
    return selected.maxByOrNull { minOf(main.end, it.end) - maxOf(main.start, it.start) }
}

// Each row says when the participant passed a point sampled on the reference route.
// Invert this correspondence at the participant's current position, preserving breaks.
internal class FlybyGaps(reference: FlybyTrack, participant: FlybyTrack) {
    private val spans = mutableListOf<List<FlybyMatch>>()

    init {
        var run = mutableListOf<FlybyMatch>()
        var length = 0.0
        fun finish() {
            // A single crossing of paths does not establish a common course.
            if (length >= 30.0) spans.add(run)
            run = mutableListOf()
            length = 0.0
        }
        for ((a, b) in participant.matches.zipWithNext()) {
            // After a U-turn, a rejected match may refer to a later passage than
            // the start of the next valid stretch. Check time order within each stretch.
            val meters = sharedMeters(reference, participant, a, b)
            if (meters == null) {
                finish()
                continue
            }
            if (run.isEmpty()) run.add(a)
            run.add(b)
            length += meters
        }
        finish()
    }

    fun passageCount(time: Double) = spans.count { time in it.first().time..it.last().time }

    // Positive when the reference reaches this place later.
    fun ahead(time: Double): Int? {
        // Two confirmed passages at this instant would make the gap ambiguous.
        val span = spans.singleOrNull { time in it.first().time..it.last().time } ?: return null
        val i = span.binarySearchBy(time) { it.time }
        if (i >= 0) return (span[i].reference - time).roundToInt()
        val a = span[-i - 2]
        val b = span[-i - 1]
        val fraction = (time - a.time) / (b.time - a.time)
        return (a.reference + fraction * (b.reference - a.reference) - time).roundToInt()
    }
}

internal fun sharedMeters(reference: FlybyTrack, participant: FlybyTrack, a: FlybyMatch, b: FlybyMatch,
                          onRejected: (String) -> Unit = {}): Double? {
    fun reject(reason: String): Double? {
        onRejected(reason)
        return null
    }
    val dt = b.time - a.time
    val dr = b.reference - a.reference
    // Consecutive reference fixes can span multiple participant fixes. Limit gaps
    // between actual GPS samples, not the time it took to cover the same distance.
    if (dt <= 0 || dr <= 0) return reject("time_order")
    if (!reference.continuous(a.reference, b.reference) || !participant.continuous(a.time, b.time)) return reject("track_break")
    // Strava omits unmatched reference samples. Never bridge the missing section.
    val index = reference.times.binarySearch(a.reference)
    if (index < 0 || reference.times.getOrNull(index + 1) != b.reference) return reject("missing_match")
    if (dr > 60) return reject("reference_pause")
    val r0 = reference.at(a.reference) ?: return reject("track_break")
    val r1 = reference.at(b.reference) ?: return reject("track_break")
    val p0 = participant.at(a.time) ?: return reject("track_break")
    val p1 = participant.at(b.time) ?: return reject("track_break")
    val scale = 40_075_017 * cos(Math.toRadians(r0.latitude))
    fun meters(x: MapPoint, y: MapPoint) = hypot(x.x - y.x, x.y - y.y) * scale
    val distance = meters(r0, r1)
    if (distance < .25 * dr || meters(p0, p1) < .25 * dt) return reject("stopped")
    if ((r1.x - r0.x) * (p1.x - p0.x) + (r1.y - r0.y) * (p1.y - p0.y) <= 0) return reject("direction")
    if (meters(r0, p0) > 25 || meters(r1, p1) > 25) return reject("separation")
    // Check inside the interval too. Its endpoints can coincide on either side of a detour.
    fun near(time: Double): Boolean {
        val p = participant.at(time) ?: return false
        val r = reference.at(a.reference + (time - a.time) / dt * dr) ?: return false
        return meters(p, r) <= 25
    }
    if (!near(a.time + dt / 2)) return reject("detour")
    val first = participant.times.binarySearch(a.time)
    var i = if (first < 0) -first - 1 else first + 1
    while (i < participant.times.size) {
        val t = participant.times[i]
        val previous = participant.times[i - 1]
        if (t - previous > 60) return reject("participant_pause")
        val from = maxOf(previous, a.time)
        val to = minOf(t, b.time)
        if (to - from >= 10) {
            val start = participant.at(from) ?: return reject("track_break")
            val end = participant.at(to) ?: return reject("track_break")
            if (meters(start, end) < .25 * (to - from)) return reject("stopped")
        }
        if (t >= b.time) break
        if (!near(t)) return reject("detour")
        i++
    }
    return distance
}
