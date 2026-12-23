package dev.stride.reader.upload

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.stride.reader.localized
import dev.stride.reader.strava.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.InputStream

class UploadFile(val key: String, val name: String, val size: Long, val open: () -> InputStream) {
    fun body() = object : RequestBody() {
        override fun contentType() = "application/octet-stream".toMediaType()
        override fun contentLength() = size
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            val written = open().source().use { sink.writeAll(it) }
            if (written == 0L) throw TrackUploadException(localized(R.string.site_track_file_empty))
            if (size >= 0 && size != written) throw TrackUploadException(localized(R.string.site_file_size_changed))
        }
    }

    companion object {
        suspend fun picked(context: Context, uri: Uri): UploadFile = withContext(Dispatchers.IO) {
            val resolver = context.applicationContext.contentResolver
            var name = "track.fit"
            var length = -1L
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            dev.stride.reader.optional("Сведения о файле") {
                resolver.query(uri, columns, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() }?.let { name = it }
                        if (!cursor.isNull(1)) length = cursor.getLong(1).coerceAtLeast(-1)
                    }
                }
            }
            UploadFile(uri.toString(), name, length) {
                resolver.openInputStream(uri) ?: throw TrackUploadException(localized(R.string.site_file_open_failed))
            }
        }
    }
}

interface TrackUploadRequests {
    suspend fun startUpload(file: UploadFile): TrackUploadProgress
    suspend fun uploadProgress(id: String): TrackUploadProgress
}
