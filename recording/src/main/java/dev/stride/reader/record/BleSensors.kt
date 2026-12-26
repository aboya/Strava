package dev.stride.reader.record

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.stride.reader.localized
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

internal object BleUuids {
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    val HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
    val HR_MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
    val CSC_SERVICE: UUID = UUID.fromString("00001816-0000-1000-8000-00805f9b34fb")
    val CSC_MEASUREMENT: UUID = UUID.fromString("00002a5b-0000-1000-8000-00805f9b34fb")
    val POWER_SERVICE: UUID = UUID.fromString("00001818-0000-1000-8000-00805f9b34fb")
    val POWER_MEASUREMENT: UUID = UUID.fromString("00002a63-0000-1000-8000-00805f9b34fb")
    val RSC_SERVICE: UUID = UUID.fromString("00001814-0000-1000-8000-00805f9b34fb")
    val RSC_MEASUREMENT: UUID = UUID.fromString("00002a53-0000-1000-8000-00805f9b34fb")
    val ENV_SERVICE: UUID = UUID.fromString("0000181a-0000-1000-8000-00805f9b34fb")
    val TEMP_ENV_CHAR: UUID = UUID.fromString("00002a6e-0000-1000-8000-00805f9b34fb")
    val HEALTH_THERM_SERVICE: UUID = UUID.fromString("00001809-0000-1000-8000-00805f9b34fb")
    val TEMP_HEALTH_CHAR: UUID = UUID.fromString("00002a1c-0000-1000-8000-00805f9b34fb")
    /** The own channel of Stryd, see docs/stryd.md. Only listened to: the pod gets no commands from here. */
    val STRYD_METRICS: UUID = UUID.fromString("7e78aa19-72cd-d3b8-a81f-5b7e589bea0f")

    val NOTIFY_CHARS = setOf(
        HR_MEASUREMENT, CSC_MEASUREMENT, POWER_MEASUREMENT,
        RSC_MEASUREMENT, TEMP_ENV_CHAR, TEMP_HEALTH_CHAR
    )
}

object BlePacketParser {
    data class CscParsed(
        val wheelRevs: Long?,
        val wheelEventTime1024: Int?,
        val crankRevs: Int?,
        val crankEventTime1024: Int?
    )

    data class PowerParsed(
        val watts: Int,
        val crankRevs: Int?,
        val crankEventTime1024: Int?
    )

    data class RscParsed(
        val speedMps: Double,
        val cadenceSpm: Int
    )

    private fun u16(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun s16(b: ByteArray, i: Int): Int {
        val v = u16(b, i)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun u32(b: ByteArray, i: Int): Long =
        (b[i].toLong() and 0xFF) or
            ((b[i + 1].toLong() and 0xFF) shl 8) or
            ((b[i + 2].toLong() and 0xFF) shl 16) or
            ((b[i + 3].toLong() and 0xFF) shl 24)

    fun parseHeartRate(data: ByteArray): Int? {
        if (data.size < 2) return null
        val flags = data[0].toInt() and 0xFF
        val hr = if ((flags and 0x01) == 0) {
            data[1].toInt() and 0xFF
        } else if (data.size >= 3) {
            u16(data, 1)
        } else null
        return hr?.takeIf { it in 1..250 }
    }

    fun parseCsc(data: ByteArray): CscParsed? {
        if (data.isEmpty()) return null
        val flags = data[0].toInt() and 0xFF
        var idx = 1
        var wheelRevs: Long? = null
        var wheelTime: Int? = null
        var crankRevs: Int? = null
        var crankTime: Int? = null
        if ((flags and 0x01) != 0) {
            if (idx + 6 > data.size) return null
            wheelRevs = u32(data, idx)
            wheelTime = u16(data, idx + 4)
            idx += 6
        }
        if ((flags and 0x02) != 0) {
            if (idx + 4 > data.size) return null
            crankRevs = u16(data, idx)
            crankTime = u16(data, idx + 2)
        }
        return CscParsed(wheelRevs, wheelTime, crankRevs, crankTime)
    }

    fun parseCyclingPower(data: ByteArray): PowerParsed? {
        if (data.size < 4) return null
        val flags = u16(data, 0)
        val watts = s16(data, 2).coerceAtLeast(0)
        var idx = 4
        if ((flags and 0x0001) != 0) idx += 1 // pedal power balance
        if ((flags and 0x0004) != 0) idx += 2 // accumulated torque
        if ((flags and 0x0010) != 0) idx += 6 // wheel revolution data
        var crankRevs: Int? = null
        var crankTime: Int? = null
        if ((flags and 0x0020) != 0 && idx + 4 <= data.size) {
            crankRevs = u16(data, idx)
            crankTime = u16(data, idx + 2)
        }
        return PowerParsed(watts, crankRevs, crankTime)
    }

    fun parseRsc(data: ByteArray): RscParsed? {
        if (data.size < 4) return null
        val speedRaw = u16(data, 1)
        val cadence = data[3].toInt() and 0xFF
        return RscParsed(speedRaw / 256.0, cadence)
    }

    fun parseEnvTemperatureC(data: ByteArray): Int? {
        if (data.size < 2) return null
        return (s16(data, 0) / 100.0).roundToInt()
    }

    fun parseHealthTemperatureC(data: ByteArray): Int? {
        if (data.size < 5) return null
        val raw = u32(data, 1)
        var mantissa = (raw and 0x00FFFFFFL).toInt()
        if ((mantissa and 0x00800000) != 0) mantissa = mantissa or -0x01000000
        val exp = (raw shr 24).toByte().toInt()
        return (mantissa * 10.0.pow(exp)).roundToInt()
    }

    /** The running metrics of a Stryd pod. Of any other packet only the header is known. */
    fun parseStryd(data: ByteArray): Map<String, Any?> {
        if (data.isEmpty()) return emptyMap()
        val header = data[0].toInt() and 0xFF
        if (header != STRYD_METRICS_HEADER || data.size < STRYD_METRICS_SIZE) return mapOf("header" to header)
        return linkedMapOf(
            "header" to header,
            "impact" to data[1].toInt(),
            "humidity" to u16(data, 2) / 2.0,
            "groundTimeMs" to u16(data, 4),
            "oscillation" to u16(data, 6) / 10.0,
            "verticalWatts" to u16(data, 8),
            "stiffness" to (data[10].toInt() and 0xFF) / 8.0,
            "elevation" to u32(data, 12).toInt() / 100.0,
            "tempC" to s16(data, 16) / 100.0,
            "airWatts" to u16(data, 18)
        )
    }

    /** Of [parseStryd], what goes to the FIT file; null for another packet. */
    fun strydMetrics(parsed: Map<String, Any?>): StrydMetrics? {
        val humidity = parsed["humidity"] as? Double ?: return null
        val climate = humidity != 0.0
        return StrydMetrics(
            groundTimeMs = parsed["groundTimeMs"] as? Int,
            oscillationCm = parsed["oscillation"] as? Double,
            formWatts = parsed["verticalWatts"] as? Int,
            stiffness = parsed["stiffness"] as? Double,
            airWatts = parsed["airWatts"] as? Int,
            // The watch drops the half percent too.
            humidity = humidity.toInt().takeIf { climate },
            temperatureC = (parsed["tempC"] as? Double)?.roundToInt().takeIf { climate },
            impact = (parsed["impact"] as? Int)?.coerceAtLeast(0)
        )
    }

    private const val STRYD_METRICS_HEADER = 50
    private const val STRYD_METRICS_SIZE = 20
}

data class ScannedBleDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val matchesRole: Boolean,
    val servicesLabel: String = "",
    val randomAddress: Boolean? = null
)

/**
 * The sensor links shared by the map preview and the recording. The recording takes them over while the
 * preview still holds them, so Start does not drop and reopen a connection.
 */
object SensorLinks {
    private val holders = HashSet<Any>()
    private var manager: BleSensorManager? = null

    @Synchronized
    fun manager(context: Context): BleSensorManager =
        manager ?: BleSensorManager(context.applicationContext).also { manager = it }

    @Synchronized
    fun hold(context: Context, holder: Any) {
        holders.add(holder)
        manager(context).connectConfigured()
    }

    @Synchronized
    fun release(holder: Any) {
        if (holders.remove(holder) && holders.isEmpty()) manager?.disconnectAll()
    }
}

class BleSensorManager(private val context: Context) {
    private val store = SensorStore(context)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter

    // Under lock: callbacks come on Binder threads.
    private val gatts = HashMap<SensorRole, BluetoothGatt>()
    private val reconnectRunnables = HashMap<SensorRole, Runnable>()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var keepConnected = false
    private val readings = SensorReadings(store::wheelCircumferenceMm)
    val info: StateFlow<BleConnectionInfo> = readings.info

    private val lock = Any()
    private var scanCallback: ScanCallback? = null

    @Volatile
    var diagnosticListener: ((BleDiagnosticEvent) -> Unit)? = null

    // Attempts in a row that ended without a connection.
    private val failures = HashMap<SensorRole, Int>()

    // How the open links came up. The preview opens them before a recording has a log to write to.
    private val linkEvents = HashMap<SensorRole, List<BleDiagnosticEvent.Connection>>()

    fun openLinks(): List<BleDiagnosticEvent.Connection> = synchronized(lock) { linkEvents.values.flatten() }

    private fun linkEvent(role: SensorRole, state: String, status: Int, detail: String? = null) {
        val event = BleDiagnosticEvent.Connection(System.currentTimeMillis(), role, state, status, detail)
        synchronized(lock) {
            linkEvents[role] = if (state == "CONNECTED") listOf(event) else linkEvents[role].orEmpty() + event
        }
        diagnosticListener?.invoke(event)
    }

    fun refreshFreshness() {
        val expired = readings.expire()
        if (expired.isNotEmpty()) diagnosticListener?.invoke(BleDiagnosticEvent.Stale(System.currentTimeMillis(), expired))
    }

    /** What the wheel did until now is not part of the recording. */
    fun restartWheel() = readings.restart()

    fun snapshotAndConsumeBikeDistance(): SensorSnapshot {
        refreshFreshness()
        return readings.take()
    }

    // Links die with the adapter, and Android does not tell their callbacks.
    private val adapterWatch = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> dropLinks()
                BluetoothAdapter.STATE_ON -> if (keepConnected) connectConfigured()
            }
        }
    }
    private var watching = false

    private fun watchAdapter() = synchronized(lock) {
        if (watching) return@synchronized
        watching = true
        context.registerReceiver(adapterWatch, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    private fun dropLinks() {
        val dead = synchronized(lock) {
            HashMap(gatts).also {
                gatts.clear()
                linkEvents.clear()
                it.keys.forEach(readings::disconnected)
            }
        }
        for ((role, gatt) in dead) {
            diagnosticListener?.invoke(BleDiagnosticEvent.Connection(System.currentTimeMillis(), role, "DISCONNECTED", 0, "bluetooth_off"))
            closeGatt(gatt)
        }
    }

    /** Connects the saved sensors. Links that are already open or opening stay as they are. */
    @SuppressLint("MissingPermission")
    fun connectConfigured() {
        val bt = adapter ?: return
        keepConnected = true
        val wanted = store.all()
        watchAdapter()
        if (!bt.isEnabled) return
        val dropped = synchronized(lock) {
            gatts.filter { (role, gatt) -> wanted.none { it.role == role && it.address == gatt.device.address } }
                .onEach { (role, _) ->
                    gatts.remove(role)
                    linkEvents.remove(role)
                    readings.disconnected(role)
                }
        }
        dropped.values.forEach(::closeGatt)
        for (saved in wanted) {
            if (synchronized(lock) { saved.role in gatts }) continue
            val (device, type) = deviceOf(bt, saved) ?: continue
            connectDevice(saved.role, device, type)
        }
    }

    private fun deviceOf(bt: BluetoothAdapter, saved: SavedSensor): Pair<BluetoothDevice, String>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return runCatching { bt.getRemoteDevice(saved.address) }.getOrNull()?.let { it to "unknown" }
        }
        val random = connectsAsRandom(saved, synchronized(lock) { failures[saved.role] ?: 0 })
        val type = if (random) BluetoothDevice.ADDRESS_TYPE_RANDOM else BluetoothDevice.ADDRESS_TYPE_PUBLIC
        return runCatching { bt.getRemoteLeDevice(saved.address, type) }.getOrNull()?.let { it to if (random) "random" else "public" }
    }

    @SuppressLint("MissingPermission")
    private fun scheduleReconnect(role: SensorRole, address: String) {
        mainHandler.post {
            synchronized(reconnectRunnables) {
                reconnectRunnables.remove(role)?.let { mainHandler.removeCallbacks(it) }
                if (!keepConnected) return@post
                val runnable = Runnable {
                    synchronized(reconnectRunnables) { reconnectRunnables.remove(role) }
                    if (!keepConnected) return@Runnable
                    val bt = adapter ?: return@Runnable
                    val saved = store.get(role) ?: return@Runnable
                    if (saved.address != address) return@Runnable
                    // Switched on again, it connects from [adapterWatch].
                    if (!bt.isEnabled) return@Runnable
                    val (device, type) = deviceOf(bt, saved) ?: return@Runnable
                    connectDevice(role, device, type)
                }
                reconnectRunnables[role] = runnable
                mainHandler.postDelayed(runnable, 2_500L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(role: SensorRole, device: BluetoothDevice, addressType: String) {
        synchronized(reconnectRunnables) {
            reconnectRunnables.remove(role)?.let { mainHandler.removeCallbacks(it) }
        }
        synchronized(lock) { gatts.remove(role) }?.let(::closeGatt)
        val pendingDescriptors = ArrayDeque<BluetoothGattCharacteristic>()
        val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val now = System.currentTimeMillis()
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    readings.connected(role)
                    synchronized(lock) { failures.remove(role) }
                    linkEvent(role, "CONNECTED", status, addressType)
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val replaced = synchronized(lock) {
                        val current = gatts[role]
                        if (current != null && current !== gatt) return@synchronized true
                        gatts.remove(role)
                        // No events: the link never came up.
                        if (linkEvents.remove(role) == null) failures[role] = (failures[role] ?: 0) + 1
                        readings.disconnected(role)
                        false
                    }
                    if (replaced) {
                        runCatching { gatt.close() }
                        return
                    }
                    diagnosticListener?.invoke(BleDiagnosticEvent.Connection(now, role, "DISCONNECTED", status, addressType))
                    runCatching { gatt.close() }
                    if (keepConnected) {
                        scheduleReconnect(role, device.address)
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    linkEvent(role, "SERVICES_FAILED", status)
                    return
                }
                pendingDescriptors.clear()
                val foundChars = mutableListOf<String>()
                for (service in gatt.services) {
                    for (ch in service.characteristics) {
                        if (ch.uuid in BleUuids.NOTIFY_CHARS) {
                            pendingDescriptors.add(ch)
                            foundChars.add(ch.uuid.toString().substring(4, 8))
                        }
                    }
                }
                linkEvent(role, "SERVICES", status, foundChars.joinToString(","))
                if (BuildConfig.DEBUG) {
                    val characteristics = gatt.services.flatMap { it.characteristics }
                    linkEvent(role, "CHARACTERISTICS", status, characteristics.joinToString(",") { "${it.uuid}:${it.properties}" })
                }
                // Last, so that a refusal cannot hold back the standard ones.
                gatt.services.flatMap { it.characteristics }.filter { it.uuid == BleUuids.STRYD_METRICS }
                    .forEach(pendingDescriptors::add)
                enableNextNotification(gatt)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                linkEvent(role, "SUBSCRIBED", status, descriptor.characteristic.uuid.toString().substring(4, 8))
                enableNextNotification(gatt)
            }

            private fun enableNextNotification(gatt: BluetoothGatt) {
                while (true) {
                    val ch = pendingDescriptors.removeFirstOrNull() ?: return
                    gatt.setCharacteristicNotification(ch, true)
                    val desc = ch.getDescriptor(BleUuids.CCCD) ?: continue
                    val value = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    } else {
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    }
                    val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(desc, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        desc.value = value
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(desc)
                    }
                    if (started) return
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                handleCharacteristic(role, characteristic.uuid, characteristic.value ?: return)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleCharacteristic(role, characteristic.uuid, value)
            }
        }, BluetoothDevice.TRANSPORT_LE)
        if (gatt != null) synchronized(lock) { gatts[role] = gatt }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt(gatt: BluetoothGatt) {
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
    }

    private fun handleCharacteristic(role: SensorRole, uuid: UUID, data: ByteArray) {
        val parsed = readings.packet(uuid, data)
        diagnosticListener?.let { cb ->
            val shortUuid = uuid.toString().substring(4, 8)
            val hex = data.joinToString("") { "%02x".format(it) }
            cb(BleDiagnosticEvent.Packet(System.currentTimeMillis(), role, shortUuid, hex, parsed))
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnectAll() {
        keepConnected = false
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(reconnectRunnables) {
            reconnectRunnables.clear()
        }
        val open = synchronized(lock) {
            linkEvents.clear()
            failures.clear()
            if (watching) {
                watching = false
                context.unregisterReceiver(adapterWatch)
            }
            gatts.values.toList().also { gatts.clear() }
        }
        open.forEach(::closeGatt)
        readings.clear()
    }

    @SuppressLint("MissingPermission")
    fun startScan(role: SensorRole, onFound: (ScannedBleDevice) -> Unit): Boolean {
        val scanner = adapter?.bluetoothLeScanner ?: return false
        stopScan()
        val targetUuid = UUID.fromString(role.primaryServiceUuid)
        val seen = HashMap<String, ScannedBleDevice>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val recordName = result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                val cachedName = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() }
                val name = recordName ?: cachedName ?: localized(R.string.recording_ble_unnamed)
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                val matches = targetUuid in uuids ||
                    (role == SensorRole.STRYD && BleUuids.POWER_SERVICE in uuids) ||
                    (role == SensorRole.BIKE_POWER_CADENCE && BleUuids.CSC_SERVICE in uuids) ||
                    (role == SensorRole.TEMPERATURE && BleUuids.HEALTH_THERM_SERVICE in uuids)
                val serviceNames = uuids.mapNotNull { uuid ->
                    when (uuid) {
                        BleUuids.HR_SERVICE -> localized(R.string.recording_ble_heart)
                        BleUuids.CSC_SERVICE -> localized(R.string.recording_ble_speed_cadence)
                        BleUuids.POWER_SERVICE -> localized(R.string.recording_ble_power)
                        BleUuids.RSC_SERVICE -> localized(R.string.recording_ble_run)
                        BleUuids.ENV_SERVICE, BleUuids.HEALTH_THERM_SERVICE -> localized(R.string.recording_ble_temperature)
                        else -> null
                    }
                }.distinct().joinToString(", ")
                val random = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) null
                    else when (dev.addressType) {
                        BluetoothDevice.ADDRESS_TYPE_RANDOM -> true
                        BluetoothDevice.ADDRESS_TYPE_PUBLIC -> false
                        else -> null
                    }
                val item = ScannedBleDevice(addr, name, result.rssi, matches, serviceNames, random)
                val prev = seen[addr]
                if (prev == null || item.matchesRole != prev.matchesRole ||
                    (prev.name == localized(R.string.recording_ble_unnamed) && item.name != localized(R.string.recording_ble_unnamed))
                ) {
                    seen[addr] = item
                    onFound(item)
                }
            }
        }
        scanCallback = cb
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return runCatching {
            scanner.startScan(null, settings, cb)
            true
        }.getOrElse { false }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        val cb = scanCallback ?: return
        scanCallback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }
}
