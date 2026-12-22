package dev.stride.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.util.Locale

class StravaSettingsApi(private val client: StravaClient, private val avatars: Avatars) : AccountSettingsRequests, AddressRequests {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val jpegMediaType = "image/jpeg".toMediaType()

    private suspend fun getSettingsHtml(path: String): String =
        client.request("$ORIGIN$path", client = HttpTransport.profileHttp) {
            desktop()
            header("Accept-Language", "en-US,en;q=0.9")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }

    suspend fun activityVisibility(): String? {
        val html = getSettingsHtml("/settings/privacy")
        return withContext(Dispatchers.Default) {
            markup("settings.privacy") {
                StravaSettingsParser.parsePrivacy(html).settings.firstOrNull { it.name == "activity_visibility" }?.selectedValue
            }
        }
    }

    override suspend fun loadAll(): StravaSettingsSnapshot = coroutineScope {
        val profileHtml = async { getSettingsHtml("/settings/profile") }
        val displayHtml = async { getSettingsHtml("/settings/display") }
        val privacyHtml = async { getSettingsHtml("/settings/privacy") }
        val emailHtml = async { getSettingsHtml("/settings/email") }
        val pHtml = profileHtml.await()
        val dHtml = displayHtml.await()
        val privHtml = privacyHtml.await()
        val eHtml = emailHtml.await()
        withContext(Dispatchers.Default) {
            val profile = StravaSettingsParser.parseProfile(pHtml)
            val display = StravaSettingsParser.parseDisplay(dHtml)
            val privacy = StravaSettingsParser.parsePrivacy(privHtml, profile.athleteId)
            val email = StravaSettingsParser.parseEmail(eHtml)
            StravaSettingsSnapshot(profile.athleteId, profile, display, privacy, email)
        }
    }

    override suspend fun loadProfile(): ProfileSettingsData {
        val html = getSettingsHtml("/settings/profile")
        return withContext(Dispatchers.Default) { StravaSettingsParser.parseProfile(html) }
    }

    override suspend fun loadHideAddress(path: String): HideAddressData {
        val html = getSettingsHtml(path)
        return withContext(Dispatchers.Default) { StravaSettingsParser.parseHideAddress(html) }
    }

    override suspend fun updateAthlete(
        athleteId: String,
        csrfToken: String,
        refererPath: String,
        fields: Map<String, Any?>
    ) {
        val payload = StravaSettingsParser.buildUpdateAthleteBody(fields)
        val body = client.request("$ORIGIN/athletes/$athleteId", client = HttpTransport.profileHttp) {
            desktop().xhr(JS_ACCEPT).from("$ORIGIN$refererPath", origin = true).csrf(csrfToken)
            header("Accept-Language", "en-US,en;q=0.9")
            put(payload.toRequestBody(jsonMediaType))
        }
        val ok = runCatching {
            JsonParser.parseString(body).asJsonObject["success"]?.asBoolean == true
        }.getOrDefault(false)
        check(ok) { "Strava rejected athlete update" }
    }

    override suspend fun updateAthleteSettings(
        csrfToken: String,
        path: String,
        settings: Map<String, Any?>
    ) {
        val payload = StravaSettingsParser.buildUpdateAthleteSettingsBody(settings)
        val body = client.request("$ORIGIN$path", client = HttpTransport.profileHttp) {
            desktop().xhr().from("$ORIGIN/settings/privacy", origin = true).csrf(csrfToken)
            header("Accept-Language", "en-US,en;q=0.9")
            put(payload.toRequestBody(jsonMediaType))
        }
        checkOptionalSuccess(body, "Strava rejected map visibility update")
    }

    override suspend fun createPrivateLocation(
        csrfToken: String,
        path: String,
        radiusMeters: Int,
        lat: Double,
        lng: Double,
        address: String
    ) {
        val payload = StravaSettingsParser.buildCreatePrivateLocationBody(radiusMeters, lat, lng, address)
        val body = client.request("$ORIGIN$path", client = HttpTransport.profileHttp) {
            desktop().xhr().from("$ORIGIN/settings/privacy/hide-address", origin = true).csrf(csrfToken)
            header("Accept-Language", "en-US,en;q=0.9")
            post(payload.toRequestBody(jsonMediaType))
        }
        checkOptionalSuccess(body, "Strava rejected address")
    }

    override suspend fun deletePrivateLocation(csrfToken: String, deletePath: String) {
        val body = client.request("$ORIGIN$deletePath", client = HttpTransport.profileHttp) {
            desktop().xhr().from("$ORIGIN/settings/privacy/hide-address", origin = true).csrf(csrfToken)
            header("Accept-Language", "en-US,en;q=0.9")
            delete()
        }
        checkOptionalSuccess(body, "Strava rejected address deletion")
    }

    override suspend fun regeneratePrivateLocation(csrfToken: String, regeneratePath: String) {
        val body = client.request("$ORIGIN$regeneratePath", client = HttpTransport.profileHttp) {
            desktop().xhr().from("$ORIGIN/settings/privacy/hide-address", origin = true).csrf(csrfToken)
            header("Accept-Language", "en-US,en;q=0.9")
            put("{}".toRequestBody(jsonMediaType))
        }
        checkOptionalSuccess(body, "Strava rejected address reposition")
    }

    private fun checkOptionalSuccess(body: String, errorMessage: String) {
        if (body.isBlank()) return
        val rejected = runCatching {
            val obj = JsonParser.parseString(body).asJsonObject
            obj["success"]?.takeIf { it.isJsonPrimitive }?.asBoolean == false ||
                !obj["error"]?.takeIf { it.isJsonPrimitive }?.asString.isNullOrBlank()
        }.getOrDefault(false)
        check(!rejected) { StravaSettingsParser.parseErrorMessage(body) ?: errorMessage }
    }

    override suspend fun searchLocations(
        query: String,
        nearLat: Double?,
        nearLng: Double?,
        refererPath: String
    ): List<LocationSuggestion> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val urlBuilder = "$ORIGIN/api/v3/map-search".toHttpUrl().newBuilder()
            .addQueryParameter("q", trimmed)
            .addQueryParameter("entity_types", "poi,locality")
            .addQueryParameter("lang", "en-US")
        if (nearLat != null && nearLng != null) {
            urlBuilder.addQueryParameter("location", String.format(Locale.ROOT, "%s,%s", nearLat, nearLng))
        }
        val json = client.request(urlBuilder.build().toString(), client = HttpTransport.profileHttp) {
            desktop().from("$ORIGIN$refererPath")
            header("Accept", "application/json, text/plain, */*")
        }
        return withContext(Dispatchers.Default) { StravaSettingsParser.parseMapSearchList(json) }
    }

    suspend fun uploadAvatar(
        context: Context,
        uri: Uri,
        athleteId: String,
        formToken: String?,
        csrfToken: String
    ): ProfileSettingsData {
        val jpegBytes = withContext(Dispatchers.IO) { prepareAvatarJpeg(context, uri) }
        val token = formToken ?: csrfToken
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("utf8", "✓")
            .addFormDataPart("_method", "patch")
            .addFormDataPart("authenticity_token", token)
            .addFormDataPart("athlete[image]", "avatar.jpg", jpegBytes.toRequestBody(jpegMediaType))
            .addFormDataPart("from", "new_settings")
            .build()

        val cropLocation = client.submit(
            "$ORIGIN/athletes/$athleteId",
            client = HttpTransport.uploadHttp
        ) {
            desktop().from("$ORIGIN/settings/profile", origin = true)
            header("Accept-Language", "en-US,en;q=0.9")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            post(multipart)
        }.moved("avatar.upload") { Regex("/pictures/[0-9]+/edit").matches(it.encodedPath) }.toString()

        val cropHtml = client.request(cropLocation, client = HttpTransport.profileHttp) {
            desktop().from("$ORIGIN/settings/profile")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        val cropForm = withContext(Dispatchers.Default) {
            StravaSettingsParser.parsePictureEdit(cropHtml, cropLocation)
        }
        val rawImage = client.requestBytes(cropForm.imageUrl, client = HttpTransport.profileHttp) {
            desktop().from(cropLocation)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawImage, 0, rawImage.size, bounds)
        val w = bounds.outWidth.coerceAtLeast(100)
        val h = bounds.outHeight.coerceAtLeast(100)
        val side = minOf(w, h)
        val x = (w - side) / 2
        val y = (h - side) / 2

        val cropBody = FormBody.Builder()
            .add("utf8", "✓")
            .add("_method", "patch")
            .add("authenticity_token", cropForm.authenticityToken)
            .add("picture[x]", x.toString())
            .add("picture[y]", y.toString())
            .add("picture[width]", side.toString())
            .add("picture[height]", side.toString())
            .add("from", cropForm.from)
            .add("commit", "Save")
            .build()

        client.submit("$ORIGIN${cropForm.actionPath}", client = HttpTransport.profileHttp) {
            desktop().from(cropLocation, origin = true)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            post(cropBody)
        }.movedTo("avatar.crop", "/settings/profile")
        val refreshed = loadProfile()
        refreshed.avatarUrl?.let { avatars[athleteId] = it }
        return refreshed
    }

    override suspend fun removeAvatar(athleteId: String, formToken: String?, csrfToken: String): ProfileSettingsData {
        val body = FormBody.Builder()
            .add("utf8", "✓")
            .add("_method", "delete")
            .add("authenticity_token", formToken ?: csrfToken)
            .build()
        val answer = client.submit("$ORIGIN/settings/remove_picture", client = HttpTransport.profileHttp) {
            desktop().from("$ORIGIN/settings/profile", origin = true).csrf(csrfToken)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            post(body)
        }
        // The dumps have no example of this answer, so any page of the site counts.
        if (answer is FormAnswer.Moved) answer.moved("avatar.remove") { true }
        val refreshed = loadProfile()
        avatars.remove(athleteId)
        return refreshed
    }

    private fun prepareAvatarJpeg(context: Context, uri: Uri): ByteArray {
        val maxEdge = 2048
        val maxBytes = 800 * 1024
        val bitmap = if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                val size = info.size
                val longest = maxOf(size.width, size.height)
                if (longest > maxEdge) {
                    decoder.setTargetSize(
                        (size.width * maxEdge / longest).coerceAtLeast(1),
                        (size.height * maxEdge / longest).coerceAtLeast(1)
                    )
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > maxEdge) {
                opts.inSampleSize *= 2
            }
            opts.inJustDecodeBounds = false
            val raw = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: error("Cannot decode image")
            val orientation = runCatching {
                context.contentResolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }
            }.getOrNull()
            val rot = when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (rot == 0f) raw
            else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot) }, true)
        }
        val out = ByteArrayOutputStream()
        var quality = 90
        while (true) {
            out.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= maxBytes || quality <= 50) break
            quality -= 10
        }
        return out.toByteArray()
    }
}
