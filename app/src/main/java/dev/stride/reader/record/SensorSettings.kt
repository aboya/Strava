package dev.stride.reader.record

import android.content.Context

internal const val DEFAULT_GPS_POLL_SECONDS = 1
internal const val MIN_GPS_POLL_SECONDS = 1
internal const val MAX_GPS_POLL_SECONDS = 60

internal fun parseGpsPollSeconds(raw: String): Int? =
    raw.trim().toIntOrNull()?.takeIf { it in MIN_GPS_POLL_SECONDS..MAX_GPS_POLL_SECONDS }

internal enum class SensorRole(val label: String, val primaryServiceUuid: String) {
    HEART_RATE("Пульсометр", "0000180d-0000-1000-8000-00805f9b34fb"),
    BIKE_SPEED("Датчик скорости (вело)", "00001816-0000-1000-8000-00805f9b34fb"),
    BIKE_POWER_CADENCE("Мощность / каденс (вело)", "00001818-0000-1000-8000-00805f9b34fb"),
    STRYD("Stryd (бег: мощность и скорость)", "00001814-0000-1000-8000-00805f9b34fb"),
    TEMPERATURE("Датчик температуры", "0000181a-0000-1000-8000-00805f9b34fb")
}

internal data class SavedSensor(
    val role: SensorRole,
    val address: String,
    val name: String
)

internal class SensorStore(context: Context) {
    private val prefs = context.getSharedPreferences("ble_sensors", Context.MODE_PRIVATE)

    fun get(role: SensorRole): SavedSensor? {
        val addr = prefs.getString("addr_${role.name}", null) ?: return null
        val name = prefs.getString("name_${role.name}", null) ?: addr
        return SavedSensor(role, addr, name)
    }

    fun all(): List<SavedSensor> = SensorRole.entries.mapNotNull(::get)

    fun save(role: SensorRole, address: String, name: String) {
        prefs.edit()
            .putString("addr_${role.name}", address)
            .putString("name_${role.name}", name.ifBlank { address })
            .apply()
    }

    fun remove(role: SensorRole) {
        prefs.edit()
            .remove("addr_${role.name}")
            .remove("name_${role.name}")
            .apply()
    }

    fun wheelCircumferenceMm(): Int =
        prefs.getInt("wheel_circumference_mm", 2105).coerceIn(500, 3500)

    fun setWheelCircumferenceMm(mm: Int) {
        prefs.edit().putInt("wheel_circumference_mm", mm.coerceIn(500, 3500)).apply()
    }

    fun gpsPollSeconds(): Int =
        prefs.getInt("gps_poll_seconds", DEFAULT_GPS_POLL_SECONDS)
            .coerceIn(MIN_GPS_POLL_SECONDS, MAX_GPS_POLL_SECONDS)

    fun setGpsPollSeconds(seconds: Int) {
        prefs.edit()
            .putInt("gps_poll_seconds", seconds.coerceIn(MIN_GPS_POLL_SECONDS, MAX_GPS_POLL_SECONDS))
            .apply()
    }

    fun gpsPollIntervalMs(): Long = gpsPollSeconds() * 1_000L
}
