package dev.stride.reader

import dev.stride.reader.activity.ActivityFacts
import dev.stride.reader.activity.ActivityStore
import dev.stride.reader.feed.FeedCache
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.library.SegmentCollection
import dev.stride.reader.record.*
import dev.stride.reader.upload.*
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.RandomAccessFile

/** Synthetic inputs only. Never swap the live cookie jar, HTTP client, SQLite table or recorder. */
internal suspend fun refactorProbe(dir: File): Map<String, Any?> = coroutineScope {
    val root = java.nio.file.Files.createTempDirectory(dir.toPath(), "stride-check").toFile()
    val cache = FeedCache(root)
    val fit = File(root, "sample.fit")
    try {
        val cookies = CookieStore()
        cookies.bindOwner("78")
        val account = AccountSession(cookies)
        val store = FeedStore(this, cache, session = cookies)
        store[FeedType.FOLLOWING].feed = Feed(emptyList(), athlete = "78")
        cache.write(FeedType.MINE, Feed(emptyList(), athlete = "42"), System.currentTimeMillis())
        val isolated = !store.restore(FeedType.MINE) && store.ownerId == "78"

        val training = TrainingPage.parse("""{"page":1,"perPage":20,"total":2,"models":[null,
            {"id":"42","sport_type":"NewKind","activity_type_display_name":"Other",
             "distance_raw":1234,"selected_tag_type":"1"}]}""", 1)
        val card = training.rows.single()
        val page = WorkoutHtml.details("""<div class="activity-summary"><div class="activity-name">A</div></div>""", card)
        val state = TimelineState(account, store, false, this)
        val changes = Changes("B", "", "", "only_me", null, emptySet(), "Ride")
        state.workouts.edited(card, card.copy(title = "B", race = false, sport = Sport.RIDE.label), changes)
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
        val ledger = ActivityStore(cookies)
        val old = ledger.request()
        ledger.rememberFacts(old, listOf(ActivityFacts("42", true)), confirmedEdit = true)
        ledger.rememberFacts(old, listOf(ActivityFacts("42", false)))
        val kept = ledger.get("42")?.race == true
        cookies.clear()
        val rejected = try {
            ledger.rememberFacts(old, listOf(ActivityFacts("42", false)))
            false
        } catch (_: StaleSession) { true }

        account.avatars["42"] = "x"
        val nav = TimelineState(account, store, false, this)
        nav.nav.layers += Layer.Segments
        nav.nav.layers += Layer.SegmentMap(SegmentCollection(SegmentTab.CREATED), segmentId = "12")
        nav.nav.layers += Layer.Detail(card.copy(description = "x".repeat(200000)), true)
        nav.nav.layers += Layer.Discussion(card)
        val saved = requireNotNull(SavedScreens.write(nav))
        val uploadNav = TimelineState(account, store, false, this)
        uploadNav.nav.layers += Layer.Tracks
        uploadNav.nav.openCreatedActivity("51", "B", "Run")
        val opensAboveTracks = (uploadNav.nav.layers.lastOrNull() as? Layer.Detail)?.item?.id == "51"
        uploadNav.nav.pop()
        val restored = TimelineState(account, store, false, this)
        restored.nav.restore(requireNotNull(SavedScreens.read(saved)))
        nav.nav.screens.keep(emptyList())
        restored.nav.screens.keep(emptyList())
        val restoredMap = restored.nav.layers.getOrNull(1) as? Layer.SegmentMap

        val ref = FitFileRef(fit.name, null, fit, fit.length(), time)
        val original = fit.readBytes()
        val copies = FitCopies()
        val preserved = try {
            copies.finish(ref, time + 901000, finished.timerMs, 0, 2) { throw java.io.IOException("test") }
            false
        } catch (_: java.io.IOException) { original.contentEquals(fit.readBytes()) }
        val copy = copies.resume(ref, time + 902000)
        val working = copy.handle.ref
        val verified = try {
            copy.handle.close()
            copies.finish(working, time + 903000, finished.timerMs + 1000, copy.writer.smoothFrom, 2, ref)
        } finally {
            working.file?.takeIf { it.exists() }?.delete()
        }
        val writes = FitWriteStatus()
        writes.attempt { throw java.io.IOException() }
        writes.attempt { }
        mapOf(
            // Another sign-in starts with nothing of the previous one.
            "texts" to ModelText.entries.count { localized(it, 1, 2).isNotBlank() },
            // 10 m a second, the packet of the third second is lost and comes with the fourth: 40.
            "wheelDistanceM" to WheelDistance().run {
                listOf(10.0, 10.0, null, 20.0).sumOf { wheel ->
                    add(SensorSnapshot(bikeDistanceDeltaM = wheel))
                    step(10.0).also { taken(10.0) }
                }.toInt()
            },
            "textSpaces" to localized(ModelText.AGO).startsWith(" "),
            "freshAccount" to AccountSession(cookies).run { avatars["42"] == null && client.csrf.known == null && facts.get("42") == null },
            "keptConfirmedEdit" to kept, "staleAccountRejected" to rejected,
            "stackRestored" to (restored.nav.layers.size == 4 && (restored.nav.layers.last() as? Layer.Discussion)?.item?.id == card.id &&
                restoredMap?.segmentId == "12" && restoredMap.collection.tab == SegmentTab.CREATED),
            "stackChars" to saved.length, "failedFitPreserved" to preserved,
            "fitReplaced" to (verified.crcValid && verified.timerMs == 5000L && fit.exists()),
            "opensAboveTracks" to (opensAboveTracks && uploadNav.nav.layers.singleOrNull() == Layer.Tracks),
            "upload" to checkUploadRetry(),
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

internal suspend fun checkUploadRetry(): Map<String, Any> {
    var posts = 0
    var checks = 0
    val requests = object : TrackUploadRequests {
        override suspend fun startUpload(file: UploadFile): TrackUploadProgress {
            posts++
            val body = TrackUploadParser.buildUploadBody("test", file)
            body.writeTo(okio.Buffer())
            return TrackUploadParser.parseUploadResponse("""[{"id":"7","workflow":"new","progress":0}]""")
        }
        override suspend fun uploadProgress(id: String): TrackUploadProgress {
            check(id == "7")
            if (++checks == 1) throw java.io.IOException("offline")
            return TrackUploadParser.parseProgressResponse(
                """[{"id":"7","workflow":"success","activity":{"id":"13"},"progress":100}]""")
        }
    }
    val state = TrackUploadState(requests) {}
    val file = UploadFile("synthetic", "track.fit", -1) { byteArrayOf(1, 2, 3).inputStream() }
    var refreshes = 0
    try { state.upload(file) { refreshes++ } } catch (_: java.io.IOException) { }
    val failed = state[file.key] as UploadUiState.Failed
    val retried = state.upload(file, failed) { refreshes++ }
    val ignored = state.upload(file, failed) { refreshes++ } == null
    return mapOf("posts" to posts, "polls" to checks, "completed" to (retried?.activityId == "13"),
        "refreshes" to refreshes, "retryAvailable" to failed.canCheckAgain, "staleRetryIgnored" to ignored)
}

/** The color behind the icon while the app starts. */
internal fun launchBackground(context: android.content.Context): String {
    val value = android.util.TypedValue()
    val attribute = if (android.os.Build.VERSION.SDK_INT >= 31) android.R.attr.windowSplashScreenBackground else android.R.attr.windowBackground
    android.view.ContextThemeWrapper(context, R.style.Theme_Stride).theme.resolveAttribute(attribute, value, true)
    return "#%08X".format(value.data)
}
