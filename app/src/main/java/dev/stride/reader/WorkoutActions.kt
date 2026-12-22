package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// The owner's requests on an activity page. Tests give their own.
internal interface WorkoutRequests {
    suspend fun activityGpx(page: ActivityPage): ActivityGpx
    suspend fun swapElevationStream(activityId: ActivityId, fromSource: String, token: String?)
    suspend fun refreshAchievements(activityId: ActivityId, token: String?)
    suspend fun deleteActivity(activityId: ActivityId, token: String?)
}

internal object WorkoutApi : WorkoutRequests {
    override suspend fun activityGpx(page: ActivityPage) = ActivityApi.activityGpx(page)
    override suspend fun swapElevationStream(activityId: ActivityId, fromSource: String, token: String?) =
        ActivityApi.swapElevationStream(activityId, fromSource, token)
    override suspend fun refreshAchievements(activityId: ActivityId, token: String?) = ActivityApi.refreshAchievements(activityId, token)
    override suspend fun deleteActivity(activityId: ActivityId, token: String?) = ActivityApi.deleteActivity(activityId, token)
}

/**
 * The owner's actions on an activity page without Compose UI: GPX export, added media, elevation
 * correction, refreshed achievements and deletion. One runs at a time. [notify] gets the message
 * for a snackbar, [reload] asks the page again after Strava changed it. A demo changes nothing remote.
 */
internal class WorkoutActions(
    private val scope: CoroutineScope,
    private val demo: Boolean,
    private val expired: () -> Unit,
    private val notify: suspend (String) -> Unit,
    private val reload: () -> Unit,
    private val api: WorkoutRequests = WorkoutApi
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
                message = action(expired, what, { message = it }) { block() } ?: message
            } finally {
                busy = false
                done()
            }
            // After the dialog closed: a snackbar waits until it is dismissed.
            message?.let { notify(it) }
        }
    }

    fun exportGpx(page: ActivityPage, title: String, save: suspend (String, GpxTrack) -> String) =
        run("Не удалось получить трек тренировки с отметками времени") { save(title, api.activityGpx(page).track) }

    // [upload] returns whether anything new was sent; only then the page is read again.
    fun addMedia(upload: suspend () -> Boolean) = run("Не удалось добавить медиа") {
        if (!demo && upload()) reload()
        "Медиа добавлено"
    }

    fun elevationSource(page: ActivityPage?) = if (demo) demoElevation else page?.elevationSource

    // Lookup means the elevation was replaced by the map's; the swap goes back or forth.
    fun swapElevation(activity: Workout, page: ActivityPage?, done: () -> Unit) {
        val corrected = elevationSource(page) == "lookup"
        run("Не удалось изменить коррекцию высоты", done) {
            if (demo) demoElevation = if (corrected) "device" else "lookup"
            else {
                api.swapElevationStream(activity.activityId, if (corrected) "lookup" else "device", page?.streams?.token)
                reload()
            }
            if (corrected) "Коррекция высоты отменена" else "Высота скорректирована"
        }
    }

    fun refreshAchievements(activity: Workout, page: ActivityPage?) = run("Не удалось обновить достижения") {
        if (!demo) api.refreshAchievements(activity.activityId, page?.streams?.token)
        reload()
        "Достижения обновлены"
    }

    // [removed] runs only after Strava deleted the activity.
    fun delete(activity: Workout, page: ActivityPage?, done: () -> Unit, removed: () -> Unit) {
        var deleted = false
        run("Не удалось удалить тренировку", { done(); if (deleted) removed() }) {
            if (!demo) api.deleteActivity(activity.activityId, page?.streams?.token)
            deleted = true
            null
        }
    }
}
