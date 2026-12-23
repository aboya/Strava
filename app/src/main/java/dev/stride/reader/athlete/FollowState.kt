package dev.stride.reader.athlete

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Whether the viewer follows [person], and the button that changes it. The demo changes only the button. */
internal class FollowState(
    private val person: Person,
    private val demo: Boolean,
    private val scope: CoroutineScope,
    private val notify: suspend (String) -> Unit,
    private val toggle: suspend (Person, AthleteId, FollowStatus) -> FollowStatus
) {
    var status by mutableStateOf<FollowStatus?>(null)
        private set
    var busy by mutableStateOf(false)
        private set

    // The profile page names the status once; a later page does not undo a change made here.
    fun loaded(follow: FollowStatus?) {
        if (status == null) status = follow
    }

    fun change(viewer: String?) {
        val current = status ?: return
        if (busy) return
        if (demo) {
            status = if (current == FollowStatus.NotFollowing) FollowStatus.Following("demo") else FollowStatus.NotFollowing
            return
        }
        busy = true
        scope.launch {
            var message: String? = null
            try {
                if (viewer == null) message = localized(R.string.session_data_missing)
                else action(localized(R.string.follow_change_failed), { message = it }) { toggle(person, AthleteId(viewer), current) }
                    ?.let { status = it }
            } finally {
                busy = false
            }
            message?.let { notify(it) }
        }
    }
}
