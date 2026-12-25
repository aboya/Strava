package dev.stride.reader.record

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import dev.stride.reader.localized
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** A live continuation is a separate, recoverable file until Stop succeeds.
 * Only a fully verified replacement can retire the raw recording and its predecessor. */
class FitCopies(private val context: Context? = null,
                         private val folder: String = "Stride") {
    private val app get() = requireNotNull(context)
    private val resolver get() = app.contentResolver

    private fun open(ref: FitFileRef): FitFileHandle {
        if (ref.file == null) return FitStorage.openForAppend(app, ref)
        val file = RandomAccessFile(ref.file, "rw")
        return FitFileHandle(ref, file.channel, file)
    }

    private fun create(source: FitFileRef, live: Boolean): FitFileRef {
        val suffix = if (live) ".fit" else ".part"
        val name = source.displayName.dropLast(4).substringBefore("_work_") + "_work_" + UUID.randomUUID() + suffix
        if (source.file != null) {
            val file = File(source.file.parentFile, name)
            check(file.createNewFile())
            return FitFileRef(name, null, file, 0, System.currentTimeMillis())
        }
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$folder")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error(localized(R.string.recording_fit_copy_failed))
        return FitFileRef(name, uri, null, 0, System.currentTimeMillis())
    }

    // A working copy whose content is in a finished file. Already gone is fine.
    fun retire(ref: FitFileRef) {
        runCatching { remove(ref) }
    }

    fun count(ref: FitFileRef) = open(ref).use { FitReader.read(it.channel).records.size }

    private fun remove(ref: FitFileRef) {
        val deleted = ref.file?.delete() ?: (resolver.delete(requireNotNull(ref.uri), null, null) == 1)
        check(deleted) { localized(R.string.recording_fit_delete_failed) }
    }

    private fun expose(ref: FitFileRef, name: String) {
        if (ref.file != null) return
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.IS_PENDING, 0)
        }
        check(resolver.update(requireNotNull(ref.uri), values, null, null) == 1) { localized(R.string.recording_fit_publish_failed) }
    }

    private fun copy(source: FitFileRef, target: FileChannel): FitSummary {
        val summary = open(source).use { input ->
            val summary = FitReader.read(input.channel, source.displayName)
            summary.requireReadable()
            var offset = 0L
            val size = input.channel.size()
            while (offset < size) {
                val n = input.channel.transferTo(offset, size - offset, target)
                check(n > 0) { localized(R.string.recording_fit_transfer_failed) }
                offset += n
            }
            summary
        }
        check(target.size() >= summary.appendOffset)
        return summary
    }

    class Continuation(val handle: FitFileHandle, val writer: FitWriter, val previous: FitSummary)

    fun resume(source: FitFileRef, at: Long = System.currentTimeMillis()): Continuation {
        val temp = create(source, live = true)
        try {
            val handle = open(temp)
            try {
                val channel = handle.channel
                val summary = copy(source, channel)
                val writer = FitWriter(channel, summary.sport, summary.startTimeMs, summary, at)
                FitReader.read(channel).verify(summary.records.size, summary.sport)
                expose(temp, temp.displayName)
                return Continuation(handle, writer, summary)
            } catch (e: Exception) {
                handle.close()
                throw e
            }
        } catch (e: Exception) {
            remove(temp)
            throw e
        }
    }

    /** Replaces [source] with its points [start]..[end], finalized again. The working copy is discarded unless the
     * verified result takes the source's place. */
    fun cropFinish(source: FitFileRef, start: Int, end: Int, productName: String = DEFAULT_PRODUCT_NAME): FitSummary {
        val temp = create(source, live = false)
        var published = false
        try {
            val src = open(source).use { FitReader.read(it.channel, source.displayName) }
            src.requireReadable()
            val expectedCount = end - start + 1
            open(temp).use { handle -> FitCrop.write(handle.channel, src, start, end, productName) }
            val result = open(temp).use { FitReader.read(it.channel) }
            result.verify(expectedCount, src.sport)
            if (temp.file != null) {
                Files.move(temp.file.toPath(), requireNotNull(source.file).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                published = true
            } else {
                // MediaStore cannot atomically replace a row: make the good copy visible, then drop the source.
                expose(temp, temp.displayName.removeSuffix(".part") + ".fit")
                published = true
                remove(source)
                expose(temp, source.displayName)
            }
            return result
        } finally {
            if (!published) remove(temp)
        }
    }

    fun finish(source: FitFileRef, endMs: Long, activeMs: Long, smoothFrom: Int, expectedCount: Int,
               previous: FitFileRef? = null, laps: LapRule? = null, smooth: (FitWriter) -> Unit = { it.smoothTrack() }): FitSummary {
        val temp = create(source, live = false)
        var published = false
        try {
            val raw = open(temp).use { handle ->
                val summary = copy(source, handle.channel)
                summary.verify(expectedCount, summary.sport)
                val writer = FitWriter(handle.channel, summary.sport, summary.startTimeMs, summary,
                    resumedAtMs = null, smoothFrom = smoothFrom)
                smooth(writer)
                writer.finalizeFile(endMs, activeMs, laps ?: summary.lapRule())
                summary
            }
            // Reopen from storage so a short or failed write cannot pass on the writer's in-memory state.
            val result = open(temp).use { FitReader.read(it.channel) }
            result.verify(expectedCount, raw.sport, activeMs)
            val destination = previous ?: source
            if (temp.file != null) {
                Files.move(temp.file.toPath(), requireNotNull(destination.file).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                published = true
                if (previous != null) remove(source)
            } else {
                // MediaStore cannot atomically replace an existing row. Make the good copy visible first.
                expose(temp, temp.displayName.removeSuffix(".part") + ".fit")
                published = true
                remove(source)
                if (previous != null) remove(previous)
                expose(temp, destination.displayName)
            }
            return result
        } finally {
            if (!published) remove(temp)
        }
    }
}
