package dev.stride.reader

import android.content.Context
import android.net.Uri
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.upload.TrackUploadState
import dev.stride.reader.upload.UploadFile
import dev.stride.reader.upload.UploadUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Track uploads as the user sees them: progress, the result in a snackbar, the refreshed feed. */
internal class UploadCoordinator(private val store: FeedStore, private val nav: Navigator,
                                 private val snackbar: SnackbarHostState, private val scope: CoroutineScope,
                                 private val uploads: TrackUploadState) {
    operator fun get(key: String) = uploads[key]
    val status get() = uploads.current?.let { localized(R.string.uploading_file, it.name, it.progress) }

    fun start(appContext: Context, uri: Uri) {
        scope.launch { upload(UploadFile.picked(appContext, uri)) }
    }

    fun start(file: UploadFile) {
        scope.launch { upload(file) }
    }

    private suspend fun upload(file: UploadFile, retry: UploadUiState.Failed? = null) {
        val result = try {
            uploads.upload(file, retry) {
                store.refreshInBackground(store[FeedType.MINE], forceWeek = true)
            } ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            return
        } catch (_: Exception) {
            val failed = uploads[file.key] as? UploadUiState.Failed ?: return
            val action = if (failed.canCheckAgain) localized(R.string.check_again) else null
            if (snackbar.showSnackbar(failed.message, actionLabel = action, duration = SnackbarDuration.Long)
                == SnackbarResult.ActionPerformed && failed.canCheckAgain) {
                scope.launch { upload(file, failed) }
            }
            return
        }
        val label = result.activityName?.takeIf { it.isNotBlank() } ?: "#${result.activityId}"
        if (snackbar.showSnackbar(localized(R.string.workout_uploaded, label), actionLabel = localized(R.string.open),
                duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
            nav.openCreatedActivity(result.activityId, label, Sport.labels[result.activityType] ?: localized(R.string.workout))
        }
    }
}
