package dev.stride.reader.upload

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateMapOf
import dev.stride.reader.HttpFailure
import dev.stride.reader.LoginRequired
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.localized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.InputStream

internal sealed interface UploadUiState {
    data object Idle : UploadUiState
    data class Uploading(val progress: Int, val name: String) : UploadUiState
    data class Uploaded(val activityId: String, val activityName: String?) : UploadUiState
    class Failed(val message: String, val canCheckAgain: Boolean) : UploadUiState
}

// Owned by the session. A transient polling failure must never cause a second POST.
internal class TrackUploadState(private val requests: TrackUploadRequests,
                                private val waitForPoll: suspend () -> Unit = { delay(1000L) }) {
    private val states = mutableStateMapOf<String, UploadUiState>()
    private val pending = mutableMapOf<String, String>()
    operator fun get(key: String) = states[key] ?: UploadUiState.Idle
    val current get() = states.values.filterIsInstance<UploadUiState.Uploading>().firstOrNull()

    suspend fun upload(file: UploadFile, retry: UploadUiState.Failed? = null,
                       onUploaded: () -> Unit = {}): TrackUploadResult? {
        val key = file.key
        // A delayed snackbar action may refer to a poll already resumed from the tracks list.
        if (retry != null && (this[key] !== retry || key !in pending)) return null
        if (this[key] is UploadUiState.Uploading) return null
        return transfer(file).also { onUploaded() }
    }

    private suspend fun transfer(file: UploadFile): TrackUploadResult {
        val key = file.key
        states[key] = UploadUiState.Uploading(0, file.name)
        try {
            val previous = pending[key]
            if (previous == null && file.size == 0L) throw TrackUploadException(localized(R.string.track_file_empty))
            var entry = if (previous == null) requests.startUpload(file) else requests.uploadProgress(previous)
            val id = previous ?: entry.uploadId
            pending[key] = id
            for (attempt in 0..45) {
                if (entry.uploadId != id) throw TrackUploadException(localized(R.string.upload_id_mismatch))
                if (entry.workflow == "error" || entry.workflow == "empty" || entry.error != null) {
                    pending.remove(key)
                    throw TrackUploadException(TrackUploadParser.formatFailure(entry))
                }
                val result = entry.activity
                if (entry.workflow == "success" && result != null) {
                    pending.remove(key)
                    states[key] = UploadUiState.Uploaded(result.activityId, result.activityName)
                    return result
                }
                states[key] = UploadUiState.Uploading(entry.progress, file.name)
                if (attempt == 45) break
                waitForPoll()
                entry = requests.uploadProgress(id)
            }
            throw TrackUploadException(localized(R.string.upload_timeout))
        } catch (e: CancellationException) {
            states.remove(key)
            throw e
        } catch (e: Exception) {
            val message = when (e) {
                is LoginRequired -> localized(R.string.login_required)
                is HttpFailure -> localized(R.string.server_error, e.status)
                is TrackUploadException -> e.message ?: localized(R.string.track_upload_error)
                else -> localized(R.string.file_upload_failed)
            }
            states[key] = UploadUiState.Failed(message, canCheckAgain = key in pending)
            throw e
        }
    }
}
