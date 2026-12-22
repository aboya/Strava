package dev.stride.reader.club

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import java.util.Locale

internal fun mergePosts(loaded: ClubPostsPage, more: ClubPostsPage): ClubPostsPage {
    val seen = loaded.posts.mapTo(mutableSetOf()) { it.id }
    return loaded.copy(posts = loaded.posts + more.posts.filter { seen.add(it.id) }, next = more.next)
}

internal fun List<ClubLeaderboardEntry>.sorted(column: ClubLeaderboardSort, ascending: Boolean): List<ClubLeaderboardEntry> {
    val comparator = when (column) {
        ClubLeaderboardSort.DISTANCE -> compareBy<ClubLeaderboardEntry> { it.distanceMeters }
        ClubLeaderboardSort.BEST_ACTIVITY -> compareBy { it.bestActivityMeters }
        ClubLeaderboardSort.ELEVATION -> compareBy { it.elevGainMeters }
        ClubLeaderboardSort.VELOCITY -> compareBy { it.velocityMps }
        ClubLeaderboardSort.ACTIVITIES -> compareBy { it.numActivities }
        ClubLeaderboardSort.TIME -> compareBy { it.movingTimeSeconds }
        ClubLeaderboardSort.NAME -> compareBy { it.name.lowercase(Locale.getDefault()) }
    }
    val ordered = sortedWith(comparator)
    return if (ascending) ordered else ordered.reversed()
}

/** Everything a club page loads, without Compose UI. The screen draws it; the club probe reads it. */
internal class ClubState(val summary: ClubSummary, private val ownerId: String?, private val api: ClubRequests) {
    val detail = Section<ClubDetail>()
    var isAdmin by mutableStateOf(false)
        private set

    var lastWeek by mutableStateOf(false)
        private set
    val leaderboard = Section<List<ClubLeaderboardEntry>>()
    var sort by mutableStateOf(ClubLeaderboardSort.DISTANCE)
        private set
    var ascending by mutableStateOf(false)
        private set

    val clubId get() = detail.value?.id ?: summary.id
    val athleteId get() = detail.value?.athleteId ?: ownerId
    val name get() = detail.value?.name ?: summary.name

    val recent = Pager<Cursor, Feed>(
        first = { api.recentActivities(clubId) },
        next = { api.recentActivities(clubId, it) },
        cursor = { it.next },
        merge = Feed::append
    )
    val posts = Pager<Cursor, ClubPostsPage>(
        first = { api.posts(clubId, athleteId = athleteId) },
        next = { api.posts(clubId, it, athleteId) },
        cursor = { it.next },
        merge = ::mergePosts
    )

    suspend fun loadDetail() {
        if (!detail.load { api.detail(summary.pathSegment, summary.id) }) return
        // Creating posts is offered only to admins. Without an answer the button stays hidden.
        isAdmin = guarded { api.adminStatus(clubId) }.getOrElse { false }
    }

    suspend fun loadLeaderboard() = leaderboard.load { api.leaderboard(clubId, lastWeek) }

    fun toggleWeek() {
        lastWeek = !lastWeek
        leaderboard.reload(clear = true)
    }

    fun sortBy(column: ClubLeaderboardSort) {
        if (sort == column) ascending = !ascending
        else {
            sort = column
            ascending = column == ClubLeaderboardSort.NAME
        }
    }

    val sortedLeaderboard get() = leaderboard.value?.sorted(sort, ascending)

    // True when the kudo was accepted; the post in the list shows it at once.
    suspend fun kudo(post: ClubPost): ClubPost? {
        if (!post.canKudo || post.liked) return null
        if (guarded { api.kudoPost(post.id, clubId) }.isFailure) return null
        return post.copy(liked = true, kudos = post.kudos + 1, canKudo = false).also(::replacePost)
    }

    fun replacePost(updated: ClubPost) = posts.update { page ->
        page.copy(posts = page.posts.map { if (it.id == updated.id) updated else it })
    }

    fun removePost(id: String) = posts.update { page -> page.copy(posts = page.posts.filterNot { it.id == id }) }
}
