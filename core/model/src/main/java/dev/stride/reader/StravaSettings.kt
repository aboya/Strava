package dev.stride.reader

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

data class ProfileSettingsData(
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

data class DisplaySettingsData(
    val csrfToken: String,
    val measurementPreference: String,
    val temperatureShowMetric: Boolean,
    val athleteType: Int,
    val prioritizeRecentFeed: Boolean
)

data class EmailSettingItem(
    val key: String,
    val label: String,
    val checked: Boolean,
    val isNewsletter: Boolean = false
)

data class EmailSettingGroup(
    val title: String,
    val items: List<EmailSettingItem>
)

data class EmailSettingsData(
    val csrfToken: String,
    val groups: List<EmailSettingGroup>
)

data class PrivacyVisibilityOption(
    val value: String,
    val title: String
)

data class PrivacyVisibilitySetting(
    val name: String,
    val title: String,
    val selectedValue: String,
    val options: List<PrivacyVisibilityOption>
)

data class MapVisibilitySettings(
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

data class PrivacySettingsData(
    val athleteId: String,
    val csrfToken: String,
    val settings: List<PrivacyVisibilitySetting>,
    val mapVisibility: MapVisibilitySettings?
)

data class RadiusOption(
    val meters: Int,
    val labelKey: String
)

data class PrivateLocationItem(
    val id: String,
    val address: String,
    val mapUrl: String?,
    val repositionRateLimited: Boolean,
    val regeneratePath: String,
    val deletePath: String,
    val radiusMeters: Int?
)

data class HideAddressData(
    val csrfToken: String,
    val radiiOptions: List<RadiusOption>,
    val privateLocations: List<PrivateLocationItem>,
    val createPath: String,
    val isAthleteUnder18: Boolean,
    val athleteLat: Double?,
    val athleteLng: Double?
)

data class StravaSettingsSnapshot(
    val athleteId: String,
    val profile: ProfileSettingsData,
    val display: DisplaySettingsData,
    val privacy: PrivacySettingsData,
    val email: EmailSettingsData
)

data class LocationSuggestion(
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

data class PictureEditForm(
    val actionPath: String,
    val authenticityToken: String,
    val from: String,
    val imageUrl: String
)

object StravaSettingsParser {
    private val csrfMetaRegex = Regex("""<meta[^>]+name=["']csrf-token["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val athletePathRegex = Regex("""Strava\.Athletes\.Athlete\(\s*["']/athletes/(\d+)["']\s*,\s*(\d+)""")
    private val weightVarRegex = Regex("""var\s+weight\s*=\s*parseFloat\(\s*["']([^"']*)["']\s*\)""")
    private val weightLabelRegex = Regex("""\{\s*label:\s*["']([^"']+)["']\s*,\s*range:\s*weight_range\s*\}""")
    private val genderAssignRegex = Regex("""athleteAttributes\[['"]gender['"]]\s*=\s*["']([^"']*)["']""")
    private val displayOptRegex = Regex("""options\.([a-zA-Z0-9_]+)\s*=\s*("[^"]*"|true|false|-?\d+)\s*;""")
    private val radiusMetersRegex = Regex("""(\d+)_m$""")

    private val privacySettingTitles get() = mapOf(
        "profile_visibility" to localized(ModelText.PROFILE_VISIBILITY),
        "activity_visibility" to localized(ModelText.WORKOUTS),
        "group_activity_visibility" to localized(ModelText.GROUP_ACTIVITIES),
        "flyby_visibility" to "Flyby",
        "local_legend_visibility" to localized(ModelText.LOCAL_LEGENDS),
        "mentions_visibility" to localized(ModelText.MENTIONS)
    )

    private val privacyOptionTitles get() = mapOf(
        "everyone" to localized(ModelText.ALL),
        "followers_only" to localized(ModelText.FOLLOWERS),
        "only_me" to localized(ModelText.ONLY_ME),
        "no_one" to localized(ModelText.NO_ONE)
    )

    private val defaultRadiiOptions = listOf(200, 400, 600, 800, 1000, 1200, 1400, 1600)
        .map { RadiusOption(it, "strava.settings.privacy.radii.${it}_m") }

    private val emailGroupTitles get() = mapOf(
        "Social Emails" to localized(ModelText.SOCIAL_EMAILS),
        "Challenges" to localized(ModelText.CHALLENGES),
        "Clubs" to localized(ModelText.CLUBS),
        "Events" to localized(ModelText.EVENTS),
        "Segment Emails" to localized(ModelText.SEGMENTS),
        "Data Permissions" to localized(ModelText.DATA_PERMISSIONS),
        "Strava Research" to localized(ModelText.STRAVA_RESEARCH),
        "Email Newsletter" to localized(ModelText.EMAIL_NEWSLETTER)
    )

    private val emailItemLabels get() = mapOf(
        "receive_kudos_emails" to localized(ModelText.EMAIL_KUDOS),
        "receive_comment_emails" to localized(ModelText.EMAIL_COMMENT),
        "email_send_follower_notices" to localized(ModelText.EMAIL_FOLLOWER),
        "email_facebook_twitter_friend_joins" to localized(ModelText.EMAIL_FRIEND_JOINED),
        "email_mentioned_in_comment" to localized(ModelText.EMAIL_MENTIONED),
        "email_post_kudos" to localized(ModelText.EMAIL_POST_KUDOS),
        "email_post_comment" to localized(ModelText.EMAIL_POST_COMMENT),
        "email_people_you_may_know" to localized(ModelText.EMAIL_PEOPLE_YOU_MAY_KNOW),
        "email_kudos_your_friend" to localized(ModelText.EMAIL_FRIEND_ACTIVITIES),
        "email_segment_analysis" to localized(ModelText.EMAIL_SEGMENT_ANALYSIS),
        "email_share_route" to localized(ModelText.EMAIL_SHARED_ROUTE),
        "email_share_activity" to localized(ModelText.EMAIL_SHARED_ACTIVITY),
        "email_share_challenge" to localized(ModelText.EMAIL_SHARED_CHALLENGE),
        "email_invite_to_challenge" to localized(ModelText.EMAIL_CHALLENGE_INVITE),
        "email_challenge_progress" to localized(ModelText.EMAIL_CHALLENGE_PROGRESS),
        "email_challenge_reward_earned" to localized(ModelText.EMAIL_CHALLENGE_GOAL),
        "email_club_invite" to localized(ModelText.EMAIL_CLUB_INVITE),
        "email_club_join_request" to localized(ModelText.EMAIL_CLUB_JOIN_REQUEST),
        "email_club_join_accepted" to localized(ModelText.EMAIL_CLUB_JOIN_ACCEPTED),
        "email_club_join" to localized(ModelText.EMAIL_CLUB_JOINED),
        "email_club_post" to localized(ModelText.EMAIL_CLUB_POST),
        "email_group_event_announcement" to localized(ModelText.EMAIL_EVENT_CREATED),
        "email_group_event_invite" to localized(ModelText.EMAIL_EVENT_INVITE),
        "email_group_event_reminder" to localized(ModelText.EMAIL_EVENT_REMINDER),
        "email_group_event_update" to localized(ModelText.EMAIL_EVENT_CHANGED),
        "email_group_event_post" to localized(ModelText.EMAIL_EVENT_POST),
        "email_group_event_comment" to localized(ModelText.EMAIL_EVENT_COMMENT),
        "email_kom_achieved" to localized(ModelText.EMAIL_KOM_ACHIEVED),
        "email_kom_lost" to localized(ModelText.EMAIL_KOM_LOST),
        "email_health_data" to localized(ModelText.EMAIL_HEALTH_DATA),
        "email_research_and_surveys" to localized(ModelText.EMAIL_SURVEYS),
        "receive_newsletter" to localized(ModelText.EMAIL_STRAVA_NEWSLETTER)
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
            avatarUrl = tplDoc.react("AvatarWrapper").field("src")?.takeIf { it.startsWith("https://") }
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
            val title = emailGroupTitles[rawTitle] ?: rawTitle.ifBlank { localized(ModelText.OTHER) }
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

    fun parsePrivacy(html: String, fallbackAthleteId: String? = null): PrivacySettingsData {
        val doc = Jsoup.parse(html)
        val csrf = parseCsrf(html)
        var athleteId: String? = null
        val settings = mutableListOf<PrivacyVisibilitySetting>()

        for (el in doc.select("[data-react-class=VisibilitySetting]")) {
            val props = el.reactProps() ?: continue
            if (athleteId == null) {
                athleteId = props.text("athleteId").ifBlank { null }
            }
            val name = props.text("name").ifBlank { continue }
            val title = privacySettingTitles[name] ?: props.text("title").ifBlank { name }
            val selectedValue = props.text("selectedValue")
            val options = props.array("options")?.mapNotNull { item ->
                val obj = item.asObj ?: return@mapNotNull null
                val value = obj.text("value").ifBlank { return@mapNotNull null }
                val optTitle = privacyOptionTitles[value] ?: obj.text("title").ifBlank { value }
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

        val mapVisibility = mapControlsEl?.reactProps()?.let { props ->
            val paths = props.obj("paths")
            val streamPrivacy = props.get("defaultStreamPrivacy")?.let { el ->
                if (el.isJsonPrimitive) el.asString else el.toString()
            }.orEmpty().ifBlank { "disabled" }
            MapVisibilitySettings(
                numPrivateLocations = props.int("numPrivateLocations") ?: 0,
                defaultStreamPrivacy = streamPrivacy,
                defaultActivityMapVisibility = props.text("defaultActivityMapVisibility").ifBlank { "everyone" },
                hideAddressPath = paths.text("hideAddress").ifBlank { "/settings/privacy/hide-address" },
                hideAnywherePath = paths.text("hideAnywhere").ifBlank { "/settings/privacy/hide-anywhere" },
                athleteSettingsPath = paths.text("athleteSettings").ifBlank { "/athlete_settings" },
                isAthleteUnder18 = props.flag("isAthleteUnder18") ?: false
            )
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
        val props = doc.react("HideAddressApp") ?: error("Missing HideAddressApp")

        val radii = props.array("radiiOptions")?.mapNotNull { item ->
            val obj = item.asObj ?: return@mapNotNull null
            val meters = obj.int("value") ?: return@mapNotNull null
            val labelKey = obj.text("label_key")
            RadiusOption(meters = meters, labelKey = labelKey)
        }.orEmpty().ifEmpty { defaultRadiiOptions }

        val locations = props.array("privateLocations")?.mapNotNull { item ->
            val obj = item.asObj ?: return@mapNotNull null
            val id = obj.text("id").ifBlank { return@mapNotNull null }
            val distanceHidden = obj.obj("distanceHidden")
            val valueKey = distanceHidden.text("value_key")
            val radiusMeters = radiusMetersRegex.find(valueKey)?.groupValues?.getOrNull(1)?.toIntOrNull()
            PrivateLocationItem(
                id = id,
                address = obj.text("address"),
                mapUrl = obj.text("mapUrl").takeIf { it.startsWith("https://") },
                repositionRateLimited = obj.flag("repositionRateLimited") ?: false,
                regeneratePath = obj.text("regeneratePrivateLocationPath").ifBlank { "/private_locations/$id/regenerate" },
                deletePath = obj.text("deletePrivateLocationPath").ifBlank { "/private_locations/$id" },
                radiusMeters = radiusMeters
            )
        }.orEmpty()

        val athleteLoc = props.getAsJsonObject("athleteLocation")
        return HideAddressData(
            csrfToken = csrf,
            radiiOptions = radii,
            privateLocations = locations,
            createPath = props.text("createPrivateLocationPath").ifBlank { "/private_locations" },
            isAthleteUnder18 = props.flag("isAthleteUnder18") ?: false,
            athleteLat = athleteLoc.number("lat"),
            athleteLng = athleteLoc.number("lng")
        )
    }

    fun formatPrivacyRadius(meters: Int, metric: Boolean): String {
        if (metric) return localized(ModelText.METERS_VALUE, meters)
        return when (meters) {
            200 -> localized(ModelText.MILES_1_8)
            400 -> localized(ModelText.MILES_1_4)
            600 -> localized(ModelText.MILES_3_8)
            800 -> localized(ModelText.MILES_1_2)
            1000 -> localized(ModelText.MILES_5_8)
            1200 -> localized(ModelText.MILES_3_4)
            1400 -> localized(ModelText.MILES_7_8)
            1600 -> localized(ModelText.MILES_1)
            else -> localized(ModelText.METERS_VALUE, meters)
        }
    }

    fun formatScoutAddress(details: com.google.gson.JsonObject?): String {
        if (details == null) return ""
        val layer = details.text("layer")
        val primary = if (layer == "house" || layer == "street") {
            listOf(details.text("housenumber"), details.text("street"))
                .filter { it.isNotBlank() }.joinToString(" ")
                .ifBlank { details.text("name") }
        } else {
            details.text("name")
        }
        val district = details.text("district").ifBlank { details.text("neighbourhood") }
        val city = details.text("city").ifBlank { details.text("locality") }
        val region = details.text("region_a").ifBlank { details.text("region") }
        val country = details.text("country")
        return listOf(primary, district, city, region, country)
            .filter { it.isNotBlank() }
            .joinToString(", ")
    }

    // Broken JSON is an error for the search field, not "nothing found".
    fun parseMapSearchList(json: String): List<LocationSuggestion> = markup("location.search") {
        val entries = JsonParser.parseString(json).asJsonObject.array("entries") ?: return emptyList()
        entries.mapNotNull { item ->
            val obj = item.asObj ?: return@mapNotNull null
            val loc = obj.obj("location") ?: return@mapNotNull null
            val lat = loc.number("lat") ?: return@mapNotNull null
            val lng = loc.number("lng") ?: return@mapNotNull null
            val details = obj.getAsJsonObject("locality_details")
            val title = obj.text("title")
            val locationText = obj.text("location_text")
            val city = details.text("city").ifBlank { details.text("locality") }
            val state = details.text("state").ifBlank { details.text("region") }
            val country = details.text("country")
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
    }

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
                return@runCatching localized(ModelText.ADDRESS_ALREADY_ADDED)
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

    fun formatWeight(value: Double): String {
        val rounded = kotlin.math.round(value * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) rounded.toInt().toString()
        else String.format(Locale.ROOT, "%.1f", rounded)
    }
}

