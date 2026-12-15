package dev.stride.reader

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import java.io.Writer
import java.util.Locale
import kotlin.math.*

internal enum class ExploreMode(val label: String) {
    ROUTES("Маршруты"), SEGMENTS("Сегменты"), NONE("Ничего")
}

internal enum class ExploreSport(val label: String, val wire: String, val segmentType: Int? = null) {
    ALL("Все виды", ""), RUN("Бег", "Run", 9), RIDE("Вело", "Ride", 1),
    TRAIL("Трейл", "TrailRun"), WALK("Ходьба", "Walk"), HIKE("Поход", "Hike"),
    MTB("Маунтинбайк", "MountainBikeRide"), GRAVEL("Гравий", "GravelRide");

    fun matches(line: ExploreLine) = this == ALL || line.sport == wire
}

internal fun overlayZoom(zoom: Double, maxZoom: Int) = (zoom.roundToInt() - 1).coerceIn(1, maxZoom)

internal data class ExploreLine(
    val id: String, val name: String, val sport: String, val meters: Double,
    val gain: Double?, val grade: Double?, val description: String,
    val lines: List<List<MapPoint>>, val segment: Boolean = false, val photo: String? = null
)

internal fun geoPoint(lat: Double, lon: Double): MapPoint {
    require(lat in -90.0..90.0 && lon in -180.0..180.0)
    return MapPoint((lon + 180) / 360, (1 - asinh(tan(Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878)))) / PI) / 2)
}

internal val MapPoint.latitude get() = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))
internal val MapPoint.longitude get() = x.mod(1.0) * 360 - 180

internal fun mapHome(html: String): Camera {
    val data = requireNotNull(Jsoup.parse(html).selectFirst("script#__NEXT_DATA__")).data()
    val location = JsonParser.parseString(data).asJsonObject.getAsJsonObject("props")
        .getAsJsonObject("pageProps").getAsJsonArray("defaultLocation")
    val point = geoPoint(location[1].asDouble, location[0].asDouble)
    return Camera(point.x, point.y, 13.0)
}

// Width and height are in dp, like Camera.scale. Include the corners of a rotated view.
internal data class Viewport(val camera: Camera, val width: Double, val height: Double) {
    fun query(sport: ExploreSport): String {
        val (ax, ay) = camera.unturn(width / 2, height / 2)
        val (bx, by) = camera.unturn(width / 2, -height / 2)
        val dx = max(abs(ax), abs(bx)) / camera.scale
        val dy = max(abs(ay), abs(by)) / camera.scale
        fun point(x: Double, y: Double): Map<String, Double> {
            val p = MapPoint(camera.x + x, (camera.y + y).coerceIn(0.0, 1.0))
            return mapOf("lat" to p.latitude, "lng" to p.longitude)
        }
        val box = mapOf("northeastCorner" to point(dx, -dy), "northwestCorner" to point(-dx, -dy),
            "southeastCorner" to point(dx, dy), "southwestCorner" to point(-dx, dy))
        val source = mapOf("boundingBoxWithPoint" to mapOf("boundingBox" to box,
            "point" to mapOf("searchPoint" to mapOf("point" to point(0.0, 0.0)))))
        val types = if (sport == ExploreSport.ALL) ExploreSport.entries.drop(1) else listOf(sport)
        val prefs = mapOf("routeTypes" to types.map { it.wire }, "excludeGeneratedRoutes" to true)
        return Gson().toJson(mapOf("args" to mapOf("prefs" to prefs, "source" to source), "first" to 15))
    }

    // Hit-test line segments, including the space between sparse polyline vertices.
    fun closest(lines: List<ExploreLine>, x: Double, y: Double): List<ExploreLine> {
        val (dx, dy) = camera.unturn(x - width / 2, y - height / 2)
        val px = camera.x + dx / camera.scale
        val py = camera.y + dy / camera.scale
        val tolerance = 16.0 / camera.scale
        return lines.mapNotNull { item ->
            if (!item.segment) {
                val start = item.lines.first().first()
                val d = hypot(px - start.x, py - start.y)
                if (d * camera.scale <= 22) return@mapNotNull item to (d - 23 / camera.scale)
            }
            var best = Double.POSITIVE_INFINITY
            for (line in item.lines) for (i in 1 until line.size) {
                val a = line[i - 1]
                val b = line[i]
                val u = b.x - a.x
                val v = b.y - a.y
                val length = u * u + v * v
                val t = if (length == 0.0) 0.0 else (((px - a.x) * u + (py - a.y) * v) / length).coerceIn(0.0, 1.0)
                best = min(best, hypot(px - a.x - t * u, py - a.y - t * v))
            }
            if (best <= tolerance) item to best else null
        }.sortedBy { it.second }.map { it.first }.distinctBy { it.id }
    }
}

internal fun decodePolyline(data: String): List<MapPoint> = buildList {
    var pos = 0
    var lat = 0
    var lon = 0
    fun delta(): Int {
        var value = 0
        var shift = 0
        do {
            require(pos < data.length && shift <= 25)
            val chunk = data[pos++].code - 63
            require(chunk in 0..63)
            value = value or ((chunk and 31) shl shift)
            shift += 5
        } while (chunk >= 32)
        return (value ushr 1) xor -(value and 1)
    }
    while (pos < data.length) {
        lat += delta()
        lon += delta()
        add(geoPoint(lat / 100000.0, lon / 100000.0))
    }
}

internal fun suggestedRoutes(body: String): List<ExploreLine> {
    val nodes = JsonParser.parseString(body).asJsonObject.getAsJsonObject("suggestedRoutesBySourceGeo")
        .getAsJsonObject("routes").getAsJsonArray("nodes")
    return nodes.mapNotNull { node ->
        val row = node.asJsonObject
        val parts = mutableListOf<MutableList<MapPoint>>()
        for (leg in row.getAsJsonArray("legs")) for (path in leg.asJsonObject.getAsJsonArray("paths")) {
            val line = decodePolyline(path.asJsonObject.getAsJsonObject("polyline")["data"].asString)
            if (line.isEmpty()) continue
            val previous = parts.lastOrNull()
            if (previous != null && previous.last() == line.first()) previous.addAll(line.drop(1))
            else parts.add(line.toMutableList())
        }
        val lines = parts.filter { it.size >= 2 }.ifEmpty { return@mapNotNull null }
        fun text(key: String) = row[key]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val photo = row["routePolylineData"]?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("media")?.takeIf { it.isJsonArray }?.asJsonArray?.firstNotNullOfOrNull { media ->
                var value = media
                for (key in listOf("mediaDetails", "imageUrlWithMetadata", "imageUrl")) {
                    value = value.takeIf { it.isJsonObject }?.asJsonObject?.get(key) ?: return@firstNotNullOfOrNull null
                }
                value.takeIf { it.isJsonPrimitive }?.asString?.takeIf(Photo::allowed)
            }
        ExploreLine(text("uid"), text("title"), text("routeType"), row["length"].asDouble,
            text("elevationGain").toDoubleOrNull(), null, text("locationSummary"), lines, photo = photo)
    }
}

internal data class GpxTrack(val lines: List<List<MapPoint>>, val times: Map<Int, String>? = null)

internal fun writeGpx(writer: Writer, title: String, track: GpxTrack) {
    val lines = track.lines
    require(lines.isNotEmpty() && lines.all { it.size >= 2 })
    val name = title.filter { it >= ' ' }.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    writer.write("""<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="Stride" xmlns="http://www.topografix.com/GPX/1/1">
<trk><name>$name</name>
""")
    for (line in lines) {
        writer.write("<trkseg>\n")
        for (p in line) {
            writer.write(String.format(Locale.ROOT, "<trkpt lat=\"%.7f\" lon=\"%.7f\"", p.latitude, p.longitude))
            val time = track.times?.getValue(p.index)
            writer.write(if (time == null) "/>\n" else "><time>$time</time></trkpt>\n")
        }
        writer.write("</trkseg>\n")
    }
    writer.write("</trk></gpx>")
}
