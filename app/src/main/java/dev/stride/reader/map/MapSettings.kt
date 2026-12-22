package dev.stride.reader.map

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.stride.reader.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

private class NetworkTiles(private val source: TileSource) : MapTiles {
    override val mapy get() = source.mapy
    override suspend fun tile(tile: MapTile) = BaseMap.tile(tile, source)
}

@Composable
internal fun rememberMapStore(): AccountStore {
    val context = LocalContext.current
    return remember(context) { AccountStore(context, "mapy") }
}

@Composable
internal fun rememberTileSource(): MapTiles? {
    val store = rememberMapStore()
    var source by remember(store) { mutableStateOf<MapTiles?>(null) }
    LaunchedEffect(store) {
        source = withContext(Dispatchers.IO) {
            NetworkTiles(runCatching { MapSettings(store.read()).source() }.getOrElse { TileSource() })
        }
    }
    return source
}
