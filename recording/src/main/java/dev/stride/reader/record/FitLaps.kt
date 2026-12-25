package dev.stride.reader.record

import kotlin.math.roundToInt

/** A lap as a FIT file keeps it. [startMeters] is the sum of the laps before it. */
data class FitLap(
    val startMs: Long, val endMs: Long, val timerMs: Long, val startMeters: Double, val meters: Double, val heartRate: Int?
) {
    val endMeters get() = startMeters + meters
}

/** A lap to be written: its bounds and the records inside. Times are of the clock, [timerMs] is without pauses. */
internal class LapCut(
    val startMs: Long, val endMs: Long, val timerMs: Long, val meters: Double, val records: List<FitRecord>,
    val ascentMeters: Double, val descentMeters: Double, val byDistance: Boolean
)

const val LAP_METERS = 1000.0

/** Where the laps end: at the distances [ends], or without them [every] so many meters. */
data class LapRule(val every: Double = LAP_METERS, val ends: List<Double>? = null) {
    /** For the same track from [meters] on. */
    fun from(meters: Double) = copy(ends = ends?.map { it - meters }?.filter { it > 0.01 })
}

/** As the file is cut already. Only a run on a stadium has other laps than kilometers. */
internal fun FitSummary.lapRule(): LapRule {
    return if (!track || laps.size < 2) LapRule() else LapRule(ends = laps.dropLast(1).map { it.endMeters })
}

/**
 * Laps of a finished run, as a watch cuts them: by the [rule] and the rest. A crossing between two records is
 * interpolated. The laps cover the whole recording, so their timers add up to [timerMs].
 */
internal fun cutLaps(records: List<FitRecord>, events: List<TimerEvent>, startMs: Long, endMs: Long, timerMs: Long,
                     rule: LapRule = LapRule()): List<LapCut> {
    val active = activeTimes(records, events, startMs)
    val laps = mutableListOf<LapCut>()
    val climb = ClimbCounter()
    var from = 0
    var lapStart = startMs
    var lapTimer = 0L
    var lapMeter = 0.0
    var ascent = 0.0
    var descent = 0.0
    val ends = rule.ends?.sorted()?.iterator()
    fun next(): Double {
        if (ends == null) return lapMeter + rule.every
        while (ends.hasNext()) ends.next().let { if (it > lapMeter + 0.01) return it }
        return Double.MAX_VALUE
    }
    var target = next()

    fun close(until: Int, atMs: Long, atTimer: Long, atMeters: Double, byDistance: Boolean) {
        laps += LapCut(lapStart, atMs, atTimer - lapTimer, atMeters - lapMeter, records.subList(from, until),
            climb.ascentMeters - ascent, climb.descentMeters - descent, byDistance)
        from = until
        lapStart = atMs
        lapTimer = atTimer
        lapMeter = atMeters
        ascent = climb.ascentMeters
        descent = climb.descentMeters
    }

    for (i in records.indices) {
        val curr = records[i]
        if (i > 0) {
            val prev = records[i - 1]
            val step = curr.distanceMeters - prev.distanceMeters
            while (step > 0 && curr.distanceMeters >= target) {
                val share = ((target - prev.distanceMeters) / step).coerceIn(0.0, 1.0)
                fun between(a: Long, b: Long) = a + ((b - a) * share).toLong()
                close(i, between(prev.timestampMs, curr.timestampMs).coerceAtLeast(lapStart),
                    between(active[i - 1], active[i]).coerceIn(lapTimer, maxOf(lapTimer, timerMs)), target, byDistance = true)
                target = next()
            }
        }
        climb.add(curr.altitudeMeters)
    }
    val total = maxOf(records.lastOrNull()?.distanceMeters ?: 0.0, lapMeter)
    close(records.size, maxOf(endMs, lapStart), maxOf(timerMs, lapTimer), total, byDistance = false)
    return laps
}

/** The timer at every record. */
internal fun activeTimes(records: List<FitRecord>, events: List<TimerEvent>, startMs: Long): List<Long> {
    val first = records.firstOrNull() ?: return emptyList()
    // Files of the first versions have no event at the start.
    val known = if (events.any { it.start && it.timeMs <= first.timestampMs }) events
        else listOf(TimerEvent(minOf(startMs, first.timestampMs), true)) + events
    val timer = FitTimer()
    var next = 0
    var previous: Long? = null
    return records.map { point ->
        while (next < known.size && known[next].timeMs <= point.timestampMs) {
            val event = known[next++]
            timer.event(event.timeMs, event.start, previous)
        }
        previous = point.timestampMs
        timer.value(point.timestampMs)
    }
}

internal fun List<Int>.averageOrNull() = if (isEmpty()) null else average().roundToInt()

/** The part of the track that [lap] covers, latitude to longitude, with its ends interpolated between the records. */
fun lapPath(records: List<FitRecord>, lap: FitLap): List<Pair<Double, Double>> {
    val placed = records.filter { it.hasPosition }
    fun at(meters: Double): Pair<Double, Double>? {
        val i = placed.indexOfFirst { it.distanceMeters >= meters }
        // The sum of the laps is rounded and may end a little after the last record.
        if (i < 0) return placed.lastOrNull()?.let { it.lat to it.lon }
        val b = placed[i]
        val a = placed.getOrNull(i - 1) ?: return b.lat to b.lon
        val share = (meters - a.distanceMeters) / (b.distanceMeters - a.distanceMeters)
        return a.lat + (b.lat - a.lat) * share to a.lon + (b.lon - a.lon) * share
    }
    val start = at(lap.startMeters) ?: return emptyList()
    val end = at(lap.endMeters) ?: return emptyList()
    val inside = placed.filter { it.distanceMeters > lap.startMeters && it.distanceMeters < lap.endMeters }
    return listOf(start) + inside.map { it.lat to it.lon } + end
}
