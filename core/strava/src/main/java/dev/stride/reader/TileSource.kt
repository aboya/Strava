package dev.stride.reader

import okhttp3.Request

class TileSource(private val apiKey: String = "") {
    val mapy get() = apiKey.isNotEmpty()

    fun request(tile: MapTile): Request {
        val path = "${tile.z}/${tile.x}/${tile.y}"
        return Request.Builder().header("User-Agent", "Stride/0.1 (Android dev.stride.reader)").apply {
            if (mapy) {
                url("https://api.mapy.com/v1/maptiles/outdoor/256@2x/$path")
                header("X-Mapy-Api-Key", apiKey)
            } else url("https://tile.openstreetmap.org/$path.png")
        }.build()
    }
}
