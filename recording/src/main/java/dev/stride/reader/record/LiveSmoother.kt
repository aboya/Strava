package dev.stride.reader.record

/**
 * A fixed-lag live realization of [smoothRecords]. During recording the newest [lagMs] of points keep changing
 * as more fixes arrive; once a point is older than that it is **finalized** — smoothed once, with the very same
 * algorithm the stop-time pass uses, and never moved again. So the file and the distance on the screen are
 * already correct, and pressing Stop no longer jumps the number.
 *
 * Why it matches the stop-time pass: the backward (RTS) pass of [TrackSmoother], and the raw-GPS blend and turn
 * windows of [smoothRecords], only look a few seconds into the future (the turn window is 8 s). A point that is
 * [lagMs] old therefore already sees the same near future the full pass would give it, as long as [windowMs]
 * reaches enough further back and forward than the smoother's memory. The tail flush at [finish] closes the gap
 * for the last [lagMs], exactly as the stop-time pass does for the end of the track.
 *
 * Positions and distances are kept as [smoothRecords] produces them: a finalized point keeps its smoothed
 * distance, and later windows accumulate from it, so the live total never drifts from the finalized track.
 */
class LiveSmoother(
    private val sport: WorkoutSport,
    private val lagMs: Long = DEFAULT_LAG_MS,
    private val windowMs: Long = DEFAULT_WINDOW_MS
) {
    // Records as the filter left them (its EMA and spline applied). [update] tracks the filter's tail rewrites;
    // frozen points (index < finalizedCount) are never touched again.
    private val raw = mutableListOf<FitRecord>()
    // Finalized smoothed position and cumulative distance, one per index in [0, finalizedCount).
    private val finalLat = mutableListOf<Double>()
    private val finalLon = mutableListOf<Double>()
    private val finalDist = mutableListOf<Double>()

    var finalizedCount = 0
        private set

    /**
     * [finalized] are (index, smoothed record) pairs to persist in place; [points] is the whole track as it
     * should be drawn now (finalized points plus the smoothed, still-moving tail); [distanceMeters] is the
     * corrected distance to show.
     */
    data class Result(
        val finalized: List<Pair<Int, FitRecord>>,
        val points: List<FitRecord>,
        val distanceMeters: Double
    )

    /** Preloads a resumed recording's existing records as already-finalized, so new indices line up with the file. */
    fun seed(records: List<FitRecord>) {
        for (r in records) {
            raw.add(r)
            finalLat.add(r.lat)
            finalLon.add(r.lon)
            finalDist.add(r.distanceMeters)
        }
        finalizedCount = records.size
    }

    /** A freshly accepted record from the filter. Append, then [advance]. */
    fun append(record: FitRecord) {
        raw.add(record)
    }

    /** The filter rewrote a tail point (its spline pass). Frozen points keep their finalized value. */
    fun update(index: Int, record: FitRecord) {
        if (index in finalizedCount until raw.size) raw[index] = record
    }

    /** Append one record and advance, for tests and simple callers. */
    fun add(record: FitRecord, gps: List<TrackObservation> = emptyList(), turns: TurnTrack? = null): Result {
        append(record)
        return advance(record.timestampMs, gps, turns)
    }

    /** At Stop: finalize everything left, so the tail gets the same treatment the end of a stop-time pass does. */
    fun finish(gps: List<TrackObservation> = emptyList(), turns: TurnTrack? = null): Result {
        val last = raw.lastOrNull()?.timestampMs ?: return Result(emptyList(), emptyList(), currentDistance())
        // A time far enough ahead that the lag threshold covers the last point.
        return advance(last + lagMs + 1, gps, turns)
    }

    private fun currentDistance() = finalDist.lastOrNull() ?: raw.lastOrNull()?.distanceMeters ?: 0.0

    /** Re-smooth the trailing window, finalize points older than the lag, and report the live track and distance. */
    fun advance(nowMs: Long, gps: List<TrackObservation> = emptyList(), turns: TurnTrack? = null): Result {
        if (raw.isEmpty()) return Result(emptyList(), emptyList(), 0.0)

        // The window starts at a finalized anchor whose distance is fixed, so forward accumulation stays exact.
        val windowStart = nowMs - windowMs
        var anchor = (finalizedCount - 1).coerceAtLeast(0)
        while (anchor > 0 && raw[anchor].timestampMs > windowStart) anchor--

        // Smooth the raw window jointly, exactly as the stop-time pass smooths the whole raw track. Feeding raw
        // (not the frozen output) keeps each window a clean joint fit, so the distance never inflates from
        // pairing an older, noisier point with a fresh one. sm[k] is the smoothed global index anchor + k; its
        // base distance is raw[anchor]'s, so only distance *deltas* within the window are used below.
        // Upper-bounded at [nowMs] so a caller that holds the whole track (a replay) cannot leak future fixes.
        val windowGps = if (gps.isEmpty()) gps else gps.filter { it.timeMs in (raw[anchor].timestampMs - 2_000L)..nowMs }
        val sm = smoothRecords(raw.subList(anchor, raw.size), sport, windowGps, turns)

        // Finalize contiguous points that have aged past the lag. A point's distance is the previous finalized
        // distance plus this window's own smoothed delta, so it never jumps back and tracks the stop-time total.
        val threshold = nowMs - lagMs
        val newlyFinal = mutableListOf<Pair<Int, FitRecord>>()
        for (k in sm.indices) {
            val gi = anchor + k
            if (gi < finalizedCount) continue
            if (gi != finalizedCount) break
            if (raw[gi].timestampMs > threshold) break
            val d = if (gi == 0) raw[0].distanceMeters
            else finalDist[gi - 1] + (sm[k].distanceMeters - sm[k - 1].distanceMeters)
            finalLat.add(sm[k].lat)
            finalLon.add(sm[k].lon)
            finalDist.add(d)
            finalizedCount = gi + 1
            newlyFinal.add(gi to sm[k].copy(distanceMeters = d))
        }

        // The whole track as it should look now: frozen head + freshly smoothed window. Finalized points keep
        // their frozen distance; the still-moving tail chains this window's smoothed deltas onto it.
        val points = ArrayList<FitRecord>(raw.size)
        for (i in 0 until anchor) points.add(raw[i].copy(lat = finalLat[i], lon = finalLon[i], distanceMeters = finalDist[i]))
        for (k in sm.indices) {
            val gi = anchor + k
            val d = when {
                gi < finalizedCount -> finalDist[gi]
                points.isEmpty() -> raw[gi].distanceMeters
                else -> points.last().distanceMeters + (sm[k].distanceMeters - sm[k - 1].distanceMeters)
            }
            points.add(sm[k].copy(distanceMeters = d))
        }
        return Result(newlyFinal, points, points.last().distanceMeters)
    }

    companion object {
        // Covers the 8 s turn window plus the backward pass's short memory; ~5 s of that is the on-screen lag.
        const val DEFAULT_LAG_MS = 10_000L
        const val DEFAULT_WINDOW_MS = 45_000L
    }
}
