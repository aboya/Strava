package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.map.MapTiles
import dev.stride.reader.map.RouteTracks
import dev.stride.reader.segment.SegmentScreens

// What the workout page opens over itself.
internal sealed interface WorkoutPane {
    // Opened from the map in the feed: going back from the map returns to the feed.
    class Map(val direct: Boolean) : WorkoutPane
    class Of(val segment: Segment) : WorkoutPane
    data object Flyby : WorkoutPane
    data object Group : WorkoutPane
    data object Matched : WorkoutPane
    data object Results : WorkoutPane
    data object Edit : WorkoutPane
    data object Crop : WorkoutPane
    data object MapVisibility : WorkoutPane
    data object CreateSegment : WorkoutPane
}

/** The loaded page with everything its parts show. Built again on every change. */
internal class WorkoutView(
    val activity: Workout, val page: ActivityPage?, val load: DetailLoad, val results: WorkoutResults,
    val hasRoute: Boolean, val tiles: MapTiles?, val demo: Boolean, val panes: Panes<WorkoutPane>
) {
    val profile get() = load.measured?.profile
    val hasEfforts get() = activity.hasEfforts
}

/** The workout after the edit form was saved, until the page is loaded again. A null [shoe] keeps the gear. */
internal fun Workout.edited(changes: Changes, shoe: String?, mediaChanged: Boolean) = copy(
    title = changes.name.trim(), description = changes.description,
    photos = if (!mediaChanged) photos else photos.filter { photo -> changes.media.any { it.id == photo.mediaId } },
    sport = Sport.labels[changes.sport] ?: changes.sport, sportCode = changes.sport,
    gear = if (changes.sport in shoeSports) shoe ?: gear else if (usesShoes) "" else gear,
    race = changes.race
)

@Composable
internal fun WorkoutPaneContent(
    pane: WorkoutPane, view: WorkoutView, timeline: TimelineState, demoChanges: Changes?,
    back: () -> Unit, close: () -> Unit, retryBest: () -> Unit,
    // The page changed on the website: closes the form and loads the page again.
    reload: (String) -> Unit, edited: (Changes, String?, Boolean) -> Unit
) {
    val activity = view.activity
    val page = view.page
    val demo = view.demo
    val profile = view.profile
    val route = view.load.route
    val source = view.tiles
    val mapReady = demo && page?.hasRoute == true || source != null
    when (pane) {
        is WorkoutPane.Map -> {
            BackHandler { if (pane.direct) back() else close() }
            // No header: the map takes the whole screen and the system back gesture closes it.
            Overlay {
                if (mapReady) RouteTracks(route, source, profile, activity.usesShoes)
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Orange, strokeWidth = 3.dp)
                }
            }
        }
        WorkoutPane.Flyby -> FlybyScreen(activity, timeline, close)
        WorkoutPane.Group -> CompanionList(
            activityId = activity.id,
            sport = activity.sport,
            date = activity.date,
            headers = page?.streams,
            people = page?.companions.orEmpty(),
            demo = demo,
            athlete = timeline.nav::openAthlete,
            workout = timeline.nav::openLinkedWorkout,
            close = close
        )
        is WorkoutPane.Of -> if (page != null) SegmentScreens(pane.segment, page, profile, route, timeline, close = close)
        WorkoutPane.Matched -> page?.matched?.let { matched ->
            MatchedRunsScreen(matched, page, profile, route, timeline, close)
        }
        WorkoutPane.Results -> MaterialTheme(colorScheme = WorkoutColors) {
            ResultsScreen(view.results, retryBest, { view.panes.open(WorkoutPane.Of(it)) }, rememberLazyListState(), close)
        }
        WorkoutPane.Edit -> WorkoutEditor(activity, demo, demoChanges, close, edited)
        WorkoutPane.Crop -> CropActivityScreen(activity, demo, { reload(localized(R.string.workout_cropped)) }, close)
        WorkoutPane.MapVisibility -> EditMapVisibilityScreen(activity, demo,
            { reload(localized(R.string.map_visibility_updated)) }, close)
        WorkoutPane.CreateSegment -> CreateSegmentScreen(activity, page?.streams?.token, demo, { segId ->
            reload(if (segId != null) localized(R.string.segment_created_id, segId) else localized(R.string.segment_created))
        }, close)
    }
}
