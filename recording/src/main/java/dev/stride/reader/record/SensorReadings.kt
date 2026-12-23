package dev.stride.reader.record

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class BleConnectionInfo(
    val connectedRoles: Set<SensorRole> = emptySet(),
    val heartRate: Int? = null,
    val cadence: Int? = null,
    val power: Int? = null,
    val temperatureC: Int? = null,
    val bikeSpeedMps: Double? = null,
    val runSpeedMps: Double? = null
)

/**
 * The latest values of the sensors, from the packets [BleSensorManager] receives. A value lives [FRESH_MS] after
 * its packet. Wheel and crank sensors send running counters, so speed and cadence come from two packets.
 * Packets come on Binder threads.
 */
class SensorReadings(
    private val wheelCircumferenceMm: () -> Int,
    private val now: () -> Long = System::currentTimeMillis
) {
    private class Value<T>(val name: String, vararg val roles: SensorRole) {
        var value: T? = null
            private set
        private var at = 0L

        fun set(next: T, atMs: Long) {
            value = next
            at = atMs
        }

        fun clear() {
            value = null
        }

        fun expire(nowMs: Long): Boolean = (value != null && nowMs - at > FRESH_MS).also { if (it) value = null }
    }

    private val heartRate = Value<Int>("hr", SensorRole.HEART_RATE)
    private val cadence = Value<Int>("cad", SensorRole.STRYD, SensorRole.BIKE_POWER_CADENCE)
    private val power = Value<Int>("pwr", SensorRole.STRYD, SensorRole.BIKE_POWER_CADENCE)
    private val temperature = Value<Int>("temp", SensorRole.TEMPERATURE)
    private val stryd = Value<StrydMetrics>("stryd", SensorRole.STRYD)
    private val bikeSpeed = Value<Double>("bikeSpeed", SensorRole.BIKE_SPEED)
    private val runSpeed = Value<Double>("runSpeed", SensorRole.STRYD)
    private val values = listOf(heartRate, cadence, power, temperature, stryd, bikeSpeed, runSpeed)
    private var wheelDistance = 0.0
    private var wheel: Pair<Long, Int>? = null
    private var wheelPacketAt = 0L
    // When the counter last moved. The event time of the sensor stands still with the wheel.
    private var wheelTurnedAt = 0L
    private var wheelAnchored = false
    private var wheelResumed = false
    private var crank: Pair<Int, Int>? = null

    private val _info = MutableStateFlow(BleConnectionInfo())
    val info: StateFlow<BleConnectionInfo> = _info.asStateFlow()

    // A pod on the shoe measures its own warmth too, so a connected thermometer always wins, even while it is silent:
    // switching between the two would draw steps.
    private fun temperatureC(roles: Set<SensorRole> = _info.value.connectedRoles) =
        temperature.value ?: stryd.value?.temperatureC.takeIf { SensorRole.TEMPERATURE !in roles }

    private fun publish(roles: Set<SensorRole> = _info.value.connectedRoles) {
        _info.value = BleConnectionInfo(roles, heartRate.value, cadence.value, power.value, temperatureC(roles),
            bikeSpeed.value, runSpeed.value)
    }

    @Synchronized
    fun connected(role: SensorRole) = publish(_info.value.connectedRoles + role)

    @Synchronized
    fun disconnected(role: SensorRole) {
        values.filter { role in it.roles }.forEach { it.clear() }
        publish(_info.value.connectedRoles - role)
    }

    @Synchronized
    fun clear() {
        values.forEach { it.clear() }
        wheelDistance = 0.0
        wheel = null
        crank = null
        wheelAnchored = false
        wheelResumed = false
        publish(emptySet())
    }

    /** Drops the values that no packet has confirmed lately. Returns their names. */
    @Synchronized
    fun expire(): List<String> {
        val at = now()
        val expired = values.filter { it.expire(at) }.map { it.name }
        if (expired.isNotEmpty()) publish()
        return expired
    }

    /**
     * A recording starts or goes on after a pause: what the wheel did before is not part of it. The counter of a
     * silent sensor is forgotten too, its next packet would bring the meters of the pause.
     */
    @Synchronized
    fun restart() {
        wheelDistance = 0.0
        if (now() - wheelPacketAt > FRESH_MS) wheel = null
        wheelAnchored = false
        wheelResumed = true
    }

    /** The values now and the distance of the wheel since the last call. */
    @Synchronized
    fun take(): SensorSnapshot {
        val distance = wheelDistance
        wheelDistance = 0.0
        return SensorSnapshot(heartRate.value, cadence.value, power.value, temperatureC(), bikeSpeed.value,
            distance.takeIf { it > 0.0 }, runSpeed.value, wheelAnchored, wheelResumed, stryd.value).also {
            wheelAnchored = false
            wheelResumed = false
        }
    }

    /** Returns what the packet said, for the raw log. */
    @Synchronized
    fun packet(characteristic: UUID, data: ByteArray): Map<String, Any?> {
        val at = now()
        val parsed = LinkedHashMap<String, Any?>()
        when (characteristic) {
            BleUuids.HR_MEASUREMENT -> {
                val hr = BlePacketParser.parseHeartRate(data)
                parsed["hr"] = hr
                hr?.let { heartRate.set(it, at) }
            }
            BleUuids.CSC_MEASUREMENT -> BlePacketParser.parseCsc(data)?.let { csc ->
                csc.wheelRevs?.let { parsed["wheelRevs"] = it }
                csc.wheelEventTime1024?.let { parsed["wheelTime1024"] = it }
                csc.crankRevs?.let { parsed["crankRevs"] = it }
                csc.crankEventTime1024?.let { parsed["crankTime1024"] = it }
                if (csc.wheelRevs != null && csc.wheelEventTime1024 != null) wheel(csc.wheelRevs, csc.wheelEventTime1024, at, parsed)
                if (csc.crankRevs != null && csc.crankEventTime1024 != null) crank(csc.crankRevs, csc.crankEventTime1024, at, parsed)
            }
            BleUuids.POWER_MEASUREMENT -> BlePacketParser.parseCyclingPower(data)?.let { packet ->
                parsed["watts"] = packet.watts
                packet.crankRevs?.let { parsed["crankRevs"] = it }
                packet.crankEventTime1024?.let { parsed["crankTime1024"] = it }
                power.set(packet.watts, at)
                if (packet.crankRevs != null && packet.crankEventTime1024 != null) {
                    crank(packet.crankRevs, packet.crankEventTime1024, at, parsed)
                }
            }
            BleUuids.RSC_MEASUREMENT -> BlePacketParser.parseRsc(data)?.let { rsc ->
                parsed["runSpeedMps"] = rsc.speedMps
                parsed["cadence"] = rsc.cadenceSpm
                runSpeed.set(rsc.speedMps, at)
                cadence.set(rsc.cadenceSpm, at)
            }
            BleUuids.TEMP_ENV_CHAR, BleUuids.TEMP_HEALTH_CHAR -> {
                val celsius = if (characteristic == BleUuids.TEMP_ENV_CHAR) BlePacketParser.parseEnvTemperatureC(data)
                    else BlePacketParser.parseHealthTemperatureC(data)
                parsed["tempC"] = celsius
                celsius?.let { temperature.set(it, at) }
            }
            // The first pods measure neither temperature nor humidity; no humidity at all is taken as a sign of that.
            BleUuids.STRYD_METRICS -> {
                parsed.putAll(BlePacketParser.parseStryd(data))
                BlePacketParser.strydMetrics(parsed)?.let { stryd.set(it, at) }
            }
        }
        publish()
        return parsed
    }

    // The counter is a running total, so a lost packet loses nothing: the next one brings its meters. The event time
    // counts 1/1024 s and starts over every 64 s; the clock of the phone tells how many times it did.
    private fun wheel(revs: Long, time: Int, at: Long, parsed: MutableMap<String, Any?>) {
        val previous = wheel
        val turnedAt = wheelTurnedAt
        wheel = revs to time
        wheelPacketAt = at
        if (previous == null || revs != previous.first) wheelTurnedAt = at
        if (previous == null) {
            wheelAnchored = true
            return
        }
        val turned = revs - previous.first
        val ticks = (time - previous.second) and 0xFFFF
        parsed["dWheelRevs"] = turned
        parsed["dWheelTicks"] = ticks
        if (turned == 0L) {
            bikeSpeed.set(0.0, at)
            parsed["bikeSpeedMps"] = 0.0
            // Nothing before this moment is left for the next packets to bring.
            if (at - turnedAt > FRESH_MS) wheelAnchored = true
            return
        }
        val clock = ticks / 1024.0
        val rounds = (((at - turnedAt) / 1000.0 - clock) / 64.0).roundToLong().coerceAtLeast(0L)
        val seconds = clock + rounds * 64.0
        val meters = turned * (wheelCircumferenceMm() / 1000.0)
        val speed = meters / seconds
        if (turned > 0L && seconds > 0.0 && speed <= MAX_WHEEL_MPS) {
            bikeSpeed.set(speed, at)
            wheelDistance += meters
            parsed["bikeSpeedMps"] = speed
            parsed["bikeDistDeltaM"] = meters
        } else {
            // A new battery or another wheel: the counter goes on from here.
            wheelAnchored = true
        }
    }

    private fun crank(revs: Int, time: Int, at: Long, parsed: MutableMap<String, Any?>) {
        val previous = crank
        crank = revs to time
        if (previous == null) return
        val turned = (revs - previous.first) and 0xFFFF
        val ticks = (time - previous.second) and 0xFFFF
        val rpm = when {
            ticks > 0 && turned in 1..60 -> ((turned / (ticks / 1024.0)) * 60.0).roundToInt().coerceIn(0, 254)
            turned == 0 -> 0
            else -> return
        }
        cadence.set(rpm, at)
        parsed["cadence"] = rpm
    }

    companion object {
        const val FRESH_MS = 5_000L
        private const val MAX_WHEEL_MPS = 35.0
    }
}
