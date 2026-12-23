package dev.stride.reader

import dev.stride.reader.feed.FeedCache
import dev.stride.reader.workout.DetailLoad
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// A ratchet against swallowed failures. `runCatching { … }.getOrNull()` hides why a page or a row was lost.
// Parsers name the failure with markup() or count skipped rows with MarkupIssues, optional requests use
// optional(). The counts are exact: a new place fails the test, and so does a removed one until it is lowered here.
class FailureHygieneTest {
    private val allowed = mapOf(
        "app/DebugCommands.kt" to 3,
        "app/Session.kt" to 4,
        "app/feed/FeedCache.kt" to 1,
        "app/map/MapLocation.kt" to 1,
        "app/workout/DetailLoad.kt" to 3,
        "app/workout/PickedMedia.kt" to 2,
        "core/model/AthleteOverview.kt" to 2,
        "core/model/CalendarYear.kt" to 2,
        "core/model/Challenges.kt" to 2,
        "core/model/Clubs.kt" to 3,
        "core/model/Feed.kt" to 1,
        "core/model/Gear.kt" to 3,
        "core/model/Json.kt" to 2,
        "core/model/MapSegment.kt" to 3,
        "core/model/Navigation.kt" to 1,
        "core/model/People.kt" to 1,
        "core/model/Segments.kt" to 1,
        "core/model/StravaSettings.kt" to 3,
        "core/model/Training.kt" to 1,
        "core/model/activity/ManualWorkout.kt" to 1,
        "core/strava/GearApi.kt" to 1,
        "core/strava/StravaClient.kt" to 1,
        "core/strava/StravaLogin.kt" to 2,
        "core/strava/StravaSettingsApi.kt" to 3,
        "core/strava/VpnTransport.kt" to 3,
        "recording/record/BleSensors.kt" to 3,
        "recording/record/LocationSources.kt" to 5,
        "recording/record/TrackRecorderService.kt" to 2
    )

    @Test fun noNewSilentFailures() {
        // Module path to its sources: "core/model/Json.kt" is a file of :core:model.
        val project = File("..").canonicalFile
        val modules = listOf("app", "core/model", "core/strava", "core/ui", "recording")
        fun sources(module: String) = File(project, "$module/src/main/java/dev/stride/reader")
        modules.forEach { assertTrue("No sources of $it", sources(it).isDirectory) }
        val pattern = Regex("""\}\s*\.getOr(?:Null|Default)\(""")
        val files = modules.flatMap { module ->
            sources(module).walk().filter { it.extension == "kt" }
                .map { "$module/${it.relativeTo(sources(module)).invariantSeparatorsPath}" to it }
        }.toMap()
        val grown = files.mapNotNull { (path, file) ->
            val count = pattern.findAll(file.readText()).count()
            val limit = allowed[path] ?: 0
            when {
                count > limit -> "$path: $count > $limit, use markup(), MarkupIssues or optional()"
                count < limit -> "$path: $count < $limit, lower the number here"
                else -> null
            }
        } + allowed.keys.filterNot(files::containsKey).map { "$it: file is gone, remove it here" }
        assertTrue("Silent failures changed:\n" + grown.joinToString("\n"), grown.isEmpty())
    }
}
