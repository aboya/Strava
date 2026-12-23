package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// A field added to Workout must be decided in WorkoutMerge.kt: shared by every list or the entry's own.
class WorkoutMergeTest {
    // These describe one entry of one list. An entry never takes them from another.
    private val own = setOf("id", "date", "location", "elapsedSeconds", "challenge", "position", "awards", "highlight")
    private val fields = Workout::class.java.declaredFields
        .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) || it.name.contains('$') }
        .onEach { it.isAccessible = true }

    private val card = Workout("7", "Автор", "Утро", "Бег", "Сегодня", emptyList(), 0, 0)
    private val full = Workout("7", "Другой", "Вечер", "Велосипед", "Вчера", listOf(Metric("Дистанция", "5 км")), 3, 1,
        mine = true, description = "Парк", location = "Город", mapUrl = "map", darkMapUrl = "dark", device = "Часы",
        avatar = "avatar", gear = "Обувь", elapsedSeconds = 60, challenge = Challenge("a", "b", "c", "d"), liked = true,
        canLike = true, commentsEnabled = true, thread = listOf(Comment("1", "Друг", null, "Да", null, 0, false)),
        photos = listOf(Photo("https://example.org/1.jpg", 1, 1)), position = Position(5, 1), athleteId = "9",
        awards = listOf(Award(AwardKind.TROPHY, 1)), highlight = Highlight(Award(AwardKind.CROWN, 1), "a", "b"), race = true,
        sportCode = "Ride", numbers = ActivityStats(distanceMeters = 5000.0))

    @Test fun everyFieldHasARule() {
        for (field in fields) assertNotEquals("Fill ${field.name} in this test", field.get(card), field.get(full).takeUnless { field.name == "id" })
        val merged = card.withShared(full)
        for (field in fields) {
            val expected = if (field.name in own) card else full
            assertEquals("No rule in WorkoutMerge.kt for ${field.name}", field.get(expected), field.get(merged))
        }
        assertTrue(fields.map { it.name }.containsAll(own))
    }

    @Test fun emptySourceKeepsWhatIsKnown() {
        val merged = full.withShared(Workout.ref("7", mine = true))
        for (name in listOf("title", "description", "gear", "device", "mapUrl", "darkMapUrl", "metrics", "avatar", "athleteId", "race",
            "sportCode", "numbers")) {
            val field = fields.single { it.name == name }
            assertEquals(name, field.get(full), field.get(merged))
        }
    }

    @Test fun openedPageLeavesTheCardItsOwnCells() {
        val short = card.copy(metrics = listOf(Metric(MetricLabel.DISTANCE, "30.12 км")))
        val page = card.copy(metrics = short.metrics + Metric("Max Power", "1,035 W") + Metric(MetricLabel.CALORIES, "971"),
            numbers = ActivityStats(calories = 971))
        val stored = short.withPage(short, page)
        assertEquals(short.metrics, stored.metrics)
        assertEquals(short.metrics, short.withShared(stored).metrics)
        assertEquals(971, stored.stats.calories)
        // The page itself still shows everything.
        assertEquals(page.metrics, page.withShared(stored).metrics)
    }

    @Test fun pageBringsTheDarkMap() {
        assertEquals("dark", card.withPage(card, card.copy(darkMapUrl = "dark")).darkMapUrl)
        assertEquals("dark", card.copy(darkMapUrl = "dark").withPage(card, card).darkMapUrl)
    }
}
