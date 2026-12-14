package dev.stride.reader

import com.google.gson.JsonParser
import kotlin.math.*

internal data class MapPoint(val x: Double, val y: Double, val index: Int = 0)
internal data class MapTile(val z: Int, val x: Int, val y: Int)
internal data class TileBox(val tile: MapTile, val x: Int, val y: Int, val width: Int, val height: Int)

// Web Mercator coordinates, in fractions of a world. Keep doubles until the camera origin is subtracted.
internal class Route(val segments: List<List<MapPoint>>) {
    private val west = segments.minOf { line -> line.minOf { it.x } }
    private val east = segments.maxOf { line -> line.maxOf { it.x } }
    private val north = segments.minOf { line -> line.minOf { it.y } }
    private val south = segments.maxOf { line -> line.maxOf { it.y } }

    fun fit(width: Double, height: Double): Camera {
        val scale = min(width * .78 / (east - west), height * .74 / (south - north))
        return Camera((west + east) / 2, (north + south) / 2, log2(scale / 256).coerceIn(1.0, 17.0))
    }

    // Keep original stream indices across privacy gaps. Never join separate visible pieces.
    fun section(range: IntRange): Route? {
        val lines = segments.mapNotNull { line ->
            line.filter { it.index in range }.takeIf { it.size > 1 }
        }
        return if (lines.isEmpty()) null else Route(lines)
    }

    companion object {
        fun parse(json: String): Route? {
            val root = JsonParser.parseString(json).asJsonObject
            val points = root["latlng"]?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
            return fromCoordinates(points, root["privacy"]?.takeIf { it.isJsonArray }?.asJsonArray)
        }

        fun fromCoordinates(points: com.google.gson.JsonArray, privacy: com.google.gson.JsonArray? = null): Route? {
            if (privacy != null && privacy.size() != points.size()) return null
            val segments = mutableListOf<List<MapPoint>>()
            var line = mutableListOf<MapPoint>()
            var last: Double? = null
            fun finish() {
                if (line.size > 1) segments.add(line)
                line = mutableListOf()
            }
            points.forEachIndexed { index, point ->
                val pair = point.takeIf { it.isJsonArray && it.asJsonArray.size() == 2 }?.asJsonArray
                fun coordinate(i: Int) = pair?.get(i)?.takeIf { it.isJsonPrimitive }?.asString?.toDoubleOrNull()
                val lat = coordinate(0)
                val lon = coordinate(1)
                val flag = privacy?.get(index)
                val hidden = flag != null && (!flag.isJsonPrimitive || flag.asString !in listOf("0", "false"))
                if (hidden || lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                    finish()
                } else {
                    val raw = (lon + 180) / 360
                    val x = raw + (last?.let { round(it - raw) } ?: 0.0)
                    last = x
                    val y = (1 - asinh(tan(Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878)))) / PI) / 2
                    line.add(MapPoint(x, y, index))
                }
            }
            finish()
            return if (segments.isEmpty()) null else Route(segments)
        }
    }
}

internal data class Camera(val x: Double, val y: Double, val zoom: Double) {
    val scale get() = 256 * 2.0.pow(zoom)

    // Focus and pan are in dp relative to the center of the viewport.
    fun move(focusX: Double, focusY: Double, panX: Double, panY: Double, factor: Double): Camera {
        val target = copy(zoom = (zoom + log2(factor)).coerceIn(1.0, 19.0))
        return target.copy(x = x + focusX / scale - (focusX + panX) / target.scale,
            y = (y + focusY / scale - (focusY + panY) / target.scale).coerceIn(0.0, 1.0))
    }

    fun tiles(width: Int, height: Int, density: Float): List<TileBox> = buildList {
        val z = zoom.roundToInt()
        val n = 1 shl z
        val edge = scale * density / n
        val left = x * n - width / (2 * edge)
        val top = y * n - height / (2 * edge)
        for (i in floor(left).toInt() until ceil(left + width / edge).toInt()) {
            for (j in max(0, floor(top).toInt()) until min(n, ceil(top + height / edge).toInt())) {
                val px = ((i - left) * edge).roundToInt()
                val py = ((j - top) * edge).roundToInt()
                add(TileBox(MapTile(z, Math.floorMod(i, n), j), px, py,
                    ((i + 1 - left) * edge).roundToInt() - px, ((j + 1 - top) * edge).roundToInt() - py))
            }
        }
    }
}
