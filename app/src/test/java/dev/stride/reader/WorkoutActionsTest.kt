package dev.stride.reader

import dev.stride.reader.workout.WorkoutActions
import dev.stride.reader.workout.addMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class WorkoutActionsTest {
    private class FakeWorkout(val refuse: Boolean = false) : WorkoutRequests {
        val calls = mutableListOf<String>()
        override suspend fun activityGpx(page: ActivityPage) = throw IOException("no streams")
        override suspend fun swapElevationStream(activityId: ActivityId, fromSource: String, token: String?) {
            calls += "swap:$fromSource"
            if (refuse) throw IOException("offline")
        }
        override suspend fun refreshAchievements(activityId: ActivityId, token: String?) {
            calls += "refresh"
        }
        override suspend fun deleteActivity(activityId: ActivityId, token: String?) {
            calls += "delete"
            if (refuse) throw IOException("offline")
        }
    }

    private val activity = Workout.ref("5", mine = true)

    private class Run(val messages: MutableList<String> = mutableListOf(), var reloads: Int = 0)

    private fun actions(api: FakeWorkout, demo: Boolean = false, block: CoroutineScope.(WorkoutActions, Run) -> Unit): Run {
        val run = Run()
        runBlocking { block(WorkoutActions(this, demo, { run.messages += it }, { run.reloads++ }, api), run) }
        return run
    }

    @Test fun deletionRemovesOnlyWhatStravaDeleted() {
        var removed = 0
        var closed = 0
        val ok = actions(FakeWorkout()) { a, _ -> a.delete(activity, null, { closed++ }) { removed++ } }
        assertEquals(1 to 1, removed to closed)
        assertTrue(ok.messages.isEmpty())
        val failed = actions(FakeWorkout(refuse = true)) { a, _ -> a.delete(activity, null, { closed++ }) { removed++ } }
        assertEquals(1 to 2, removed to closed)
        assertEquals(listOf("Не удалось удалить тренировку (Ошибка сети)"), failed.messages)
    }

    @Test fun elevationSwapsBackAndReloads() {
        val api = FakeWorkout()
        val run = actions(api) { a, _ -> a.swapElevation(activity, null) {} }
        assertEquals(listOf("swap:device"), api.calls)
        assertEquals(1, run.reloads)
        assertEquals(listOf("Высота скорректирована"), run.messages)
        // The demo changes only its own source.
        val demo = actions(api, demo = true) { a, _ ->
            a.swapElevation(activity, null) {}
        }
        assertEquals(1, api.calls.size)
        assertEquals(0, demo.reloads)
    }

    @Test fun oneActionAtATime() {
        val api = FakeWorkout()
        lateinit var actions: WorkoutActions
        val run = actions(api) { a, _ ->
            actions = a
            a.refreshAchievements(activity, null)
            assertTrue(a.busy)
            a.delete(activity, null, {}) { error("second action") }
        }
        assertEquals(listOf("refresh"), api.calls)
        assertEquals(listOf("Достижения обновлены"), run.messages)
        assertFalse(actions.busy)
    }

    @Test fun mediaReloadsOnlyAfterAnUpload() {
        val none = actions(FakeWorkout()) { a, _ -> a.addMedia { false } }
        assertEquals(0, none.reloads)
        val sent = actions(FakeWorkout()) { a, _ -> a.addMedia { true } }
        assertEquals(1, sent.reloads)
        assertEquals(listOf("Медиа добавлено"), sent.messages)
        val failed = actions(FakeWorkout()) { a, _ -> a.addMedia { throw IOException("offline") } }
        assertEquals(listOf("Не удалось добавить медиа (Ошибка сети)"), failed.messages)
    }
}
