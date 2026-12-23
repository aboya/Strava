package dev.stride.reader.club

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R

internal fun mergeClubs(loaded: ClubSearchPage, more: ClubSearchPage): ClubSearchPage {
    val seen = loaded.clubs.mapTo(mutableSetOf()) { it.id }
    return loaded.copy(clubs = loaded.clubs + more.clubs.filter { seen.add(it.id) }, nextPage = more.nextPage)
}

// The query a search ran with. Editing the fields does not change pages already loaded.
internal data class ClubQuery(val text: String, val country: String, val sport: ClubSport)

/** My clubs, the club search and membership changes, without Compose UI. */
internal class ClubsState(private val owner: () -> String?, private val api: ClubsRequests) {
    val mine = Section<List<ClubSummary>>()

    var text by mutableStateOf("")
    var country by mutableStateOf("")
    var sport by mutableStateOf(ClubSport.ALL)
    var query by mutableStateOf<ClubQuery?>(null)
        private set
    val results = Pager<Int, ClubSearchPage>(
        first = { val q = requireNotNull(query); api.search(q.text, q.country, q.sport, 1) },
        next = { page -> val q = requireNotNull(query); api.search(q.text, q.country, q.sport, page) },
        cursor = { it.nextPage },
        merge = ::mergeClubs
    )

    // The club whose membership is changing. One at a time.
    var pending by mutableStateOf<String?>(null)
        private set

    suspend fun loadMine() = mine.load { api.myClubs() }

    fun search() {
        query = ClubQuery(text, country, sport)
        results.reload()
    }

    private fun mark(id: String, joined: Boolean) = results.update { page ->
        page.copy(clubs = page.clubs.map { if (it.id == id) it.copy(joined = joined, canJoin = !joined) else it })
    }

    // Each returns the message for the snackbar.
    suspend fun join(club: ClubSummary): String? = membership(club) {
        val done = action(localized(R.string.club_join_failed), it) { api.join(ClubId(club.id)) }
        if (done != null) {
            mark(club.id, true)
            mine.reload(clear = true)
            localized(R.string.club_joined)
        } else null
    }

    suspend fun leave(club: ClubSummary): String? = membership(club) { fail ->
        val done = action(localized(R.string.club_leave_failed), fail) {
            val athleteId = owner() ?: api.detail(club.pathSegment, club.id).athleteId
            if (athleteId.isNullOrBlank()) false
            else {
                api.leave(ClubId(club.id), AthleteId(athleteId))
                true
            }
        }
        when (done) {
            null -> null
            false -> null.also { fail(localized(R.string.profile_id_missing)) }
            true -> {
                mine.value = mine.value?.filterNot { it.id == club.id }
                mark(club.id, false)
                localized(R.string.club_left)
            }
        }
    }

    private suspend fun membership(club: ClubSummary, block: suspend ((String) -> Unit) -> String?): String? {
        if (pending != null) return null
        pending = club.id
        var failure: String? = null
        return try {
            block { failure = it } ?: failure
        } finally {
            pending = null
        }
    }
}
