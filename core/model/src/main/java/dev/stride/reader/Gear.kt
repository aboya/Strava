package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.RequestBody
import org.jsoup.Jsoup
import kotlin.math.roundToInt

data class BikeGear(
    val id: String,
    val name: String,
    val totalDistance: String,
    val description: String,
    val active: Boolean,
    val isDefault: Boolean,
    val defaultSports: List<String>
)

data class ShoeGear(
    val id: String,
    val displayName: String,
    val brandName: String,
    val modelName: String,
    val nickname: String,
    val totalDistance: String,
    val description: String,
    val active: Boolean,
    val isDefault: Boolean,
    val notificationDistanceMeters: Int?,
    val defaultSports: List<String>
)

data class GearPageConfig(
    val athleteId: String,
    val csrfToken: String,
    val metric: Boolean,
    val bikeDefaults: Map<String, List<String>>,
    val shoeDefaults: Map<String, List<String>>,
    val bikeDefaultSports: List<String>,
    val shoeDefaultSports: List<String>,
    val brands: List<String>
)

data class GearData(
    val athleteId: String,
    val csrfToken: String,
    val metric: Boolean,
    val bikes: List<BikeGear>,
    val shoes: List<ShoeGear>,
    val bikeDefaultSports: List<String>,
    val shoeDefaultSports: List<String>,
    val brands: List<String>
)

data class BikeDraft(
    val name: String,
    val frameType: Int,
    val weight: Double,
    val brandName: String = "",
    val modelName: String = "",
    val notes: String = "",
    val defaultSports: List<String> = emptyList()
)

data class ShoeDraft(
    val brandName: String,
    val modelName: String,
    val nickname: String = "",
    val description: String = "",
    val notificationDistanceMeters: Int? = null,
    val defaultSports: List<String> = emptyList()
)

object GearLabels {
    val bikeFrameTypes get() = listOf(
        3 to localized(ModelText.BIKE_ROAD),
        1 to localized(ModelText.BIKE_MOUNTAIN),
        5 to localized(ModelText.BIKE_GRAVEL),
        2 to localized(ModelText.BIKE_CYCLOCROSS),
        4 to localized(ModelText.BIKE_TIME_TRIAL)
    )

    val bikeSports = listOf(
        "Ride",
        "MountainBikeRide",
        "GravelRide",
        "EBikeRide",
        "EMountainBikeRide",
        "VirtualRide",
        "Handcycle",
        "Velomobile"
    )

    val shoeSportsDefault = listOf("Run", "TrailRun", "VirtualRun", "Hike", "Walk")

    fun sportName(code: String): String = Sport.label(code, code)

    fun shoeNotificationOptionsMeters(metric: Boolean): List<Int> =
        if (metric) listOf(400, 500, 550, 600, 650, 700, 800, 1000, 1200).map { it * 1000 }
        else listOf(250, 300, 350, 400, 450, 500, 600, 700, 800).map { (it * METERS_PER_MILE).roundToInt() }

    fun formatNotificationDistance(meters: Int, metric: Boolean): String =
        if (metric) localized(ModelText.KM_VALUE, (meters / 1000.0).roundToInt())
        else localized(ModelText.MILES_COUNT, (meters / METERS_PER_MILE).roundToInt())
}

object GearParser {
    private val athleteIdRegex = Regex("""currentAthleteId\s*:\s*(\d+)""")
    private val metricRegex = Regex("""window\._measurement_preference\s*=\s*["'](meters|feet)["']""")
    private val defaultGearKeyRegex = Regex("""currentDefaultGear\s*:\s*\{""")
    private val defaultShoeSportsKeyRegex = Regex("""defaultShoeSports\s*:\s*\[""")
    private val brandsKeyRegex = Regex("""brands\s*:\s*\[""")

    fun parseSettingsPage(html: String): GearPageConfig {
        val csrf = StravaSettingsParser.parseCsrf(html)
        val athleteId = athleteIdRegex.find(html)?.groupValues?.getOrNull(1)
            ?: Regex("""/athletes/(\d+)/gear/""").find(html)?.groupValues?.getOrNull(1)
            ?: error("Missing athlete ID on gear page")
        val metric = metricRegex.find(html)?.groupValues?.getOrNull(1) != "feet"

        val defaultGearObj = defaultGearKeyRegex.find(html)?.let { match ->
            val raw = StravaSettingsParser.extractBalanced(html, match.range.last, '{', '}')
            runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        }
        val (bikeDefaults, shoeDefaults) = parseDefaultGearMap(defaultGearObj)

        val shoeSports = parseJsonStringArray(html, defaultShoeSportsKeyRegex)
            .takeIf { it.isNotEmpty() } ?: GearLabels.shoeSportsDefault

        val doc = Jsoup.parse(html)
        val bikeTpl = doc.selectFirst("script#bike-dialog")?.data().orEmpty()
        val bikeSports = if (bikeTpl.isNotBlank()) {
            Jsoup.parse(bikeTpl).select("input.default_sports")
                .mapNotNull { it.attr("value").trim().takeIf { v -> v.isNotEmpty() } }
                .takeIf { it.isNotEmpty() } ?: GearLabels.bikeSports
        } else GearLabels.bikeSports

        val brands = parseJsonStringArray(html, brandsKeyRegex)

        return GearPageConfig(
            athleteId = athleteId,
            csrfToken = csrf,
            metric = metric,
            bikeDefaults = bikeDefaults,
            shoeDefaults = shoeDefaults,
            bikeDefaultSports = bikeSports,
            shoeDefaultSports = shoeSports,
            brands = brands
        )
    }

    private fun parseJsonStringArray(html: String, keyRegex: Regex): List<String> =
        keyRegex.find(html)?.let { match ->
            val raw = StravaSettingsParser.extractBalanced(html, match.range.last, '[', ']')
            runCatching {
                JsonParser.parseString(raw).asJsonArray.mapNotNull {
                    it.asText?.trim()?.takeIf { s -> s.isNotEmpty() }
                }
            }.getOrNull()
        }.orEmpty()

    fun parseDefaultGearMap(obj: JsonObject?): Pair<Map<String, List<String>>, Map<String, List<String>>> {
        if (obj == null) return emptyMap<String, List<String>>() to emptyMap()
        fun readBucket(key: String): Map<String, List<String>> {
            val bucket = obj.obj(key) ?: return emptyMap()
            return bucket.entrySet().associate { (gearId, arr) ->
                val sports = arr.asList?.mapNotNull {
                    it.asText?.trim()?.takeIf { s -> s.isNotEmpty() }
                }.orEmpty()
                gearId to sports
            }
        }
        return readBucket("0") to readBucket("1")
    }

    fun parseBikes(json: String, defaults: Map<String, List<String>>): List<BikeGear> {
        val arr = JsonParser.parseString(json).asJsonArray
        return arr.mapNotNull { row ->
            val el = row.asObj ?: return@mapNotNull null
            val id = el.text("id").ifBlank { return@mapNotNull null }
            BikeGear(
                id = id,
                name = el.text("display_name").ifBlank { localized(ModelText.BIKE_NUMBER, id) },
                totalDistance = el.text("total_distance").ifBlank { "0" },
                description = el.text("description"),
                active = el.flag("active") == true,
                isDefault = el.flag("default") == true,
                defaultSports = defaults[id].orEmpty()
            )
        }
    }

    fun parseShoes(json: String, defaults: Map<String, List<String>>): List<ShoeGear> {
        val arr = JsonParser.parseString(json).asJsonArray
        return arr.mapNotNull { row ->
            val el = row.asObj ?: return@mapNotNull null
            val id = el.text("id").ifBlank { return@mapNotNull null }
            val brand = el.text("brand_name")
            val model = el.text("model_name")
            val nickname = el.text("name")
            val displayName = el.text("display_name").ifBlank {
                listOf(brand, model, nickname).filter { it.isNotBlank() }.joinToString(" ").ifBlank { localized(ModelText.SHOES_NUMBER, id) }
            }
            ShoeGear(
                id = id,
                displayName = displayName,
                brandName = brand,
                modelName = model,
                nickname = nickname,
                totalDistance = el.text("total_distance").ifBlank { "0" },
                description = el.text("description"),
                active = el.flag("active") == true,
                isDefault = el.flag("default") == true,
                notificationDistanceMeters = el.int("notification_distance")?.takeIf { it > 0 },
                defaultSports = defaults[id].orEmpty()
            )
        }
    }

    fun parseBrands(json: String): List<String> = runCatching {
        JsonParser.parseString(json).asJsonObject.getAsJsonArray("brands").mapNotNull {
            it.asText?.trim()?.takeIf { s -> s.isNotEmpty() }
        }
    }.getOrDefault(emptyList())

    fun buildBikeFormBody(draft: BikeDraft): FormBody = FormBody.Builder().apply {
        add("name", draft.name.trim())
        add("frame_type", draft.frameType.toString())
        add("weight", StravaSettingsParser.formatWeight(draft.weight))
        add("brand_name", draft.brandName.trim())
        add("model_name", draft.modelName.trim())
        add("notes", draft.notes.trim())
        for (sport in draft.defaultSports) {
            add("default_sports[]", sport)
        }
    }.build()

    fun buildShoeFormBody(draft: ShoeDraft, shoeId: String? = null): FormBody = FormBody.Builder().apply {
        add("brandName", draft.brandName.trim())
        add("modelName", draft.modelName.trim())
        add("name", draft.nickname.trim())
        add("description", draft.description.trim())
        for (sport in draft.defaultSports) {
            add("default_sports[]", sport)
        }
        draft.notificationDistanceMeters?.takeIf { it > 0 }?.let {
            add("notification_distance", it.toString())
        }
        if (shoeId != null) {
            add("shoeId", shoeId)
        }
    }.build()
}

