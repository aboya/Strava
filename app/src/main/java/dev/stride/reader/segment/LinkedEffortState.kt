package dev.stride.reader.segment

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.feed.FeedStore

private suspend fun Layer.ProfileSegment.comparison(store: FeedStore, segments: SegmentApi): Layer.Comparison {
    val board = segments.board(segmentId, null, BoardFilter.ALL, 1)
    return againstLeader(board, store.ownerId) {
        val info = segments.mapSegment(segmentId)
        info.record ?: if (info.hasPersonalResult) {
            segments.board(segmentId, info.meters, BoardFilter.MINE, 1)
                .bestForViewer(info.viewer ?: store.ownerId)
        } else null
    }
}

internal data class LinkedEffort(val page: ActivityPage, val segment: Segment, val comparison: Layer.Comparison?)

/** An effort opened by a link, a profile or a leaderboard: the workout it belongs to, the exact lap and its streams. */
internal class LinkedEffortState(
    private val layer: Layer.LinkedSegment,
    private val store: FeedStore,
    private val demo: Boolean,
    private val segments: SegmentApi,
    private val activities: ActivityApi
) {
    var version by mutableIntStateOf(0)
        private set
    var loaded by mutableStateOf<LinkedEffort?>(null)
        private set
    var profile by mutableStateOf<Profile?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set

    fun reload() {
        version++
    }

    suspend fun load() {
        failure = null
        guarded {
            val target = if (layer is Layer.ProfileSegment && layer.compare) layer.comparison(store, segments) else layer
            val comparison = target as? Layer.Comparison
            val first = target.effort
            val item = first.workout(segments.effortActivity(first), target.sport, target.mine)
            val details = if (demo) {
                val segment = sampleSegments().first().segment!!.copy(effort = first)
                ActivityPage(item, false, segments = listOf(ResultRow(segment.name, "", segment = segment)))
            } else activities.details(item)
            val match = requireNotNull(details.matchSegment(layer.segmentId, first))
            val selected = if (comparison == null) match else match.copy(
                effort = first.copy(range = match.effort.range, activityId = details.workout.id))
            loaded = LinkedEffort(details, selected, comparison)
            profile = if (demo) sampleProfile() else activities.profile(details.workout, details.streams, keepStreams = true)
        }.onFailure {
            failure = when (it) {
                is LoginRequired -> null
                is ComparisonUnavailable -> it.reason
                else -> localized(R.string.effort_open_failed)
            }
        }
    }
}
