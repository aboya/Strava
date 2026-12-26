package dev.stride.reader.record

import android.content.Context
import androidx.annotation.StringRes
import dev.stride.reader.localized

const val DEFAULT_GPS_POLL_SECONDS = 1
const val MIN_GPS_POLL_SECONDS = 1
const val MAX_GPS_POLL_SECONDS = 60

fun parseGpsPollSeconds(raw: String): Int? =
    raw.trim().toIntOrNull()?.takeIf { it in MIN_GPS_POLL_SECONDS..MAX_GPS_POLL_SECONDS }

enum class SensorRole(@StringRes private val labelText: Int, val primaryServiceUuid: String) {
    HEART_RATE(R.string.recording_role_heart, "0000180d-0000-1000-8000-00805f9b34fb"),
    BIKE_SPEED(R.string.recording_role_bike_speed, "00001816-0000-1000-8000-00805f9b34fb"),
    BIKE_POWER_CADENCE(R.string.recording_role_bike_power, "00001818-0000-1000-8000-00805f9b34fb"),
    STRYD(R.string.recording_role_stryd, "00001814-0000-1000-8000-00805f9b34fb"),
    TEMPERATURE(R.string.recording_role_temperature, "0000181a-0000-1000-8000-00805f9b34fb");

    val label get() = localized(labelText)
}

data class SavedSensor(
    val role: SensorRole,
    val address: String,
    val name: String,
    /** Whether the address is a random one, as the scan saw it; null when it did not say. */
    val randomAddress: Boolean? = null
)

/**
 * The type of address to connect with. Android forgets it when Bluetooth restarts, takes the address for a
 * public one, and then a sensor with a random address is not found until the next scan. The two upper bits of a
 * static random address are ones. A public address may look the same, so without the word of a scan every third
 * attempt in a row tries the other type.
 */
fun connectsAsRandom(sensor: SavedSensor, failures: Int): Boolean {
    sensor.randomAddress?.let { return it }
    val looksRandom = (sensor.address.take(2).toIntOrNull(16) ?: 0) shr 6 == 3
    return if (failures % 3 == 2) !looksRandom else looksRandom
}

class SensorStore(context: Context) {
    private val prefs = context.getSharedPreferences("ble_sensors", Context.MODE_PRIVATE)

    fun get(role: SensorRole): SavedSensor? {
        val addr = prefs.getString("addr_${role.name}", null) ?: return null
        val name = prefs.getString("name_${role.name}", null) ?: addr
        val random = "random_${role.name}".takeIf(prefs::contains)?.let { prefs.getBoolean(it, false) }
        return SavedSensor(role, addr, name, random)
    }

    fun all(): List<SavedSensor> = SensorRole.entries.mapNotNull(::get)

    fun save(role: SensorRole, address: String, name: String, randomAddress: Boolean?) {
        prefs.edit()
            .apply { if (randomAddress == null) remove("random_${role.name}") else putBoolean("random_${role.name}", randomAddress) }
            .putString("addr_${role.name}", address)
            .putString("name_${role.name}", name.ifBlank { address })
            .apply()
    }

    fun remove(role: SensorRole) {
        prefs.edit()
            .remove("addr_${role.name}")
            .remove("name_${role.name}")
            .remove("random_${role.name}")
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

    /** Keeps the GNSS chip listening all the time while a track is recorded, see [LocationSources]. */
    fun fullTracking(): Boolean = prefs.getBoolean("gnss_full_tracking", true)

    fun setFullTracking(on: Boolean) {
        prefs.edit().putBoolean("gnss_full_tracking", on).apply()
    }

    fun gpsPollIntervalMs(): Long = gpsPollSeconds() * 1_000L
}
