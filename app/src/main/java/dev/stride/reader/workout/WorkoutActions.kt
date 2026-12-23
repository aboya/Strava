package dev.stride.reader.workout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The owner's actions on an activity page without Compose UI: GPX export, added media, elevation
 * correction, refreshed achievements and deletion. One runs at a time. [notify] gets the message
 * for a snackbar, [reload] asks the page again after Strava changed it. A demo changes nothing remote.
 */
internal class WorkoutActions(
    private val scope: CoroutineScope,
    private val demo: Boolean,
    private val notify: suspend (String) -> Unit,
    private val reload: () -> Unit,
    private val api: WorkoutRequests
) {
    var busy by mutableStateOf(false)
        private set
    // The demo keeps its elevation source here, as the page would.
    var demoElevation by mutableStateOf("device")
        private set

    private fun run(what: String, done: () -> Unit = {}, block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            var message: String? = null
            try {
                message = action(what, { message = it }) { block() } ?: message
            } finally {
                busy = false
                done()
            }
            // After the dialog closed: a snackbar waits until it is dismissed.
            message?.let { notify(it) }
        }
    }

    fun exportGpx(page: ActivityPage, title: String, save: suspend (String, GpxTrack) -> String) =
        run(localized(R.string.workout_track_failed)) { save(title, api.activityGpx(page).track) }

    // [upload] returns whether anything new was sent; only then the page is read again.
    fun addMedia(upload: suspend () -> Boolean) = run(localized(R.string.media_add_failed)) {
        if (!demo && upload()) reload()
        localized(R.string.media_added)
    }

    fun elevationSource(page: ActivityPage?) = if (demo) demoElevation else page?.elevationSource

    // Lookup means the elevation was replaced by the map's; the swap goes back or forth.
    fun swapElevation(activity: Workout, page: ActivityPage?, done: () -> Unit) {
        val corrected = elevationSource(page) == "lookup"
        run(localized(R.string.elevation_change_failed), done) {
            if (demo) demoElevation = if (corrected) "device" else "lookup"
            else {
                api.swapElevationStream(activity.activityId, if (corrected) "lookup" else "device", page?.streams?.token)
                reload()
            }
            if (corrected) localized(R.string.elevation_reverted) else localized(R.string.elevation_corrected)
        }
    }

    fun refreshAchievements(activity: Workout, page: ActivityPage?) = run(localized(R.string.achievements_failed)) {
        if (!demo) api.refreshAchievements(activity.activityId, page?.streams?.token)
        reload()
        localized(R.string.achievements_updated)
    }

    // [removed] runs only after Strava deleted the activity.
    fun delete(activity: Workout, page: ActivityPage?, done: () -> Unit, removed: () -> Unit) {
        var deleted = false
        run(localized(R.string.workout_delete_failed), { done(); if (deleted) removed() }) {
            if (!demo) api.deleteActivity(activity.activityId, page?.streams?.token)
            deleted = true
            null
        }
    }
}
