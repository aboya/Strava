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

internal data class ProfileSettingsData(
    val athleteId: String,
    val csrfToken: String,
    val formToken: String?,
    val avatarUrl: String?,
    val firstName: String,
    val lastName: String,
    val birthYear: String,
    val birthMonth: String,
    val birthDay: String,
    val gender: String,
    val city: String,
    val state: String,
    val country: String,
    val timezone: String,
    val isUpdatingZone: Boolean,
    val weight: String,
    val weightLabel: String,
    val weightMin: Double,
    val weightMax: Double,
    val username: String
) {
    val locationDisplay: String
        get() = listOf(city, state, country).filter { it.isNotBlank() }.joinToString(", ")

    val vanityUrl: String
        get() = if (username.isBlank()) "" else "$ORIGIN/athletes/$username"
}

internal data class DisplaySettingsData(
    val csrfToken: String,
    val measurementPreference: String,
    val temperatureShowMetric: Boolean,
    val athleteType: Int,
    val prioritizeRecentFeed: Boolean
)

internal data class EmailSettingItem(
    val key: String,
    val label: String,
    val checked: Boolean,
    val isNewsletter: Boolean = false
)

internal data class EmailSettingGroup(
    val title: String,
    val items: List<EmailSettingItem>
)

internal data class EmailSettingsData(
    val csrfToken: String,
    val groups: List<EmailSettingGroup>
)

internal data class PrivacyVisibilityOption(
    val value: String,
    val title: String
)

internal data class PrivacyVisibilitySetting(
    val name: String,
    val title: String,
    val selectedValue: String,
    val options: List<PrivacyVisibilityOption>
)

internal data class MapVisibilitySettings(
    val numPrivateLocations: Int,
    val defaultStreamPrivacy: String,
    val defaultActivityMapVisibility: String,
    val hideAddressPath: String = "/settings/privacy/hide-address",
    val hideAnywherePath: String = "/settings/privacy/hide-anywhere",
    val athleteSettingsPath: String = "/athlete_settings",
    val isAthleteUnder18: Boolean = false
) {
    val hideAllMaps: Boolean get() = defaultActivityMapVisibility != "everyone"
}

internal data class PrivacySettingsData(
    val athleteId: String,
    val csrfToken: String,
    val settings: List<PrivacyVisibilitySetting>,
    val mapVisibility: MapVisibilitySettings?
)

internal data class RadiusOption(
    val meters: Int,
    val labelKey: String
)

internal data class PrivateLocationItem(
    val id: String,
    val address: String,
    val mapUrl: String?,
    val repositionRateLimited: Boolean,
    val regeneratePath: String,
    val deletePath: String,
    val radiusMeters: Int?
)

internal data class HideAddressData(
    val csrfToken: String,
    val radiiOptions: List<RadiusOption>,
    val privateLocations: List<PrivateLocationItem>,
    val createPath: String,
    val isAthleteUnder18: Boolean,
    val athleteLat: Double?,
    val athleteLng: Double?
)

internal data class StravaSettingsSnapshot(
    val athleteId: String,
    val profile: ProfileSettingsData,
    val display: DisplaySettingsData,
    val privacy: PrivacySettingsData,
    val email: EmailSettingsData
)

internal data class LocationSuggestion(
    val title: String,
    val locationText: String,
    val city: String,
    val state: String,
    val country: String,
    val lat: Double,
    val lng: Double,
    val formattedAddress: String = ""
) {
    val displayLabel: String
        get() = formattedAddress.ifBlank {
            locationText.ifBlank { listOf(title, state, country).filter { it.isNotBlank() }.joinToString(", ") }
        }
}

internal data class PictureEditForm(
    val actionPath: String,
    val authenticityToken: String,
    val from: String,
    val imageUrl: String
)

internal object StravaSettingsParser {
    private val csrfMetaRegex = Regex("""<meta[^>]+name=["']csrf-token["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val athletePathRegex = Regex("""Strava\.Athletes\.Athlete\(\s*["']/athletes/(\d+)["']\s*,\s*(\d+)""")
    private val weightVarRegex = Regex("""var\s+weight\s*=\s*parseFloat\(\s*["']([^"']*)["']\s*\)""")
    private val weightLabelRegex = Regex("""\{\s*label:\s*["']([^"']+)["']\s*,\s*range:\s*weight_range\s*\}""")
    private val genderAssignRegex = Regex("""athleteAttributes\[['"]gender['"]]\s*=\s*["']([^"']*)["']""")
    private val displayOptRegex = Regex("""options\.([a-zA-Z0-9_]+)\s*=\s*("[^"]*"|true|false|-?\d+)\s*;""")
    private val radiusMetersRegex = Regex("""(\d+)_m$""")

    private val privacySettingTitles = mapOf(
        "profile_visibility" to "Кто видит профиль",
        "activity_visibility" to "Тренировки",
        "group_activity_visibility" to "Групповые тренировки",
        "flyby_visibility" to "Flyby",
        "local_legend_visibility" to "Локальные легенды",
        "mentions_visibility" to "Упоминания"
    )

    private val privacyOptionTitles = mapOf(
        "everyone" to "Все",
        "followers_only" to "Подписчики",
        "only_me" to "Только я",
        "no_one" to "Никто"
    )

    private val defaultRadiiOptions = listOf(200, 400, 600, 800, 1000, 1200, 1400, 1600)
        .map { RadiusOption(it, "strava.settings.privacy.radii.${it}_m") }

    private val emailGroupTitles = mapOf(
        "Social Emails" to "Социальные уведомления",
        "Challenges" to "Челленджи",
        "Clubs" to "Клубы",
        "Events" to "События",
        "Segment Emails" to "Сегменты",
        "Data Permissions" to "Разрешения на данные",
        "Strava Research" to "Исследования Strava",
        "Email Newsletter" to "Email-рассылка"
    )

    private val emailItemLabels = mapOf(
        "receive_kudos_emails" to "Кто-то поставил kudo моей тренировке",
        "receive_comment_emails" to "Кто-то прокомментировал мою тренировку",
        "email_send_follower_notices" to "Кто-то подписался на меня",
        "email_facebook_twitter_friend_joins" to "Знакомый присоединился к Strava",
        "email_mentioned_in_comment" to "Кто-то упомянул меня",
        "email_post_kudos" to "Кто-то поставил kudo моему посту",
        "email_post_comment" to "Кто-то прокомментировал мой пост или ответил на комментарий",
        "email_people_you_may_know" to "Появились новые друзья для подписки",
        "email_kudos_your_friend" to "Друзья опубликовали интересные тренировки",
        "email_segment_analysis" to "Доступен анализ недавнего прохождения сегмента",
        "email_share_route" to "Кто-то поделился со мной маршрутом",
        "email_share_activity" to "Кто-то поделился со мной тренировкой",
        "email_share_challenge" to "Кто-то поделился со мной челленджем",
        "email_invite_to_challenge" to "Приглашение присоединиться к челленджу",
        "email_challenge_progress" to "Участие, прогресс или завершение челленджа",
        "email_challenge_reward_earned" to "Достижение цели челленджа",
        "email_club_invite" to "Друг пригласил меня в клуб",
        "email_club_join_request" to "Запрос на вступление в клуб (для администратора)",
        "email_club_join_accepted" to "Заявка на вступление в клуб одобрена",
        "email_club_join" to "Я вступил(а) в клуб",
        "email_club_post" to "Новый пост в одном из моих клубов",
        "email_group_event_announcement" to "Новое событие в одном из моих клубов",
        "email_group_event_invite" to "Приглашение на событие",
        "email_group_event_reminder" to "Напоминание за 24 часа до события",
        "email_group_event_update" to "Изменение или отмена события",
        "email_group_event_post" to "Новое обсуждение в событии",
        "email_group_event_comment" to "Новый комментарий в обсуждении события",
        "email_kom_achieved" to "Достигнут новый KOM / QOM / CR / LCL",
        "email_kom_lost" to "Кто-то забрал мой KOM / QOM / CR / LCL",
        "email_health_data" to "Загружен файл с данными о здоровье без согласия",
        "email_research_and_surveys" to "Опросы, отзывы о продукте и исследования",
        "receive_newsletter" to "Информационная рассылка Strava"
    )

    private val gson = Gson()

    fun parseCsrf(html: String): String {
        val doc = Jsoup.parse(html)
        return doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()
            ?: csrfMetaRegex.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?: error("Missing CSRF token")
    }

    private fun jsAttr(block: String, key: String): String? {
        val quotedKey = Regex.escape(key)
        val strMatch = Regex("""(?:^|[,\s{])['"]?$quotedKey['"]?\s*:\s*"((?:\\.|[^"\\])*)"(?:\s*[,}])""")
            .find(block)
        if (strMatch != null) {
            return runCatching {
                JsonParser.parseString("\"${strMatch.groupValues[1]}\"").asString
            }.getOrDefault(strMatch.groupValues[1])
        }
        val primMatch = Regex("""(?:^|[,\s{])['"]?$quotedKey['"]?\s*:\s*(true|false|null|-?\d+(?:\.\d+)?)(?:\s*[,}])""")
            .find(block)
        return primMatch?.groupValues?.getOrNull(1)?.takeUnless { it == "null" }
    }

    fun parseProfile(html: String): ProfileSettingsData {
        val doc = Jsoup.parse(html)
        val csrf = parseCsrf(html)

        var formToken: String? = null
        var avatarUrl: String? = null
        var formAthleteId: String? = null

        val profileTpl = doc.selectFirst("script#my-profile-template")?.data().orEmpty()
        if (profileTpl.isNotBlank()) {
            val tplDoc = Jsoup.parse(profileTpl)
            val form = tplDoc.selectFirst("form.edit_athlete")
            formToken = form?.selectFirst("input[name=authenticity_token]")?.attr("value")?.trim()?.ifBlank { null }
            formAthleteId = form?.attr("action")?.let { Regex("""/athletes/(\d+)""").find(it)?.groupValues?.getOrNull(1) }
            val reactProps = tplDoc.selectFirst("[data-react-class=AvatarWrapper]")?.attr("data-react-props")
            if (!reactProps.isNullOrBlank()) {
                avatarUrl = runCatching {
                    JsonParser.parseString(reactProps).asJsonObject["src"]?.asString
                }.getOrNull()?.takeIf { it.startsWith("https://") }
            }
            if (avatarUrl == null) {
                avatarUrl = tplDoc.selectFirst(".upload-link img")?.attr("src")?.takeIf { it.startsWith("https://") }
            }
        }

        val currentAthleteJson = Regex("""new\s+Strava\.Models\.CurrentAthlete\(\s*(\{.*?\})\s*\)""")
            .find(html)?.groupValues?.getOrNull(1)
            ?.let { runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull() }

        val athleteId = formAthleteId
            ?: athletePathRegex.find(html)?.groupValues?.getOrNull(1)
            ?: currentAthleteJson?.get("id")?.asString
            ?: error("Missing athlete ID")

        val attrStart = html.indexOf("var athleteAttributes =")
        val attrBlock = if (attrStart >= 0) {
            val openBrace = html.indexOf('{', attrStart)
            if (openBrace >= 0) extractBalancedBraces(html, openBrace) else ""
        } else ""

        val weightLabel = weightLabelRegex.find(html)?.groupValues?.getOrNull(1)
            ?: currentAthleteJson?.get("weight_measurement_unit")?.takeIf { it.isJsonPrimitive }?.asString
            ?: "kg"
        val isImperial = weightLabel.equals("lbs", ignoreCase = true)
        val weightKg = weightVarRegex.find(html)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
        val weightText = if (weightKg != null && !weightKg.isNaN() && weightKg > 0.0) {
            val converted = if (isImperial) weightKg * 2.20462262 else weightKg
            formatWeight(converted)
        } else ""

        val gender = genderAssignRegex.find(html)?.groupValues?.getOrNull(1)
            ?: jsAttr(attrBlock, "gender")
            ?: when (currentAthleteJson?.get("gender")?.takeIf { it.isJsonPrimitive }?.asString) {
                "M" -> "man"
                "F" -> "woman"
                else -> ""
            }

        val geo = currentAthleteJson?.getAsJsonObject("geo")

        return ProfileSettingsData(
            athleteId = athleteId,
            csrfToken = csrf,
            formToken = formToken,
            avatarUrl = avatarUrl,
            firstName = jsAttr(attrBlock, "firstname")
                ?: currentAthleteJson?.get("first_name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            lastName = jsAttr(attrBlock, "lastname")
                ?: currentAthleteJson?.get("last_name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            birthYear = jsAttr(attrBlock, "dateofbirth(1i)").orEmpty(),
            birthMonth = jsAttr(attrBlock, "dateofbirth(2i)").orEmpty(),
            birthDay = jsAttr(attrBlock, "dateofbirth(3i)").orEmpty(),
            gender = if (gender == "unset") "" else gender,
            city = jsAttr(attrBlock, "city")
                ?: geo?.get("city")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            state = jsAttr(attrBlock, "state")
                ?: geo?.get("state")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            country = jsAttr(attrBlock, "country")
                ?: geo?.get("country")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
            timezone = jsAttr(attrBlock, "zone").orEmpty(),
            isUpdatingZone = jsAttr(attrBlock, "is_updating_zone") == "true",
            weight = weightText,
            weightLabel = weightLabel,
            weightMin = if (isImperial) 55.1 else 25.0,
            weightMax = if (isImperial) 749.6 else 340.0,
            username = jsAttr(attrBlock, "username").orEmpty()
        )
    }

    fun parseDisplay(html: String): DisplaySettingsData {
        val csrf = parseCsrf(html)
        val options = mutableMapOf<String, String>()
        for (match in displayOptRegex.findAll(html)) {
            options[match.groupValues[1]] = match.groupValues[2].trim('"')
        }
        return DisplaySettingsData(
            csrfToken = csrf,
            measurementPreference = options["measurement_preference"]?.takeIf { it in setOf("meters", "feet") } ?: "meters",
            temperatureShowMetric = options["temperature_show_metric"] != "false",
            athleteType = options["athlete_type"]?.toIntOrNull()?.takeIf { it in setOf(0, 1) } ?: 0,
            prioritizeRecentFeed = options["prioritize_recent_activities_feed"] != "false"
        )
    }

    fun parseEmail(html: String): EmailSettingsData {
        val doc = Jsoup.parse(html)
        val csrf = parseCsrf(html)
        val container = doc.selectFirst("#my-email-preferences") ?: error("Missing #my-email-preferences")
        val groups = mutableListOf<EmailSettingGroup>()

        for (section in container.select(".setting-group")) {
            val rawTitle = section.selectFirst(".setting-label h5")?.text()?.trim().orEmpty()
            val title = emailGroupTitles[rawTitle] ?: rawTitle.ifBlank { "Прочее" }
            val items = mutableListOf<EmailSettingItem>()
            var newsletterOn: Boolean? = null

            for (li in section.select("ul.setting-options li")) {
                val input = li.selectFirst("input") ?: continue
                val type = input.attr("type").lowercase(Locale.ROOT)
                val name = input.attr("name").ifBlank { input.attr("id") }.trim()
                if (name.isBlank()) continue
                val checked = input.hasAttr("checked")
                if (type == "radio" && name == "receive_newsletter") {
                    if (input.attr("id") == "receive_newsletter_on" || input.attr("value") == "true") {
                        newsletterOn = checked
                    }
                    continue
                }
                if (type == "checkbox") {
                    val rawLabel = li.selectFirst("span")?.text()?.trim().orEmpty()
                        .ifBlank { li.text().trim() }
                    val label = emailItemLabels[name] ?: rawLabel.ifBlank { name }
                    items += EmailSettingItem(key = name, label = label, checked = checked)
                }
            }
            if (newsletterOn != null) {
                items += EmailSettingItem(
                    key = "receive_newsletter",
                    label = emailItemLabels["receive_newsletter"] ?: "Email Newsletter",
                    checked = newsletterOn,
                    isNewsletter = true
                )
            }
            if (items.isNotEmpty()) {
                groups += EmailSettingGroup(title = title, items = items)
            }
        }
        return EmailSettingsData(csrfToken = csrf, groups = groups)
    }

    private fun com.google.gson.JsonObject?.str(key: String): String =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

    private fun com.google.gson.JsonObject?.intOrNull(key: String): Int? =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrNull() }

    private fun com.google.gson.JsonObject?.boolOrNull(key: String): Boolean? =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrNull() }

    private fun com.google.gson.JsonObject?.doubleOrNull(key: String): Double? =
        this?.get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble }.getOrNull() }

    fun parsePrivacy(html: String, fallbackAthleteId: String? = null): PrivacySettingsData {
        val doc = Jsoup.parse(html)
        val csrf = parseCsrf(html)
        var athleteId: String? = null
        val settings = mutableListOf<PrivacyVisibilitySetting>()

        for (el in doc.select("[data-react-class=VisibilitySetting]")) {
            val rawProps = el.attr("data-react-props").ifBlank { continue }
            val props = runCatching { JsonParser.parseString(rawProps).asJsonObject }.getOrNull() ?: continue
            if (athleteId == null) {
                athleteId = props.str("athleteId").ifBlank { null }
            }
            val name = props.str("name").ifBlank { continue }
            val title = privacySettingTitles[name] ?: props.str("title").ifBlank { name }
            val selectedValue = props.str("selectedValue")
            val options = props.getAsJsonArray("options")?.mapNotNull { item ->
                val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val value = obj.str("value").ifBlank { return@mapNotNull null }
                val optTitle = privacyOptionTitles[value] ?: obj.str("title").ifBlank { value }
                PrivacyVisibilityOption(value = value, title = optTitle)
            }.orEmpty()
            if (options.isNotEmpty()) {
                settings += PrivacyVisibilitySetting(
                    name = name,
                    title = title,
                    selectedValue = selectedValue,
                    options = options
                )
            }
        }

        val resolvedAthleteId = athleteId
            ?: athletePathRegex.find(html)?.groupValues?.getOrNull(1)
            ?: fallbackAthleteId
            ?: error("Missing athlete ID on privacy page")

        val mapControlsEl = doc.selectFirst("[data-react-class=MapVisibilityControls]")
            ?: doc.selectFirst("script#my-privacy-template")?.data()?.takeIf { it.isNotBlank() }
                ?.let { Jsoup.parse(it).selectFirst("[data-react-class=MapVisibilityControls]") }

        val mapVisibility = mapControlsEl?.attr("data-react-props")?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()?.let { props ->
                val paths = props.getAsJsonObject("paths")
                val streamPrivacy = props.get("defaultStreamPrivacy")?.let { el ->
                    if (el.isJsonPrimitive) el.asString else el.toString()
                }.orEmpty().ifBlank { "disabled" }
                MapVisibilitySettings(
                    numPrivateLocations = props.intOrNull("numPrivateLocations") ?: 0,
                    defaultStreamPrivacy = streamPrivacy,
                    defaultActivityMapVisibility = props.str("defaultActivityMapVisibility").ifBlank { "everyone" },
                    hideAddressPath = paths.str("hideAddress").ifBlank { "/settings/privacy/hide-address" },
                    hideAnywherePath = paths.str("hideAnywhere").ifBlank { "/settings/privacy/hide-anywhere" },
                    athleteSettingsPath = paths.str("athleteSettings").ifBlank { "/athlete_settings" },
                    isAthleteUnder18 = props.boolOrNull("isAthleteUnder18") ?: false
                )
            }
        }

        return PrivacySettingsData(
            athleteId = resolvedAthleteId,
            csrfToken = csrf,
            settings = settings,
            mapVisibility = mapVisibility
        )
    }

    fun parseHideAddress(html: String): HideAddressData {
        val doc = Jsoup.parse(html)
        val csrf = parseCsrf(html)
        val rawProps = doc.selectFirst("[data-react-class=HideAddressApp]")?.attr("data-react-props")
            ?.takeIf { it.isNotBlank() } ?: error("Missing HideAddressApp")
        val props = JsonParser.parseString(rawProps).asJsonObject

        val radii = props.getAsJsonArray("radiiOptions")?.mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val meters = obj.intOrNull("value") ?: return@mapNotNull null
            val labelKey = obj.str("label_key")
            RadiusOption(meters = meters, labelKey = labelKey)
        }.orEmpty().ifEmpty { defaultRadiiOptions }

        val locations = props.getAsJsonArray("privateLocations")?.mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = obj.str("id").ifBlank { return@mapNotNull null }
            val distanceHidden = obj.getAsJsonObject("distanceHidden")
            val valueKey = distanceHidden.str("value_key")
            val radiusMeters = radiusMetersRegex.find(valueKey)?.groupValues?.getOrNull(1)?.toIntOrNull()
            PrivateLocationItem(
                id = id,
                address = obj.str("address"),
                mapUrl = obj.str("mapUrl").takeIf { it.startsWith("https://") },
                repositionRateLimited = obj.boolOrNull("repositionRateLimited") ?: false,
                regeneratePath = obj.str("regeneratePrivateLocationPath").ifBlank { "/private_locations/$id/regenerate" },
                deletePath = obj.str("deletePrivateLocationPath").ifBlank { "/private_locations/$id" },
                radiusMeters = radiusMeters
            )
        }.orEmpty()

        val athleteLoc = props.getAsJsonObject("athleteLocation")
        return HideAddressData(
            csrfToken = csrf,
            radiiOptions = radii,
            privateLocations = locations,
            createPath = props.str("createPrivateLocationPath").ifBlank { "/private_locations" },
            isAthleteUnder18 = props.boolOrNull("isAthleteUnder18") ?: false,
            athleteLat = athleteLoc.doubleOrNull("lat"),
            athleteLng = athleteLoc.doubleOrNull("lng")
        )
    }

    fun formatPrivacyRadius(meters: Int, metric: Boolean): String {
        if (metric) return "$meters м"
        return when (meters) {
            200 -> "1/8 миль"
            400 -> "1/4 миль"
            600 -> "3/8 миль"
            800 -> "1/2 миль"
            1000 -> "5/8 миль"
            1200 -> "3/4 миль"
            1400 -> "7/8 миль"
            1600 -> "1 миля"
            else -> "$meters м"
        }
    }

    fun formatScoutAddress(details: com.google.gson.JsonObject?): String {
        if (details == null) return ""
        val layer = details.str("layer")
        val primary = if (layer == "house" || layer == "street") {
            listOf(details.str("housenumber"), details.str("street"))
                .filter { it.isNotBlank() }.joinToString(" ")
                .ifBlank { details.str("name") }
        } else {
            details.str("name")
        }
        val district = details.str("district").ifBlank { details.str("neighbourhood") }
        val city = details.str("city").ifBlank { details.str("locality") }
        val region = details.str("region_a").ifBlank { details.str("region") }
        val country = details.str("country")
        return listOf(primary, district, city, region, country)
            .filter { it.isNotBlank() }
            .joinToString(", ")
    }

    fun parseMapSearchList(json: String): List<LocationSuggestion> = runCatching {
        val entries = JsonParser.parseString(json).asJsonObject.getAsJsonArray("entries") ?: return emptyList()
        entries.mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val loc = obj.getAsJsonObject("location") ?: return@mapNotNull null
            val lat = loc.doubleOrNull("lat") ?: return@mapNotNull null
            val lng = loc.doubleOrNull("lng") ?: return@mapNotNull null
            val details = obj.getAsJsonObject("locality_details")
            val title = obj.str("title")
            val locationText = obj.str("location_text")
            val city = details.str("city").ifBlank { details.str("locality") }
            val state = details.str("state").ifBlank { details.str("region") }
            val country = details.str("country")
            val formatted = formatScoutAddress(details).ifBlank { locationText.ifBlank { title } }
            LocationSuggestion(
                title = title,
                locationText = locationText,
                city = city,
                state = state,
                country = country,
                lat = lat,
                lng = lng,
                formattedAddress = formatted
            )
        }
    }.getOrDefault(emptyList())

    fun parsePictureEdit(html: String, pageUrl: String): PictureEditForm {
        val doc = Jsoup.parse(html)
        val form = doc.selectFirst("form.edit_picture, form[action^=/pictures/]") ?: error("Missing crop form")
        val action = form.attr("action").trim().ifBlank { error("Missing crop action") }
        val token = form.selectFirst("input[name=authenticity_token]")?.attr("value")?.trim()
            ?.takeIf { it.isNotBlank() } ?: error("Missing crop token")
        val from = form.selectFirst("input[name=from]")?.attr("value")?.trim().orEmpty().ifBlank { "new_settings" }
        val imgSrc = doc.selectFirst("img.cropper")?.attr("src")?.trim()?.takeIf { it.isNotBlank() }
            ?: "$action.jpg"
        val resolvedImg = if (imgSrc.startsWith("http")) imgSrc else ORIGIN + imgSrc
        return PictureEditForm(actionPath = action, authenticityToken = token, from = from, imageUrl = resolvedImg)
    }

    fun buildUpdateAthleteBody(fields: Map<String, Any?>): String =
        gson.toJson(mapOf("athlete" to fields))

    fun buildUpdateAthleteSettingsBody(settings: Map<String, Any?>): String =
        gson.toJson(mapOf("settings" to settings))

    fun buildCreatePrivateLocationBody(radius: Int, lat: Double, lng: Double, address: String): String =
        gson.toJson(
            mapOf(
                "radius" to radius,
                "lat_lng" to String.format(Locale.ROOT, "%s,%s", lat, lng),
                "address" to address
            )
        )

    fun parseErrorMessage(detail: String?): String? {
        if (detail.isNullOrBlank()) return null
        return runCatching {
            val obj = JsonParser.parseString(detail).asJsonObject
            if (obj.get("is_duplicate_error")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) {
                return@runCatching "Этот адрес уже добавлен"
            }
            val messages = obj.getAsJsonObject("messages")
            if (messages != null && messages.size() > 0) {
                val firstEntry = messages.entrySet().first()
                val arr = firstEntry.value.asJsonArray
                if (arr.size() > 0) return@runCatching arr[0].asString
            }
            obj.get("error")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj.get("message")?.takeIf { it.isJsonPrimitive }?.asString
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun extractBalancedBraces(text: String, openIndex: Int): String =
        extractBalanced(text, openIndex, '{', '}')

    internal fun extractBalanced(text: String, openIndex: Int, open: Char = '{', close: Char = '}'): String {
        var depth = 0
        var inQuote: Char? = null
        var escaped = false
        for (i in openIndex until text.length) {
            val c = text[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (c == '\\' && inQuote != null) {
                escaped = true
                continue
            }
            if (inQuote != null) {
                if (c == inQuote) inQuote = null
                continue
            }
            when (c) {
                '"', '\'' -> inQuote = c
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return text.substring(openIndex, i + 1)
                }
            }
        }
        return text.substring(openIndex)
    }

    internal fun formatWeight(value: Double): String {
        val rounded = kotlin.math.round(value * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString()
        else String.format(Locale.ROOT, "%.1f", rounded)
    }
}

internal object StravaSettingsApi {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val jpegMediaType = "image/jpeg".toMediaType()

    private suspend fun getSettingsHtml(path: String): String =
        Workouts.request("$ORIGIN$path", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Accept-Language", "en-US,en;q=0.9")
        }

    suspend fun loadAll(): StravaSettingsSnapshot = coroutineScope {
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

    suspend fun loadProfile(): ProfileSettingsData {
        val html = getSettingsHtml("/settings/profile")
        return withContext(Dispatchers.Default) { StravaSettingsParser.parseProfile(html) }
    }

    suspend fun loadHideAddress(path: String = "/settings/privacy/hide-address"): HideAddressData {
        val html = getSettingsHtml(path)
        return withContext(Dispatchers.Default) { StravaSettingsParser.parseHideAddress(html) }
    }

    suspend fun updateAthlete(
        athleteId: String,
        csrfToken: String,
        refererPath: String,
        fields: Map<String, Any?>
    ) {
        val payload = StravaSettingsParser.buildUpdateAthleteBody(fields)
        val body = Workouts.request("$ORIGIN/athletes/$athleteId", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
            header("Accept-Language", "en-US,en;q=0.9")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrfToken)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN$refererPath")
            put(payload.toRequestBody(jsonMediaType))
        }
        val ok = runCatching {
            JsonParser.parseString(body).asJsonObject["success"]?.asBoolean == true
        }.getOrDefault(false)
        check(ok) { "Strava rejected athlete update" }
    }

    suspend fun updateAthleteSettings(
        csrfToken: String,
        path: String = "/athlete_settings",
        settings: Map<String, Any?>
    ) {
        val payload = StravaSettingsParser.buildUpdateAthleteSettingsBody(settings)
        val body = Workouts.request("$ORIGIN$path", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Accept-Language", "en-US,en;q=0.9")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrfToken)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/settings/privacy")
            put(payload.toRequestBody(jsonMediaType))
        }
        checkOptionalSuccess(body, "Strava rejected map visibility update")
    }

    suspend fun createPrivateLocation(
        csrfToken: String,
        path: String = "/private_locations",
        radiusMeters: Int,
        lat: Double,
        lng: Double,
        address: String
    ) {
        val payload = StravaSettingsParser.buildCreatePrivateLocationBody(radiusMeters, lat, lng, address)
        val body = Workouts.request("$ORIGIN$path", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Accept-Language", "en-US,en;q=0.9")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrfToken)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/settings/privacy/hide-address")
            post(payload.toRequestBody(jsonMediaType))
        }
        checkOptionalSuccess(body, "Strava rejected address")
    }

    suspend fun deletePrivateLocation(csrfToken: String, deletePath: String) {
        val body = Workouts.request("$ORIGIN$deletePath", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Accept-Language", "en-US,en;q=0.9")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrfToken)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/settings/privacy/hide-address")
            delete()
        }
        checkOptionalSuccess(body, "Strava rejected address deletion")
    }

    suspend fun regeneratePrivateLocation(csrfToken: String, regeneratePath: String) {
        val body = Workouts.request("$ORIGIN$regeneratePath", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Accept-Language", "en-US,en;q=0.9")
            header("X-Requested-With", "XMLHttpRequest")
            header("X-CSRF-Token", csrfToken)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/settings/privacy/hide-address")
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

    suspend fun searchLocations(
        query: String,
        nearLat: Double? = null,
        nearLng: Double? = null,
        refererPath: String = "/settings/profile"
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
        val json = Workouts.request(urlBuilder.build().toString(), client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Referer", "$ORIGIN$refererPath")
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

        val cropLocation = Workouts.requestRedirectLocation(
            "$ORIGIN/athletes/$athleteId",
            client = HttpTransport.uploadHttp
        ) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Accept-Language", "en-US,en;q=0.9")
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/settings/profile")
            post(multipart)
        } ?: error("Missing crop redirect after avatar upload")

        val cropHtml = Workouts.request(cropLocation, client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Referer", "$ORIGIN/settings/profile")
        }
        val cropForm = withContext(Dispatchers.Default) {
            StravaSettingsParser.parsePictureEdit(cropHtml, cropLocation)
        }
        val rawImage = Workouts.requestBytes(cropForm.imageUrl, client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", cropLocation)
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

        Workouts.requestRedirectLocation("$ORIGIN${cropForm.actionPath}", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Origin", ORIGIN)
            header("Referer", cropLocation)
            post(cropBody)
        }
        val refreshed = loadProfile()
        refreshed.avatarUrl?.let { Workouts.avatars[athleteId] = it }
        return refreshed
    }

    suspend fun removeAvatar(athleteId: String, formToken: String?, csrfToken: String): ProfileSettingsData {
        val body = FormBody.Builder()
            .add("utf8", "✓")
            .add("_method", "delete")
            .add("authenticity_token", formToken ?: csrfToken)
            .build()
        Workouts.requestRedirectLocation("$ORIGIN/settings/remove_picture", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("X-CSRF-Token", csrfToken)
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/settings/profile")
            post(body)
        }
        val refreshed = loadProfile()
        Workouts.avatars.remove(athleteId)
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
