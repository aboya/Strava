package dev.stride.reader

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val GPX_MIME = "application/gpx+xml"

internal fun gpxBaseName(title: String): String =
    title.replace(Regex("""[^\p{L}\p{N} _.-]"""), "_").take(80).trim(' ', '.').ifBlank { "Stride" }

internal suspend fun Context.downloadGpx(title: String, track: GpxTrack): Uri = withContext(Dispatchers.IO) {
    val name = gpxBaseName(title)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        @Suppress("DEPRECATION")
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val file = writeLegacyDownload(directory, title, track)
        return@withContext FileProvider.getUriForFile(this@downloadGpx, "$packageName.gpx", file)
    }

    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, "$name.gpx")
        put(MediaStore.Downloads.MIME_TYPE, GPX_MIME)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = checkNotNull(contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
    try {
        checkNotNull(contentResolver.openOutputStream(uri)).bufferedWriter().use { writeGpx(it, title, track) }
        val publish = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        check(contentResolver.update(uri, publish, null, null) == 1)
        uri
    } catch (e: Exception) {
        runCatching { contentResolver.delete(uri, null, null) }
        throw e
    }
}

internal fun writeLegacyDownload(directory: File, title: String, track: GpxTrack): File {
    check(directory.mkdirs() || directory.isDirectory)
    val name = gpxBaseName(title)
    var file = File(directory, "$name.gpx")
    var index = 1
    while (!file.createNewFile()) file = File(directory, "$name (${index++}).gpx")
    try {
        file.bufferedWriter().use { writeGpx(it, title, track) }
        return file
    } catch (e: Exception) {
        file.delete()
        throw e
    }
}

internal fun Context.openGpx(uri: Uri) {
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, GPX_MIME)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(view, "Открыть GPX с помощью"))
}
