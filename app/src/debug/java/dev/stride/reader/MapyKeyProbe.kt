package dev.stride.reader

import android.content.Context
import dev.stride.reader.map.MapSettings
import java.io.File

// The Mapy key as the settings screen saves it. The key comes in a file, so that it stays out of
// the command line and logcat, and the reply never has it.
internal suspend fun mapyKeyProbe(context: Context, send: Boolean): Map<String, Any?> {
    val store = AccountStore(context, "mapy")
    val before = MapSettings(store.read())
    if (!send) return mapOf("hasKey" to before.hasKey, "enabled" to before.enabled, "tile" to loads(before))
    val input = File(context.cacheDir, "mapy.key")
    if (!input.exists()) throw BadProbe("key_file")
    val key = try {
        input.readText().trim()
    } finally {
        input.delete()
    }
    if (key.isEmpty() || key.any { it !in '!'..'~' }) throw BadProbe("key_format")
    val next = before.updated(useMapy = true, replacement = key, remove = false)
    // A refused key must not replace a working one.
    if (!loads(next)) throw BadProbe("key_refused")
    store.save(requireNotNull(next.record))
    val after = MapSettings(store.read())
    return mapOf("hadKey" to before.hasKey, "hasKey" to after.hasKey, "enabled" to after.enabled, "tile" to true)
}

private suspend fun loads(settings: MapSettings) = settings.enabled && BaseMap.tile(MapTile(5, 17, 10), settings.source()) != null
