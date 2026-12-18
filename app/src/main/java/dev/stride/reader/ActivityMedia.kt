package dev.stride.reader

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType

internal val mediaUuid = Regex("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

internal data class EditMedia(
    val id: String, val type: Int, val caption: String = "", val preview: String? = null,
    val local: String? = null, val takenAt: Long = 0, val trim: Boolean = false
) {
    init {
        require(mediaUuid.matches(id) && type in 1..2)
    }

    fun metadata(athlete: Long) = JsonObject().apply {
        require(athlete > 0 && takenAt > 0)
        addProperty("athlete_id", athlete)
        addProperty("uuid", id)
        addProperty("taken_at", takenAt)
        addProperty("media_type", type)
        add("location", JsonNull.INSTANCE)
    }.toString()
}

// Keep successful uploads for the lifetime of the draft, including a retry of the final form POST.
internal class MediaUploads {
    private val sent = mutableSetOf<String>()

    suspend fun prepare(entries: List<EditMedia>, send: suspend (EditMedia, Int, Int) -> Unit) {
        val pending = entries.filter { it.local != null && it.id !in sent }
        pending.forEachIndexed { index, item ->
            send(item, index + 1, pending.size)
            sent.add(item.id)
        }
    }
}

internal class MediaForm(val athlete: Long, val entries: List<EditMedia>, private val primary: String?) {
    companion object {
        fun parse(data: JsonObject, activity: String, viewer: String): MediaForm {
            require(data["activityId"].asString == activity && data["athleteId"].asString == viewer)
            val entries = data.getAsJsonArray("media").map {
                val row = it.asJsonObject
                require(row["athlete_id"].asString == viewer)
                val image = row["urls"]?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()
                    ?.sortedBy { entry -> entry.key.toIntOrNull() ?: Int.MAX_VALUE }
                    ?.firstNotNullOfOrNull { entry -> entry.value.takeIf { it.isJsonPrimitive }?.asString?.takeIf(Photo::allowed) }
                EditMedia(row["unique_id"].asString, row["media_type"].asInt,
                    row["caption"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(), image)
            }
            return MediaForm(viewer.toLong(), entries, data["defaultPhotoId"]?.takeIf { it.isJsonPrimitive }?.asString)
        }
    }

    fun append(builder: FormBody.Builder, media: List<EditMedia>) {
        require(media.distinctBy { it.id }.size == media.size)
        media.forEachIndexed { index, item ->
            val key = "photos[${item.id}]"
            builder.add("$key[rank]", index.toString())
            builder.add("$key[media_type]", item.type.toString())
            builder.add("$key[caption]", item.caption)
        }
        builder.add("default_photo_id", media.find { it.id == primary }?.id ?: media.firstOrNull()?.id.orEmpty())
    }
}

internal fun Photo.captionPath(): String {
    require(editable && mediaId != null && mediaUuid.matches(mediaId))
    return "/media/${if (video) 2 else 1}/$mediaId/add_caption"
}

internal fun captionBody(value: String) = JsonObject().apply { addProperty("caption", value) }.toString()

// The metadata response gives max_size, 1600 for photos. The site does not say whether it limits the edge
// in pixels or the file in KB, and S3 accepts a larger file either way. Keep a photo within both readings.
internal const val PHOTO_LIMIT = 1600

internal class UploadTarget private constructor(val url: HttpUrl, val contentType: MediaType, val maxSize: Int?) {
    // Longest photo edge in pixels and the largest JPEG in bytes.
    val photoEdge get() = minOf(maxSize ?: PHOTO_LIMIT, PHOTO_LIMIT)
    val photoBytes get() = photoEdge * 1024L

    companion object {
        fun parse(body: String, type: Int): UploadTarget {
            val data = JsonParser.parseString(body).asJsonObject
            val url = data["uri"].asString.toHttpUrl()
            val headers = data.getAsJsonObject("header")
            require(data["method"].asString == "PUT" && url.isHttps && url.port == 443 &&
                url.username.isEmpty() && url.password.isEmpty() && url.host == headers["Host"].asString &&
                url.host.matches(Regex("""strava-(?:photo|video)-uploads-prod\.s3(?:-accelerate)?\.amazonaws\.com""")))
            val mime = headers["Content-Type"].asString.toMediaType()
            require(mime.type == (if (type == 2) "video" else "image") || mime.toString() == "application/octet-stream")
            val limit = data["max_size"]?.takeIf { it.isJsonPrimitive }?.asString?.toIntOrNull()?.takeIf { it >= 256 }
            return UploadTarget(url, mime, limit)
        }
    }
}

// Lower the JPEG quality until the file fits. The edge is already within the limit.
internal fun jpegQualities() = listOf(90, 84, 78, 70, 60)
