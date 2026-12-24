package dev.stride.reader

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import dev.stride.reader.record.*
import java.io.IOException
import java.util.UUID

/** A private random prefix in a separate Downloads subdirectory. Never select a user's recording. */
internal fun fitStorageProbe(context: Context): Map<String, Any> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw BadProbe("MediaStore")
    val folder = "FitDiagnostics"
    val resolver = context.contentResolver
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val prefix = UUID.randomUUID().toString()
    val name = "$prefix.fit"
    val path = "${Environment.DIRECTORY_DOWNLOADS}/$folder/"
    val copies = FitCopies(context, folder)
    val t = 1_700_000_000_000L
    fun files(): List<FitFileRef> {
        val columns = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
        val filter = "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
        return buildList {
            resolver.query(collection, columns, filter, arrayOf(path, "$prefix%"), null)?.use { c ->
                while (c.moveToNext()) {
                    val display = c.getString(1)
                    if (display.startsWith(prefix)) add(FitFileRef(display, ContentUris.withAppendedId(
                        collection, c.getLong(0)), null, 0, t))
                }
            }
        }
    }
    val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
        put(MediaStore.Downloads.RELATIVE_PATH, path)
    }))
    val ref = FitFileRef(name, uri, null, 0, t)
    try {
        FitStorage.openForAppend(context, ref).use { handle ->
            val w = FitWriter(handle.channel, WorkoutSport.RUN, t)
            for (i in 0..4) w.appendRecord(FitRecord(t + i * 1000, 0.0, 0.0, null, 0.0, 0.0))
            w.finalizeFile(t + 5000, 5000)
        }
        val original = FitStorage.openStream(context, ref).use { it.readBytes() }
        val live = copies.resume(ref, t + 6000)
        live.handle.use {
            live.writer.appendRecord(FitRecord(t + 7000, 0.0, 0.0, null, 0.0, 0.0))
        }
        fun finish(fail: Boolean) = copies.finish(live.handle.ref, t + 8000, 7000, live.writer.smoothFrom, 6, ref) {
            it.smoothTrack()
            if (fail) throw IOException("test")
        }
        val failedSafely = try {
            finish(true)
            false
        } catch (_: IOException) {
            FitStorage.openStream(context, ref).use { original.contentEquals(it.readBytes()) }
        }
        finish(false)
        val remaining = files()
        val published = remaining.single()
        val verified = FitStorage.openForAppend(context, published).use { FitReader.read(it.channel) }
        // The same replacement as the crop on the screen of a track.
        copies.cropFinish(published, 1, 4)
        val cropped = files()
        val croppedFile = FitStorage.openForAppend(context, cropped.single()).use { FitReader.read(it.channel) }
        // The same deletion as the swipe on the screen of tracks.
        FitStorage.delete(context, cropped.single())
        return mapOf("trackDeleted" to files().isEmpty(), "failedFitPreserved" to failedSafely, "remaining" to remaining.size,
            "originalDeleted" to (published.uri != uri), "nameKept" to (published.displayName == name),
            "records" to verified.records.size, "timerMs" to verified.timerMs, "crcValid" to verified.crcValid,
            "cropNameKept" to (cropped.single().displayName == name), "cropRecords" to croppedFile.records.size,
            "cropTimerMs" to croppedFile.timerMs, "cropCrcValid" to croppedFile.crcValid)
    } finally {
        files().forEach { resolver.delete(requireNotNull(it.uri), null, null) }
    }
}
