package dev.stride.reader.club

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File

/** An open club post without Compose UI. [changed] keeps the list behind it the same. One change runs at a time. */
internal class ClubPostState(
    private val clubId: String,
    initial: ClubPost,
    private val scope: CoroutineScope,
    private val changed: (ClubPost) -> Unit,
    private val api: ClubPostRequests
) {
    var post by mutableStateOf(initial)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private fun show(updated: ClubPost) {
        post = updated
        changed(updated)
    }

    // The card already shows the post; the page adds the thread and photos.
    suspend fun load() {
        guarded { api.postDetail(clubId, post) }.onSuccess(::show)
    }

    private fun <T> change(what: String, request: suspend () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action(what, { error = it }) { done(request()) }
            } finally {
                busy = false
            }
        }
    }

    fun kudo() {
        if (!post.canKudo || post.liked) return
        change("Не удалось поставить кудос", { api.kudoPost(post.id, clubId) }) {
            show(post.copy(liked = true, kudos = post.kudos + 1, canKudo = false))
        }
    }

    fun comment(text: String, sent: () -> Unit) =
        change("Не удалось отправить комментарий", { api.commentPost(post.id, clubId, text) }) { added ->
            show(post.copy(thread = post.thread + added, comments = post.comments + 1))
            sent()
        }

    fun deleteComment(id: String) = change("Не удалось удалить комментарий", { api.deleteComment(id, clubId) }) {
        show(post.copy(thread = post.thread.filterNot { it.id == id }, comments = (post.comments - 1).coerceAtLeast(0)))
    }

    fun delete(deleted: (String) -> Unit) =
        change("Не удалось удалить пост", { api.deletePost(post.id, clubId) }) { deleted(post.id) }
}

/** The dialog of a new club post. */
internal class NewClubPost(private val scope: CoroutineScope, private val api: ClubPostRequests) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    // [photo] copies the picked picture into a temporary file; the file goes away whatever the answer is.
    fun publish(club: ClubState, title: String, body: String, photo: (suspend () -> File)?, created: () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            var file: File? = null
            try {
                action("Не удалось опубликовать пост", { error = it }) {
                    file = photo?.invoke()
                    api.createPost(club.clubId, club.name, club.detail.value?.avatarUrl ?: club.summary.avatarUrl,
                        title, body, file, club.athleteId)
                }?.let { created() }
            } finally {
                file?.delete()
                busy = false
            }
        }
    }
}
