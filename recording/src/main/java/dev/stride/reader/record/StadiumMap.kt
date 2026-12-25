package dev.stride.reader.record

import dev.stride.reader.MapTile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/** A picture of the map, 0xAARRGGBB row by row. */
class MapPicture(val width: Int, val height: Int, val pixels: IntArray)

/** The base map chosen in the settings. Throws when there is no picture. */
fun interface MapPictures {
    suspend fun tile(tile: MapTile): MapPicture
}

/**
 * Where a stadium lies: the centre, the direction of the straights (counter-clockwise from the east) and the size in
 * meters. [field]: the size is that of the rectangular field in it.
 */
data class StadiumPlace(val lat: Double, val lon: Double, val angle: Double, val length: Double, val width: Double, val field: Boolean = false)

/**
 * The stadium as the map draws it, near [place] that the points gave. Null when it is not drawn.
 *
 * The map is only a picture, so any area of an even colour with the outline of a stadium will do, whatever its colour
 * is: the field inside of the track or the whole track. Both have the centre and the direction of the lanes. Without
 * one a rectangle will do that fills the inside of the lane, the football field.
 */
suspend fun stadiumOnMap(place: StadiumPlace, map: MapPictures): StadiumPlace? {
    val world = 1 shl ZOOM
    val lat = place.lat * PI / 180
    val x = (place.lon + 180) / 360 * world
    val y = (1 - asinh(tan(lat)) / PI) / 2 * world
    val tileMeters = EQUATOR_M * cos(lat) / world
    val reach = (place.length / 2 + MARGIN_M) / tileMeters
    val left = floor(x - reach).toInt()
    val top = floor(y - reach).toInt()
    val columns = floor(x + reach).toInt() - left + 1
    val rows = floor(y + reach).toInt() - top + 1
    var side = 0
    var pixels = IntArray(0)
    for (row in 0 until rows) for (column in 0 until columns) {
        val picture = map.tile(MapTile(ZOOM, left + column, top + row))
        if (side == 0) {
            side = picture.width
            pixels = IntArray(side * columns * side * rows)
        }
        require(picture.width == side && picture.height == side)
        for (line in 0 until side) picture.pixels.copyInto(pixels, (row * side + line) * columns * side + column * side, line * side, (line + 1) * side)
    }
    val found = drawnStadium(MapPicture(side * columns, side * rows, pixels), tileMeters / side, (x - left) * side, (y - top) * side, place) ?: return null
    val centreX = left + found.x / side
    val centreY = top + found.y / side
    return StadiumPlace(atan(sinh(PI * (1 - 2 * centreY / world))) * 180 / PI, centreX / world * 360 - 180, found.angle, found.length, found.width, found.field)
}

/** In pixels from the upper left corner, the size in meters. */
internal class Drawn(val x: Double, val y: Double, val angle: Double, val length: Double, val width: Double, val field: Boolean)

internal fun drawnStadium(picture: MapPicture, meters: Double, x: Double, y: Double, near: StadiumPlace): Drawn? {
    val w = picture.width
    val h = picture.height
    val pixels = picture.pixels
    val seen = BooleanArray(w * h)
    val area = IntArray(w * h)
    // The number of the area each pixel has been filled for, to need no clearing.
    val inside = IntArray(w * h)
    var number = 0
    var best: Drawn? = null
    var least = Double.MAX_VALUE
    val c = cos(near.angle)
    val s = sin(near.angle)
    for (start in pixels.indices) {
        if (seen[start]) continue
        val dx = (start % w - x) * meters
        val dy = (y - start / w) * meters
        if (abs(dx * c + dy * s) > near.length / 2 || abs(-dx * s + dy * c) > near.width / 2) continue
        number++
        var size = 1
        area[0] = start
        seen[start] = true
        inside[start] = number
        var next = 0
        var minX = w
        var maxX = 0
        var minY = h
        var maxY = 0
        while (next < size) {
            val p = area[next++]
            val px = p % w
            val py = p / w
            minX = minOf(minX, px)
            maxX = maxOf(maxX, px)
            minY = minOf(minY, py)
            maxY = maxOf(maxY, py)
            fun visit(q: Int) {
                // The shading of the relief changes slowly, a line or a border does not.
                if (seen[q] || !alike(pixels[p], pixels[q], STEP) || !alike(pixels[start], pixels[q], SHADE)) return
                seen[q] = true
                inside[q] = number
                area[size++] = q
            }
            if (px > 0) visit(p - 1)
            if (px < w - 1) visit(p + 1)
            if (py > 0) visit(p - w)
            if (py < h - 1) visit(p + w)
        }
        if (size * meters * meters < near.length * near.width * LEAST_AREA) continue
        if (minX == 0 || minY == 0 || maxX == w - 1 || maxY == h - 1) continue
        for ((drawn, wrong) in shapesOf(filled(inside, number, w, minX, maxX, minY, maxY), maxX - minX + 1, minX, minY, meters)) {
            // Any oval is better than a field.
            val rank = if (drawn.field) 1 + wrong else wrong
            if (rank >= least || wrong > (if (drawn.field) MOST_WRONG_FIELD else MOST_WRONG) || abs(turn(near.angle, drawn.angle)) > MOST_TURN ||
                hypot(drawn.x - x, drawn.y - y) * meters > MOST_SHIFT_M || !(if (drawn.field) drawn.fills(near) else drawn.like(near))) continue
            least = rank
            best = drawn
        }
    }
    return best
}

private fun Drawn.like(near: StadiumPlace) = length in near.length * 0.6..near.length * 1.4 && width in near.width * 0.5..near.width * 1.5

// Its corners are inside of the lane, and there is no room for another one beside it.
private fun Drawn.fills(near: StadiumPlace): Boolean {
    val beyond = (length / 2 - (near.length - near.width) / 2).coerceAtLeast(0.0)
    return length >= near.length / 2 && width >= near.width * 0.55 && hypot(beyond, width / 2) <= near.width / 2 + CORNER_M
}

/** From one direction of the straights to another, the shorter way: a stadium looks the same from both ends. */
fun turn(from: Double, to: Double) = (to - from).mod(PI).let { if (it > PI / 2) it - PI else it }

private fun alike(a: Int, b: Int, most: Int) = abs((a shr 16 and 255) - (b shr 16 and 255)) <= most &&
    abs((a shr 8 and 255) - (b shr 8 and 255)) <= most && abs((a and 255) - (b and 255)) <= most

// The box around an area, true in it and in everything it encloses: a field, a name, an icon.
private fun filled(inside: IntArray, number: Int, w: Int, minX: Int, maxX: Int, minY: Int, maxY: Int): BooleanArray {
    val columns = maxX - minX + 1
    val rows = maxY - minY + 1
    val result = BooleanArray(columns * rows) { true }
    val queue = IntArray(columns * rows)
    var size = 0
    fun visit(column: Int, row: Int) {
        val i = row * columns + column
        if (!result[i] || inside[(minY + row) * w + minX + column] == number) return
        result[i] = false
        queue[size++] = i
    }
    for (column in 0 until columns) { visit(column, 0); visit(column, rows - 1) }
    for (row in 0 until rows) { visit(0, row); visit(columns - 1, row) }
    var next = 0
    while (next < size) {
        val i = queue[next++]
        val column = i % columns
        val row = i / columns
        if (column > 0) visit(column - 1, row)
        if (column < columns - 1) visit(column + 1, row)
        if (row > 0) visit(column, row - 1)
        if (row < rows - 1) visit(column, row + 1)
    }
    return result
}

// The oval and the rectangle with the centre, the direction and the size of the area, and how much is not like them:
// as a part of the bends of the oval, and of the whole rectangle.
private fun shapesOf(area: BooleanArray, columns: Int, minX: Int, minY: Int, meters: Double): List<Pair<Drawn, Double>> {
    var n = 0
    var mx = 0.0
    var my = 0.0
    for (i in area.indices) if (area[i]) {
        n++
        mx += i % columns
        my += i / columns
    }
    mx /= n
    my /= n
    var xx = 0.0
    var yy = 0.0
    var xy = 0.0
    for (i in area.indices) if (area[i]) {
        val x = i % columns - mx
        val y = my - i / columns
        xx += x * x
        yy += y * y
        xy += x * y
    }
    val angle = atan2(2 * xy, xx - yy) / 2
    val c = cos(angle)
    val s = sin(angle)
    fun u(i: Int) = (i % columns - mx) * c + (my - i / columns) * s
    fun v(i: Int) = -(i % columns - mx) * s + (my - i / columns) * c
    val result = mutableListOf<Pair<Drawn, Double>>()
    fun add(length: Double, width: Double, field: Boolean, wrong: Double) {
        result += Drawn(minX + mx + 0.5, minY + my + 0.5, angle, length * meters, width * meters, field) to wrong
    }
    val spread = hypot(xx - yy, 2 * xy)
    val length = sqrt(6 * (xx + yy + spread) / n)
    val width = sqrt(6 * (xx + yy - spread) / n)
    if (length > width * 1.15) {
        val within = area.indices.count { area[it] && abs(u(it)) <= length / 2 && abs(v(it)) <= width / 2 }
        add(length, width, true, (n + length * width - 2 * within) / n)
    }

    val strip = STRIP_M / meters
    // The pixels at the ends of the strip count in part, a whole row of them is a lot on a coarse map.
    val radius = area.indices.sumOf { if (area[it]) (strip + 0.5 - abs(u(it))).coerceIn(0.0, 1.0) else 0.0 } / (2 * strip) / 2
    val half = (n - PI * radius * radius) / (4 * radius)
    // Without straights there is no direction.
    if (half < radius / 4) return result
    // Both are of the same size, so as much of the oval lies beside the area.
    val wrong = 2 * area.indices.count { area[it] && hypot((abs(u(it)) - half).coerceAtLeast(0.0), v(it)) > radius }
    add(2 * (half + radius), 2 * radius, false, wrong / (PI * radius * radius))
    return result
}

private const val EQUATOR_M = 40_075_016.686
// 0.2–0.3 m in a pixel, or twice that on the map without double pixels.
private const val ZOOM = 18
private const val MARGIN_M = 30.0
private const val STEP = 4
private const val SHADE = 24
private const val LEAST_AREA = 0.25
private const val STRIP_M = 5.0
// Of the area of the bends: a rectangle is 0.23 off, bends of four straight pieces each some 0.05.
private const val MOST_WRONG = 0.12
// An oval is some 0.1 off a rectangle.
private const val MOST_WRONG_FIELD = 0.06
private const val CORNER_M = 2.0
private const val MOST_SHIFT_M = 15.0
private const val MOST_TURN = 10 * PI / 180
