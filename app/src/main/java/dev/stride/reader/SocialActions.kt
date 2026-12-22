package dev.stride.reader

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.feed.same
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Instant

/** Kudos and comments. The result goes to [workouts], from where every screen reads it. */
internal class SocialActions(
    private val workouts: WorkoutRepository, private val nav: Navigator, private val snackbar: SnackbarHostState,
    private val demo: Boolean, private val scope: CoroutineScope,
    private val likers: suspend (LikeSource) -> List<Person>,
    private val send: suspend (Workout, SocialAction) -> Workout
) {
    // The workout with a comment on its way. One at a time.
    var pending by mutableStateOf<Workout?>(null)
        private set
    private val liking = mutableSetOf<String>()

    suspend fun people(source: LikeSource?): List<Person> =
        if (source == null) demoPeople else likers(source)

    fun submit(item: Workout, action: SocialAction) {
        if (action == SocialAction.Kudos) kudo(item) else comment(item, action)
    }

    private fun kudo(item: Workout) {
        val id = item.id ?: return
        if (!item.canLike || item.mine || item.liked || !liking.add(id)) return
        workouts.kudo(item)
        val thread = discussion(item)
        scope.launch {
            try {
                if (!demo) send(item, SocialAction.Kudos)
                workouts.kudoAnswered(item, accepted = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                workouts.kudoAnswered(item, accepted = false)
                Debug.log("Kudos $id: ${Debug.failure(failure)}")
                report(thread, failure)
            } finally {
                liking.remove(id)
            }
        }
    }

    private fun comment(item: Workout, action: SocialAction) {
        if (pending != null) return
        pending = item
        val thread = discussion(item)
        thread?.error = null
        scope.launch {
            try {
                val result = when {
                    !demo -> send(item, action)
                    action is SocialAction.Write -> item.withComment(Comment(System.nanoTime().toString(),
                        "Вы", null, action.text.trim(), Instant.now(), 0, false, demoPeople.last(), deletable = true))
                    action is SocialAction.Delete -> action.removeFrom(item)
                    else -> action.confirmed(item, """{"success":true}""")
                }
                workouts.update(item) {
                    if (action is SocialAction.Delete) {
                        if (it.thread.none { message -> message.id == action.id }) it
                        else it.copy(thread = it.thread.filterNot { message -> message.id == action.id }, comments = result.comments)
                    } else it.copy(thread = result.thread, comments = result.comments)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Debug.log("${action.javaClass.simpleName} ${item.id}: ${Debug.failure(failure)}")
                report(thread, failure)
            } finally {
                pending = null
            }
        }
    }

    private fun discussion(item: Workout) = (nav.layers.lastOrNull() as? Layer.Discussion)?.takeIf { it.item.same(item) }

    // In the discussion where it was sent from, if that is still open.
    private fun report(thread: Layer.Discussion?, failure: Exception) {
        val message = when (failure) {
            is LoginRequired -> "Сессия истекла. Войдите снова."
            is HttpFailure -> "Strava отклонила запрос (HTTP ${failure.status}). Обновите ленту перед повтором."
            else -> "Нет подтверждения от Strava. Обновите ленту перед повтором."
        }
        if (thread != null && thread in nav.layers) thread.error = message
        else scope.launch { snackbar.showSnackbar(message) }
    }
}
