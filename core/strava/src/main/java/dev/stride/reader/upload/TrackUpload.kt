package dev.stride.reader.upload

import dev.stride.reader.asList
import dev.stride.reader.asObj
import dev.stride.reader.field
import dev.stride.reader.int
import dev.stride.reader.id
import dev.stride.reader.localized
import dev.stride.reader.obj
import com.google.gson.JsonParser
import dev.stride.reader.strava.R
import okhttp3.MultipartBody
import okhttp3.RequestBody
import org.jsoup.Jsoup
import java.io.IOException

class TrackUploadException(message: String) : IOException(message)

data class TrackUploadResult(
    val uploadId: String,
    val activityId: String,
    val activityName: String?,
    val activityType: String?,
    val activityUrl: String?
)

data class TrackUploadProgress(
    val uploadId: String,
    val workflow: String,
    val progress: Int,
    val activity: TrackUploadResult?,
    val error: String?,
    val duplicateName: String?,
    val duplicateUrl: String?
)

object TrackUploadParser {

    fun parseCsrfToken(html: String): String? {
        val doc = Jsoup.parse(html)
        val meta = doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()
        if (!meta.isNullOrBlank()) return meta
        return doc.selectFirst("form[action=/upload/files] input[name=authenticity_token]")
            ?.attr("value")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    fun buildUploadBody(csrf: String, file: UploadFile): RequestBody =
        MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("_method", "post")
            .addFormDataPart("authenticity_token", csrf)
            .addFormDataPart("files[]", file.name, file.body())
            .build()

    fun parseUploadResponse(json: String): TrackUploadProgress = parseFirstEntry(json)

    fun parseProgressResponse(json: String): TrackUploadProgress = parseFirstEntry(json)

    fun formatFailure(entry: TrackUploadProgress): String {
        if (entry.workflow == "empty") return localized(R.string.site_track_file_empty)
        val dupName = entry.duplicateName?.takeIf { it.isNotBlank() }
        val err = entry.error?.takeIf { it.isNotBlank() }
        return when {
            dupName != null && err != null -> "$err ($dupName)"
            dupName != null -> localized(R.string.site_workout_duplicate, dupName)
            err != null -> err
            else -> localized(R.string.site_file_processing_error)
        }
    }

    private fun parseFirstEntry(json: String): TrackUploadProgress {
        val array = JsonParser.parseString(json).asList
            ?: throw TrackUploadException(localized(R.string.site_upload_bad_response))
        val item = array.firstOrNull().asObj
            ?: throw TrackUploadException(localized(R.string.site_upload_empty_response))

        val uploadId = item.field("id_str") ?: item.field("id")
            ?: throw TrackUploadException(localized(R.string.site_upload_id_missing))
        val workflow = item.field("workflow").orEmpty()
        val progress = item.int("progress")?.coerceIn(0, 100) ?: 0
        val error = item.field("error")
        val duplicateName = item.field("duplicate_name")
        val duplicateUrl = item.field("duplicate_url")
        val activity = item.obj("activity")?.let { act ->
            val actId = act.id("id_str") ?: act.id("id") ?: return@let null
            TrackUploadResult(
                uploadId = uploadId,
                activityId = actId,
                activityName = act.field("name"),
                activityType = act.field("display_type") ?: act.field("type"),
                activityUrl = act.field("activity_url")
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

}
