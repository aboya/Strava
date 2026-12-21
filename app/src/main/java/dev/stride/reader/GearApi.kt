package dev.stride.reader

import com.google.gson.JsonElement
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

internal data class BikeGear(
    val id: String,
    val name: String,
    val totalDistance: String,
    val description: String,
    val active: Boolean,
    val isDefault: Boolean,
    val defaultSports: List<String>
)

internal data class ShoeGear(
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

internal data class GearPageConfig(
    val athleteId: String,
    val csrfToken: String,
    val metric: Boolean,
    val bikeDefaults: Map<String, List<String>>,
    val shoeDefaults: Map<String, List<String>>,
    val bikeDefaultSports: List<String>,
    val shoeDefaultSports: List<String>,
    val brands: List<String>
)

internal data class GearData(
    val athleteId: String,
    val csrfToken: String,
    val metric: Boolean,
    val bikes: List<BikeGear>,
    val shoes: List<ShoeGear>,
    val bikeDefaultSports: List<String>,
    val shoeDefaultSports: List<String>,
    val brands: List<String>
)

internal data class BikeDraft(
    val name: String,
    val frameType: Int,
    val weight: Double,
    val brandName: String = "",
    val modelName: String = "",
    val notes: String = "",
    val defaultSports: List<String> = emptyList()
)

internal data class ShoeDraft(
    val brandName: String,
    val modelName: String,
    val nickname: String = "",
    val description: String = "",
    val notificationDistanceMeters: Int? = null,
    val defaultSports: List<String> = emptyList()
)

internal object GearLabels {
    val bikeFrameTypes = listOf(
        3 to "Шоссейный",
        1 to "Горный (MTB)",
        5 to "Гравийный",
        2 to "Велокросс",
        4 to "Разделочный (TT)"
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

    val sportNames = mapOf(
        "Ride" to "Велосипед",
        "MountainBikeRide" to "Горный велосипед",
        "GravelRide" to "Гравийник",
        "EBikeRide" to "Электровелосипед",
        "EMountainBikeRide" to "Электро-МТБ",
        "VirtualRide" to "Виртуальный велоспорт",
        "Handcycle" to "Хэндбайк",
        "Velomobile" to "Веломобиль",
        "Run" to "Бег",
        "TrailRun" to "Трейл",
        "VirtualRun" to "Виртуальный бег",
        "Hike" to "Поход",
        "Walk" to "Ходьба"
    )

    fun sportName(code: String): String = sportNames[code] ?: FeedParser.sports[code] ?: code

    fun shoeNotificationOptionsMeters(metric: Boolean): List<Int> =
        if (metric) listOf(400, 500, 550, 600, 650, 700, 800, 1000, 1200).map { it * 1000 }
        else listOf(250, 300, 350, 400, 450, 500, 600, 700, 800).map { (it * 1609.344).roundToInt() }

    fun formatNotificationDistance(meters: Int, metric: Boolean): String =
        if (metric) "${(meters / 1000.0).roundToInt()} км"
        else "${(meters / 1609.344).roundToInt()} миль"
}

internal object GearParser {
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
                    it.takeIf { p -> p.isJsonPrimitive }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() }
                }
            }.getOrNull()
        }.orEmpty()

    fun parseDefaultGearMap(obj: JsonObject?): Pair<Map<String, List<String>>, Map<String, List<String>>> {
        if (obj == null) return emptyMap<String, List<String>>() to emptyMap()
        fun readBucket(key: String): Map<String, List<String>> {
            val bucket = obj.get(key)?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyMap()
            return bucket.entrySet().associate { (gearId, arr) ->
                val sports = arr.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull {
                    it.takeIf { p -> p.isJsonPrimitive }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() }
                }.orEmpty()
                gearId to sports
            }
        }
        return readBucket("0") to readBucket("1")
    }

    private fun JsonElement?.str(key: String): String =
        this?.takeIf { it.isJsonObject }?.asJsonObject?.get(key)
            ?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()

    private fun JsonElement?.bool(key: String): Boolean =
        this?.takeIf { it.isJsonObject }?.asJsonObject?.get(key)
            ?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false

    private fun JsonElement?.intOrNull(key: String): Int? =
        this?.takeIf { it.isJsonObject }?.asJsonObject?.get(key)
            ?.takeIf { it.isJsonPrimitive }?.asInt

    fun parseBikes(json: String, defaults: Map<String, List<String>>): List<BikeGear> {
        val arr = JsonParser.parseString(json).asJsonArray
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val id = el.str("id").ifBlank { return@mapNotNull null }
            BikeGear(
                id = id,
                name = el.str("display_name").ifBlank { "Велосипед #$id" },
                totalDistance = el.str("total_distance").ifBlank { "0" },
                description = el.str("description"),
                active = el.bool("active"),
                isDefault = el.bool("default"),
                defaultSports = defaults[id].orEmpty()
            )
        }
    }

    fun parseShoes(json: String, defaults: Map<String, List<String>>): List<ShoeGear> {
        val arr = JsonParser.parseString(json).asJsonArray
        return arr.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val id = el.str("id").ifBlank { return@mapNotNull null }
            val brand = el.str("brand_name")
            val model = el.str("model_name")
            val nickname = el.str("name")
            val displayName = el.str("display_name").ifBlank {
                listOf(brand, model, nickname).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Кроссовки #$id" }
            }
            ShoeGear(
                id = id,
                displayName = displayName,
                brandName = brand,
                modelName = model,
                nickname = nickname,
                totalDistance = el.str("total_distance").ifBlank { "0" },
                description = el.str("description"),
                active = el.bool("active"),
                isDefault = el.bool("default"),
                notificationDistanceMeters = el.intOrNull("notification_distance")?.takeIf { it > 0 },
                defaultSports = defaults[id].orEmpty()
            )
        }
    }

    fun parseBrands(json: String): List<String> = runCatching {
        JsonParser.parseString(json).asJsonObject.getAsJsonArray("brands").mapNotNull {
            it.takeIf { p -> p.isJsonPrimitive }?.asString?.trim()?.takeIf { s -> s.isNotEmpty() }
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

internal object GearApi {
    private val emptyPutBody: RequestBody = FormBody.Builder().build()

    private fun okhttp3.Request.Builder.gearAjaxHeaders(csrf: String) {
        header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
        header("Accept-Language", "en-US,en;q=0.9")
        header("X-Requested-With", "XMLHttpRequest")
        header("X-CSRF-Token", csrf)
        header("Origin", ORIGIN)
        header("Referer", "$ORIGIN/settings/gear")
    }

    suspend fun load(): GearData = coroutineScope {
        val html = Workouts.request("$ORIGIN/settings/gear", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Accept-Language", "en-US,en;q=0.9")
        }
        val config = withContext(Dispatchers.Default) { GearParser.parseSettingsPage(html) }
        val ts = System.currentTimeMillis()
        val bikesJob = async {
            Workouts.request("$ORIGIN/athletes/${config.athleteId}/gear/bikes?_=$ts", client = Workouts.profileHttp) {
                header("User-Agent", RecaptchaMinter.DESKTOP_UA)
                header("Accept", "application/json, text/javascript, */*")
                header("X-Requested-With", "XMLHttpRequest")
                header("X-CSRF-Token", config.csrfToken)
                header("Referer", "$ORIGIN/settings/gear")
            }
        }
        val shoesJob = async {
            Workouts.request("$ORIGIN/athletes/${config.athleteId}/gear/shoes?_=$ts", client = Workouts.profileHttp) {
                header("User-Agent", RecaptchaMinter.DESKTOP_UA)
                header("Accept", "application/json, text/javascript, */*")
                header("X-Requested-With", "XMLHttpRequest")
                header("X-CSRF-Token", config.csrfToken)
                header("Referer", "$ORIGIN/settings/gear")
            }
        }
        val brandsJob = if (config.brands.isEmpty()) async {
            runCatching {
                Workouts.request("$ORIGIN/brands/running", client = Workouts.profileHttp) {
                    header("User-Agent", RecaptchaMinter.DESKTOP_UA)
                    header("Accept", "application/json, text/plain, */*")
                    header("X-Requested-With", "XMLHttpRequest")
                    header("Referer", "$ORIGIN/settings/gear")
                }
            }.getOrNull()
        } else null

        val bikesJson = bikesJob.await()
        val shoesJson = shoesJob.await()
        val fetchedBrands = brandsJob?.await()?.let { GearParser.parseBrands(it) }.orEmpty()
        withContext(Dispatchers.Default) {
            GearData(
                athleteId = config.athleteId,
                csrfToken = config.csrfToken,
                metric = config.metric,
                bikes = GearParser.parseBikes(bikesJson, config.bikeDefaults),
                shoes = GearParser.parseShoes(shoesJson, config.shoeDefaults),
                bikeDefaultSports = config.bikeDefaultSports,
                shoeDefaultSports = config.shoeDefaultSports,
                brands = config.brands.ifEmpty { fetchedBrands }
            )
        }
    }

    suspend fun createBike(csrf: String, draft: BikeDraft) {
        val body = GearParser.buildBikeFormBody(draft)
        val response = Workouts.request("$ORIGIN/bikes", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            post(body)
        }
        checkSuccess(response)
    }

    suspend fun setBikeRetired(csrf: String, bikeId: String, retire: Boolean) {
        val action = if (retire) "retire" else "unretire"
        val response = Workouts.request("$ORIGIN/bikes/$bikeId/$action", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            put(emptyPutBody)
        }
        checkSuccess(response)
    }

    suspend fun deleteBike(csrf: String, bikeId: String) {
        val response = Workouts.request("$ORIGIN/bikes/$bikeId", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            delete()
        }
        checkSuccess(response)
    }

    suspend fun createShoe(athleteId: String, csrf: String, draft: ShoeDraft) {
        val body = GearParser.buildShoeFormBody(draft)
        val response = Workouts.request("$ORIGIN/athletes/$athleteId/gear", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            post(body)
        }
        checkSuccess(response)
    }

    suspend fun updateShoe(athleteId: String, csrf: String, shoeId: String, draft: ShoeDraft) {
        val body = GearParser.buildShoeFormBody(draft, shoeId = shoeId)
        val response = Workouts.request("$ORIGIN/athletes/$athleteId/gear/$shoeId", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            put(body)
        }
        checkSuccess(response)
    }

    suspend fun setShoeRetired(athleteId: String, csrf: String, shoeId: String, retire: Boolean) {
        val action = if (retire) "retire" else "unretire"
        val response = Workouts.request("$ORIGIN/athletes/$athleteId/gear/$shoeId/$action", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            put(emptyPutBody)
        }
        checkSuccess(response)
    }

    suspend fun deleteShoe(athleteId: String, csrf: String, shoeId: String) {
        val response = Workouts.request("$ORIGIN/athletes/$athleteId/gear/$shoeId", client = Workouts.profileHttp) {
            gearAjaxHeaders(csrf)
            delete()
        }
        checkSuccess(response)
    }

    private fun checkSuccess(body: String) {
        val ok = runCatching {
            JsonParser.parseString(body).asJsonObject["success"]?.asBoolean == true
        }.getOrDefault(false)
        check(ok) { "Strava rejected gear request" }
    }
}
