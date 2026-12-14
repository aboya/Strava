package dev.stride.reader

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

internal class TileSource(private val apiKey: String = "") {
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

// Keep the provider and its key together in mapy.enc. Older installations already
// used the Mapy host as the first field whenever a key was configured.
internal class MapSettings(val record: Account? = null) {
    val hasKey = !record?.password.isNullOrEmpty()
    val enabled = hasKey && record?.email == "api.mapy.com"

    fun source() = if (enabled) TileSource(requireNotNull(record).password) else TileSource()

    fun updated(useMapy: Boolean, replacement: String, remove: Boolean): MapSettings {
        val key = when {
            remove -> ""
            replacement.isNotEmpty() -> replacement
            else -> record?.password.orEmpty()
        }
        require(key.all { it in '!'..'~' })
        require(!useMapy || key.isNotEmpty())
        if (key.isEmpty()) return MapSettings()
        return MapSettings(Account(if (useMapy) "api.mapy.com" else "disabled", key))
    }
}

@Composable
internal fun rememberMapStore(): AccountStore {
    val context = LocalContext.current
    return remember(context) { AccountStore(context, "mapy") }
}

@Composable
internal fun rememberTileSource(): TileSource? {
    val store = rememberMapStore()
    var source by remember(store) { mutableStateOf<TileSource?>(null) }
    LaunchedEffect(store) {
        source = withContext(Dispatchers.IO) {
            runCatching { MapSettings(store.read()).source() }.getOrElse { TileSource() }
        }
    }
    return source
}
