package dev.stride.reader.record

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.core.content.FileProvider
import dev.stride.reader.localized
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.ReadableByteChannel
import java.nio.channels.WritableByteChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private class DualFdChannel(private val pfd: ParcelFileDescriptor) : FileChannel() {
    private val readCh = FileInputStream(pfd.fileDescriptor).channel
    private val writeCh = FileOutputStream(pfd.fileDescriptor).channel

    override fun read(dst: ByteBuffer): Int = readCh.read(dst)
    override fun read(dsts: Array<out ByteBuffer>, offset: Int, length: Int): Long = readCh.read(dsts, offset, length)
    override fun read(dst: ByteBuffer, position: Long): Int = readCh.read(dst, position)
    override fun write(src: ByteBuffer): Int = writeCh.write(src)
    override fun write(srcs: Array<out ByteBuffer>, offset: Int, length: Int): Long = writeCh.write(srcs, offset, length)
    override fun write(src: ByteBuffer, position: Long): Int = writeCh.write(src, position)
    override fun position(): Long = writeCh.position()
    override fun position(newPosition: Long): FileChannel {
        writeCh.position(newPosition)
        return this
    }
    override fun size(): Long = writeCh.size()
    override fun truncate(size: Long): FileChannel {
        writeCh.truncate(size)
        return this
    }
    override fun force(metaData: Boolean) = writeCh.force(metaData)
    override fun transferTo(position: Long, count: Long, target: WritableByteChannel): Long =
        readCh.transferTo(position, count, target)
    override fun transferFrom(src: ReadableByteChannel, position: Long, count: Long): Long =
        writeCh.transferFrom(src, position, count)
    override fun map(mode: MapMode, position: Long, size: Long): MappedByteBuffer =
        throw UnsupportedOperationException()
    override fun lock(position: Long, size: Long, shared: Boolean): FileLock =
        writeCh.lock(position, size, shared)
    override fun tryLock(position: Long, size: Long, shared: Boolean): FileLock? =
        writeCh.tryLock(position, size, shared)
    override fun implCloseChannel() {
        runCatching { readCh.close() }
        runCatching { writeCh.close() }
        runCatching { pfd.close() }
    }
}

data class FitFileRef(
    val displayName: String,
    val uri: Uri?,
    val file: File?,
    val sizeBytes: Long,
    val modifiedMs: Long
)

class FitFileHandle(
    val ref: FitFileRef,
    val channel: FileChannel,
    private val closeable: Closeable
) : Closeable {
    override fun close() {
        runCatching { channel.force(false) }
        runCatching { closeable.close() }
    }
}

object FitStorage {
    private const val SUBFOLDER = "Stride"
    private const val FIT_MIME = "application/octet-stream"
    private const val LOG_EXT = ".jsonl"
    const val IMU_EXT = ".imu"
    const val WALK_EXT = ".walk"

    fun logFileNameFor(fitDisplayName: String, ext: String = LOG_EXT): String {
        val base = if (fitDisplayName.endsWith(".fit", ignoreCase = true)) {
            fitDisplayName.dropLast(4)
        } else {
            fitDisplayName
        }
        return "$base$ext"
    }

    private fun buildFileName(sport: WorkoutSport, timeMs: Long): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(timeMs))
        val tag = when (sport) {
            WorkoutSport.BIKE -> "ride"
            WorkoutSport.RUN -> "run"
            WorkoutSport.WALK -> "walk"
        }
        return "Stride_${tag}_$stamp.fit"
    }

    fun createNew(context: Context, sport: WorkoutSport, startTimeMs: Long): FitFileHandle {
        val name = buildFileName(sport, startTimeMs)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, FIT_MIME)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error(localized(R.string.recording_fit_create_failed, SUBFOLDER))
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: error(localized(R.string.recording_fit_open_failed))
            val channel = DualFdChannel(pfd)
            val ref = FitFileRef(name, uri, null, 0L, startTimeMs)
            FitFileHandle(ref, channel, channel)
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            val raf = RandomAccessFile(file, "rw")
            val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.gpx", file)
            val ref = FitFileRef(name, shareUri, file, 0L, startTimeMs)
            FitFileHandle(ref, raf.channel, raf)
        }
    }

    fun findLatest(context: Context): FitFileRef? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ? " +
                "AND ${MediaStore.Downloads.IS_PENDING} = 0"
            val args = arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER/", "%.fit")
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, sort
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE))
                val modSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED))
                if (size < FitProtocol.HEADER_SIZE) return null
                val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                FitFileRef(name, uri, null, size, modSec * 1000L)
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            val latest = dir.listFiles { f -> f.isFile && f.name.endsWith(".fit", ignoreCase = true) && f.length() >= FitProtocol.HEADER_SIZE }
                ?.maxByOrNull { it.lastModified() } ?: return null
            val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.gpx", latest)
            FitFileRef(latest.name, shareUri, latest, latest.length(), latest.lastModified())
        }
    }

    fun openForAppend(context: Context, ref: FitFileRef): FitFileHandle {
        return if (ref.file != null) {
            val raf = RandomAccessFile(ref.file, "rw")
            FitFileHandle(ref, raf.channel, raf)
        } else {
            val uri = requireNotNull(ref.uri)
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: error(localized(R.string.recording_fit_latest_open_failed))
            val channel = DualFdChannel(pfd)
            FitFileHandle(ref, channel, channel)
        }
    }

    fun listFiles(context: Context, limit: Int = 20): List<FitFileRef> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val out = mutableListOf<FitFileRef>()
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} = ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ? " +
                "AND ${MediaStore.Downloads.IS_PENDING} = 0"
            val args = arrayOf("${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER/", "%.fit")
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, sort
            )?.use { cursor ->
                while (cursor.moveToNext() && out.size < limit) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                    val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME))
                    val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE))
                    val modSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED))
                    val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    out.add(FitFileRef(name, uri, null, size, modSec * 1000L))
                }
            }
            out
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            dir.listFiles { f -> f.isFile && f.name.endsWith(".fit", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.take(limit)
                ?.map {
                    val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.gpx", it)
                    FitFileRef(it.name, shareUri, it, it.length(), it.lastModified())
                } ?: emptyList()
        }
    }

    fun delete(context: Context, ref: FitFileRef) {
        // An entry that is already gone is what was asked for.
        if (ref.file != null) check(ref.file.delete() || !ref.file.exists())
        else context.contentResolver.delete(requireNotNull(ref.uri), null, null)
    }

    fun share(context: Context, ref: FitFileRef) {
        val uri = ref.uri ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = FIT_MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, ref.displayName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, ref.displayName).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun createOrOpenLog(context: Context, fitDisplayName: String, startTimeMs: Long, ext: String = LOG_EXT): FitFileHandle {
        val name = logFileNameFor(fitDisplayName, ext)
        val existing = findLogByName(context, name)
        if (existing != null) {
            val handle = openForAppend(context, existing)
            handle.channel.position(handle.channel.size())
            return handle
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, FIT_MIME)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error(localized(R.string.recording_log_create_failed, SUBFOLDER))
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: error(localized(R.string.recording_log_open_failed))
            val channel = DualFdChannel(pfd)
            val ref = FitFileRef(name, uri, null, 0L, startTimeMs)
            FitFileHandle(ref, channel, channel)
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            val raf = RandomAccessFile(file, "rw")
            raf.channel.position(raf.channel.size())
            val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.gpx", file)
            val ref = FitFileRef(name, shareUri, file, raf.length(), startTimeMs)
            FitFileHandle(ref, raf.channel, raf)
        }
    }

    fun findLogForFit(context: Context, fitDisplayName: String): FitFileRef? =
        findLogByName(context, logFileNameFor(fitDisplayName))

    /** The sensor file of a .jsonl log; runs recorded before it existed have none. */
    fun findImuForLog(context: Context, logDisplayName: String): FitFileRef? =
        findLogByName(context, logDisplayName.removeSuffix(LOG_EXT) + IMU_EXT)

    /** The [WalkTrace] of an unfinished walk, by the name its FIT file started with. */
    fun findWalkTrace(context: Context, fitDisplayName: String): FitFileRef? =
        findLogByName(context, logFileNameFor(fitDisplayName, WALK_EXT))

    private fun findLogByName(context: Context, logName: String): FitFileRef? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.DISPLAY_NAME} = ?"
            val args = arrayOf("%$SUBFOLDER%", logName)
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, sort
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE))
                val modSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED))
                val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                FitFileRef(name, uri, null, size, modSec * 1000L)
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            val file = File(dir, logName)
            if (!file.isFile) return null
            val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.gpx", file)
            FitFileRef(file.name, shareUri, file, file.length(), file.lastModified())
        }
    }

    fun listLogFiles(context: Context, limit: Int = 20): List<FitFileRef> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val out = mutableListOf<FitFileRef>()
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.DATE_MODIFIED
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ? AND ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%$SUBFOLDER%", "%$LOG_EXT")
            val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, sort
            )?.use { cursor ->
                while (cursor.moveToNext() && out.size < limit) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                    val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME))
                    val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE))
                    val modSec = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED))
                    val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                    out.add(FitFileRef(name, uri, null, size, modSec * 1000L))
                }
            }
            out
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBFOLDER)
            dir.listFiles { f -> f.isFile && f.name.endsWith(LOG_EXT, ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.take(limit)
                ?.map {
                    val shareUri = FileProvider.getUriForFile(context, "${context.packageName}.gpx", it)
                    FitFileRef(it.name, shareUri, it, it.length(), it.lastModified())
                } ?: emptyList()
        }
    }

    /** Streams a log line by line; a 90-minute run writes ~50 MB, too much to hold as one string. */
    fun <T> useLogLines(context: Context, ref: FitFileRef, block: (Sequence<String>) -> T): T {
        return openStream(context, ref).bufferedReader(Charsets.UTF_8).use { reader ->
            block(reader.lineSequence().filter { it.isNotBlank() })
        }
    }

    fun openStream(context: Context, ref: FitFileRef): InputStream {
        if (ref.file != null) return ref.file.inputStream()
        val uri = requireNotNull(ref.uri) { localized(R.string.recording_log_unavailable) }
        return context.contentResolver.openInputStream(uri) ?: error(localized(R.string.recording_log_read_failed))
    }
}
