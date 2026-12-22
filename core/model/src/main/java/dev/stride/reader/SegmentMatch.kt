package dev.stride.reader

import kotlin.math.abs

// Some leaderboard responses round long numeric IDs. Match only within the linked
// activity and segment, and never guess between multiple laps.
fun ActivityPage.matchSegment(segmentId: String, row: SegmentEffort): Segment? {
    if (row.activityId != null && row.activityId != workout.id) return null
    val candidates = segments.mapNotNull { it.segment }.filter { it.id == segmentId }
    return candidates.firstOrNull { it.effort.id == row.id } ?: candidates.singleOrNull {
        row.id.length >= 16 && row.id.toDoubleOrNull() != null &&
            it.effort.id.toDoubleOrNull() == row.id.toDoubleOrNull() && abs(it.effort.seconds - row.seconds) < 1
    }
}

// Resolve the exact lap even when the comparison row comes from a different activity.
fun ActivityPage.exportEffort(segmentId: String, reference: SegmentEffort): SegmentEffort? {
    val match = matchSegment(segmentId, reference)?.effort ?: return null
    if (match.range == null || abs(match.seconds - reference.seconds) >= 1) return null
    return match.copy(startInstant = match.startInstant ?: reference.startInstant,
        date = reference.date.takeIf { it.contains('T') } ?: match.date)
}
