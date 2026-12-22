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
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    val NOTIFY_CHARS = setOf(
        HR_MEASUREMENT, CSC_MEASUREMENT, POWER_MEASUREMENT,
        RSC_MEASUREMENT, TEMP_ENV_CHAR, TEMP_HEALTH_CHAR
    )
}

internal object BlePacketParser {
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
}

internal data class ScannedBleDevice(
    val address: String,
    val name: String,
    val rssi: Int,
    val matchesRole: Boolean,
    val servicesLabel: String = ""
)

internal data class BleConnectionInfo(
    val connectedRoles: Set<SensorRole> = emptySet(),
    val heartRate: Int? = null,
    val cadence: Int? = null,
    val power: Int? = null,
    val temperatureC: Int? = null,
    val bikeSpeedMps: Double? = null,
    val runSpeedMps: Double? = null
)

/**
 * The sensor links shared by the map preview and the recording. The recording takes them over while the
 * preview still holds them, so Start does not drop and reopen a connection.
 */
internal object SensorLinks {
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

internal class BleSensorManager(private val context: Context) {
    private val store = SensorStore(context)
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager?.adapter

    // Under lock: callbacks come on Binder threads.
    private val gatts = HashMap<SensorRole, BluetoothGatt>()
    private val reconnectRunnables = HashMap<SensorRole, Runnable>()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var keepConnected = false
    private val _info = MutableStateFlow(BleConnectionInfo())
    val info: StateFlow<BleConnectionInfo> = _info.asStateFlow()

    private val lock = Any()
    private var hrValue: Pair<Int, Long>? = null
    private var cadValue: Pair<Int, Long>? = null
    private var pwrValue: Pair<Int, Long>? = null
    private var tempValue: Pair<Int, Long>? = null
    private var bikeSpeedValue: Pair<Double, Long>? = null
    private var runSpeedValue: Pair<Double, Long>? = null
    private var pendingBikeDistanceDelta = 0.0

    private var prevWheelRevs: Long? = null
    private var prevWheelTime: Int? = null
    private var prevCrankRevs: Int? = null
    private var prevCrankTime: Int? = null

    private var scanCallback: ScanCallback? = null

    @Volatile
    var diagnosticListener: ((BleDiagnosticEvent) -> Unit)? = null

    fun refreshFreshness() {
        val now = System.currentTimeMillis()
        val staleEvent = synchronized(lock) {
            pruneStaleLocked(now)
        }
        staleEvent?.let { diagnosticListener?.invoke(it) }
    }

    private fun pruneStaleLocked(now: Long): BleDiagnosticEvent.Stale? {
        fun <T> fresh(pair: Pair<T, Long>?): Pair<T, Long>? = pair?.takeIf { now - it.second <= 5_000L }
        val expired = mutableListOf<String>()
        val nextHr = fresh(hrValue).also { if (hrValue != null && it == null) expired.add("hr") }
        val nextCad = fresh(cadValue).also { if (cadValue != null && it == null) expired.add("cad") }
        val nextPwr = fresh(pwrValue).also { if (pwrValue != null && it == null) expired.add("pwr") }
        val nextTemp = fresh(tempValue).also { if (tempValue != null && it == null) expired.add("temp") }
        val nextBikeSpd = fresh(bikeSpeedValue).also { if (bikeSpeedValue != null && it == null) expired.add("bikeSpeed") }
        val nextRunSpd = fresh(runSpeedValue).also { if (runSpeedValue != null && it == null) expired.add("runSpeed") }
        hrValue = nextHr
        cadValue = nextCad
        pwrValue = nextPwr
        tempValue = nextTemp
        bikeSpeedValue = nextBikeSpd
        runSpeedValue = nextRunSpd
        val cur = _info.value
        val next = cur.copy(
            heartRate = hrValue?.first,
            cadence = cadValue?.first,
            power = pwrValue?.first,
            temperatureC = tempValue?.first,
            bikeSpeedMps = bikeSpeedValue?.first,
            runSpeedMps = runSpeedValue?.first
        )
        if (next != cur) _info.value = next
        return if (expired.isNotEmpty()) BleDiagnosticEvent.Stale(now, expired) else null
    }

    fun snapshotAndConsumeBikeDistance(): SensorSnapshot {
        val now = System.currentTimeMillis()
        var staleEvent: BleDiagnosticEvent.Stale? = null
        val snap = synchronized(lock) {
            staleEvent = pruneStaleLocked(now)
            val delta = pendingBikeDistanceDelta
            pendingBikeDistanceDelta = 0.0
            SensorSnapshot(
                heartRate = hrValue?.first,
                cadence = cadValue?.first,
                power = pwrValue?.first,
                temperatureC = tempValue?.first,
                bikeSpeedMps = bikeSpeedValue?.first,
                bikeDistanceDeltaM = delta.takeIf { it > 0.0 },
                runSpeedMps = runSpeedValue?.first
            )
        }
        staleEvent?.let { diagnosticListener?.invoke(it) }
        return snap
    }

    /** Connects the saved sensors. Links that are already open or opening stay as they are. */
    @SuppressLint("MissingPermission")
    fun connectConfigured() {
        val bt = adapter ?: return
        if (!bt.isEnabled) return
        keepConnected = true
        val wanted = store.all()
        val dropped = synchronized(lock) {
            gatts.filter { (role, gatt) -> wanted.none { it.role == role && it.address == gatt.device.address } }
                .onEach { (role, _) ->
                    gatts.remove(role)
                    forgetLocked(role)
                }
        }
        dropped.values.forEach(::closeGatt)
        for (saved in wanted) {
            if (synchronized(lock) { saved.role in gatts }) continue
            val device = runCatching { bt.getRemoteDevice(saved.address) }.getOrNull() ?: continue
            connectDevice(saved.role, device)
        }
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
                    if (!bt.isEnabled) return@Runnable
                    val saved = store.get(role) ?: return@Runnable
                    if (saved.address != address) return@Runnable
                    val device = runCatching { bt.getRemoteDevice(address) }.getOrNull() ?: return@Runnable
                    connectDevice(role, device)
                }
                reconnectRunnables[role] = runnable
                mainHandler.postDelayed(runnable, 2_500L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectDevice(role: SensorRole, device: BluetoothDevice) {
        synchronized(reconnectRunnables) {
            reconnectRunnables.remove(role)?.let { mainHandler.removeCallbacks(it) }
        }
        synchronized(lock) { gatts.remove(role) }?.let(::closeGatt)
        val pendingDescriptors = ArrayDeque<BluetoothGattCharacteristic>()
        val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val now = System.currentTimeMillis()
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    synchronized(lock) {
                        _info.value = _info.value.copy(connectedRoles = _info.value.connectedRoles + role)
                    }
                    diagnosticListener?.invoke(BleDiagnosticEvent.Connection(now, role, "CONNECTED", status))
                    gatt.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val replaced = synchronized(lock) {
                        val current = gatts[role]
                        if (current != null && current !== gatt) return@synchronized true
                        gatts.remove(role)
                        forgetLocked(role)
                        false
                    }
                    if (replaced) {
                        runCatching { gatt.close() }
                        return
                    }
                    diagnosticListener?.invoke(BleDiagnosticEvent.Connection(now, role, "DISCONNECTED", status))
                    runCatching { gatt.close() }
                    if (keepConnected) {
                        scheduleReconnect(role, device.address)
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val now = System.currentTimeMillis()
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    diagnosticListener?.invoke(BleDiagnosticEvent.Connection(now, role, "SERVICES_FAILED", status))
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
                diagnosticListener?.invoke(
                    BleDiagnosticEvent.Connection(now, role, "SERVICES", status, foundChars.joinToString(","))
                )
                enableNextNotification(gatt)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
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

    private fun forgetLocked(role: SensorRole) {
        when (role) {
            SensorRole.HEART_RATE -> hrValue = null
            SensorRole.TEMPERATURE -> tempValue = null
            SensorRole.BIKE_SPEED -> bikeSpeedValue = null
            SensorRole.STRYD -> {
                runSpeedValue = null
                pwrValue = null
                cadValue = null
            }
            SensorRole.BIKE_POWER_CADENCE -> {
                pwrValue = null
                cadValue = null
            }
        }
        _info.value = _info.value.copy(
            connectedRoles = _info.value.connectedRoles - role,
            heartRate = hrValue?.first,
            cadence = cadValue?.first,
            power = pwrValue?.first,
            temperatureC = tempValue?.first,
            bikeSpeedMps = bikeSpeedValue?.first,
            runSpeedMps = runSpeedValue?.first
        )
    }

    private fun handleCharacteristic(role: SensorRole, uuid: UUID, data: ByteArray) {
        val now = System.currentTimeMillis()
        val parsed = LinkedHashMap<String, Any?>()
        synchronized(lock) {
            when (uuid) {
                BleUuids.HR_MEASUREMENT -> {
                    val hr = BlePacketParser.parseHeartRate(data)
                    parsed["hr"] = hr
                    hr?.let {
                        hrValue = it to now
                        _info.value = _info.value.copy(heartRate = it)
                    }
                }
                BleUuids.CSC_MEASUREMENT -> {
                    val csc = BlePacketParser.parseCsc(data)
                    if (csc != null) {
                        csc.wheelRevs?.let { parsed["wheelRevs"] = it }
                        csc.wheelEventTime1024?.let { parsed["wheelTime1024"] = it }
                        csc.crankRevs?.let { parsed["crankRevs"] = it }
                        csc.crankEventTime1024?.let { parsed["crankTime1024"] = it }
                        if (csc.wheelRevs != null && csc.wheelEventTime1024 != null) {
                            val prevR = prevWheelRevs
                            val prevT = prevWheelTime
                            if (prevR != null && prevT != null) {
                                val dRevs = (csc.wheelRevs - prevR).coerceAtLeast(0L)
                                val dTimeTicks = (csc.wheelEventTime1024 - prevT) and 0xFFFF
                                parsed["dWheelRevs"] = dRevs
                                parsed["dWheelTicks"] = dTimeTicks
                                if (dTimeTicks > 0 && dRevs in 1..200) {
                                    val distM = dRevs * (store.wheelCircumferenceMm() / 1000.0)
                                    val spd = distM / (dTimeTicks / 1024.0)
                                    bikeSpeedValue = spd to now
                                    pendingBikeDistanceDelta += distM
                                    _info.value = _info.value.copy(bikeSpeedMps = spd)
                                    parsed["bikeSpeedMps"] = spd
                                    parsed["bikeDistDeltaM"] = distM
                                } else if (dRevs == 0L) {
                                    bikeSpeedValue = 0.0 to now
                                    _info.value = _info.value.copy(bikeSpeedMps = 0.0)
                                    parsed["bikeSpeedMps"] = 0.0
                                }
                            }
                            prevWheelRevs = csc.wheelRevs
                            prevWheelTime = csc.wheelEventTime1024
                        }
                        if (csc.crankRevs != null && csc.crankEventTime1024 != null) {
                            updateCrankCadence(csc.crankRevs, csc.crankEventTime1024, now)?.let {
                                parsed["cadence"] = it
                            }
                        }
                    }
                }
                BleUuids.POWER_MEASUREMENT -> {
                    val pwr = BlePacketParser.parseCyclingPower(data)
                    if (pwr != null) {
                        parsed["watts"] = pwr.watts
                        pwr.crankRevs?.let { parsed["crankRevs"] = it }
                        pwr.crankEventTime1024?.let { parsed["crankTime1024"] = it }
                        pwrValue = pwr.watts to now
                        _info.value = _info.value.copy(power = pwr.watts)
                        if (pwr.crankRevs != null && pwr.crankEventTime1024 != null) {
                            updateCrankCadence(pwr.crankRevs, pwr.crankEventTime1024, now)?.let {
                                parsed["cadence"] = it
                            }
                        }
                    }
                }
                BleUuids.RSC_MEASUREMENT -> {
                    val rsc = BlePacketParser.parseRsc(data)
                    if (rsc != null) {
                        parsed["runSpeedMps"] = rsc.speedMps
                        parsed["cadence"] = rsc.cadenceSpm
                        runSpeedValue = rsc.speedMps to now
                        cadValue = rsc.cadenceSpm to now
                        _info.value = _info.value.copy(runSpeedMps = rsc.speedMps, cadence = rsc.cadenceSpm)
                    }
                }
                BleUuids.TEMP_ENV_CHAR -> {
                    val t = BlePacketParser.parseEnvTemperatureC(data)
                    parsed["tempC"] = t
                    t?.let {
                        tempValue = it to now
                        _info.value = _info.value.copy(temperatureC = it)
                    }
                }
                BleUuids.TEMP_HEALTH_CHAR -> {
                    val t = BlePacketParser.parseHealthTemperatureC(data)
                    parsed["tempC"] = t
                    t?.let {
                        tempValue = it to now
                        _info.value = _info.value.copy(temperatureC = it)
                    }
                }
            }
        }
        diagnosticListener?.let { cb ->
            val shortUuid = uuid.toString().substring(4, 8)
            val hex = data.joinToString("") { "%02x".format(it) }
            cb(BleDiagnosticEvent.Packet(now, role, shortUuid, hex, parsed))
        }
    }

    private fun updateCrankCadence(crankRevs: Int, crankTime1024: Int, now: Long): Int? {
        val prevR = prevCrankRevs
        val prevT = prevCrankTime
        var computed: Int? = null
        if (prevR != null && prevT != null) {
            val dRevs = (crankRevs - prevR) and 0xFFFF
            val dTime = (crankTime1024 - prevT) and 0xFFFF
            if (dTime > 0 && dRevs in 1..60) {
                val rpm = ((dRevs / (dTime / 1024.0)) * 60.0).roundToInt().coerceIn(0, 254)
                cadValue = rpm to now
                _info.value = _info.value.copy(cadence = rpm)
                computed = rpm
            } else if (dRevs == 0) {
                cadValue = 0 to now
                _info.value = _info.value.copy(cadence = 0)
                computed = 0
            }
        }
        prevCrankRevs = crankRevs
        prevCrankTime = crankTime1024
        return computed
    }

    @SuppressLint("MissingPermission")
    fun disconnectAll() {
        keepConnected = false
        mainHandler.removeCallbacksAndMessages(null)
        synchronized(reconnectRunnables) {
            reconnectRunnables.clear()
        }
        val open = synchronized(lock) { gatts.values.toList().also { gatts.clear() } }
        open.forEach(::closeGatt)
        synchronized(lock) {
            hrValue = null
            cadValue = null
            pwrValue = null
            tempValue = null
            bikeSpeedValue = null
            runSpeedValue = null
            pendingBikeDistanceDelta = 0.0
            prevWheelRevs = null
            prevWheelTime = null
            prevCrankRevs = null
            prevCrankTime = null
            _info.value = BleConnectionInfo()
        }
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
                val name = recordName ?: cachedName ?: "Без имени"
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid }.orEmpty()
                val matches = targetUuid in uuids ||
                    (role == SensorRole.STRYD && BleUuids.POWER_SERVICE in uuids) ||
                    (role == SensorRole.BIKE_POWER_CADENCE && BleUuids.CSC_SERVICE in uuids) ||
                    (role == SensorRole.TEMPERATURE && BleUuids.HEALTH_THERM_SERVICE in uuids)
                val serviceNames = uuids.mapNotNull { uuid ->
                    when (uuid) {
                        BleUuids.HR_SERVICE -> "Пульс"
                        BleUuids.CSC_SERVICE -> "Скорость/каденс"
                        BleUuids.POWER_SERVICE -> "Мощность"
                        BleUuids.RSC_SERVICE -> "Бег (RSC)"
                        BleUuids.ENV_SERVICE, BleUuids.HEALTH_THERM_SERVICE -> "Температура"
                        else -> null
                    }
                }.distinct().joinToString(", ")
                val item = ScannedBleDevice(addr, name, result.rssi, matches, serviceNames)
                val prev = seen[addr]
                if (prev == null || item.matchesRole != prev.matchesRole ||
                    (prev.name == "Без имени" && item.name != "Без имени")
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
