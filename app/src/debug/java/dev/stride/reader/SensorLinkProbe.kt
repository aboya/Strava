package dev.stride.reader

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import dev.stride.reader.record.RecordingPhase
import dev.stride.reader.record.SavedSensor
import dev.stride.reader.record.SensorStore
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.record.connectsAsRandom
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Opens a link to every saved sensor with one type of address, and closes it. Addresses are not returned. */
internal suspend fun sensorLinkProbe(context: Context, type: String?): Map<String, Any?> {
    check(TrackRecorder.state.value.phase == RecordingPhase.IDLE) { "A recording is running" }
    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) { "Android 13 is needed" }
    val sensors = SensorStore(context).all()
    return mapOf("sensors" to sensors.map { saved ->
        val random = when (type) {
            "random" -> true
            "public" -> false
            else -> connectsAsRandom(saved, 0)
        }
        mapOf("role" to saved.role.name, "heldByApp" to (saved.role in TrackRecorder.state.value.connectedSensors),
            "scannedRandom" to saved.randomAddress,
            "attempts" to (0..3).map { if (connectsAsRandom(saved, it)) "random" else "public" },
            "tried" to if (random) "random" else "public") + tryLink(context, saved, random)
    })
}

@SuppressLint("MissingPermission", "NewApi")
private suspend fun tryLink(context: Context, saved: SavedSensor, random: Boolean): Map<String, Any?> {
    val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    val device = adapter.getRemoteLeDevice(saved.address,
        if (random) BluetoothDevice.ADDRESS_TYPE_RANDOM else BluetoothDevice.ADDRESS_TYPE_PUBLIC)
    val answer = CompletableDeferred<Pair<Boolean, Int>>()
    val startedAt = System.currentTimeMillis()
    val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            answer.complete((newState == BluetoothProfile.STATE_CONNECTED) to status)
        }
    }, BluetoothDevice.TRANSPORT_LE)
    val result = withTimeoutOrNull(LINK_MS) { answer.await() }
    gatt?.disconnect()
    gatt?.close()
    return mapOf("connected" to (result?.first == true), "status" to result?.second, "ms" to System.currentTimeMillis() - startedAt)
}

private const val LINK_MS = 10_000L
