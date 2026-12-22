package dev.stride.reader

import dev.stride.reader.record.*
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl

/** Synthetic inputs only. Never swap the live cookie jar, HTTP client, SQLite table or recorder. */
internal suspend fun refactorProbe(dir: File): Map<String, Any?> = coroutineScope {
    val root = java.nio.file.Files.createTempDirectory(dir.toPath(), "stride-check").toFile()
    val cache = FeedCache(root)
    val fit = File(root, "sample.fit")
    try {
        val cookies = CookieStore()
        cookies.bindOwner("78")
        val store = FeedStore(this, cache, session = cookies)
        store[FeedType.FOLLOWING].feed = Feed(emptyList(), athlete = "78")
        cache.write(FeedType.MINE, Feed(emptyList(), athlete = "42"), System.currentTimeMillis())
        val isolated = !store.restore(FeedType.MINE) && store.ownerId == "78"

        val training = TrainingPage.parse("""{"page":1,"perPage":20,"total":2,"models":[null,
            {"id":"42","sport_type":"NewKind","activity_type_display_name":"Other",
             "distance_raw":1234,"selected_tag_type":"1"}]}""", 1)
        val card = training.rows.single()
        val page = WorkoutHtml.details("""<div class="activity-summary"><div class="activity-name">A</div></div>""", card)
        val state = TimelineState(store, false, this)
        val changes = Changes("B", "", "", "only_me", null, emptySet(), "Ride")
        state.edited(card, card.copy(title = "B", race = false, sport = Sport.RIDE.label), changes)
        val projected = state.workouts.current(page.workout)
        state.remove(card)

        val target = "$ORIGIN/activities/42".toHttpUrl()
        val accepted = listOf(301, 302, 303, 307, 308).filter { code ->
            try {
                FormAnswer.Moved(target, code).movedTo("activity.edit", "/activities/42")
                true
            } catch (_: FormRejected) { false }
        }
        val time = 1_700_000_000_000L
        val partial = RandomAccessFile(fit, "rw").use { file ->
            val writer = FitWriter(file.channel, WorkoutSport.BIKE, time)
            writer.appendRecord(FitRecord(time, 0.0, 0.0, null, 0.0, 0.0))
            writer.writeTimerEvent(time + 2000, false)
            writer.writeTimerEvent(time + 802000, true)
            writer.appendRecord(FitRecord(time + 803000, 0.0, 0.0, null, 1.0, 1.0))
            FitReader.read(file.channel)
        }
        val finished = RandomAccessFile(fit, "rw").use { file ->
            val writer = FitWriter(file.channel, partial.sport, time, partial, time + 900000)
            writer.finalizeFile(time + 901000)
            FitReader.read(file.channel)
        }
        val writes = FitWriteStatus()
        writes.attempt { throw java.io.IOException() }
        writes.attempt { }
        mapOf(
            "cacheIsolated" to isolated, "reportedRace" to page.reportedRace,
            "race" to card.race, "distanceMeters" to card.stats.distanceMeters,
            "keptSportCode" to (card.sportCode == "NewKind"),
            "skipped" to training.skipped.map { it.parser },
            "sharedEdit" to (projected?.title == "B" && projected.race == false && projected.kind == Sport.RIDE),
            "deleted" to (state.workouts.current(page.workout) == null),
            "acceptedEditCodes" to accepted, "interruptedSport" to partial.sport.name,
            "interruptedMs" to partial.timerMs, "resumedMs" to finished.timerMs,
            "crcValid" to (partial.crcValid && finished.crcValid),
            "writeErrorRetained" to (writes.result(null) != null)
        )
    } finally {
        cache.clear()
        fit.delete()
        root.delete()
    }
}
