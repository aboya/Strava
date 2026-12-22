package dev.stride.reader

import dev.stride.reader.settings.GearState
import dev.stride.reader.workout.TrackEditState
import dev.stride.reader.workout.VisiblePart
import dev.stride.reader.workout.cropLoadError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class EditStatesTest {
    private val lists = GearData("9", "token", true, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

    private open inner class FakeGear : GearRequests {
        val calls = mutableListOf<String>()
        var loadFails = false
        override suspend fun load(): GearData {
            calls += "load"
            if (loadFails) throw IOException("нет сети")
            return lists
        }
        override suspend fun createBike(csrf: String, draft: BikeDraft) = Unit
        override suspend fun setBikeRetired(csrf: String, bikeId: String, retire: Boolean) { calls += "retire $bikeId $csrf" }
        override suspend fun deleteBike(csrf: String, bikeId: String) { throw FormRejected("gear", "success") }
        override suspend fun createShoe(athleteId: String, csrf: String, draft: ShoeDraft) = Unit
        override suspend fun updateShoe(athleteId: String, csrf: String, shoeId: String, draft: ShoeDraft) = Unit
        override suspend fun setShoeRetired(athleteId: String, csrf: String, shoeId: String, retire: Boolean) = Unit
        override suspend fun deleteShoe(athleteId: String, csrf: String, shoeId: String) { throw LoginRequired() }
    }

    @Test fun gearIsReadAgainAfterAChange() = runBlocking {
        val api = FakeGear()
        val messages = mutableListOf<String>()
        var closed = 0
        val state = GearState({ messages += it }, api)
        state.change("рано") { setBikeRetired(it.csrfToken, "b1", true) }
        state.load()
        state.change("Готово", { closed++ }) { setBikeRetired(it.csrfToken, "b1", true) }
        assertEquals(listOf("load", "retire b1 token", "load"), api.calls)
        assertEquals(listOf("Готово"), messages)
        assertEquals(1, closed)
        assertFalse(state.busy)
    }

    @Test fun savedChangeIsNotReportedAsFailedWhenTheListsDoNotLoad() = runBlocking {
        val api = FakeGear()
        val messages = mutableListOf<String>()
        val state = GearState({ messages += it }, api)
        state.load()
        api.loadFails = true
        state.change("Готово") { setBikeRetired(it.csrfToken, "b1", true) }
        assertEquals(listOf("Готово. Список не обновился (Ошибка сети)"), messages)
        assertEquals(lists, state.gear)
    }

    @Test fun refusedChangeKeepsTheDialogAndExpiredLoginIsSilent() = runBlocking {
        val messages = mutableListOf<String>()
        var closed = 0
        val state = GearState({ messages += it }, FakeGear())
        state.load()
        state.change("Готово", { closed++ }) { deleteBike(it.csrfToken, "b1") }
        assertEquals(listOf("Не удалось обновить снаряжение (Strava не приняла изменения)"), messages)
        state.change("Готово", { closed++ }) { deleteShoe(it.athleteId, it.csrfToken, "s1") }
        assertEquals(1, messages.size)
        assertEquals(0, closed)
    }

    @Test fun trackFormTellsWhyItDidNotLoad() = runBlocking {
        val edit = TrackEditState<String>(::cropLoadError) { throw HttpFailure(403) }
        edit.load()
        assertEquals("Strava не разрешает обрезку этой тренировки (HTTP 403).", edit.error)
        assertFalse(edit.save("Сбой") { null })
    }

    @Test fun refusedTrackFormCanBeSentAgain() = runBlocking {
        val edit = TrackEditState(::cropLoadError) { "форма" }
        edit.load()
        assertFalse(edit.save("Сбой") { "Такой сегмент уже есть" })
        assertEquals("Такой сегмент уже есть", edit.error)
        assertFalse(edit.save("Сбой") { throw IOException() })
        assertEquals("Сбой (Ошибка сети)", edit.error)
        assertFalse(edit.saving)
        assertTrue(edit.save("Сбой") { null })
        assertNull(edit.error)
    }

    @Test fun secondTapDoesNotSendTheFormTwice() = runBlocking {
        val edit = TrackEditState(::cropLoadError) { "форма" }
        edit.load()
        val answer = CompletableDeferred<Unit>()
        var sent = 0
        CoroutineScope(Dispatchers.Unconfined).launch { edit.save("Сбой") { sent++; answer.await(); null } }
        assertFalse(edit.save("Сбой") { sent++; null })
        answer.complete(Unit)
        assertEquals(1, sent)
        assertTrue(edit.saving)
    }

    @Test fun hiddenPointsMakeTheRoundTrip() {
        val part = VisiblePart.of(listOf(1, 1, 0, 0, 0, 1), 5)
        assertEquals(VisiblePart(false, 2, 4), part)
        assertEquals(listOf(0..1, 5..5), part.hidden(5))
        assertEquals(emptyList<IntRange>(), VisiblePart.of(listOf(0, 0, 0), 2).hidden(2))
        assertEquals(listOf(0..2), VisiblePart.of(listOf(1, 1, 1), 2).hidden(2))
    }
}
