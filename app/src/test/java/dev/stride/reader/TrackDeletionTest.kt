package dev.stride.reader

import androidx.compose.material3.SnackbarHostState
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.TrackDeletion
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackDeletionTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val snackbar = SnackbarHostState()
    private val deletion = TrackDeletion(snackbar, scope)
    private val deleted = mutableListOf<String>()
    private var busy = false
    private var broken = false
    private val files = object : TrackDeletion.Files {
        override suspend fun busy(ref: FitFileRef) = busy
        override suspend fun delete(ref: FitFileRef) {
            if (broken) throw IOException("disk")
            deleted += ref.displayName
        }
    }
    private fun ref(name: String) = FitFileRef(name, null, File(name), 0, 0)
    private fun swipe(name: String) = deletion.delete(ref(name), files)

    @After fun stop() = scope.cancel()

    @Test fun fileGoesOnlyWhenTheOfferIsOver() {
        swipe("a")
        assertEquals(1, deletion.hidden.size)
        assertEquals(emptyList<String>(), deleted)
        snackbar.currentSnackbarData!!.dismiss()
        assertEquals(listOf("a"), deleted)
        assertEquals(1, deletion.hidden.size)
    }

    @Test fun undoBringsTheRowBack() {
        swipe("a")
        snackbar.currentSnackbarData!!.performAction()
        assertEquals(emptySet<String>(), deletion.hidden)
        assertEquals(emptyList<String>(), deleted)
        assertNull(snackbar.currentSnackbarData)
    }

    @Test fun nextSwipeConfirmsThePrevious() {
        swipe("a")
        swipe("b")
        assertEquals(listOf("a"), deleted)
        snackbar.currentSnackbarData!!.performAction()
        assertEquals(listOf("a"), deleted)
        assertEquals(1, deletion.hidden.size)
    }

    @Test fun recordingContinuedMeanwhileAndFailuresKeepTheRow() {
        swipe("a")
        busy = true
        snackbar.currentSnackbarData!!.dismiss()
        assertEquals(emptyList<String>(), deleted)
        assertEquals(emptySet<String>(), deletion.hidden)
        snackbar.currentSnackbarData!!.dismiss()
        busy = false
        broken = true
        swipe("b")
        snackbar.currentSnackbarData!!.dismiss()
        assertEquals(emptySet<String>(), deletion.hidden)
    }
}
