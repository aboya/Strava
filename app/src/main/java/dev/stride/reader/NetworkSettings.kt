package dev.stride.reader

import android.content.Context
import androidx.core.content.edit

internal const val DEFAULT_TIMEOUT_SECONDS = 30
internal const val MIN_TIMEOUT_SECONDS = 5
internal const val MAX_TIMEOUT_SECONDS = 300

internal data class NetworkConfig(
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val vpnEnabled: Boolean = false
)

internal fun parseTimeoutSeconds(text: String): Int? =
    text.trim().toIntOrNull()?.takeIf { it in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS }

internal class NetworkSettings(context: Context) {
    private val prefs = context.getSharedPreferences("network", Context.MODE_PRIVATE)

    fun read(): Int =
        prefs.getInt("timeout_seconds", DEFAULT_TIMEOUT_SECONDS).coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    fun readConfig(): NetworkConfig = NetworkConfig(
        timeoutSeconds = read(),
        vpnEnabled = prefs.getBoolean("vpn_enabled", false)
    )

    fun save(seconds: Int) {
        require(seconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS)
        prefs.edit { putInt("timeout_seconds", seconds) }
    }

    fun saveConfig(config: NetworkConfig) {
        require(config.timeoutSeconds in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS)
        prefs.edit {
            putInt("timeout_seconds", config.timeoutSeconds)
            putBoolean("vpn_enabled", config.vpnEnabled)
            remove("vpn_source")
        }
    }
}
