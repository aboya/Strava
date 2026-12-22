package dev.stride.reader.activity

import dev.stride.reader.array
import dev.stride.reader.asText
import dev.stride.reader.field
import dev.stride.reader.int
import dev.stride.reader.nextProps
import dev.stride.reader.obj
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import dev.stride.reader.MapPoint
import dev.stride.reader.Route
import dev.stride.reader.geoPoint
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import kotlin.math.round

internal data class MapVisibilityData(
    val csrf: String,
    val length: Int,
    val points: List<MapPoint?>,
    val distance: List<Double>,
    val privacy: List<Int>,
    val route: Route?
)

internal data class ActivityEditorStreams(
    val route: Route?,
    val points: List<MapPoint?>,
    val time: List<Int>,
    val distance: List<Double>,
    val speedKmh: List<Double>,
    val altitude: List<Double?>,
    val heartrate: List<Int?>
)

internal data class TruncateLoadData(
    val token: String,
    val csrf: String,
    val streams: ActivityEditorStreams
)

internal data class SegmentCheckResult(
    val reason: String?,
    val hasSimilar: Boolean
)

internal data class CreateSegmentData(
    val csrf: String,
    val athleteId: String?,
    val initialStartIndex: Int,
    val initialEndIndex: Int,
    val streams: ActivityEditorStreams
)

internal object ActivityActionParser {
    private val gson = Gson()

    fun parseCsrfToken(html: String): String? = csrfToken(Jsoup.parse(html))

    private fun csrfToken(doc: Document) =
        doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("input[name=authenticity_token]")?.attr("value")?.trim()?.takeIf { it.isNotEmpty() }

    fun parseTruncateToken(html: String): String? {
        val doc = Jsoup.parse(html)
        return doc.selectFirst("form[action$=/truncate] input[name=authenticity_token]")
            ?.attr("value")?.trim()?.takeIf { it.isNotEmpty() }
            ?: csrfToken(doc)
    }

    fun parseTruncateStatus(json: String): Boolean {
        val obj = JsonParser.parseString(json).asJsonObject
        return obj.get("truncating")?.asBoolean ?: false
    }

    fun buildStreamPrivacyBody(subStreams: List<IntRange>, length: Int): String {
        val ranges = subStreams
            .filter { !it.isEmpty() }
            .map { listOf(it.first.coerceIn(0, length - 1), it.last.coerceIn(0, length - 1)) }
        return gson.toJson(mapOf("sub_streams" to ranges, "length" to length))
    }

    fun parseMapVisibility(csrf: String, streamsJson: String): MapVisibilityData {
        val root = JsonParser.parseString(streamsJson).asJsonObject
        val latlng = root.array("latlng") ?: JsonArray()
        val distanceArr = root.array("distance")
        val privacyArr = root.array("privacy")
        val points = parseMapPoints(latlng)
        val distance = (0 until points.size).map { i ->
            distanceArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
        }
        val privacy = (0 until points.size).map { i ->
            privacyArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
        }
        val route = Route.fromCoordinates(latlng, null)
        return MapVisibilityData(
            csrf = csrf,
            length = points.size,
            points = points,
            distance = distance,
            privacy = privacy,
            route = route
        )
    }

    fun parseEditorStreams(streamsJson: String): ActivityEditorStreams {
        val root = JsonParser.parseString(streamsJson).asJsonObject
        val latlng = root.array("latlng") ?: JsonArray()
        val points = parseMapPoints(latlng)
        val count = maxOf(
            points.size,
            root.array("time")?.size() ?: 0,
            root.array("distance")?.size() ?: 0
        )
        val timeArr = root.array("time")
        val distArr = root.array("distance")
        val velArr = root.array("velocity_smooth")
        val altArr = root.array("altitude")
        val hrArr = root.array("heartrate")

        val time = (0 until count).map { i -> timeArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asInt ?: i }
        val distance = (0 until count).map { i -> distArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0 }
        val speedKmh = (0 until count).map { i ->
            val v = velArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
            (v * 3.6).coerceAtLeast(0.0)
        }
        val altitude = (0 until count).map { i ->
            altArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asDouble
        }
        val heartrate = (0 until count).map { i ->
            hrArr?.getOrNull(i)?.takeIf { it.isJsonPrimitive }?.asInt
        }
        val route = Route.fromCoordinates(latlng, null)
        return ActivityEditorStreams(
            route = route,
            points = points,
            time = time,
            distance = distance,
            speedKmh = speedKmh,
            altitude = altitude,
            heartrate = heartrate
        )
    }

    fun parseNewSegmentRange(html: String): Pair<Int, Int>? {
        val props = nextProps(html)
        return (props.int("startIndex") ?: return null) to (props.int("endIndex") ?: return null)
    }

    fun parseCurrentAthleteId(json: String): String? {
        val obj = JsonParser.parseString(json).asJsonObject
        val athlete = obj.obj("currentAthlete") ?: obj
        return athlete.field("id_str")
            ?: athlete.field("id")
    }

    fun buildCheckSegmentsBody(activityId: String, startIndex: Int, endIndex: Int): String =
        gson.toJson(
            mapOf(
                "checkSegmentParams" to mapOf(
                    "identifier" to activityId,
                    "endIndex" to endIndex,
                    "startIndex" to startIndex,
                    "useActivityId" to true
                )
            )
        )

    fun parseCheckSegmentsResponse(json: String): SegmentCheckResult {
        val obj = JsonParser.parseString(json).asJsonObject
        val first = obj.array("checkSegments")?.firstOrNull()?.asJsonObject ?: return SegmentCheckResult(null, false)
        val reason = first.get("reason")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString
        val similar = first.get("similarSegments")?.let { !it.isJsonNull && (!it.isJsonArray || it.asJsonArray.size() > 0) } ?: false
        return SegmentCheckResult(reason, similar)
    }

    fun buildCreateSegmentBody(
        activityId: String,
        name: String,
        startIndex: Int,
        endIndex: Int,
        restrictedToAthleteId: String?
    ): String {
        val item = linkedMapOf<String, Any>(
            "activityId" to activityId,
            "name" to name.trim(),
            "startIndex" to startIndex,
            "endIndex" to endIndex
        )
        if (!restrictedToAthleteId.isNullOrBlank()) {
            item["restrictedToAthleteId"] = restrictedToAthleteId
        }
        return gson.toJson(mapOf("newSegmentParams" to listOf(item)))
    }

    fun parseCreateSegmentResponse(json: String): String? {
        val obj = JsonParser.parseString(json).asJsonObject
        val ids = obj.obj("createSegments")?.getAsJsonArray("segmentIds")
        return ids?.firstOrNull().asText
    }

    private fun parseMapPoints(points: JsonArray): List<MapPoint?> {
        var lastX: Double? = null
        return (0 until points.size()).map { index ->
            val pair = points.get(index)?.takeIf { it.isJsonArray && it.asJsonArray.size() == 2 }?.asJsonArray
            val lat = pair?.get(0).asText?.toDoubleOrNull()
            val lon = pair?.get(1).asText?.toDoubleOrNull()
            if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                null
            } else {
                val p = geoPoint(lat, lon)
                val x = p.x + (lastX?.let { round(it - p.x) } ?: 0.0)
                lastX = x
                p.copy(x = x, index = index)
            }
        }
    }

    private fun JsonArray.getOrNull(index: Int) = if (index in 0 until size()) get(index) else null
}
