package dev.stride.reader.workout

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.*
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import dev.stride.reader.*
import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID

private const val VIDEO_SECONDS = 31

internal suspend fun Context.pickedMedia(uri: Uri): EditMedia = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    val type = when (contentResolver.getType(uri)?.substringBefore('/')) {
        "image" -> 1
        "video" -> 2
        else -> error("Unsupported media")
    }
    val taken = runCatching {
        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATE_TAKEN), null, null, null)?.use {
            if (it.moveToFirst()) it.getLong(0) else null
        }
    }.getOrNull()?.takeIf { it > 0 } ?: System.currentTimeMillis()
    val trim = type == 2 && videoInfo(uri) {
        val duration = requireNotNull(extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)).toLong()
        require(duration > 0)
        duration > VIDEO_SECONDS * 1000
    }
    EditMedia(UUID.randomUUID().toString(), type, local = uri.toString(), takenAt = taken, trim = trim)
}

private fun <T> Context.videoInfo(uri: Uri, read: MediaMetadataRetriever.() -> T): T {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(this, uri)
        return retriever.read()
    } finally {
        retriever.release()
    }
}

internal suspend fun Context.localPreview(item: EditMedia): Bitmap? = withContext(Dispatchers.IO) {
    val uri = Uri.parse(item.local)
    if (item.type == 1) decodePhoto(uri, 256)
    else videoInfo(uri) {
        if (Build.VERSION.SDK_INT >= 27) getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256)
        else frameAtTime
    }
}

private fun Context.decodePhoto(uri: Uri, edge: Int): Bitmap {
    if (Build.VERSION.SDK_INT >= 28) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            val size = info.size
            val longest = maxOf(size.width, size.height)
            if (longest > edge) decoder.setTargetSize((size.width * edge / longest).coerceAtLeast(1),
                (size.height * edge / longest).coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    fun decode() = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    decode()
    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > edge) options.inSampleSize *= 2
    options.inJustDecodeBounds = false
    val image = requireNotNull(decode())
    val orientation = runCatching { contentResolver.openInputStream(uri)?.use {
        ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } }.getOrNull()
    val rotation = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270 -> 270
        else -> 0
    }
    if (rotation == 0) return image
    return Bitmap.createBitmap(image, 0, 0, image.width, image.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
}

// Copy encoded audio/video samples. The website also limits a clip to the first 31 seconds.
private fun Context.writeClip(uri: Uri, file: File) {
    val input = MediaExtractor()
    try {
        input.setDataSource(this, uri, null)
        val output = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val tracks = mutableMapOf<Int, Int>()
            var capacity = 4 * 1024 * 1024
            var video = -1
            var audio = false
            for (index in 0 until input.trackCount) {
                val format = input.getTrackFormat(index)
                when (format.getString(MediaFormat.KEY_MIME)?.substringBefore('/')) {
                    "video" -> {
                        if (video >= 0) continue
                        video = index
                        if (format.containsKey(MediaFormat.KEY_ROTATION)) output.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
                    }
                    "audio" -> if (audio) continue else audio = true
                    else -> continue
                }
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) capacity = maxOf(capacity, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                input.selectTrack(index)
                tracks[index] = output.addTrack(format)
            }
            require(video >= 0)
            output.start()
            val buffer = ByteBuffer.allocateDirect(capacity.coerceAtMost(16 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            var hasVideo = false
            while (input.sampleTrackIndex >= 0 && input.sampleTime < VIDEO_SECONDS * 1_000_000L) {
                val size = input.readSampleData(buffer, 0)
                if (size < 0) break
                val flags = if (input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, input.sampleTime, flags)
                output.writeSampleData(tracks.getValue(input.sampleTrackIndex), buffer, info)
                if (input.sampleTrackIndex == video) hasVideo = true
                if (!input.advance()) break
            }
            output.stop()
            check(hasVideo)
        } finally {
            output.release()
        }
    } finally {
        input.release()
    }
}

internal suspend fun ActivityApi.sendMedia(context: Context, workout: Workout, form: EditForm, item: EditMedia) = withContext(Dispatchers.IO) {
    val uri = Uri.parse(requireNotNull(item.local))
    val file = File.createTempFile("upload-", if (item.type == 1) ".jpg" else ".mp4", context.cacheDir)
    try {
        uploadMedia(workout, form, item, file) { target ->
            if (item.type == 2) context.writeClip(uri, file) else context.writePhoto(uri, file, target.photoEdge, target.photoBytes)
        }
    } finally {
        file.delete()
    }
}

// S3 accepts a photo above the limit from the metadata response, but Strava may never attach it to the activity.
internal fun Context.writePhoto(uri: Uri, file: File, edge: Int, bytes: Long) {
    val bitmap = decodePhoto(uri, edge)
    try {
        for (quality in jpegQualities()) {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it)) }
            if (file.length() <= bytes) return
        }
        error("Photo exceeds the upload limit")
    } finally {
        bitmap.recycle()
    }
}
