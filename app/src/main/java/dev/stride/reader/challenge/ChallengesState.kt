package dev.stride.reader.challenge

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The challenge gallery: the cards of one sport and joining or leaving a challenge. */
internal class ChallengesState(
    private val scope: CoroutineScope,
    private val notify: suspend (String) -> Unit,
    private val api: ChallengeGalleryRequests
) {
    var sport by mutableStateOf(ChallengeSport.ALL)
        private set
    val cards = Section<List<GalleryChallenge>>()
    var pending by mutableStateOf<Long?>(null)
        private set

    fun choose(choice: ChallengeSport) {
        if (choice == sport) return
        sport = choice
        cards.reload(clear = true)
    }

    suspend fun load() {
        val asked = sport
        cards.load { api.challenges(asked) }
    }

    fun toggle(card: GalleryChallenge) {
        if (pending != null) return
        pending = card.id
        scope.launch {
            var failure: Failure? = null
            try {
                guarded { api.toggle(card) }.onSuccess {
                    cards.value = cards.value?.map { if (it.id == card.id) it.copy(joined = !card.joined) else it }
                }.onFailure { if (it !is LoginRequired) failure = Failure.of(it) }
            } finally {
                pending = null
            }
            failure?.let { notify(localized(R.string.change_not_confirmed, it.message)) }
        }
    }
}
