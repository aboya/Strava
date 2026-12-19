package dev.stride.reader.record

import android.location.Location
import android.os.Build
import android.os.SystemClock
import com.google.gson.GsonBuilder
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.nio.channels.Channels
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

internal data class TrackLogStats(
    val fileName: String,
    val lineCount: Long,
    val bytesWritten: Long,
    val rawGpsFixes: Long,
    val gmsFusedFixes: Long,
    val otherLocFixes: Long,
    val filterAccepted: Long,
    val filterRejected: Long,
    val sensorEvents: Long,
    val blePackets: Long,
    val gnssUpdates: Long,
    val lastError: String?
)

internal data class ImuIntervalSummary(
    val linAccCount: Int,
    val linAccMax: Float?,
    val linAccMean: Float?,
    val linAccTriggerCount: Int,
    val accCount: Int,
    val accDevMax: Float?,
    val accDevTriggerCount: Int,
    val gyroCount: Int,
    val gyroMax: Float?,
    val lastBaroHpa: Float?
)

internal class ImuIntervalTracker {
    private val lock = Any()
    private var linAccCount = 0
    private var linAccMax = 0f
    private var linAccSum = 0.0
    private var linAccTriggerCount = 0
    private var accCount = 0
    private var accDevMax = 0f
    private var accDevTriggerCount = 0
    private var gyroCount = 0
    private var gyroMax = 0f
    private var lastBaroHpa: Float? = null

    fun recordLinearAccel(mag: Float, triggered: Boolean) {
        synchronized(lock) {
            linAccCount++
            if (mag > linAccMax) linAccMax = mag
            linAccSum += mag
            if (triggered) linAccTriggerCount++
        }
    }

    fun recordAccel(devFromG: Float, triggered: Boolean) {
        synchronized(lock) {
            accCount++
            if (devFromG > accDevMax) accDevMax = devFromG
            if (triggered) accDevTriggerCount++
        }
    }

    fun recordGyro(mag: Float) {
        synchronized(lock) {
            gyroCount++
            if (mag > gyroMax) gyroMax = mag
        }
    }

    fun recordBaro(hpa: Float) {
        synchronized(lock) {
            lastBaroHpa = hpa
        }
    }

    fun snapshotAndReset(): ImuIntervalSummary {
        synchronized(lock) {
            val out = ImuIntervalSummary(
                linAccCount = linAccCount,
                linAccMax = if (linAccCount > 0) linAccMax else null,
                linAccMean = if (linAccCount > 0) (linAccSum / linAccCount).toFloat() else null,
                linAccTriggerCount = linAccTriggerCount,
                accCount = accCount,
                accDevMax = if (accCount > 0) accDevMax else null,
                accDevTriggerCount = accDevTriggerCount,
                gyroCount = gyroCount,
                gyroMax = if (gyroCount > 0) gyroMax else null,
                lastBaroHpa = lastBaroHpa
            )
            linAccCount = 0
            linAccMax = 0f
            linAccSum = 0.0
            linAccTriggerCount = 0
            accCount = 0
            accDevMax = 0f
            accDevTriggerCount = 0
            gyroCount = 0
            gyroMax = 0f
            return out
        }
    }
}

internal sealed interface BleDiagnosticEvent {
    data class Connection(
        val timestampMs: Long,
        val role: SensorRole,
        val state: String,
        val gattStatus: Int? = null,
        val detail: String? = null
    ) : BleDiagnosticEvent

    data class Packet(
        val timestampMs: Long,
        val role: SensorRole,
        val charUuid: String,
        val rawHex: String,
        val parsed: Map<String, Any?>
    ) : BleDiagnosticEvent

    data class Stale(
        val timestampMs: Long,
        val expiredFields: List<String>
    ) : BleDiagnosticEvent
}

internal class TrackLogWriter(private val handle: FitFileHandle) {
    private val gson = GsonBuilder().serializeSpecialFloatingPointValues().create()
    private val queue = LinkedBlockingQueue<String>()
    private val closing = AtomicBoolean(false)
    private val flushRequested = AtomicBoolean(false)

    private val lineCount = AtomicLong(0L)
    private val bytesWritten = AtomicLong(handle.ref.sizeBytes)
    private val rawGpsFixes = AtomicLong(0L)
    private val gmsFusedFixes = AtomicLong(0L)
    private val otherLocFixes = AtomicLong(0L)
    private val filterAccepted = AtomicLong(0L)
    private val filterRejected = AtomicLong(0L)
    private val sensorEvents = AtomicLong(0L)
    private val blePackets = AtomicLong(0L)
    private val gnssUpdates = AtomicLong(0L)

    @Volatile
    private var lastError: String? = null

    private val writerThread = thread(start = true, isDaemon = true, name = "StrideTrackLog") {
        val writer = BufferedWriter(OutputStreamWriter(Channels.newOutputStream(handle.channel), Charsets.UTF_8), 16_384)
        var lastFlushMs = monoMs()
        var lastForceMs = lastFlushMs
        var unflushed = 0
        try {
            while (true) {
                val item = queue.poll(500L, TimeUnit.MILLISECONDS)
                val now = monoMs()
                if (item != null) {
                    if (item === SENTINEL) break
                    writer.write(item)
                    writer.newLine()
                    val nBytes = item.toByteArray(Charsets.UTF_8).size + 1L
                    lineCount.incrementAndGet()
                    bytesWritten.addAndGet(nBytes)
                    unflushed++
                    // Drain immediately available lines in a batch before flushing
                    while (unflushed < 64) {
                        val next = queue.poll() ?: break
                        if (next === SENTINEL) {
                            writer.flush()
                            runCatching { handle.channel.force(false) }
                            return@thread
                        }
                        writer.write(next)
                        writer.newLine()
                        val b = next.toByteArray(Charsets.UTF_8).size + 1L
                        lineCount.incrementAndGet()
                        bytesWritten.addAndGet(b)
                        unflushed++
                    }
                }
                val forceNow = flushRequested.getAndSet(false)
                if (unflushed > 0 && (forceNow || now - lastFlushMs >= 1_000L || unflushed >= 32)) {
                    writer.flush()
                    lastFlushMs = now
                    unflushed = 0
                }
                if (forceNow || now - lastForceMs >= 5_000L) {
                    runCatching { handle.channel.force(false) }
                    lastForceMs = now
                }
                if (closing.get() && queue.isEmpty()) break
            }
            writer.flush()
            runCatching { handle.channel.force(false) }
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
        } finally {
            runCatching { writer.close() }
            runCatching { handle.close() }
        }
    }

    fun enqueue(type: String, payload: Map<String, Any?>, tsMs: Long = System.currentTimeMillis()) {
        if (closing.get()) return
        val row = LinkedHashMap<String, Any?>(payload.size + 3)
        row["tsMs"] = tsMs
        row["monoMs"] = monoMs()
        row["type"] = type
        for ((k, v) in payload) {
            if (v != null) row[k] = sanitizeValue(v)
        }
        runCatching {
            queue.offer(gson.toJson(row))
        }.onFailure { err ->
            lastError = "${err.javaClass.simpleName}: ${err.message}"
        }
    }

    fun logLocation(
        source: String,
        isPrimary: Boolean,
        phase: RecordingPhase,
        location: Location,
        tsMs: Long,
        monoNs: Long
    ) {
        when (source) {
            SOURCE_GPS -> rawGpsFixes.incrementAndGet()
            SOURCE_GMS_FUSED -> gmsFusedFixes.incrementAndGet()
            else -> otherLocFixes.incrementAndGet()
        }
        val map = LinkedHashMap<String, Any?>(20)
        map["source"] = source
        map["provider"] = location.provider
        map["isPrimary"] = isPrimary
        map["phase"] = phase.name
        map["lat"] = location.latitude
        map["lon"] = location.longitude
        if (location.hasAccuracy()) map["accM"] = location.accuracy
        if (location.hasAltitude()) map["altM"] = location.altitude
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && location.hasMslAltitude()) {
            map["mslAltM"] = location.mslAltitudeMeters
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasVerticalAccuracy()) {
            map["vAccM"] = location.verticalAccuracyMeters
        }
        if (location.hasSpeed()) map["speedMps"] = location.speed
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasSpeedAccuracy()) {
            map["speedAccMps"] = location.speedAccuracyMetersPerSecond
        }
        if (location.hasBearing()) map["bearingDeg"] = location.bearing
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && location.hasBearingAccuracy()) {
            map["bearingAccDeg"] = location.bearingAccuracyDegrees
        }
        map["locTimeMs"] = location.time
        map["locAgeMs"] = tsMs - location.time
        val locMonoMs = location.elapsedRealtimeNanos / 1_000_000L
        map["locMonoMs"] = locMonoMs
        map["locMonoAgeMs"] = (monoNs / 1_000_000L) - locMonoMs
        val isMock = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            location.isMock
        } else {
            @Suppress("DEPRECATION")
            location.isFromMockProvider
        }
        map["isMock"] = isMock
        location.extras?.takeIf { it.containsKey("satellites") }?.let { extras ->
            map["satellites"] = extras.getInt("satellites")
        }
        enqueue("loc", map, tsMs)
    }

    fun logFilter(
        sample: GpsSample,
        sport: WorkoutSport,
        pollMs: Long,
        accelMoving: Boolean?,
        lastAccelMotionAgeMs: Long?,
        imuSummary: ImuIntervalSummary?,
        sensors: SensorSnapshot,
        trace: FilterTrace
    ) {
        if (trace.accepted != null) filterAccepted.incrementAndGet() else filterRejected.incrementAndGet()
        val calc = LinkedHashMap<String, Any?>(16).apply {
            trace.dtMs?.let { put("dtMs", it) }
            trace.dtSec?.let { put("dtSec", it) }
            trace.rawDeltaM?.let { put("rawDeltaM", it) }
            trace.rawGeoSpeed?.let { put("rawGeoSpeed", it) }
            trace.dopplerSpeed?.let { put("dopplerSpeed", it) }
            trace.stepFromLastFixM?.let { put("stepFromLastFixM", it) }
            put("movingStreak", trace.movingStreak)
            trace.prev2DistM?.let { put("prev2DistM", it) }
            trace.alpha?.let { put("alpha", it) }
            trace.smoothLat?.let { put("smoothLat", it) }
            trace.smoothLon?.let { put("smoothLon", it) }
            trace.gpsDeltaM?.let { put("gpsDeltaM", it) }
            trace.effectiveSpeed?.let { put("effectiveSpeed", it) }
            trace.distDelta?.let { put("distDelta", it) }
            put("smoothedGpsSpeed", trace.smoothedGpsSpeed)
            put("totalDistM", trace.totalDistanceMeters)
        }
        val payload = LinkedHashMap<String, Any?>(12).apply {
            put("decision", trace.decision)
            put("reason", trace.reason)
            put("sport", sport.name)
            put("pollMs", pollMs)
            put("sample", mapOf(
                "source" to sample.source,
                "tsMs" to sample.timestampMs,
                "lat" to sample.lat,
                "lon" to sample.lon,
                "altM" to sample.altitudeMeters,
                "accM" to sample.accuracyMeters,
                "gpsSpeedMps" to sample.gpsSpeedMps,
                "bearingDeg" to sample.bearingDeg
            ))
            accelMoving?.let { put("accelMoving", it) }
            lastAccelMotionAgeMs?.let { put("lastAccelMotionAgeMs", it) }
            imuSummary?.let { put("imu", it) }
            put("sensors", mapOf(
                "hr" to sensors.heartRate,
                "cad" to sensors.cadence,
                "pwr" to sensors.power,
                "tempC" to sensors.temperatureC,
                "bikeSpeedMps" to sensors.bikeSpeedMps,
                "bikeDistDeltaM" to sensors.bikeDistanceDeltaM,
                "runSpeedMps" to sensors.runSpeedMps
            ))
            put("calc", calc)
            trace.accepted?.let { rec ->
                put("record", mapOf(
                    "lat" to rec.lat,
                    "lon" to rec.lon,
                    "altM" to rec.altitudeMeters,
                    "distM" to rec.distanceMeters,
                    "speedMps" to rec.speedMps,
                    "hr" to rec.heartRate,
                    "cad" to rec.cadence,
                    "pwr" to rec.power,
                    "tempC" to rec.temperatureC
                ))
            }
            if (trace.splineAdjustments.isNotEmpty()) {
                put("splineCount", trace.splineAdjustments.size)
                put("splineUpdates", trace.splineAdjustments)
            }
        }
        enqueue("filter", payload, sample.timestampMs)
    }

    fun logSensorSample(kind: String, fields: Map<String, Any?>, tsMs: Long) {
        sensorEvents.incrementAndGet()
        val payload = LinkedHashMap<String, Any?>(fields.size + 1)
        payload["kind"] = kind
        payload.putAll(fields)
        enqueue("sensor", payload, tsMs)
    }

    fun logGnssStatus(
        svCount: Int,
        usedInFix: Int,
        avgCn0: Float?,
        maxCn0: Float?,
        constellations: Map<String, Map<String, Int>>,
        tsMs: Long
    ) {
        gnssUpdates.incrementAndGet()
        enqueue(
            "gnss",
            mapOf(
                "svCount" to svCount,
                "usedInFix" to usedInFix,
                "avgCn0" to avgCn0,
                "maxCn0" to maxCn0,
                "constellations" to constellations
            ),
            tsMs
        )
    }

    fun logBleEvent(event: BleDiagnosticEvent) {
        when (event) {
            is BleDiagnosticEvent.Connection -> enqueue(
                "ble_conn",
                mapOf(
                    "role" to event.role.name,
                    "state" to event.state,
                    "gattStatus" to event.gattStatus,
                    "detail" to event.detail
                ),
                event.timestampMs
            )
            is BleDiagnosticEvent.Packet -> {
                blePackets.incrementAndGet()
                enqueue(
                    "ble_pkt",
                    mapOf(
                        "role" to event.role.name,
                        "uuid" to event.charUuid,
                        "hex" to event.rawHex,
                        "parsed" to event.parsed
                    ),
                    event.timestampMs
                )
            }
            is BleDiagnosticEvent.Stale -> enqueue(
                "ble_stale",
                mapOf("expired" to event.expiredFields),
                event.timestampMs
            )
        }
    }

    fun requestFlush() {
        flushRequested.set(true)
    }

    fun snapshotStats(): TrackLogStats = TrackLogStats(
        fileName = handle.ref.displayName,
        lineCount = lineCount.get(),
        bytesWritten = bytesWritten.get(),
        rawGpsFixes = rawGpsFixes.get(),
        gmsFusedFixes = gmsFusedFixes.get(),
        otherLocFixes = otherLocFixes.get(),
        filterAccepted = filterAccepted.get(),
        filterRejected = filterRejected.get(),
        sensorEvents = sensorEvents.get(),
        blePackets = blePackets.get(),
        gnssUpdates = gnssUpdates.get(),
        lastError = lastError
    )

    fun closeAndFlush(timeoutMs: Long = 3_000L) {
        if (!closing.compareAndSet(false, true)) return
        flushRequested.set(true)
        queue.offer(SENTINEL)
        runCatching { writerThread.join(timeoutMs) }
    }

    private fun sanitizeValue(v: Any): Any? = when (v) {
        is Double -> if (v.isFinite()) v else null
        is Float -> if (v.isFinite()) v else null
        else -> v
    }

    companion object {
        const val SOURCE_GPS = "gps"
        const val SOURCE_GMS_FUSED = "gms_fused"
        const val SOURCE_LM_FUSED = "lm_fused"
        const val SOURCE_NETWORK = "network"
        private val SENTINEL = String(charArrayOf())

        private val useSystemClock: Boolean by lazy {
            try {
                SystemClock.elapsedRealtime()
                true
            } catch (_: Throwable) {
                false
            }
        }

        private fun monoMs(): Long =
            if (useSystemClock) SystemClock.elapsedRealtime() else System.nanoTime() / 1_000_000L
    }
}
