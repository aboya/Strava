package dev.stride.reader

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.record.TrackDeletion
import dev.stride.reader.training.TrainingState
import dev.stride.reader.upload.TrackUploadState
import kotlinx.coroutines.CoroutineScope

/**
 * What one signed-in session shows, put together from its parts. New behaviour belongs to a part, or to a new
 * one, not here. The feeds live in [store], the changes of workouts in [workouts].
 */
internal class TimelineState(
    val account: AccountSession, val store: FeedStore, val demo: Boolean, scope: CoroutineScope,
    send: suspend (Workout, SocialAction) -> Workout = account.social::submit
) {
    val snackbar = SnackbarHostState()
    val workouts get() = store.workouts
    val nav = Navigator(store, demo, scope, account.clubs)
    val social = SocialActions(workouts, nav, snackbar, demo, scope, account.social::likers, send)
    val uploads = UploadCoordinator(store, nav, snackbar, scope, TrackUploadState(account.activities))
    val trackDeletion = TrackDeletion(snackbar, scope)
    val notifications = NotificationState(demo, account.social::notifications)
    val training = TrainingState(workouts)
    val pages = PageProgress()
    var demoChanges by mutableStateOf<Changes?>(null)

    // The workout of an open screen as it is now. A deleted one stays until its screen closes.
    fun shown(item: Workout) = workouts.current(item) ?: item

    fun author(item: Workout): Person? {
        val id = item.athleteId ?: store.ownerId?.takeIf { item.mine }
        return id?.let { Person(it, item.author, item.avatar) }
    }

    fun remove(item: Workout) {
        workouts.remove(item)
        nav.closeEmpty()
    }
}

/** The dot on the bell. The list itself is loaded by its dialog. */
internal class NotificationState(private val demo: Boolean, private val load: suspend () -> List<FeedNotification>) {
    var unread by mutableStateOf(false)
    private var checked = false

    suspend fun check() {
        if (checked) return
        checked = true
        refresh()
    }

    suspend fun refresh() {
        if (demo) return
        guarded {
            val list = load()
            checked = true
            unread = list.any { it.unread }
        }
    }
}

/** Activity pages being loaded now: the workout and its discussion need the same page. */
internal class PageProgress {
    private val counts = mutableStateMapOf<String, Int>()
    private val failures = mutableStateMapOf<String, Boolean>()

    fun loading(id: String) = id in counts
    fun failed(id: String) = failures[id] == true

    fun started(id: String) {
        counts[id] = (counts[id] ?: 0) + 1
        failures -= id
    }

    fun finished(id: String, failed: Boolean) {
        val left = (counts[id] ?: 0) - 1
        if (left > 0) counts[id] = left
        else {
            counts -= id
            failures[id] = failed
        }
    }
}
