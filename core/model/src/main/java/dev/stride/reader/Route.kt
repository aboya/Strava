package dev.stride.reader

import com.google.gson.JsonParser
import kotlin.math.*

data class MapPoint(val x: Double, val y: Double, val index: Int = 0)
data class MapTile(val z: Int, val x: Int, val y: Int)
data class TileBox(val tile: MapTile, val x: Int, val y: Int, val width: Int, val height: Int)

// What panels take from each side of a map, in dp.
data class MapInsets(val left: Double, val top: Double, val right: Double, val bottom: Double)

// Web Mercator coordinates, in fractions of a world. Keep doubles until the camera origin is subtracted.
class Route(val segments: List<List<MapPoint>>) {
    private val west = segments.minOf { line -> line.minOf { it.x } }
    private val east = segments.maxOf { line -> line.maxOf { it.x } }
    private val north = segments.minOf { line -> line.minOf { it.y } }
    private val south = segments.maxOf { line -> line.maxOf { it.y } }

    // Test the cached bounds before projecting a saved segment's full stream.
    fun intersects(camera: Camera, radius: Double) =
        west <= camera.x + radius && east >= camera.x - radius &&
            north <= camera.y + radius && south >= camera.y - radius

    fun fit(width: Double, height: Double): Camera {
        val scale = min(width * .78 / (east - west), height * .74 / (south - north))
        return Camera((west + east) / 2, (north + south) / 2, log2(scale / 256).coerceIn(1.0, 17.0))
    }

    // Reserve room for the filters, side controls, attribution and start/finish markers.
    fun fitSelection(width: Double, height: Double): Camera {
        val left = 25.0
        val right = 72.0
        val top = 84.0
        val bottom = 56.0
        val scale = min((width - left - right).coerceAtLeast(1.0) / (east - west),
            (height - top - bottom).coerceAtLeast(1.0) / (south - north))
        val camera = Camera((west + east) / 2, (north + south) / 2, log2(scale / 256).coerceIn(1.0, 19.0))
        return camera.copy(x = camera.x + (right - left) / (2 * camera.scale),
            y = camera.y + (bottom - top) / (2 * camera.scale))
    }

    // The free area that shows the route larger wins. The bearing of the map stays.
    fun fitBeside(width: Double, height: Double, areas: List<MapInsets>, bearing: Double = 0.0): Camera {
        val a = Math.toRadians(bearing)
        val xs = segments.flatten().map { it.x * cos(a) - it.y * sin(a) }
        val ys = segments.flatten().map { it.x * sin(a) + it.y * cos(a) }
        return areas.map { area ->
            val scale = min((width - area.left - area.right).coerceAtLeast(1.0) / (xs.max() - xs.min()),
                (height - area.top - area.bottom).coerceAtLeast(1.0) / (ys.max() - ys.min()))
            val camera = Camera(0.0, 0.0, log2(scale / 256).coerceIn(1.0, 18.0), bearing)
            val (x, y) = camera.unturn((xs.min() + xs.max()) / 2 - (area.left - area.right) / 2 / camera.scale,
                (ys.min() + ys.max()) / 2 - (area.top - area.bottom) / 2 / camera.scale)
            camera.copy(x = x, y = y)
        }.maxBy { it.zoom }
    }

    private val steps by lazy { segments.map { line -> line.zipWithNext { a, b -> hypot(b.x - a.x, b.y - a.y) } } }

    // A point at this share of the drawn length. Mercator scale is uniform across one segment.
    fun at(fraction: Double): MapPoint {
        var left = steps.sumOf { it.sum() } * fraction.coerceIn(0.0, 1.0)
        segments.forEachIndexed { i, line ->
            steps[i].forEachIndexed { j, step ->
                if (left <= step && step > 0) {
                    val a = line[j]
                    val b = line[j + 1]
                    val f = left / step
                    return MapPoint(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f)
                }
                left -= step
            }
        }
        return segments.last().last()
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
            val points = root.array("latlng") ?: return null
            return fromCoordinates(points, root.array("privacy"))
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
                fun coordinate(i: Int) = pair?.get(i).asText?.toDoubleOrNull()
                val lat = coordinate(0)
                val lon = coordinate(1)
                val flag = privacy?.get(index)
                val hidden = flag != null && (!flag.isJsonPrimitive || flag.asString !in listOf("0", "false"))
                if (hidden || lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                    finish()
                } else {
                    val point = geoPoint(lat, lon)
                    val raw = point.x
                    val x = raw + (last?.let { round(it - raw) } ?: 0.0)
                    last = x
                    line.add(point.copy(x = x, index = index))
                }
            }
            finish()
            return if (segments.isEmpty()) null else Route(segments)
        }
    }
}

// The map is drawn turned clockwise by bearing degrees around the center of the viewport.
data class Camera(val x: Double, val y: Double, val zoom: Double, val bearing: Double = 0.0) {
    val scale get() = 256 * 2.0.pow(zoom)

    // A screen vector expressed along the map axes.
    fun unturn(dx: Double, dy: Double): Pair<Double, Double> {
        val a = Math.toRadians(bearing)
        return Pair(dx * cos(a) + dy * sin(a), -dx * sin(a) + dy * cos(a))
    }

    // Focus and pan are in dp relative to the center of the viewport, along the screen axes.
    fun move(focusX: Double, focusY: Double, panX: Double, panY: Double, factor: Double, turn: Double = 0.0): Camera {
        val (fx, fy) = unturn(focusX, focusY)
        val (px, py) = unturn(panX, panY)
        val target = copy(zoom = (zoom + log2(factor)).coerceIn(1.0, 19.0))
        val moved = target.copy(x = x + fx / scale - (fx + px) / target.scale,
            y = (y + fy / scale - (fy + py) / target.scale).coerceIn(0.0, 1.0))
        return if (turn == 0.0) moved else moved.turn(focusX + panX, focusY + panY, turn)
    }

    // Turn around a screen point, which keeps the same place of the map under it.
    fun turn(focusX: Double, focusY: Double, degrees: Double): Camera {
        val (ax, ay) = unturn(focusX, focusY)
        val next = copy(bearing = (bearing + degrees).mod(360.0))
        val (bx, by) = next.unturn(focusX, focusY)
        return next.copy(x = x + (ax - bx) / scale, y = (y + (ay - by) / scale).coerceIn(0.0, 1.0))
    }

    fun tiles(width: Int, height: Int, density: Float, z: Int = zoom.roundToInt()): List<TileBox> = buildList {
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
