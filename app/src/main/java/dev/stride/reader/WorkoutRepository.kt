package dev.stride.reader

import androidx.compose.runtime.mutableStateMapOf

/**
 * Shared state for one signed-in user. Lists own ordering, dates and cursors. Once a workout is
 * opened or changed, its shared fields are published here, including to screens opened later.
 * Deletion survives slow responses until the session ends.
 */
internal class WorkoutRepository {
    private data class Entry(val workout: Workout, val revision: Long)
    private val byId = mutableStateMapOf<String, Entry>()
    var revision = 0L
        private set
    private val removed = mutableStateMapOf<String, Boolean>()
    private val edits = mutableStateMapOf<String, Int>()

    fun version(item: Workout) = item.id?.let { edits[it] } ?: 0
    fun edited(item: Workout) {
        item.id?.let { edits[it] = version(item) + 1 }
    }

    fun current(item: Workout): Workout? {
        val id = item.id ?: return item
        if (removed[id] == true) return null
        val shared = byId[id]?.workout ?: return item
        val edited = id in edits
        return item.copy(
            title = shared.title.ifBlank { item.title },
            description = if (edited) shared.description else shared.description.ifBlank { item.description },
            gear = if (edited) shared.gear else shared.gear.ifBlank { item.gear },
            sport = shared.sport.ifBlank { item.sport }, sportCode = shared.sportCode ?: item.sportCode,
            race = shared.race ?: item.race,
            photos = if (edited || shared.mine) shared.photos else shared.photos.ifEmpty { item.photos },
            author = shared.author.ifBlank { item.author }, athleteId = shared.athleteId ?: item.athleteId,
            avatar = shared.avatar ?: item.avatar, device = shared.device.ifBlank { item.device },
            mapUrl = shared.mapUrl ?: item.mapUrl, mine = shared.mine,
            kudos = shared.kudos, liked = shared.liked, canLike = shared.canLike,
            commentsEnabled = shared.commentsEnabled, comments = shared.comments, thread = shared.thread,
            metrics = shared.metrics.ifEmpty { item.metrics },
            numbers = if (shared.numbers == null) item.numbers else item.stats.mergePage(shared.numbers)
        )
    }

    fun rows(items: List<Workout>) = items.mapNotNull(::current)
    fun project(feed: Feed) = feed.copy(workouts = rows(feed.workouts))

    // A feed response may refresh shared cards only if nothing changed since it was requested.
    // The feed contains a preview of the discussion and may omit page-only fields.
    fun received(feed: Feed, requestedAt: Long): Feed {
        for (card in feed.workouts) {
            val id = card.id ?: continue
            val entry = byId[id] ?: continue
            if (entry.revision > requestedAt) continue
            val previous = entry.workout
            val pendingLike = previous.liked && !card.liked
            val merged = card.copy(
                gear = card.gear.ifBlank { previous.gear },
                device = card.device.ifBlank { previous.device },
                race = card.race ?: previous.race,
                numbers = if (previous.numbers == null) card.numbers else previous.stats.mergePage(card.stats),
                liked = pendingLike || card.liked,
                canLike = !pendingLike && card.canLike,
                kudos = if (pendingLike) maxOf(previous.kudos, card.kudos) else card.kudos,
                thread = if (card.comments == previous.comments && previous.thread.size > card.thread.size)
                    previous.thread else card.thread
            )
            byId[id] = Entry(merged, ++revision)
        }
        return project(feed)
    }

    fun project(week: WeekHistory) = week.copy(rows = week.rows.mapNotNull { row ->
        if (removed[row.id] == true) return@mapNotNull null
        val edit = byId[row.id]?.workout?.takeIf { row.id in edits } ?: return@mapNotNull row
        row.copy(sport = edit.sportCode ?: row.sport, race = edit.race ?: row.race)
    })

    fun project(year: CalendarYear) = year.copy(days = year.days.mapValues { (_, entries) ->
        entries.mapNotNull { entry ->
            if (removed[entry.id] == true) return@mapNotNull null
            val edit = byId[entry.id]?.workout?.takeIf { entry.id in edits } ?: return@mapNotNull entry
            entry.copy(name = edit.title, sport = edit.sport)
        }
    }.filterValues { it.isNotEmpty() })

    fun change(item: Workout, transform: (Workout) -> Workout): Workout? {
        val before = current(item) ?: return null
        val updated = transform(before)
        require(updated.id == item.id)
        item.id?.let { byId[it] = Entry(updated, ++revision) }
        return updated
    }

    fun remove(item: Workout) {
        item.id?.let {
            byId.remove(it)
            removed[it] = true
        }
    }

    fun clear() {
        byId.clear()
        removed.clear()
        edits.clear()
    }
}
