package dev.stride.reader.map

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import dev.stride.reader.*
import dev.stride.reader.record.MapPicture
import dev.stride.reader.record.MapPictures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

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
    override suspend fun tile(tile: MapTile) = BaseMap.tile(tile, source)
}

internal fun chosenTiles(store: AccountStore) = runCatching { MapSettings(store.read()).source() }.getOrElse { TileSource() }

/** The same pictures as pixels, for the recording to find the stadium on them. [source] is asked for every tile. */
internal fun mapPictures(source: () -> TileSource) = MapPictures { tile ->
    val image = BaseMap.tile(tile, withContext(Dispatchers.IO) { source() }) ?: throw IOException("tile")
    IntArray(image.width * image.height).let { pixels ->
        image.readPixels(pixels)
        MapPicture(image.width, image.height, pixels)
    }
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
            NetworkTiles(chosenTiles(store))
        }
    }
    return source
}
