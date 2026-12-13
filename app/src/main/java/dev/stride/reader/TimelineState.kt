package dev.stride.reader

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal sealed interface Layer {
    data object Discussion : Layer
    data class Likers(val source: LikeSource?, val reply: Boolean) : Layer
    data class Athlete(val person: Person) : Layer
    data class Photos(val photos: List<Photo>, val start: Int) : Layer
}

// What is open above the feed and the social actions on it. The feed itself lives in FeedStore.
internal class TimelineState(val store: FeedStore, val demo: Boolean, private val scope: CoroutineScope) {
    val snackbar = SnackbarHostState()
    var selected by mutableStateOf<Workout?>(null)
    var discussion by mutableStateOf<Workout?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var pending by mutableStateOf<Workout?>(null)
        private set
    var demoChanges by mutableStateOf<Changes?>(null)
    // Discussion, likers and profiles stack above the feed or the open workout.
    val layers = mutableStateListOf<Layer>()
    val pinned get() = selected != null || layers.isNotEmpty()

    fun openComments(item: Workout) {
        error = null
        discussion = item
        layers.remove(Layer.Discussion)
        layers += Layer.Discussion
    }

    fun openLikers(item: Workout, comment: Comment? = null) {
        val source = when {
            demo -> null
            comment != null -> LikeSource.Reply(comment.id)
            else -> LikeSource.Activity(item.id ?: return)
        }
        layers += Layer.Likers(source, comment != null)
    }

    fun openPhotos(item: Workout, start: Int) {
        layers += Layer.Photos(item.photos, start)
    }

    suspend fun people(source: LikeSource?): List<Person> =
        if (source == null) demoPeople else Workouts.likers(source, store.actions)

    fun pop() {
        if (layers.removeAt(layers.lastIndex) == Layer.Discussion) discussion = null
    }

    // The newest copy of a workout replaces the loaded ones everywhere it is shown.
    fun replace(item: Workout, change: (Workout) -> Workout) {
        store.update(item, change)
        selected?.takeIf { it.same(item) }?.let { selected = change(it) }
        discussion?.takeIf { it.same(item) }?.let { discussion = change(it) }
    }

    fun submit(item: Workout, action: SocialAction) {
        if (pending != null) return
        pending = item
        error = null
        val actions = store.actions
        scope.launch {
            try {
                val result = when {
                    !demo -> Workouts.submit(item, requireNotNull(actions), action)
                    action is SocialAction.Write -> item.withComment(Comment(System.nanoTime().toString(),
                        "Вы", null, action.text.trim(), java.time.Instant.now(), 0, false))
                    else -> action.confirmed(item, """{"success":true}""")
                }
                replace(item) {
                    it.copy(kudos = result.kudos, liked = result.liked, canLike = result.canLike,
                        thread = result.thread, comments = result.comments)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Debug.log("${action.javaClass.simpleName} ${item.id}: ${Debug.failure(failure)}")
                val message = when (failure) {
                    is LoginRequired -> "Сессия истекла. Войдите снова."
                    is HttpFailure -> "Strava отклонила запрос (HTTP ${failure.status}). Обновите ленту перед повтором."
                    else -> "Нет подтверждения от Strava. Обновите ленту перед повтором."
                }
                if (discussion == item) error = message else scope.launch { snackbar.showSnackbar(message) }
            } finally {
                pending = null
            }
        }
    }
}
