package dev.stride.reader

import org.junit.Assert.*
import org.junit.Test
import java.io.File

// Texts for the user live in res/values/strings.xml of their module. Kotlin keeps only the words listed below:
// the debug log and optional() names, words of the website that parsers compare with, and the sample workouts
// of the demo. The counts of lines are exact, as in FailureHygieneTest.
class StringResourcesTest {
    private val allowed = mapOf(
        "app/DebugCommands.kt" to 15,
        "app/Session.kt" to 3,
        "app/TimelineDebug.kt" to 26,
        "app/club/ClubDetailScreen.kt" to 1,
        "app/feed/FeedStore.kt" to 4,
        "app/record/RecordScreen.kt" to 1,
        "app/segment/SegmentScreen.kt" to 1,
        "app/settings/HideAddressDialog.kt" to 1,
        "app/training/Calendar.kt" to 2,
        "app/workout/DetailLoad.kt" to 1,
        "app/workout/FlybyScreen.kt" to 2,
        "core/model/ActivityStats.kt" to 4,
        "core/model/Debug.kt" to 1,
        "core/model/Library.kt" to 1,
        "core/model/MatchedRuns.kt" to 7,
        "core/model/People.kt" to 3,
        "core/model/SegmentSample.kt" to 1,
        "core/model/Week.kt" to 4,
        "core/strava/ClubApi.kt" to 1,
        "core/strava/Cookies.kt" to 2,
        "core/strava/GearApi.kt" to 1,
        "core/strava/StravaLogin.kt" to 8,
        "core/strava/activity/ActivityApi.kt" to 2,
        "core/strava/activity/ActivityStore.kt" to 1,
        "core/strava/upload/UploadFile.kt" to 1,
        "core/ui/Sections.kt" to 1,
        "recording/record/RecordingSession.kt" to 1,
        "recording/record/TrackRecorder.kt" to 2,
        "recording/record/TrackRecorderService.kt" to 1
    )
    private val modules = listOf("app", "core/model", "core/strava", "core/ui", "recording")
    private val sources = modules.flatMap { module ->
        val root = File(TestTexts.root, "$module/src/main/java/dev/stride/reader")
        root.walk().filter { it.extension == "kt" }.map { "$module/${it.relativeTo(root).invariantSeparatorsPath}" to it.readText() }
    }.toMap()

    @Test fun russianTextStaysInResources() {
        val block = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
        val comment = Regex("""(^|\s)//.*$""")
        val russian = Regex("[А-Яа-яЁё]")
        val changed = sources.mapNotNull { (path, text) ->
            val count = block.replace(text, "").lines().count { russian.containsMatchIn(comment.replace(it, "")) }
            val limit = allowed[path] ?: 0
            when {
                count > limit -> "$path: $count > $limit, move the text to strings.xml"
                count < limit -> "$path: $count < $limit, change the number here"
                else -> null
            }
        } + allowed.keys.filterNot(sources::containsKey).map { "$it: file is gone, remove it here" }
        assertTrue("Russian text in code changed:\n" + changed.joinToString("\n"), changed.isEmpty())
    }

    @Test fun namesAreUniqueAcrossModules() {
        // The application merges the resources of all modules, so an equal name would replace a text silently.
        val repeated = TestTexts.files.values.flatMap { it.keys }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        assertEquals(emptySet<String>(), repeated)
        val prefixes = mapOf("core/model" to "model_", "core/strava" to "site_", "core/ui" to "ui_", "recording" to "recording_")
        for ((module, prefix) in prefixes) {
            assertTrue(module, TestTexts.files.getValue(module).keys.all { it.startsWith(prefix) })
            assertTrue(module, TestTexts.files.getValue("app").keys.none { it.startsWith(prefix) })
        }
    }

    @Test fun modelKeysAndTheirTextsMatch() {
        assertEquals(ModelText.entries.map { "model_" + it.name.lowercase() }.toSet(), TestTexts.files.getValue("core/model").keys)
    }

    @Test fun everyTextIsUsed() {
        val used = sources.values.flatMap { Regex("""R\.string\.(\w+)""").findAll(it).map { m -> m.groupValues[1] } }.toSet()
        val keys = sources.filterKeys { it != "app/ResourceTexts.kt" }.values
            .flatMap { Regex("""ModelText\.(\w+)""").findAll(it).map { m -> "model_" + m.groupValues[1].lowercase() } }.toSet()
        val unused = TestTexts.strings.keys.filter { if (it.startsWith("model_")) it !in keys else it !in used }
        assertEquals(emptyList<String>(), unused)
    }

    @Test fun argumentsAreNumbered() {
        // Numbered arguments let a translation change their order.
        for ((name, text) in TestTexts.strings) {
            val numbers = Regex("""%(\d+)\${'$'}s""").findAll(text).map { it.groupValues[1].toInt() }.toList()
            assertEquals(name, (1..numbers.size).toList(), numbers.sorted())
            // Numbers are formatted in code, where the locale is chosen.
            assertFalse(name, Regex("""%[-+.\d]*[dfs]""").containsMatchIn(text.replace("%%", "")))
        }
    }
}
