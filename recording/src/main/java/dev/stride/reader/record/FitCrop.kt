package dev.stride.reader.record

import java.nio.channels.FileChannel

/**
 * Writes the points [start]..[end] of a finished recording as a new, finalized FIT file. The distance and the clock
 * begin at the first kept point, pauses inside the range stay pauses, and the laps, climb and totals are counted
 * again. The points are already smoothed, so nothing is smoothed here.
 */
object FitCrop {
    /** [src] must be readable. Writes into the empty [channel]; does not touch the source. */
    fun write(channel: FileChannel, src: FitSummary, start: Int, end: Int, productName: String = DEFAULT_PRODUCT_NAME) {
        require(start in src.records.indices && end in src.records.indices && start < end) { "crop range" }
        val kept = src.records.subList(start, end + 1)
        val first = kept.first()
        val writer = FitWriter(channel, src.sport, first.timestampMs, indoor = src.indoor, track = src.track, productName = productName)
        val pauses = pauses(src, first.timestampMs, kept.last().timestampMs)
        var next = 0
        for (r in kept) {
            // Times are whole seconds: a point in the second of a stop came before it, in the second of a start after it.
            while (next < pauses.size && pauses[next].let { if (it.start) it.timeMs <= r.timestampMs else it.timeMs < r.timestampMs }) {
                writer.writeTimerEvent(pauses[next].timeMs, pauses[next].start)
                next++
            }
            writer.appendRecord(r.copy(distanceMeters = (r.distanceMeters - first.distanceMeters).coerceAtLeast(0.0)))
        }
        writer.finalizeFile(kept.last().timestampMs, lapRule = src.lapRule().from(first.distanceMeters))
    }

    // The stops and starts between two kept points, in turn. The new file is running from its first point.
    private fun pauses(src: FitSummary, fromMs: Long, toMs: Long): List<TimerEvent> {
        val result = mutableListOf<TimerEvent>()
        var running = true
        for (event in src.timerEvents) {
            if (event.timeMs < fromMs || event.timeMs >= toMs) continue
            if (event.start && running) {
                if (event.timeMs == fromMs) continue
                // The process was killed: there is no stop, the time ran up to the last point before the restart.
                val last = src.records.lastOrNull { it.timestampMs <= event.timeMs }?.timestampMs ?: continue
                result += TimerEvent(maxOf(last, fromMs), false)
                result += event
            } else if (event.start != running) {
                result += event
                running = event.start
            }
        }
        return result
    }
}
