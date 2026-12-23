package dev.stride.reader.record

import android.Manifest
import android.os.Build

/** What to ask the user for before a recording. With [gps] there is nothing to record without precise location. */
fun missingPermissions(sdk: Int, hasSensors: Boolean, gps: Boolean = true, granted: (String) -> Boolean): List<String> = buildList {
    if (gps && !granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    fun need(permission: String) { if (!granted(permission)) add(permission) }
    if (sdk >= Build.VERSION_CODES.TIRAMISU) need(Manifest.permission.POST_NOTIFICATIONS)
    if (sdk >= Build.VERSION_CODES.S && hasSensors) need(Manifest.permission.BLUETOOTH_CONNECT)
    if (sdk < Build.VERSION_CODES.Q) need(Manifest.permission.WRITE_EXTERNAL_STORAGE)
}
