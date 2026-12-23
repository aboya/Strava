package dev.stride.reader.segment

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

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
    val others = selected.filterNot { it.id == mine.id || mine.person?.id?.let { id -> it.person?.id == id } == true }
    return if (others.isEmpty()) emptyList() else listOf(mine) + others
}

// Only use a complete personal page or an explicitly ranked best effort.
internal fun SegmentPage.bestForViewer(viewer: String?): SegmentEffort? {
    if (rows.any { it.person?.let { person -> person.id != viewer } == true }) return null
    return record ?: rows.firstOrNull { it.rank == 1 }
        ?: if (!more && (total ?: rows.size) == rows.size) rows.minByOrNull { it.seconds } else null
}

internal class ComparisonUnavailable(val reason: String) : Exception()

internal suspend fun Layer.ProfileSegment.againstLeader(board: SegmentPage, viewer: String?,
                                                        personal: suspend () -> SegmentEffort?): Layer.Comparison {
    val leader = board.rows.firstOrNull { it.rank == 1 }
        ?: board.rows.firstOrNull()?.takeIf { it.rank == null }
        ?: throw ComparisonUnavailable(localized(R.string.leader_result_unavailable))
    // On another athlete's profile only the signed-in viewer's result belongs in the first slot.
    val own = if (mine) {
        // The leaderboard supplies the activity ID but often omits the profile photo.
        val ranked = board.rows.firstOrNull { it.id == effort.id } ?: effort
        val owner = effort.person
        if (owner?.avatar != null && (ranked.person?.id ?: owner.id) == owner.id) {
            ranked.copy(person = owner)
        } else ranked
    } else board.rows.firstOrNull { viewer != null && it.person?.id == viewer } ?: board.record ?: personal()
    if (own == null) throw ComparisonUnavailable(localized(R.string.own_result_missing))
    val pair = withPersonalResult(own, listOf(leader))
    if (pair.isEmpty() || viewer != null && leader.person?.id == viewer) {
        throw ComparisonUnavailable(localized(R.string.already_leading))
    }
    return Layer.Comparison(segmentId, sport, pair, own.id)
}

@Composable
internal fun LinkedSegmentScreen(layer: Layer.LinkedSegment, timeline: TimelineState) {
    val account = LocalAccount.current
    val state = retain("effort") { LinkedEffortState(layer, timeline.store, timeline.demo, account.segments, account.activities) }
    LoadOnce("effort", state.version) { state.load() }
    val result = state.loaded
    if (result == null) {
        Overlay {
            TopBar(if (layer is Layer.ProfileSegment && !layer.compare) "Segment" else "Analyze Effort", timeline.nav::pop)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (state.failure != null) TextButton({ state.reload() }) { Text(stringResource(R.string.failure_retry, state.failure.orEmpty())) }
                else CircularProgressIndicator()
            }
        }
        return
    }
    SegmentScreens(result.segment, result.page, state.profile, null, timeline, result.comparison, timeline.nav::pop)
}
