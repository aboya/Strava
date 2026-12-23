package dev.stride.reader.record

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.Debug
import dev.stride.reader.R
import dev.stride.reader.localized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Deletes recorded tracks the way a mail client does: the row goes at once, the file only when the offer to undo
 * is over. A process killed meanwhile keeps the file.
 */
internal class TrackDeletion(private val snackbar: SnackbarHostState, private val scope: CoroutineScope) {
    /** The file operations. [busy] is a recording that goes on or waits to be continued. */
    interface Files {
        suspend fun busy(ref: FitFileRef): Boolean
        suspend fun delete(ref: FitFileRef)
    }

    var hidden by mutableStateOf(emptySet<String>())
        private set
    private var offered = 0

    fun delete(ref: FitFileRef, files: Files) {
        val key = ref.uploadKey
        if (key in hidden) return
        hidden = hidden + key
        // The next deletion confirms the one before it.
        if (offered > 0) snackbar.currentSnackbarData?.dismiss()
        scope.launch {
            val problem = try {
                when {
                    files.busy(ref) -> R.string.track_busy
                    undone() -> null
                    // It may have been continued while the offer was shown.
                    files.busy(ref) -> R.string.track_busy
                    else -> {
                        files.delete(ref)
                        return@launch
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Debug.log("track delete: ${Debug.failure(e)}")
                R.string.track_delete_failed
            }
            hidden = hidden - key
            if (problem != null) snackbar.showSnackbar(localized(problem))
        }
    }

    private suspend fun undone(): Boolean {
        offered++
        try {
            return snackbar.showSnackbar(localized(R.string.track_deleted), actionLabel = localized(R.string.undo),
                duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed
        } finally {
            offered--
        }
    }
}
