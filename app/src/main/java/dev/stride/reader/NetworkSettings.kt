package dev.stride.reader

import android.content.Context
import androidx.core.content.edit

internal const val DEFAULT_TIMEOUT_SECONDS = 30
internal const val MIN_TIMEOUT_SECONDS = 5
internal const val MAX_TIMEOUT_SECONDS = 300

internal fun parseTimeoutSeconds(text: String): Int? =
    text.trim().toIntOrNull()?.takeIf { it in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS }

internal class NetworkSettings(context: Context) {
    private val prefs = context.getSharedPreferences("network", Context.MODE_PRIVATE)

    fun read(): Int =
        prefs.getInt("timeout_seconds", DEFAULT_TIMEOUT_SECONDS).coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    fun save(seconds: Int) {
        require(seconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS)
        prefs.edit { putInt("timeout_seconds", seconds) }
    }
}
