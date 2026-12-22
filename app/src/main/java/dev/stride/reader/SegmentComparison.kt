package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

// Some leaderboard responses round long numeric IDs. Match only within the linked
// activity and segment, and never guess between multiple laps.
internal fun ActivityPage.matchSegment(segmentId: String, row: SegmentEffort): Segment? {
    if (row.activityId != null && row.activityId != workout.id) return null
    val candidates = segments.mapNotNull { it.segment }.filter { it.id == segmentId }
    return candidates.firstOrNull { it.effort.id == row.id } ?: candidates.singleOrNull {
        row.id.length >= 16 && row.id.toDoubleOrNull() != null &&
            it.effort.id.toDoubleOrNull() == row.id.toDoubleOrNull() && abs(it.effort.seconds - row.seconds) < 1
    }
}

// Resolve the exact lap even when the comparison row comes from a different activity.
internal fun ActivityPage.exportEffort(segmentId: String, reference: SegmentEffort): SegmentEffort? {
    val match = matchSegment(segmentId, reference)?.effort ?: return null
    if (match.range == null || abs(match.seconds - reference.seconds) >= 1) return null
    return match.copy(startInstant = match.startInstant ?: reference.startInstant,
        date = reference.date.takeIf { it.contains('T') } ?: match.date)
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

internal class ComparisonUnavailable(val reason: String) : Exception()

internal suspend fun Layer.ProfileSegment.againstLeader(board: SegmentPage, viewer: String?,
                                                        personal: suspend () -> SegmentEffort?): Layer.Comparison {
    val leader = board.rows.firstOrNull { it.rank == 1 }
        ?: board.rows.firstOrNull()?.takeIf { it.rank == null }
        ?: throw ComparisonUnavailable("Результат лидера недоступен")
    // On another athlete's profile only the signed-in viewer's result belongs in the first slot.
    val own = if (mine) {
        // The leaderboard supplies the activity ID but often omits the profile photo.
        val ranked = board.rows.firstOrNull { it.id == effort.id } ?: effort
        val owner = effort.person
        if (owner?.avatar != null && (ranked.person == null || ranked.person.id == owner.id)) {
            ranked.copy(person = owner)
        } else ranked
    } else board.rows.firstOrNull { viewer != null && it.person?.id == viewer } ?: board.record ?: personal()
    if (own == null) throw ComparisonUnavailable("Нет доступного личного результата на этом сегменте")
    val pair = withPersonalResult(own, listOf(leader))
    if (pair.isEmpty() || viewer != null && leader.person?.id == viewer) {
        throw ComparisonUnavailable("Вы уже лидируете на этом сегменте")
    }
    return Layer.Comparison(segmentId, sport, pair, own.id)
}

private suspend fun Layer.ProfileSegment.comparison(store: FeedStore): Layer.Comparison {
    val board = SegmentApi.board(segmentId, null, BoardFilter.ALL, 1)
    return againstLeader(board, store.ownerId) {
        val info = SegmentApi.mapSegment(segmentId)
        info.record ?: if (info.hasPersonalResult) {
            SegmentApi.board(segmentId, info.meters, BoardFilter.MINE, 1)
                .bestForViewer(info.viewer ?: store.ownerId)
        } else null
    }
}

private data class LinkedEffort(val page: ActivityPage, val segment: Segment, val comparison: Layer.Comparison?)

@Composable
internal fun LinkedSegmentScreen(layer: Layer.LinkedSegment, timeline: TimelineState, expired: () -> Unit) {
    var loaded by retain("effort.loaded") { mutableStateOf<LinkedEffort?>(null) }
    var profile by retain("effort.profile") { mutableStateOf<Profile?>(null) }
    var failure by retain("effort.failure") { mutableStateOf<String?>(null) }
    var retry by retain("effort.retry") { mutableIntStateOf(0) }
    LoadOnce("effort", retry) {
        failure = null
        try {
            val target = if (layer is Layer.ProfileSegment && layer.compare) layer.comparison(timeline.store) else layer
            val comparison = target as? Layer.Comparison
            val first = target.effort
            val id = SegmentApi.effortActivity(first)
            val item = first.workout(id, target.sport, target.mine)
            val details = if (timeline.demo) {
                val segment = sampleSegments().first().segment!!.copy(effort = first)
                ActivityPage(item, false, segments = listOf(ResultRow(segment.name, "", segment = segment)))
            } else ActivityApi.details(item)
            val match = requireNotNull(details.matchSegment(layer.segmentId, first))
            val selected = if (comparison == null) match else match.copy(
                effort = first.copy(range = match.effort.range, activityId = details.workout.id))
            loaded = LinkedEffort(details, selected, comparison)
            profile = if (timeline.demo) sampleProfile()
                else ActivityApi.profile(details.workout, details.streams, keepStreams = true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (e: ComparisonUnavailable) {
            failure = e.reason
        } catch (_: Exception) {
            failure = "Не удалось открыть прохождение"
        }
    }
    val result = loaded
    if (result == null) {
        Overlay {
            TopBar(if (layer is Layer.ProfileSegment && !layer.compare) "Segment" else "Analyze Effort", timeline::pop)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (failure != null) TextButton({ retry++ }) { Text("$failure · Повторить") }
                else CircularProgressIndicator()
            }
        }
        return
    }
    SegmentScreens(result.segment, result.page, profile, null, timeline, expired, result.comparison, timeline::pop)
}
