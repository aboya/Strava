package dev.stride.reader.record

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.io.IOException

internal class TrackUploadException(message: String) : IOException(message)

internal data class TrackUploadResult(
    val uploadId: String,
    val activityId: String,
    val activityName: String?,
    val activityType: String?,
    val activityUrl: String?
)

internal data class TrackUploadProgress(
    val uploadId: String,
    val workflow: String,
    val progress: Int,
    val activity: TrackUploadResult?,
    val error: String?,
    val duplicateName: String?,
    val duplicateUrl: String?
)

internal object TrackUploadParser {
    private val FIT_MEDIA_TYPE = "application/octet-stream".toMediaType()

    fun parseCsrfToken(html: String): String? {
        val doc = Jsoup.parse(html)
        val meta = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()
        if (!meta.isNullOrBlank()) return meta
        return doc.selectFirst("form[action=/upload/files] input[name=authenticity_token]")
            ?.attr("value")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    fun buildUploadBody(csrf: String, fileName: String, bytes: ByteArray): RequestBody =
        MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("_method", "post")
            .addFormDataPart("authenticity_token", csrf)
            .addFormDataPart("files[]", fileName, bytes.toRequestBody(FIT_MEDIA_TYPE))
            .build()

    fun parseUploadResponse(json: String): TrackUploadProgress = parseFirstEntry(json)

    fun parseProgressResponse(json: String): TrackUploadProgress = parseFirstEntry(json)

    fun formatFailure(entry: TrackUploadProgress): String {
        if (entry.workflow == "empty") return "Файл трека пустой"
        val dupName = entry.duplicateName?.takeIf { it.isNotBlank() }
        val err = entry.error?.takeIf { it.isNotBlank() }
        return when {
            dupName != null && err != null -> "$err ($dupName)"
            dupName != null -> "Дубликат тренировки: $dupName"
            err != null -> err
            else -> "Ошибка обработки файла на Strava"
        }
    }

    private fun parseFirstEntry(json: String): TrackUploadProgress {
        val array = JsonParser.parseString(json).takeIf { it.isJsonArray }?.asJsonArray
            ?: throw TrackUploadException("Некорректный ответ сервера загрузки")
        val item = array.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
            ?: throw TrackUploadException("Пустой ответ сервера загрузки")

        val uploadId = item.str("id_str") ?: item.str("id")
            ?: throw TrackUploadException("Сервер не вернул ID загрузки")
        val workflow = item.str("workflow").orEmpty()
        val progress = item["progress"]?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
        val error = item.str("error")
        val duplicateName = item.str("duplicate_name")
        val duplicateUrl = item.str("duplicate_url")
        val activity = item["activity"]?.takeIf { it.isJsonObject }?.asJsonObject?.let { act ->
            val actId = act.str("id_str") ?: act.str("id") ?: return@let null
            TrackUploadResult(
                uploadId = uploadId,
                activityId = actId,
                activityName = act.str("name"),
                activityType = act.str("display_type") ?: act.str("type"),
                activityUrl = act.str("activity_url")
            )
        }

        return TrackUploadProgress(
            uploadId = uploadId,
            workflow = workflow,
            progress = progress,
            activity = activity,
            error = error,
            duplicateName = duplicateName,
            duplicateUrl = duplicateUrl
        )
    }

    private fun JsonObject.str(key: String): String? {
        val el: JsonElement = get(key) ?: return null
        if (el.isJsonNull || !el.isJsonPrimitive) return null
        return el.asString.takeIf { it.isNotBlank() }
    }
}
