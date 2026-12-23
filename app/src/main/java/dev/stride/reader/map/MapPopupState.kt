package dev.stride.reader.map

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.segment.bestForViewer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// The requests of a map card. Tests and probes give their own.
internal interface MapPopupRequests {
    suspend fun mapSegment(id: String): MapSegment
    suspend fun mapBoard(item: ExploreLine, filter: BoardFilter, index: Int): SegmentPage
    suspend fun effortActivity(row: SegmentEffort): String
    suspend fun effortGpx(segmentId: String, leader: SegmentEffort): GpxTrack
}

internal class MapPopupApi(private val segments: SegmentApi, private val activities: ActivityApi) : MapPopupRequests {
    override suspend fun mapSegment(id: String) = segments.mapSegment(id)
    override suspend fun mapBoard(item: ExploreLine, filter: BoardFilter, index: Int) = segments.mapBoard(item, filter, index)
    override suspend fun effortActivity(row: SegmentEffort) = segments.effortActivity(row)
    override suspend fun effortGpx(segmentId: String, leader: SegmentEffort) = activities.effortGpx(segmentId, leader)
}

internal val ExploreLine.sportName get() = Sport.labels[sport] ?: localized(R.string.workout)

// The activity behind a leaderboard row of a map segment.
internal suspend fun MapPopupRequests.effortWorkout(item: ExploreLine, row: SegmentEffort, ownerId: String?,
                                                    personal: Boolean = false): Workout {
    val id = effortActivity(row)
    val mine = personal || row.person?.id?.let { it == ownerId } == true
    return row.workout(id, item.sportName, mine)
}

/**
 * The card of a selected map line without Compose UI: segment details, the personal record,
 * opening a result and the GPX export. Segment details live in [MapBrowser.details], so the leaderboard
 * and the map share them. Only one of opening and exporting runs at a time.
 */
internal class MapPopupState(
    private val scope: CoroutineScope,
    private val browser: MapBrowser,
    val item: ExploreLine,
    private val ownerId: String?,
    private val api: MapPopupRequests
) {
    var segmentFailure by mutableStateOf<Failure?>(null)
        private set
    // The screen keys the segment request on it.
    var attempt by mutableIntStateOf(0)
        private set
    var opening by mutableStateOf(false)
        private set
    var message by mutableStateOf("")

    val details get() = browser.details
    val busy get() = browser.exporting || opening
    val loadingSegment get() = item.segment && details == null && segmentFailure == null

    suspend fun loadSegment() {
        if (!item.segment || browser.details != null) return
        segmentFailure = null
        guarded { api.mapSegment(item.id) }
            .onSuccess { if (browser.selected?.id == item.id) browser.details = it }
            .onFailure { if (it !is LoginRequired) segmentFailure = Failure.of(it) }
    }

    fun retrySegment() {
        segmentFailure = null
        attempt++
    }

    // The map page says a personal result exists but not which one. The personal board has it.
    suspend fun loadRecord() {
        val shown = browser.details ?: return
        if (!shown.hasPersonalResult || shown.record != null) return
        // Some accounts cannot load the personal board. The public segment stays available.
        val board = guarded { api.mapBoard(item, BoardFilter.MINE, 1) }.getOrElse { return }
        val best = board.bestForViewer(shown.viewer ?: ownerId) ?: return
        if (browser.details === shown) browser.details = shown.copy(record = best)
    }

    fun open(row: SegmentEffort, show: (Workout) -> Unit) {
        if (busy) return
        opening = true
        scope.launch {
            try {
                action(localized(R.string.workout_open_failed), { message = it }) {
                    api.effortWorkout(item, row, ownerId, personal = row == details?.record)
                }?.let(show)
            } finally {
                opening = false
            }
        }
    }

    // A segment exports the leader's full activity with timestamps, a route its own lines.
    fun export(save: suspend (String, GpxTrack) -> String) {
        if (browser.exporting) return
        val leader = details?.leader
        if (item.segment && leader == null) return
        browser.exporting = true
        message = ""
        scope.launch {
            try {
                val what = if (item.segment) localized(R.string.leader_track_failed)
                    else localized(R.string.gpx_prepare_failed)
                action(what, { message = it }) {
                    save(item.name, if (item.segment) api.effortGpx(item.id, requireNotNull(leader)) else GpxTrack(item.lines))
                }?.let { message = it }
            } finally {
                browser.exporting = false
            }
        }
    }
}
