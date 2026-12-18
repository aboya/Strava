package dev.stride.reader

import android.content.Context
import androidx.core.content.edit

internal const val DEFAULT_TIMEOUT_SECONDS = 30
internal const val MIN_TIMEOUT_SECONDS = 5
internal const val MAX_TIMEOUT_SECONDS = 300

internal enum class VpnSourceOption(val id: String, val label: String) {
    IGARECK_BLACK("igareck_black", "VLESS · igareck (чёрные списки)"),
    IGARECK_WHITE("igareck_white", "VLESS · igareck (белые списки)"),
    VLESS_FASTNODES_RU("vless_fastnodes_ru", "VLESS · FastNodes RU"),
    HY2_FASTNODES_RU("hy2_fastnodes_ru", "Hysteria 2 · FastNodes RU"),
    VLESS_ALL_GITHUB("vless_all", "VLESS · все списки GitHub");

    companion object {
        val DEFAULT = IGARECK_BLACK
        fun fromId(id: String?): VpnSourceOption = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

internal data class NetworkConfig(
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val vpnEnabled: Boolean = false,
    val vpnSource: VpnSourceOption = VpnSourceOption.DEFAULT
)

internal fun parseTimeoutSeconds(text: String): Int? =
    text.trim().toIntOrNull()?.takeIf { it in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS }

internal class NetworkSettings(context: Context) {
    private val prefs = context.getSharedPreferences("network", Context.MODE_PRIVATE)

    fun read(): Int =
        prefs.getInt("timeout_seconds", DEFAULT_TIMEOUT_SECONDS).coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    fun readConfig(): NetworkConfig = NetworkConfig(
        timeoutSeconds = read(),
        vpnEnabled = prefs.getBoolean("vpn_enabled", false),
        vpnSource = VpnSourceOption.fromId(prefs.getString("vpn_source", null))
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
            putString("vpn_source", config.vpnSource.id)
        }
    }
}
