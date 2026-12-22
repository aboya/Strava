package dev.stride.reader

import androidx.compose.runtime.mutableStateMapOf

/**
 * The only place where a workout changes after it was loaded. Lists keep the server's answer as it came with their
 * own order, dates and cursors, and read every workout through [current]: a change by ID is therefore visible in
 * all of them, including the screens opened later. Deletion survives slow responses until the session ends.
 *
 * [changed] is told the ID, for whoever keeps a copy on disk, and whether the user edited or deleted the workout.
 */
internal class WorkoutRepository(private val changed: (id: String, edited: Boolean) -> Unit = { _, _ -> }) {
    private data class Entry(val workout: Workout, val revision: Long)
    private val byId = mutableStateMapOf<String, Entry>()
    var revision = 0L
        private set
    private val removed = mutableStateMapOf<String, Boolean>()
    private val edits = mutableStateMapOf<String, Int>()
    // Kudos on their way to Strava. They are shown at once and disappear by themselves when Strava refuses.
    private val pendingKudos = mutableStateMapOf<String, Boolean>()
    // Captions written in the photo viewer, by media ID.
    private val captions = mutableStateMapOf<String, String>()

    fun version(item: Workout) = item.id?.let { edits[it] } ?: 0

    fun current(item: Workout): Workout? {
        val id = item.id ?: return item
        if (id in removed) return null
        val shared = byId[id]?.workout ?: return item.withCaptions()
        val known = item.withShared(shared, exact = id in edits)
        return (if (id in pendingKudos) known.withKudo() else known).withCaptions()
    }

    private fun Workout.withCaptions() = if (photos.none { it.mediaId in captions }) this
        else copy(photos = photos.map { it.copy(caption = caption(it)) })

    fun caption(photo: Photo) = photo.mediaId?.let { captions[it] } ?: photo.caption

    fun captionSaved(photo: Photo, value: String) {
        captions[requireNotNull(photo.mediaId)] = value
        photo.activityId?.let { changed(it, false) }
    }

    fun rows(items: List<Workout>) = items.mapNotNull(::current)
    fun project(feed: Feed) = feed.copy(workouts = rows(feed.workouts))

    // A feed response may refresh shared cards only if nothing changed since it was requested.
    fun received(feed: Feed, requestedAt: Long): Feed {
        for (card in feed.workouts) {
            val id = card.id ?: continue
            val entry = byId[id] ?: continue
            if (entry.revision > requestedAt) continue
            byId[id] = Entry(entry.workout.withCard(card), ++revision)
        }
        return project(feed)
    }

    fun project(week: WeekHistory) = week.copy(rows = week.rows.mapNotNull { row ->
        if (row.id in removed) return@mapNotNull null
        val edit = editedWorkout(row.id) ?: return@mapNotNull row
        row.copy(sport = edit.sportCode ?: row.sport, race = edit.race ?: row.race)
    })

    fun project(year: CalendarYear) = year.copy(days = year.days.mapValues { (_, entries) ->
        entries.mapNotNull { entry ->
            if (entry.id in removed) return@mapNotNull null
            val edit = editedWorkout(entry.id) ?: return@mapNotNull entry
            entry.copy(name = edit.title, sport = edit.sport)
        }
    }.filterValues { it.isNotEmpty() })

    private fun editedWorkout(id: String) = byId[id]?.workout?.takeIf { id in edits }

    fun update(item: Workout, transform: (Workout) -> Workout) {
        val id = item.id ?: return
        if (id in removed) return
        val before = byId[id]?.workout?.let { item.withShared(it, exact = id in edits) } ?: item
        val updated = transform(before)
        require(updated.id == id)
        byId[id] = Entry(updated, ++revision)
        changed(id, false)
    }

    // [saved] is the workout as the editor left it.
    fun edited(item: Workout, saved: Workout, changes: Changes) {
        val id = item.id ?: return
        // The new values must be there before the ID counts as edited: an edited workout is taken literally.
        update(item) { it.withEdit(saved, changes) }
        saved.photos.forEach { captions.remove(it.mediaId) }
        edits[id] = version(item) + 1
        changed(id, true)
    }

    fun loaded(opened: Workout, page: Workout) = update(opened) { it.withPage(opened, page) }

    fun kudo(item: Workout) {
        val id = item.id ?: return
        if (id !in byId) byId[id] = Entry(item, ++revision)
        pendingKudos[id] = true
    }

    fun kudoAnswered(item: Workout, accepted: Boolean) {
        val id = item.id ?: return
        pendingKudos.remove(id) ?: return
        if (accepted) update(item) { it.withKudo() }
    }

    fun remove(item: Workout) {
        val id = item.id ?: return
        byId.remove(id)
        pendingKudos.remove(id)
        removed[id] = true
        changed(id, true)
    }

    fun clear() {
        byId.clear()
        removed.clear()
        edits.clear()
        pendingKudos.clear()
        captions.clear()
    }
}
