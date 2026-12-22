package dev.stride.reader

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// A ratchet against swallowed failures. `runCatching { … }.getOrNull()` hides why a page or a row was lost.
// Parsers name the failure with markup() or count skipped rows with MarkupIssues, optional requests use
// optional(). The counts are exact: a new place fails the test, and so does a removed one until it is lowered here.
class FailureHygieneTest {
    private val allowed = mapOf(
        "dev/stride/reader/AthleteOverview.kt" to 3,
        "dev/stride/reader/Calendar.kt" to 2,
        "dev/stride/reader/Challenges.kt" to 2,
        "dev/stride/reader/Clubs.kt" to 6,
        "dev/stride/reader/Debug.kt" to 3,
        "dev/stride/reader/DetailLoad.kt" to 3,
        "dev/stride/reader/Feed.kt" to 1,
        "dev/stride/reader/FeedCache.kt" to 1,
        "dev/stride/reader/GearApi.kt" to 4,
        "dev/stride/reader/MapLocation.kt" to 1,
        "dev/stride/reader/MapSegment.kt" to 3,
        "dev/stride/reader/MatchedRuns.kt" to 1,
        "dev/stride/reader/Navigation.kt" to 1,
        "dev/stride/reader/People.kt" to 1,
        "dev/stride/reader/PickedMedia.kt" to 2,
        "dev/stride/reader/Segments.kt" to 1,
        "dev/stride/reader/Session.kt" to 5,
        "dev/stride/reader/StravaClient.kt" to 1,
        "dev/stride/reader/StravaLogin.kt" to 2,
        "dev/stride/reader/StravaSettings.kt" to 12,
        "dev/stride/reader/TimelineState.kt" to 1,
        "dev/stride/reader/Training.kt" to 1,
        "dev/stride/reader/VpnTransport.kt" to 3,
        "dev/stride/reader/WorkoutHtml.kt" to 2,
        "dev/stride/reader/WorkoutResults.kt" to 1,
        "dev/stride/reader/activity/ManualWorkout.kt" to 4,
        "dev/stride/reader/record/BleSensors.kt" to 3,
        "dev/stride/reader/record/LocationSources.kt" to 5,
        "dev/stride/reader/record/TrackRecorderService.kt" to 6
    )

    @Test fun noNewSilentFailures() {
        val root = File("src/main/java")
        assertTrue("Run from the app module", root.isDirectory)
        val pattern = Regex("""\}\s*\.getOr(?:Null|Default)\(""")
        val grown = root.walk().filter { it.extension == "kt" }.mapNotNull { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            val count = pattern.findAll(file.readText()).count()
            val limit = allowed[path] ?: 0
            when {
                count > limit -> "$path: $count > $limit, use markup(), MarkupIssues or optional()"
                count < limit -> "$path: $count < $limit, lower the number here"
                else -> null
            }
        }.toList() + allowed.keys.filterNot { File(root, it).isFile }.map { "$it: file is gone, remove it here" }
        assertTrue("Silent failures changed:\n" + grown.joinToString("\n"), grown.isEmpty())
    }
}
