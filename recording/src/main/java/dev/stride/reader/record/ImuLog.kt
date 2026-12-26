package dev.stride.reader.record

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** What a record of the .imu file holds. The codes are the file format: add new ones, never renumber. */
enum class ImuKind(val code: Int, val key: String) {
    GYRO(1, "gyro"),
    GYRO_RAW(2, "gyro_raw"),
    ACC(3, "acc"),
    LIN_ACC(4, "lin_acc"),
    ROT(5, "rot"),
    GAME_ROT(6, "game_rot"),
    MAG(7, "mag"),
    MAG_RAW(8, "mag_raw"),
    BARO(9, "baro"),
    GYRO_TEMP(10, "gyro_temp");

    companion object {
        fun of(code: Int) = entries.find { it.code == code }
    }
}

/**
 * The binary sensor log of a debug recording, next to its .jsonl. The format is described in docs/imu-log.md:
 * little-endian records of [RECORD_BYTES] bytes, the first one a header. Writes go to their own thread, so slow
 * storage delays no sensor event.
 */
class ImuLog(private val handle: FitFileHandle) {
    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "StrideImuLog").apply { isDaemon = true } }
    private var buffer = newBuffer()
    private var closed = false

    @Volatile
    var samples = 0L
        private set

    @Volatile
    var bytesWritten = 0L
        private set

    @Volatile
    var lastError: String? = null
        private set
    val fileName: String get() = handle.ref.displayName

    init {
        // A killed process may leave a torn record at the end: a resumed run continues after the last whole one.
        val size = handle.channel.size()
        val whole = size - size % RECORD_BYTES
        if (whole != size) handle.channel.truncate(whole)
        handle.channel.position(whole)
        bytesWritten = whole
        if (whole == 0L) buffer.put(MAGIC).putInt(VERSION).putInt(RECORD_BYTES).putInt(0)
    }

    /** Ties the sensor clock to the wall clock. */
    fun sync(tNs: Long, wallMs: Long) = synchronized(lock) {
        if (closed) return
        buffer.putLong(tNs and TIME_MASK).putLong(wallMs).putInt(0)
        handOverIfFull()
    }

    fun add(kind: ImuKind, accuracy: Int, tNs: Long, x: Float, y: Float, z: Float) = synchronized(lock) {
        if (closed) return
        val tag = kind.code or ((accuracy + 1).coerceIn(0, 7) shl KIND_BITS)
        buffer.putLong((tag.toLong() shl TIME_BITS) or (tNs and TIME_MASK)).putFloat(x).putFloat(y).putFloat(z)
        samples++
        handOverIfFull()
    }

    fun flush() = synchronized(lock) { if (!closed) handOver() }

    fun close(timeoutMs: Long = 3_000L) {
        synchronized(lock) {
            if (closed) return
            handOver()
            closed = true
        }
        writer.execute { handle.close() }
        writer.shutdown()
        writer.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun handOverIfFull() {
        if (buffer.remaining() < RECORD_BYTES) handOver()
    }

    private fun handOver() {
        if (buffer.position() == 0) return
        val full = buffer
        full.flip()
        buffer = newBuffer()
        writer.execute {
            try {
                while (full.hasRemaining()) bytesWritten += handle.channel.write(full)
            } catch (e: Exception) {
                lastError = "${e.javaClass.simpleName}: ${e.message}"
            }
        }
    }

    companion object {
        const val RECORD_BYTES = 20
        const val VERSION = 1
        val MAGIC = "STRIDIMU".toByteArray(Charsets.US_ASCII)
        const val TIME_BITS = 56
        const val TIME_MASK = (1L shl TIME_BITS) - 1
        const val KIND_BITS = 5
        private const val BUFFER_RECORDS = 1_000

        private fun newBuffer(): ByteBuffer =
            ByteBuffer.allocate(BUFFER_RECORDS * RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
    }
}

/** Reads every sensor that may help with the track at up to 200 Hz, on its own thread, into the current [ImuLog]. */
class ImuLogger(context: Context, private val log: () -> ImuLog?) : SensorEventListener {
    private class Source(val kind: ImuKind, val sensor: Sensor, val periodUs: Int)

    private val sensorManager: SensorManager = context.getSystemService(SensorManager::class.java)
    private val sources = listOf(
        ImuKind.GYRO to Sensor.TYPE_GYROSCOPE,
        ImuKind.GYRO_RAW to Sensor.TYPE_GYROSCOPE_UNCALIBRATED,
        ImuKind.ACC to Sensor.TYPE_ACCELEROMETER,
        ImuKind.LIN_ACC to Sensor.TYPE_LINEAR_ACCELERATION,
        ImuKind.ROT to Sensor.TYPE_ROTATION_VECTOR,
        ImuKind.GAME_ROT to Sensor.TYPE_GAME_ROTATION_VECTOR,
        ImuKind.MAG to Sensor.TYPE_MAGNETIC_FIELD,
        ImuKind.MAG_RAW to Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED,
        ImuKind.BARO to Sensor.TYPE_PRESSURE
    ).mapNotNull { (kind, type) ->
        sensorManager.getDefaultSensor(type)?.let { Source(kind, it, maxOf(FASTEST_US, it.minDelay)) }
    } + listOfNotNull(
        sensorManager.getSensorList(Sensor.TYPE_ALL).find { it.stringType == GYRO_TEMPERATURE }
            ?.let { Source(ImuKind.GYRO_TEMP, it, TEMPERATURE_US) }
    )
    private val kinds = sources.associate { it.sensor.type to it.kind }
    private var thread: HandlerThread? = null

    // Both belong to the sensor thread.
    private var syncedLog: ImuLog? = null
    private var lastSyncNs = 0L

    /** Returns what was registered, for the event log. */
    fun start(): Map<String, Any?> {
        stop()
        val worker = HandlerThread("StrideImu").also { it.start() }
        thread = worker
        val handler = Handler(worker.looper)
        val registered = sources.associate {
            val started = try {
                sensorManager.registerListener(this, it.sensor, it.periodUs, handler)
            } catch (_: SecurityException) {
                false
            }
            it.kind.key to mapOf("name" to it.sensor.name, "periodUs" to it.periodUs,
                "minDelayUs" to it.sensor.minDelay, "started" to started)
        }
        return mapOf(
            "sensors" to registered,
            "available" to sensorManager.getSensorList(Sensor.TYPE_ALL).map { "${it.stringType}:${it.minDelay}" }
        )
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val out = log() ?: return
        val kind = kinds[event.sensor.type] ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        if (out !== syncedLog || now - lastSyncNs >= SYNC_NS) {
            out.sync(now, System.currentTimeMillis())
            syncedLog = out
            lastSyncNs = now
        }
        val v = event.values
        // q and -q are the same rotation: with w ≥ 0 three components are enough.
        val sign = if ((kind == ImuKind.ROT || kind == ImuKind.GAME_ROT) && v.size > 3 && v[3] < 0) -1f else 1f
        out.add(kind, event.accuracy, event.timestamp, sign * v[0],
            sign * (v.getOrNull(1) ?: 0f), sign * (v.getOrNull(2) ?: 0f))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        // The shortest period Android 12+ gives without the HIGH_SAMPLING_RATE_SENSORS permission.
        const val FASTEST_US = 5_000
        const val TEMPERATURE_US = 500_000
        const val SYNC_NS = 60_000_000_000L
        const val GYRO_TEMPERATURE = "com.google.sensor.gyro_temperature"
    }
}

/** The turns that the recording had in memory, from its .imu file. */
fun readTurns(stream: InputStream): TurnTrack {
    val turns = TurnTracker()
    readImu(stream) { kind, _, wallMs, x, y, z -> if (kind == ImuKind.GAME_ROT.code) turns.add(wallMs, x, y, z) }
    return turns.track()
}

/** The turns that [GyroListener] gives while recording, from an .imu file. */
fun readGyroTurns(stream: InputStream): TurnTrack {
    val turns = GyroTurns()
    val samples = mutableListOf<Pair<Long, Double>>()
    var said = 0L
    readImu(stream) { kind, timeNs, wallMs, x, y, z ->
        if (kind == ImuKind.ACC.code) turns.acceleration(x, y, z)
        else if (kind == ImuKind.GYRO.code) turns.rotation(timeNs, x, y, z)?.let {
            if (timeNs - said >= GyroTurns.PERIOD_MS * 1_000_000) {
                said = timeNs
                samples.add(wallMs to it)
            }
        }
    }
    return TurnTrack.of(samples)
}

// The kind, the time since the phone was started, the wall clock and three values. There are millions of samples, so
// an interface and not a function type, which would box them all.
private fun interface ImuSample {
    fun take(kind: Int, timeNs: Long, wallMs: Long, x: Double, y: Double, z: Double)
}

private fun readImu(stream: InputStream, sample: ImuSample) {
    val bytes = ByteArray(ImuLog.RECORD_BYTES)
    val record = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun next(): Boolean {
        var got = 0
        while (got < bytes.size) {
            val n = stream.read(bytes, got, bytes.size - got)
            if (n < 0) return false
            got += n
        }
        return true
    }
    require(next() && bytes.copyOf(ImuLog.MAGIC.size).contentEquals(ImuLog.MAGIC)) { "imu_header" }
    var offsetMs: Long? = null
    while (next()) {
        val word = record.getLong(0)
        val timeNs = word and ImuLog.TIME_MASK
        val tag = (word ushr ImuLog.TIME_BITS).toInt()
        if (tag == 0) offsetMs = record.getLong(8) - timeNs / 1_000_000
        else offsetMs?.let {
            sample.take(tag and ((1 shl ImuLog.KIND_BITS) - 1), timeNs, it + timeNs / 1_000_000,
                record.getFloat(8).toDouble(), record.getFloat(12).toDouble(), record.getFloat(16).toDouble())
        }
    }
}

/**
 * Counts, real rates, gaps and value ranges of an .imu file by sensor. `peak` is the largest vector length;
 * the barometer and the temperature have `min` and `max` instead.
 */
fun summarizeImuLog(stream: InputStream): Map<String, Any?> {
    class Totals {
        var n = 0L
        var first = 0L
        var last = 0L
        var gap = 0L
        var longGaps = 0
        var backwards = 0
        var min = Float.MAX_VALUE
        var max = -Float.MAX_VALUE
        var peak = 0f
        val accuracy = LongArray(8)
    }

    val totals = arrayOfNulls<Totals>(1 shl ImuLog.KIND_BITS)
    val bytes = ByteArray(ImuLog.RECORD_BYTES)
    val record = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    // Less than a record is left only in a file that is being written or was cut off.
    fun next(): Int {
        var got = 0
        while (got < bytes.size) {
            val n = stream.read(bytes, got, bytes.size - got)
            if (n < 0) break
            got += n
        }
        return got
    }
    require(next() == bytes.size && bytes.copyOf(ImuLog.MAGIC.size).contentEquals(ImuLog.MAGIC)) { "imu_header" }
    require(record.getInt(8) == ImuLog.VERSION) { "imu_version" }
    var syncs = 0
    var firstOffsetMs: Long? = null
    var lastOffsetMs = 0L
    var tail = next()
    while (tail == bytes.size) {
        val word = record.getLong(0)
        val tNs = word and ImuLog.TIME_MASK
        val tag = (word ushr ImuLog.TIME_BITS).toInt()
        if (tag == 0) {
            syncs++
            lastOffsetMs = record.getLong(8) - tNs / 1_000_000
            if (firstOffsetMs == null) firstOffsetMs = lastOffsetMs
        } else {
            val x = record.getFloat(8)
            val y = record.getFloat(12)
            val z = record.getFloat(16)
            val code = tag and (totals.size - 1)
            val t = totals[code] ?: Totals().also { totals[code] = it; it.first = tNs; it.last = tNs }
            val step = tNs - t.last
            if (step < 0) t.backwards++
            if (step > t.gap) t.gap = step
            if (step > LONG_GAP_NS) t.longGaps++
            t.last = tNs
            t.n++
            t.accuracy[tag shr ImuLog.KIND_BITS]++
            t.min = minOf(t.min, x)
            t.max = maxOf(t.max, x)
            t.peak = maxOf(t.peak, sqrt(x * x + y * y + z * z))
        }
        tail = next()
    }
    fun tenths(value: Double) = Math.round(value * 10) / 10.0
    val sensors = linkedMapOf<String, Any?>()
    totals.forEachIndexed { code, t ->
        if (t == null) return@forEachIndexed
        val kind = ImuKind.of(code)
        val seconds = (t.last - t.first) / 1e9
        sensors[kind?.key ?: "kind_$code"] = buildMap<String, Any?> {
            put("samples", t.n)
            put("rateHz", if (seconds > 0) tenths((t.n - 1) / seconds) else null)
            put("seconds", tenths(seconds))
            put("maxGapMs", tenths(t.gap / 1e6))
            put("gapsOver1s", t.longGaps)
            put("backwards", t.backwards)
            // As in SensorEvent.accuracy: -1 no contact, 0 unreliable … 3 high.
            put("accuracy", t.accuracy.indices.filter { t.accuracy[it] > 0 }.associate { (it - 1).toString() to t.accuracy[it] })
            if (kind == ImuKind.BARO || kind == ImuKind.GYRO_TEMP) {
                put("min", t.min)
                put("max", t.max)
            } else {
                put("peak", t.peak)
            }
        }
    }
    return mapOf(
        "syncs" to syncs,
        // How far the wall clock moved against the sensor clock between the first and the last sync.
        "clockDriftMs" to firstOffsetMs?.let { lastOffsetMs - it },
        "tailBytes" to tail,
        "sensors" to sensors
    )
}

private const val LONG_GAP_NS = 1_000_000_000L
