package dev.stride.reader

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

// Some leaderboard responses round long numeric IDs. Match only within the linked
// activity and segment, and never guess between multiple laps.
internal fun Details.matchSegment(segmentId: String, row: SegmentEffort): Segment? {
    if (row.activityId != null && row.activityId != workout.id) return null
    val candidates = segments.mapNotNull { it.segment }.filter { it.id == segmentId }
    return candidates.firstOrNull { it.effort.id == row.id } ?: candidates.singleOrNull {
        row.id.length >= 16 && row.id.toDoubleOrNull() != null &&
            it.effort.id.toDoubleOrNull() == row.id.toDoubleOrNull() && abs(it.effort.seconds - row.seconds) < 1
    }
}

internal const val MAX_BOARD_ROWS = 5

internal class BoardSelection {
    var ids by mutableStateOf(emptySet<String>())
        private set

    fun toggle(row: SegmentEffort) {
        if (row.id in ids) ids -= row.id
        else if (ids.size < MAX_BOARD_ROWS) ids += row.id
    }

    fun clear() { ids = emptySet() }

    // The order of taps must not affect the reference workout.
    fun ordered(rows: List<SegmentEffort>) = rows.filter { it.id in ids }
}

internal fun SegmentBoard.personalResult(filter: BoardFilter, viewer: String?, pr: SegmentEffort?): SegmentEffort? {
    val mine = rows.firstOrNull { viewer != null && it.person?.id == viewer }
    if (mine != null) return mine
    val best = record ?: pr ?: return null
    rows.firstOrNull { it.id == best.id }?.let { return it }
    // A personal best in the overall standings need not belong to a gender-specific board.
    if (record == null && filter != BoardFilter.ALL && personalRank == null) return null
    return best.copy(rank = personalRank ?: best.rank)
}

internal fun withPersonalResult(mine: SegmentEffort?, selected: List<SegmentEffort>): List<SegmentEffort> {
    if (mine == null) return emptyList()
    val others = selected.filterNot { it.id == mine.id || mine.person != null && it.person?.id == mine.person.id }
    return if (others.isEmpty()) emptyList() else listOf(mine) + others
}

// Only use a complete personal page or an explicitly ranked best effort.
internal fun SegmentPage.bestForViewer(viewer: String?): SegmentEffort? {
    if (rows.any { it.person != null && it.person.id != viewer }) return null
    return record ?: rows.firstOrNull { it.rank == 1 }
        ?: if (!more && (total ?: rows.size) == rows.size) rows.minByOrNull { it.seconds } else null
}

@Composable
internal fun ComparisonScreen(layer: Layer.Comparison, timeline: TimelineState, expired: () -> Unit) {
    val first = layer.attempts.first()
    var page by remember { mutableStateOf<Details?>(null) }
    var profile by remember { mutableStateOf<Profile?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(retry) {
        failed = false
        try {
            val id = Workouts.segmentActivity(first)
            val item = first.workout(id, layer.sport, first.id == layer.personalId)
            val details = if (timeline.demo) {
                val segment = sampleSegments().first().segment!!.copy(effort = first)
                Details(item, false, segments = listOf(ResultRow(segment.name, "", segment = segment)))
            } else Workouts.details(item)
            requireNotNull(details.matchSegment(layer.segmentId, first))
            page = details
            profile = if (timeline.demo) sampleProfile()
                else Workouts.profile(details.workout, details.streams, keepStreams = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            failed = true
        }
    }
    val details = page
    if (details == null) {
        Overlay {
            TopBar("Analyze Effort", timeline::pop)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (failed) TextButton({ retry++ }) { Text("Не удалось открыть прохождение · Повторить") }
                else CircularProgressIndicator()
            }
        }
        return
    }
    val segment = remember(details) {
        val match = requireNotNull(details.matchSegment(layer.segmentId, first))
        match.copy(effort = first.copy(range = match.effort.range, activityId = details.workout.id))
    }
    SegmentScreens(segment, details, profile, null, timeline, expired, layer, timeline::pop)
}
