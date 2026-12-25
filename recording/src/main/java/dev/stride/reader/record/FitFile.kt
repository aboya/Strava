package dev.stride.reader.record

import androidx.annotation.StringRes
import dev.stride.reader.localized
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// The indoor sub-sports are indoor_cycling, treadmill and indoor_walking.
enum class WorkoutSport(@StringRes private val labelText: Int, val fitSport: Int, val indoorSubSport: Int) {
    BIKE(R.string.recording_sport_bike, 2, 6),
    RUN(R.string.recording_sport_run, 1, 1),
    WALK(R.string.recording_sport_walk, 11, 27);

    val label get() = localized(labelText)

    companion object {
        fun fromFitSport(sport: Int): WorkoutSport = entries.firstOrNull { it.fitSport == sport } ?: RUN
    }
}

private const val TRACK_SUB_SPORT = 4

data class FitRecord(
    val timestampMs: Long,
    // Both NaN in a recording without GPS.
    val lat: Double,
    val lon: Double,
    val altitudeMeters: Double?,
    val distanceMeters: Double,
    val speedMps: Double,
    val heartRate: Int? = null,
    val cadence: Int? = null,
    val power: Int? = null,
    val temperatureC: Int? = null,
    val fileOffset: Long = -1L,
    val stryd: StrydMetrics? = null
) {
    val hasPosition get() = !lat.isNaN() && !lon.isNaN()
}

/** What a Stryd pod measures besides speed, cadence and power. */
data class StrydMetrics(
    val groundTimeMs: Int? = null,
    val oscillationCm: Double? = null,
    val formWatts: Int? = null,
    val stiffness: Double? = null,
    val airWatts: Int? = null,
    val humidity: Int? = null,
    val temperatureC: Int? = null,
    val impact: Int? = null
)

/**
 * Total ascent and descent with a 2 m hysteresis. A per-sample 0.5 m threshold summed raw GNSS noise
 * (1051 m on a run the barometric watch measured at 350 m) and dropped smooth fused climbs (62 m).
 * With 2 m the same run gives 308 m from fused altitude.
 */
class ClimbCounter(start: Double? = null, ascent: Double = 0.0, descent: Double = 0.0) {
    var ascentMeters = ascent
        private set
    var descentMeters = descent
        private set
    private var reference = start

    fun add(altitudeM: Double?) {
        val alt = altitudeM ?: return
        val ref = reference
        when {
            ref == null -> reference = alt
            alt - ref > HYSTERESIS_M -> { ascentMeters += alt - ref; reference = alt }
            ref - alt > HYSTERESIS_M -> { descentMeters += ref - alt; reference = alt }
        }
    }

    companion object {
        const val HYSTERESIS_M = 2.0
    }
}

enum class FitReadStatus { COMPLETE, TRUNCATED, UNSUPPORTED, CORRUPT }

data class FitSummary(
    val sport: WorkoutSport,
    val startTimeMs: Long,
    val records: List<FitRecord>,
    val totalDistanceMeters: Double,
    val totalAscentMeters: Double,
    val totalDescentMeters: Double,
    val appendOffset: Long,
    val wasFinalized: Boolean,
    val crcValid: Boolean,
    val timerMs: Long,
    val timerEvents: List<TimerEvent>,
    val status: FitReadStatus = FitReadStatus.COMPLETE,
    val stopOffset: Long? = null,
    // Recorded without GPS.
    val indoor: Boolean = false,
    // A run on a stadium.
    val track: Boolean = false,
    val laps: List<FitLap> = emptyList()
) {
    fun requireReadable() {
        when (status) {
            FitReadStatus.COMPLETE -> check(crcValid) { localized(R.string.recording_fit_crc_mismatch) }
            FitReadStatus.TRUNCATED -> check(!wasFinalized && records.isNotEmpty()) { localized(R.string.recording_fit_truncated) }
            FitReadStatus.UNSUPPORTED -> error(localized(R.string.recording_fit_unsupported))
            FitReadStatus.CORRUPT -> error(localized(R.string.recording_fit_corrupt))
        }
    }

    fun verify(count: Int, expectedSport: WorkoutSport, activeMs: Long? = null) {
        check(status == FitReadStatus.COMPLETE && crcValid && records.size == count && sport == expectedSport) {
            localized(R.string.recording_fit_check_failed)
        }
        if (activeMs != null) check(wasFinalized && timerMs == activeMs) { localized(R.string.recording_fit_timer_mismatch) }
    }
}

data class TimerEvent(val timeMs: Long, val start: Boolean)

// Count explicit intervals even without GPS reception. An interrupted writer has no final stop.
class FitTimer(initial: Long = 0L) {
    private var counted = initial
    private var since: Long? = null

    fun event(at: Long, start: Boolean, lastRecord: Long? = null) {
        if (start) {
            if (since != null && lastRecord != null) counted = value(lastRecord)
            since = at
        } else {
            counted = value(at)
            since = null
        }
    }

    fun value(at: Long) = counted + (since?.let { (at - it).coerceAtLeast(0L) } ?: 0L)
}

internal object FitProtocol {
    const val HEADER_SIZE = 14
    const val PROTOCOL_VERSION = 0x20
    const val PROFILE_VERSION = 2132
    const val FIT_EPOCH_UNIX_SECONDS = 631065600L
    const val RECORD_DATA_SIZE = 30
    const val NO_POSITION = 0x7FFFFFFF
    const val STRYD_DATA_SIZE = RECORD_DATA_SIZE + 4 + 12

    private val CRC_TABLE = intArrayOf(
        0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
        0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400
    )

    fun crc16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, initial: Int = 0): Int {
        var crc = initial
        for (i in offset until offset + length) {
            val v = bytes[i].toInt() and 0xFF
            var tmp = CRC_TABLE[crc and 0xF]
            crc = (crc ushr 4) and 0x0FFF
            crc = crc xor tmp xor CRC_TABLE[v and 0xF]
            tmp = CRC_TABLE[crc and 0xF]
            crc = (crc ushr 4) and 0x0FFF
            crc = crc xor tmp xor CRC_TABLE[(v ushr 4) and 0xF]
        }
        return crc
    }

    fun toFitTimestamp(unixMs: Long): Long =
        ((unixMs / 1000L) - FIT_EPOCH_UNIX_SECONDS).coerceAtLeast(0L)

    fun fromFitTimestamp(fitSec: Long): Long =
        (fitSec + FIT_EPOCH_UNIX_SECONDS) * 1000L

    fun toSemicircles(degrees: Double): Int =
        if (degrees.isNaN()) NO_POSITION else (degrees * (2147483648.0 / 180.0)).roundToInt()

    fun fromSemicircles(semicircles: Int): Double =
        semicircles * (180.0 / 2147483648.0)
}

private data class FitFieldDef(val num: Int, val size: Int, val baseType: Int)

// The name shown as the recording device, e.g. "Stride Pixel 10 Pro". Fixed, null-padded, in file_id and device_info.
internal const val DEVICE_NAME_SIZE = 24
internal const val DEFAULT_PRODUCT_NAME = "Stride"

private val FILE_ID_FIELDS = listOf(
    FitFieldDef(0, 1, 0x00),
    FitFieldDef(1, 2, 0x84),
    FitFieldDef(2, 2, 0x84),
    FitFieldDef(3, 4, 0x8C),
    FitFieldDef(4, 4, 0x86),
    FitFieldDef(8, DEVICE_NAME_SIZE, 0x07)
)

// Creator device: manufacturer "development" (255) and a product name of our own.
private val DEVICE_INFO_FIELDS = listOf(
    FitFieldDef(0, 1, 0x02),
    FitFieldDef(2, 2, 0x84),
    FitFieldDef(25, 1, 0x00),
    FitFieldDef(27, DEVICE_NAME_SIZE, 0x07)
)

private val EVENT_FIELDS = listOf(
    FitFieldDef(253, 4, 0x86),
    FitFieldDef(0, 1, 0x00),
    FitFieldDef(1, 1, 0x00)
)

private val RECORD_FIELDS = listOf(
    FitFieldDef(253, 4, 0x86),
    FitFieldDef(0, 4, 0x85),
    FitFieldDef(1, 4, 0x85),
    FitFieldDef(5, 4, 0x86),
    FitFieldDef(78, 4, 0x86),
    FitFieldDef(73, 4, 0x86),
    FitFieldDef(7, 2, 0x84),
    FitFieldDef(3, 1, 0x02),
    FitFieldDef(4, 1, 0x02),
    FitFieldDef(13, 1, 0x01)
)

// Ground time and oscillation have standard fields, as cadence does.
private val STRYD_RECORD_FIELDS = RECORD_FIELDS + listOf(FitFieldDef(41, 2, 0x84), FitFieldDef(39, 2, 0x84))

private class StrydField(val num: Int, val size: Int, val baseType: Int, val title: String, val units: String, val native: Int = 0xFF)

// The rest goes where the Connect IQ field of Stryd puts it on a watch: its application id, field numbers, types
// and names, read from a file of a Forerunner 965. See docs/stryd.md.
private val STRYD_APP_ID = "18fb2cf01a4b430dad66988c847421f4".chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private const val STRYD_APP_VERSION = 165
private val STRYD_FIELDS = listOf(
    StrydField(0, 2, 0x84, "Power", "Watts", native = 7),
    StrydField(8, 2, 0x84, "Form Power", "Watts"),
    StrydField(9, 4, 0x88, "Leg Spring Stiffness", "kN/m"),
    StrydField(11, 1, 0x02, "Air Power", "Watts"),
    StrydField(15, 1, 0x02, "Stryd Humidity", "%"),
    StrydField(16, 1, 0x01, "Stryd Temperature", "c", native = 13),
    StrydField(24, 1, 0x02, "Impact Loading Rate", "bw/sec")
)

private val LAP_FIELDS = listOf(
    FitFieldDef(254, 2, 0x84),
    FitFieldDef(253, 4, 0x86),
    FitFieldDef(2, 4, 0x86),
    FitFieldDef(7, 4, 0x86),
    FitFieldDef(8, 4, 0x86),
    FitFieldDef(9, 4, 0x86),
    FitFieldDef(110, 4, 0x86),
    FitFieldDef(111, 4, 0x86),
    FitFieldDef(19, 2, 0x84),
    FitFieldDef(20, 2, 0x84),
    FitFieldDef(21, 2, 0x84),
    FitFieldDef(22, 2, 0x84),
    FitFieldDef(79, 2, 0x84),
    FitFieldDef(77, 2, 0x84),
    FitFieldDef(0, 1, 0x00),
    FitFieldDef(1, 1, 0x00),
    FitFieldDef(15, 1, 0x02),
    FitFieldDef(16, 1, 0x02),
    FitFieldDef(17, 1, 0x02),
    FitFieldDef(24, 1, 0x00),
    FitFieldDef(25, 1, 0x00)
)

private val SESSION_FIELDS = listOf(
    FitFieldDef(253, 4, 0x86),
    FitFieldDef(2, 4, 0x86),
    FitFieldDef(7, 4, 0x86),
    FitFieldDef(8, 4, 0x86),
    FitFieldDef(9, 4, 0x86),
    FitFieldDef(124, 4, 0x86),
    FitFieldDef(125, 4, 0x86),
    FitFieldDef(20, 2, 0x84),
    FitFieldDef(21, 2, 0x84),
    FitFieldDef(22, 2, 0x84),
    FitFieldDef(23, 2, 0x84),
    FitFieldDef(25, 2, 0x84),
    FitFieldDef(26, 2, 0x84),
    FitFieldDef(91, 2, 0x84),
    FitFieldDef(89, 2, 0x84),
    FitFieldDef(0, 1, 0x00),
    FitFieldDef(1, 1, 0x00),
    FitFieldDef(5, 1, 0x00),
    FitFieldDef(6, 1, 0x00),
    FitFieldDef(16, 1, 0x02),
    FitFieldDef(17, 1, 0x02),
    FitFieldDef(18, 1, 0x02),
    FitFieldDef(57, 1, 0x01)
)

private val ACTIVITY_FIELDS = listOf(
    FitFieldDef(253, 4, 0x86),
    FitFieldDef(0, 4, 0x86),
    FitFieldDef(1, 2, 0x84),
    FitFieldDef(2, 1, 0x00),
    FitFieldDef(3, 1, 0x00),
    FitFieldDef(4, 1, 0x00)
)

/**
 * Incremental, crash-safe FIT file writer backed by a FileChannel.
 * Writes records immediately as they arrive and supports in-place coordinate updates
 * (for spline smoothing) as well as resuming an interrupted or finalized FIT file.
 */
class FitWriter(
    private val channel: FileChannel,
    private var sport: WorkoutSport,
    private var startTimeMs: Long,
    resumeFrom: FitSummary? = null,
    resumedAtMs: Long? = System.currentTimeMillis(),
    val smoothFrom: Int = if (resumeFrom?.wasFinalized == true) resumeFrom.records.size else 0,
    indoor: Boolean = false,
    track: Boolean = false,
    // Shown as the recording device in Strava; a resumed file keeps the name it was created with.
    private val productName: String = DEFAULT_PRODUCT_NAME
) {
    // A file goes on as it was started.
    val indoor = resumeFrom?.indoor ?: indoor
    val track = resumeFrom?.track ?: track
    private val subSport get() = if (indoor) sport.indoorSubSport else if (track) TRACK_SUB_SPORT else 0

    private var dataEndOffset: Long = FitProtocol.HEADER_SIZE.toLong()
    private val records = mutableListOf<FitRecord>()
    private var climb = ClimbCounter()
    private val timer = FitTimer(resumeFrom?.timerMs ?: 0L)
    private val events = mutableListOf<TimerEvent>()
    private val crc = RunningCrc(channel)
    // Written before the first record that needs it: a file without a pod has no fields of Stryd.
    private var strydDefined = false

    init {
        if (resumeFrom != null) {
            resumeFrom.requireReadable()
            sport = resumeFrom.sport
            startTimeMs = resumeFrom.startTimeMs
            records.addAll(resumeFrom.records)
            climb = ClimbCounter(
                start = records.lastOrNull { it.altitudeMeters != null }?.altitudeMeters,
                ascent = resumeFrom.totalAscentMeters,
                descent = resumeFrom.totalDescentMeters
            )
            dataEndOffset = if (resumedAtMs == null) resumeFrom.stopOffset ?: resumeFrom.appendOffset
                else resumeFrom.appendOffset
            // The final stop is cut off with the rest and written again.
            events.addAll(if (resumedAtMs == null && resumeFrom.stopOffset != null) resumeFrom.timerEvents.dropLast(1)
                else resumeFrom.timerEvents)
            channel.truncate(dataEndOffset)
            channel.position(dataEndOffset)
            // Finalizing a working copy must not insert a new timer start.
            if (resumedAtMs != null) {
                writeDefinition(1, 21, EVENT_FIELDS)
                writeSport()
                writeEventData(resumedAtMs, eventType = 0)
                writeDefinition(2, 20, RECORD_FIELDS)
                syncHeaderAndTrailerCrc(flush = true)
            }
        } else {
            channel.truncate(0)
            channel.position(0)
            writeHeader(0L)
            writeDefinition(0, 0, FILE_ID_FIELDS)
            writeFileIdData(startTimeMs)
            writeSport()
            writeDeviceInfo()
            writeDefinition(1, 21, EVENT_FIELDS)
            writeEventData(startTimeMs, eventType = 0)
            writeDefinition(2, 20, RECORD_FIELDS)
            syncHeaderAndTrailerCrc(flush = true)
        }
    }

    val recordCount: Int get() = records.size
    // In ms for the points of this writer, in whole seconds for those it was resumed from.
    val recordTimes: List<Long> get() = records.map { it.timestampMs }

    fun appendRecord(record: FitRecord): FitRecord {
        val offset = dataEndOffset
        val definitions = if (record.stryd != null && !strydDefined) strydDefinitions() else ByteArray(0)
        val saved = record.copy(fileOffset = offset + definitions.size)
        val bytes = definitions + encodeRecord(saved)
        channel.position(offset)
        writeFully(bytes)
        // Counted only once it is in the file: a full disk fails above and leaves the writer as it was.
        dataEndOffset = offset + bytes.size
        if (record.stryd != null) strydDefined = true
        climb.add(record.altitudeMeters)
        records.add(saved)
        syncHeaderAndTrailerCrc(flush = false)
        return saved
    }

    fun updateRecordInPlace(index: Int, updated: FitRecord) {
        if (index !in records.indices) return
        val existing = records[index]
        // The filter counts one more after a point that could not be written.
        if (existing.timestampMs != updated.timestampMs) return
        if (existing.fileOffset < FitProtocol.HEADER_SIZE) return
        // The metrics decide the size of the record, so they stay.
        val replacement = updated.copy(fileOffset = existing.fileOffset, stryd = existing.stryd)
        val bytes = encodeRecord(replacement)
        crc.changedAt(existing.fileOffset)
        channel.position(existing.fileOffset)
        writeFully(bytes)
        records[index] = replacement
    }

    /** Before [finalizeFile]: rewrites the records since [smoothFrom] with [smoothRecords]. Returns the distance before and after. */
    fun smoothTrack(raw: RawTrack? = null): Pair<Double, Double>? {
        if (records.size - smoothFrom < 3) return null
        val before = records.last().distanceMeters
        // The stretch keeps its first distance, so earlier records keep theirs.
        val saved = records.subList(smoothFrom, records.size).toList()
        val exact = raw?.takeIf { it.times.size == records.size }
        val timed = if (exact == null) saved else saved.mapIndexed { i, r -> r.copy(timestampMs = exact.times[smoothFrom + i]) }
        smoothRecords(timed, sport, exact?.gps.orEmpty(), exact?.turns)
            .forEachIndexed { i, r -> updateRecordInPlace(smoothFrom + i, r.copy(timestampMs = saved[i].timestampMs)) }
        return before to records.last().distanceMeters
    }

    /** Before [finalizeFile]: moves the records since [smoothFrom] onto the paths of the [corrections]. */
    fun correctPath(corrections: List<CompassCorrection>) {
        val saved = records.subList(smoothFrom, records.size).toList()
        applyCorrections(saved, corrections).forEachIndexed { i, r -> if (r != saved[i]) updateRecordInPlace(smoothFrom + i, r) }
    }

    fun flushHeaderAndCrc() {
        syncHeaderAndTrailerCrc(flush = true)
    }

    fun writeTimerEvent(timestampMs: Long, start: Boolean) {
        channel.position(dataEndOffset)
        writeEventData(timestampMs, if (start) 0 else 1)
        syncHeaderAndTrailerCrc(flush = true)
    }

    /** [lapRule] is for a run, the others are one lap. */
    fun finalizeFile(endTimeMs: Long, activeMs: Long? = null, lapRule: LapRule = LapRule()) {
        channel.position(dataEndOffset)
        writeEventData(endTimeMs, eventType = 4) // stop_all

        val timerTimeMs = activeMs ?: timer.value(endTimeMs)
        val elapsedMs = (endTimeMs - startTimeMs).coerceAtLeast(timerTimeMs)
        val totalDist = records.lastOrNull()?.distanceMeters ?: 0.0
        val avgSpeed = if (timerTimeMs > 0) totalDist / (timerTimeMs / 1000.0) else 0.0
        val maxSpeed = records.maxOfOrNull { it.speedMps } ?: 0.0
        val hrs = records.mapNotNull { it.heartRate }
        val cads = records.mapNotNull { it.cadence }
        val pwrs = records.mapNotNull { it.power }
        val temps = records.mapNotNull { it.temperatureC }

        val avgHr = if (hrs.isNotEmpty()) hrs.average().roundToInt() else 0xFF
        val maxHr = hrs.maxOrNull() ?: 0xFF
        val avgCad = if (cads.isNotEmpty()) cads.average().roundToInt() else 0xFF
        val avgPwr = if (pwrs.isNotEmpty()) pwrs.average().roundToInt() else 0xFFFF
        val maxPwr = pwrs.maxOrNull() ?: 0xFFFF
        val avgTemp = if (temps.isNotEmpty()) temps.average().roundToInt() else 0x7F
        val avgGround = averageGround(records)
        val avgOscillation = averageOscillation(records)

        // Only here: smoothing has changed the distance by now.
        val laps = if (sport == WorkoutSport.RUN) cutLaps(records, events, startTimeMs, endTimeMs, timerTimeMs, lapRule).dropEmptyTail()
            else listOf(LapCut(startTimeMs, endTimeMs, timerTimeMs, totalDist, records,
                climb.ascentMeters, climb.descentMeters, byDistance = false))
        writeDefinition(3, 19, LAP_FIELDS)
        laps.forEachIndexed(::writeLap)

        writeDefinition(4, 18, SESSION_FIELDS)
        writeSessionData(
            endTimeMs, startTimeMs, elapsedMs, timerTimeMs, totalDist,
            avgSpeed, maxSpeed, avgPwr, maxPwr,
            climb.ascentMeters.roundToInt().coerceIn(0, 65534),
            climb.descentMeters.roundToInt().coerceIn(0, 65534),
            avgGround, avgOscillation,
            sport.fitSport, avgHr, maxHr, avgCad, avgTemp, laps.size
        )

        writeDefinition(5, 34, ACTIVITY_FIELDS)
        writeActivityData(endTimeMs, timerTimeMs)

        syncHeaderAndTrailerCrc(flush = true)
    }

    private fun writeHeader(dataSize: Long) {
        val buf = ByteBuffer.allocate(FitProtocol.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(FitProtocol.HEADER_SIZE.toByte())
        buf.put(FitProtocol.PROTOCOL_VERSION.toByte())
        buf.putShort(FitProtocol.PROFILE_VERSION.toShort())
        buf.putInt(dataSize.toInt())
        buf.put('.'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put('I'.code.toByte())
        buf.put('T'.code.toByte())
        val raw = buf.array()
        val crc = FitProtocol.crc16(raw, 0, 12)
        buf.putShort(crc.toShort())
        channel.position(0)
        writeFully(raw)
    }

    private fun syncHeaderAndTrailerCrc(flush: Boolean) {
        val dataSize = (dataEndOffset - FitProtocol.HEADER_SIZE).coerceAtLeast(0L)
        writeHeader(dataSize)
        val fileCrc = crc.upTo(dataEndOffset)
        val crcBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(fileCrc.toShort()).array()
        channel.position(dataEndOffset)
        writeFully(crcBuf)
        channel.truncate(dataEndOffset + 2)
        if (flush) channel.force(false)
    }

    private fun writeDefinition(localNum: Int, globalMesgNum: Int, fields: List<FitFieldDef>) {
        val arr = definition(localNum, globalMesgNum, fields)
        writeFully(arr)
        dataEndOffset += arr.size
    }

    private fun definition(localNum: Int, globalMesgNum: Int, fields: List<FitFieldDef>, developer: List<StrydField> = emptyList()): ByteArray {
        val developerSize = if (developer.isEmpty()) 0 else 1 + developer.size * 3
        val buf = ByteBuffer.allocate(6 + fields.size * 3 + developerSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put((0x40 or (if (developer.isEmpty()) 0 else 0x20) or (localNum and 0x0F)).toByte())
        buf.put(0) // reserved
        buf.put(0) // little-endian
        buf.putShort(globalMesgNum.toShort())
        buf.put(fields.size.toByte())
        for (f in fields) {
            buf.put(f.num.toByte())
            buf.put(f.size.toByte())
            buf.put(f.baseType.toByte())
        }
        if (developer.isNotEmpty()) buf.put(developer.size.toByte())
        for (f in developer) {
            buf.put(f.num.toByte())
            buf.put(f.size.toByte())
            buf.put(0) // developer_data_index
        }
        return buf.array()
    }

    /** developer_data_id, a field_description of every field and the definition of the record that has them. */
    private fun strydDefinitions(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(definition(8, 207, listOf(FitFieldDef(1, 16, 0x0D), FitFieldDef(4, 4, 0x86), FitFieldDef(3, 1, 0x02))))
        out.write(ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            .put(8).put(STRYD_APP_ID).putInt(STRYD_APP_VERSION).put(0).array())
        out.write(definition(9, 206, listOf(FitFieldDef(3, NAME_SIZE, 0x07), FitFieldDef(8, UNITS_SIZE, 0x07),
            FitFieldDef(14, 2, 0x84), FitFieldDef(0, 1, 0x02), FitFieldDef(1, 1, 0x02), FitFieldDef(2, 1, 0x02),
            FitFieldDef(15, 1, 0x02))))
        for (f in STRYD_FIELDS) {
            out.write(ByteBuffer.allocate(7 + NAME_SIZE + UNITS_SIZE).order(ByteOrder.LITTLE_ENDIAN)
                .put(9).put(f.title.toByteArray().copyOf(NAME_SIZE)).put(f.units.toByteArray().copyOf(UNITS_SIZE))
                .putShort(20).put(0).put(f.num.toByte()).put(f.baseType.toByte()).put(f.native.toByte()).array())
        }
        out.write(definition(7, 20, STRYD_RECORD_FIELDS, STRYD_FIELDS))
        return out.toByteArray()
    }

    private fun java.io.ByteArrayOutputStream.write(bytes: ByteArray) = write(bytes, 0, bytes.size)

    private fun writeFileIdData(timeMs: Long) {
        val buf = ByteBuffer.allocate(14 + DEVICE_NAME_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x00.toByte()) // local 0
        buf.put(4.toByte())    // activity
        buf.putShort(255.toShort()) // development manufacturer
        buf.putShort(1.toShort())   // product
        buf.putInt(1)               // serial
        buf.putInt(FitProtocol.toFitTimestamp(timeMs).toInt())
        buf.put(deviceNameBytes())  // product_name
        val arr = buf.array()
        writeFully(arr)
        dataEndOffset += arr.size
    }

    // The creator device message that most readers, Strava included, take the device name from.
    private fun writeDeviceInfo() {
        writeDefinition(10, 23, DEVICE_INFO_FIELDS)
        val buf = ByteBuffer.allocate(1 + 1 + 2 + 1 + DEVICE_NAME_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x0A.toByte()) // local 10
        buf.put(0.toByte())    // device_index: creator
        buf.putShort(255.toShort()) // development manufacturer
        buf.put(5.toByte())    // source_type: local
        buf.put(deviceNameBytes()) // product_name
        val arr = buf.array()
        writeFully(arr)
        dataEndOffset += arr.size
    }

    // Null-terminated, truncated to the fixed field size.
    private fun deviceNameBytes(): ByteArray =
        productName.toByteArray().copyOf(DEVICE_NAME_SIZE).also { it[DEVICE_NAME_SIZE - 1] = 0 }

    // Standard FIT sport message, present even if the session/lap trailer was never written.
    private fun writeSport() {
        writeDefinition(6, 12, listOf(FitFieldDef(0, 1, 0x00), FitFieldDef(1, 1, 0x00)))
        writeFully(byteArrayOf(6, sport.fitSport.toByte(), subSport.toByte()))
        dataEndOffset += 3
    }

    private fun writeEventData(timeMs: Long, eventType: Int) {
        val buf = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x01.toByte()) // local 1
        buf.putInt(FitProtocol.toFitTimestamp(timeMs).toInt())
        buf.put(0.toByte()) // timer event
        buf.put(eventType.toByte())
        val arr = buf.array()
        writeFully(arr)
        timer.event(timeMs, eventType == 0)
        events += TimerEvent(timeMs, eventType == 0)
        dataEndOffset += arr.size
    }

    private fun encodeRecord(r: FitRecord): ByteArray {
        val stryd = r.stryd
        val buf = ByteBuffer.allocate(if (stryd == null) FitProtocol.RECORD_DATA_SIZE else FitProtocol.STRYD_DATA_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
        buf.put(if (stryd == null) 2 else 7) // local type
        buf.putInt(FitProtocol.toFitTimestamp(r.timestampMs).toInt())
        buf.putInt(FitProtocol.toSemicircles(r.lat))
        buf.putInt(FitProtocol.toSemicircles(r.lon))
        buf.putInt((r.distanceMeters * 100.0).roundToLong().coerceAtLeast(0L).toInt())
        val altEncoded = r.altitudeMeters?.let { ((it + 500.0) * 5.0).roundToLong().coerceIn(0L, 0xFFFFFFFEL) }
            ?: 0xFFFFFFFFL
        buf.putInt(altEncoded.toInt())
        buf.putInt((r.speedMps * 1000.0).roundToLong().coerceAtLeast(0L).toInt())
        buf.putShort((r.power?.coerceIn(0, 65534) ?: 0xFFFF).toShort())
        buf.put((r.heartRate?.coerceIn(0, 254) ?: 0xFF).toByte())
        buf.put((r.cadence?.coerceIn(0, 254) ?: 0xFF).toByte())
        buf.put((r.temperatureC?.coerceIn(-127, 126) ?: 0x7F).toByte())
        if (stryd != null) {
            // A foot that stands has neither; the standard fields leave that out, as the watch does.
            buf.putShort(tenths(stryd.groundTimeMs?.takeIf { it > 0 }?.toDouble()).toShort())
            buf.putShort(tenths(stryd.oscillationCm?.takeIf { it > 0.0 }?.times(10.0)).toShort())
            buf.putShort((r.power?.coerceIn(0, 65534) ?: 0xFFFF).toShort())
            buf.putShort((stryd.formWatts?.coerceIn(0, 65534) ?: 0xFFFF).toShort())
            if (stryd.stiffness != null) buf.putFloat(stryd.stiffness.toFloat()) else buf.putInt(-1)
            buf.put((stryd.airWatts?.coerceIn(0, 254) ?: 0xFF).toByte())
            buf.put((stryd.humidity?.coerceIn(0, 254) ?: 0xFF).toByte())
            buf.put((stryd.temperatureC?.coerceIn(-127, 126) ?: 0x7F).toByte())
            buf.put((stryd.impact?.coerceIn(0, 254) ?: 0xFF).toByte())
        }
        return buf.array()
    }

    // The standard fields keep ms and mm in tenths.
    private fun tenths(value: Double?) =
        if (value == null || value.isNaN()) 0xFFFF else (value * 10.0).roundToInt().coerceIn(0, 65534)

    private fun averageGround(records: List<FitRecord>) =
        tenths(records.mapNotNull { it.stryd?.groundTimeMs?.takeIf { ms -> ms > 0 } }.average())

    private fun averageOscillation(records: List<FitRecord>) =
        tenths(records.mapNotNull { it.stryd?.oscillationCm?.takeIf { cm -> cm > 0.0 } }.average() * 10.0)

    // A stop right at a kilometer leaves nothing for one more lap.
    private fun List<LapCut>.dropEmptyTail(): List<LapCut> =
        if (size > 1 && last().meters < 0.01 && last().timerMs < 1_000L) dropLast(1) else this

    private fun writeLap(index: Int, lap: LapCut) {
        val hrs = lap.records.mapNotNull { it.heartRate }
        val pwrs = lap.records.mapNotNull { it.power }
        val avgSpd = if (lap.timerMs > 0) lap.meters / (lap.timerMs / 1000.0) else 0.0
        val maxSpd = lap.records.maxOfOrNull { it.speedMps } ?: 0.0
        val buf = ByteBuffer.allocate(1 + LAP_FIELDS.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x03.toByte())
        buf.putShort(index.toShort())
        buf.putInt(FitProtocol.toFitTimestamp(lap.endMs).toInt())
        buf.putInt(FitProtocol.toFitTimestamp(lap.startMs).toInt())
        buf.putInt((lap.endMs - lap.startMs).coerceAtLeast(lap.timerMs).toInt())
        buf.putInt(lap.timerMs.toInt())
        buf.putInt((lap.meters * 100.0).roundToLong().toInt())
        buf.putInt((avgSpd * 1000.0).roundToLong().toInt())
        buf.putInt((maxSpd * 1000.0).roundToLong().toInt())
        buf.putShort((pwrs.averageOrNull() ?: 0xFFFF).toShort())
        buf.putShort((pwrs.maxOrNull() ?: 0xFFFF).toShort())
        buf.putShort(lap.ascentMeters.roundToInt().coerceIn(0, 65534).toShort())
        buf.putShort(lap.descentMeters.roundToInt().coerceIn(0, 65534).toShort())
        buf.putShort(averageGround(lap.records).toShort())
        buf.putShort(averageOscillation(lap.records).toShort())
        buf.put(9.toByte()) // lap
        buf.put(1.toByte()) // stop
        buf.put((hrs.averageOrNull() ?: 0xFF).toByte())
        buf.put((hrs.maxOrNull() ?: 0xFF).toByte())
        buf.put((lap.records.mapNotNull { it.cadence }.averageOrNull() ?: 0xFF).toByte())
        buf.put((if (lap.byDistance) 2 else 7).toByte()) // lap_trigger: distance or session_end
        buf.put(sport.fitSport.toByte())
        val arr = buf.array()
        writeFully(arr)
        dataEndOffset += arr.size
    }

    private fun writeSessionData(
        endMs: Long, startMs: Long, elapsedMs: Long, timerMs: Long, distM: Double,
        avgSpd: Double, maxSpd: Double, avgPwr: Int, maxPwr: Int,
        ascent: Int, descent: Int, avgGround: Int, avgOscillation: Int, fitSport: Int, avgHr: Int, maxHr: Int, avgCad: Int, avgTemp: Int, laps: Int
    ) {
        val buf = ByteBuffer.allocate(53).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x04.toByte())
        buf.putInt(FitProtocol.toFitTimestamp(endMs).toInt())
        buf.putInt(FitProtocol.toFitTimestamp(startMs).toInt())
        buf.putInt(elapsedMs.toInt())
        buf.putInt(timerMs.toInt())
        buf.putInt((distM * 100.0).roundToLong().toInt())
        buf.putInt((avgSpd * 1000.0).roundToLong().toInt())
        buf.putInt((maxSpd * 1000.0).roundToLong().toInt())
        buf.putShort(avgPwr.toShort())
        buf.putShort(maxPwr.toShort())
        buf.putShort(ascent.toShort())
        buf.putShort(descent.toShort())
        buf.putShort(0.toShort()) // first_lap_index
        buf.putShort(laps.toShort()) // num_laps
        buf.putShort(avgGround.toShort())
        buf.putShort(avgOscillation.toShort())
        buf.put(9.toByte()) // lap
        buf.put(1.toByte()) // stop
        buf.put(fitSport.toByte())
        buf.put(subSport.toByte())
        buf.put(avgHr.toByte())
        buf.put(maxHr.toByte())
        buf.put(avgCad.toByte())
        buf.put(avgTemp.toByte())
        val arr = buf.array()
        writeFully(arr)
        dataEndOffset += arr.size
    }

    private fun writeActivityData(endMs: Long, timerMs: Long) {
        val buf = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x05.toByte())
        buf.putInt(FitProtocol.toFitTimestamp(endMs).toInt())
        buf.putInt(timerMs.toInt())
        buf.putShort(1.toShort()) // num_sessions
        buf.put(0.toByte()) // manual
        buf.put(26.toByte()) // activity
        buf.put(1.toByte()) // stop
        val arr = buf.array()
        writeFully(arr)
        dataEndOffset += arr.size
    }

    private fun writeFully(bytes: ByteArray) {
        val buf = ByteBuffer.wrap(bytes)
        while (buf.hasRemaining()) {
            channel.write(buf)
        }
    }

    private companion object {
        const val NAME_SIZE = 24
        const val UNITS_SIZE = 8
    }
}

/**
 * CRC of a growing FIT file without rereading it on every record. The header ends with its own CRC, which
 * makes the CRC of the whole header zero, so the count starts after it whatever size the header declares.
 * A rewritten record costs only the bytes since the block it is in.
 */
internal class RunningCrc(private val channel: FileChannel) {
    private var end = START
    private var value = 0
    // CRC of the data before each block.
    private val blocks = mutableListOf(0)
    private val buffer = ByteBuffer.allocate(BLOCK)

    fun changedAt(offset: Long) {
        if (offset >= end) return
        val block = ((offset - START).coerceAtLeast(0L) / BLOCK).toInt()
        end = START + block.toLong() * BLOCK
        value = blocks[block]
        while (blocks.size > block + 1) blocks.removeAt(blocks.lastIndex)
    }

    fun upTo(length: Long): Int {
        while (end < length) {
            val blockEnd = START + blocks.size.toLong() * BLOCK
            buffer.clear()
            buffer.limit((minOf(length, blockEnd) - end).toInt())
            channel.position(end)
            val read = channel.read(buffer)
            if (read <= 0) break
            value = FitProtocol.crc16(buffer.array(), 0, read, value)
            end += read
            if (end == blockEnd) blocks.add(value)
        }
        return value
    }

    private companion object {
        const val START = FitProtocol.HEADER_SIZE.toLong()
        const val BLOCK = 4096
    }
}

/**
 * Parses an existing FIT file (either finalized or interrupted mid-recording)
 * so we can resume appending to it or inspect its contents in tests/probes.
 */
object FitReader {
    // Developer fields follow the standard ones. The only developer in our files is Stryd.
    private data class Def(val globalMesg: Int, val arch: Int, val fields: List<FitFieldDef>, val developer: List<FitFieldDef>) {
        val dataSize get() = fields.sumOf { it.size } + developer.sumOf { it.size }
    }

    fun read(channel: FileChannel, fileName: String? = null): FitSummary {
        val size = channel.size()
        require(size >= FitProtocol.HEADER_SIZE) { "FIT file too small: $size" }
        require(size <= Int.MAX_VALUE) { localized(R.string.recording_fit_too_large) }
        val all = ByteArray(size.toInt())
        val buf = ByteBuffer.wrap(all)
        channel.position(0)
        while (buf.hasRemaining()) {
            if (channel.read(buf) <= 0) throw java.io.EOFException(localized(R.string.recording_fit_read_failed))
        }
        val headerSize = all[0].toInt() and 0xFF
        require(headerSize >= 12 && size >= headerSize) { "Invalid FIT headerSize=$headerSize" }
        require(all[8] == '.'.code.toByte() && all[9] == 'F'.code.toByte() &&
            all[10] == 'I'.code.toByte() && all[11] == 'T'.code.toByte()) { "Missing .FIT magic" }

        val bb = ByteBuffer.wrap(all).order(ByteOrder.LITTLE_ENDIAN)
        val declaredDataSize = bb.getInt(4).toLong() and 0xFFFFFFFFL
        val expectedEnd = (headerSize + declaredDataSize).coerceAtMost(size)
        val crcValid = if (size >= headerSize + declaredDataSize + 2) {
            val expectedCrc = bb.getShort((headerSize + declaredDataSize).toInt()).toInt() and 0xFFFF
            val actualCrc = FitProtocol.crc16(all, 0, (headerSize + declaredDataSize).toInt())
            expectedCrc == actualCrc
        } else false

        var status = when {
            headerSize != FitProtocol.HEADER_SIZE -> FitReadStatus.UNSUPPORTED
            FitProtocol.crc16(all, 0, headerSize) != 0 -> FitReadStatus.CORRUPT
            size < headerSize + declaredDataSize + 2 -> FitReadStatus.TRUNCATED
            !crcValid || size != headerSize + declaredDataSize + 2 -> FitReadStatus.CORRUPT
            else -> FitReadStatus.COMPLETE
        }
        val defs = HashMap<Int, Def>()
        val records = mutableListOf<FitRecord>()
        // Pre-sport-message files only have the type in their name until finalized.
        var sport = when (fileName?.substringBeforeLast('.')?.substringAfter("Stride_")?.substringBefore('_')) {
            "ride" -> WorkoutSport.BIKE
            "walk" -> WorkoutSport.WALK
            else -> WorkoutSport.RUN
        }
        val timer = FitTimer()
        val events = mutableListOf<TimerEvent>()
        val laps = mutableListOf<FitLap>()
        var hasSportMessage = false
        var subSport = 0
        var sessionTimer: Long? = null
        var startTimeMs = 0L
        var appendOffset = headerSize.toLong()
        var stopOffset: Long? = null
        var wasFinalized = false
        var pos = headerSize

        while (pos < expectedEnd) {
            val msgStart = pos
            val header = all[pos].toInt() and 0xFF
            pos++
            if ((header and 0x80) != 0) {
                status = FitReadStatus.UNSUPPORTED
                break
            }
            val isDef = (header and 0x40) != 0
            val hasDev = (header and 0x20) != 0
            val local = header and 0x0F
            if (isDef) {
                if (pos + 5 > expectedEnd) { pos = msgStart; break }
                pos++ // reserved
                val arch = all[pos++].toInt() and 0xFF
                val gLo = all[pos++].toInt() and 0xFF
                val gHi = all[pos++].toInt() and 0xFF
                val global = if (arch == 0) (gHi shl 8) or gLo else (gLo shl 8) or gHi
                val numFields = all[pos++].toInt() and 0xFF
                if (pos + numFields * 3 > expectedEnd) { pos = msgStart; break }
                val fields = ArrayList<FitFieldDef>(numFields)
                repeat(numFields) {
                    val num = all[pos++].toInt() and 0xFF
                    val fSize = all[pos++].toInt() and 0xFF
                    val base = all[pos++].toInt() and 0xFF
                    fields.add(FitFieldDef(num, fSize, base))
                }
                val developer = ArrayList<FitFieldDef>()
                if (hasDev) {
                    val count = if (pos < expectedEnd) all[pos++].toInt() and 0xFF else -1
                    if (count < 0 || pos + count * 3 > expectedEnd) { pos = msgStart; break }
                    repeat(count) {
                        developer.add(FitFieldDef(all[pos].toInt() and 0xFF, all[pos + 1].toInt() and 0xFF, 0))
                        pos += 3
                    }
                }
                if (hasDev && global != 20 || arch != 0 || global !in setOf(0, 12, 18, 19, 20, 21, 23, 34, 206, 207)) {
                    status = FitReadStatus.UNSUPPORTED
                    break
                }
                defs[local] = Def(global, arch, fields, developer)
                if (global in setOf(18, 19, 34)) {
                    wasFinalized = true
                } else if (!wasFinalized) {
                    appendOffset = pos.toLong()
                }
            } else {
                val def = defs[local]
                if (def == null) {
                    status = FitReadStatus.UNSUPPORTED
                    break
                }
                if (pos + def.dataSize > expectedEnd) { pos = msgStart; break }
                val dataBuf = ByteBuffer.wrap(all, pos, def.dataSize).slice()
                    .order(if (def.arch == 0) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN)
                when (def.globalMesg) {
                    0 -> { // file_id
                        var off = 0
                        for (f in def.fields) {
                            if (f.num == 4 && f.size == 4) {
                                val ts = dataBuf.getInt(off).toLong() and 0xFFFFFFFFL
                                if (startTimeMs == 0L) startTimeMs = FitProtocol.fromFitTimestamp(ts)
                            }
                            off += f.size
                        }
                    }
                    12, 21 -> {
                        var off = 0
                        var at: Long? = null
                        var kind: Int? = null
                        var eventType: Int? = null
                        for (f in def.fields) {
                            if (f.num == 253 && f.size == 4) at = FitProtocol.fromFitTimestamp(dataBuf.getInt(off).toLong() and 0xFFFFFFFFL)
                            if (f.num == 0 && f.size == 1) kind = dataBuf.get(off).toInt() and 0xff
                            if (f.num == 1 && f.size == 1) eventType = dataBuf.get(off).toInt() and 0xff
                            off += f.size
                        }
                        if (def.globalMesg == 12 && kind != null) {
                            sport = WorkoutSport.fromFitSport(kind)
                            // Absent in the files of earlier versions.
                            subSport = eventType ?: 0
                            hasSportMessage = true
                        } else if (def.globalMesg == 21 && kind == 0 && at != null && eventType in listOf(0, 1, 4)) {
                            stopOffset = if (eventType == 4) msgStart.toLong() else null
                            events += TimerEvent(at, eventType == 0)
                            timer.event(at, eventType == 0, records.lastOrNull()?.timestampMs)
                        }
                    }
                    20 -> { // record
                        var ts = 0L
                        var lat = Double.NaN
                        var lon = Double.NaN
                        var dist = 0.0
                        var alt: Double? = null
                        var spd = 0.0
                        var pwr: Int? = null
                        var hr: Int? = null
                        var cad: Int? = null
                        var temp: Int? = null
                        var ground: Int? = null
                        var oscillation: Double? = null
                        var off = 0
                        for (f in def.fields) {
                            when (f.num) {
                                253 -> if (f.size == 4) ts = FitProtocol.fromFitTimestamp(dataBuf.getInt(off).toLong() and 0xFFFFFFFFL)
                                0 -> if (f.size == 4) {
                                    val raw = dataBuf.getInt(off)
                                    if (raw != FitProtocol.NO_POSITION) lat = FitProtocol.fromSemicircles(raw)
                                }
                                1 -> if (f.size == 4) {
                                    val raw = dataBuf.getInt(off)
                                    if (raw != FitProtocol.NO_POSITION) lon = FitProtocol.fromSemicircles(raw)
                                }
                                5 -> if (f.size == 4) {
                                    val raw = dataBuf.getInt(off).toLong() and 0xFFFFFFFFL
                                    if (raw != 0xFFFFFFFFL) dist = raw / 100.0
                                }
                                78 -> if (f.size == 4) {
                                    val raw = dataBuf.getInt(off).toLong() and 0xFFFFFFFFL
                                    if (raw != 0xFFFFFFFFL) alt = raw / 5.0 - 500.0
                                }
                                73 -> if (f.size == 4) {
                                    val raw = dataBuf.getInt(off).toLong() and 0xFFFFFFFFL
                                    if (raw != 0xFFFFFFFFL) spd = raw / 1000.0
                                }
                                7 -> if (f.size == 2) {
                                    val raw = dataBuf.getShort(off).toInt() and 0xFFFF
                                    if (raw != 0xFFFF) pwr = raw
                                }
                                3 -> if (f.size == 1) {
                                    val raw = dataBuf.get(off).toInt() and 0xFF
                                    if (raw != 0xFF) hr = raw
                                }
                                4 -> if (f.size == 1) {
                                    val raw = dataBuf.get(off).toInt() and 0xFF
                                    if (raw != 0xFF) cad = raw
                                }
                                13 -> if (f.size == 1) {
                                    val raw = dataBuf.get(off).toInt()
                                    if (raw != 0x7F) temp = raw
                                }
                                41 -> if (f.size == 2) {
                                    val raw = dataBuf.getShort(off).toInt() and 0xFFFF
                                    if (raw != 0xFFFF) ground = (raw / 10.0).roundToInt()
                                }
                                39 -> if (f.size == 2) {
                                    val raw = dataBuf.getShort(off).toInt() and 0xFFFF
                                    if (raw != 0xFFFF) oscillation = raw / 100.0
                                }
                            }
                            off += f.size
                        }
                        // Null only for a record without these fields: the writer tells the two sizes apart by it.
                        val stryd = if (def.developer.isEmpty()) null else {
                            var metrics = StrydMetrics(groundTimeMs = ground, oscillationCm = oscillation)
                            for (f in def.developer) {
                                val u8 = if (f.size == 1) (dataBuf.get(off).toInt() and 0xFF).takeIf { it != 0xFF } else null
                                metrics = when {
                                    f.num == 8 && f.size == 2 -> metrics.copy(formWatts = (dataBuf.getShort(off).toInt() and 0xFFFF).takeIf { it != 0xFFFF })
                                    f.num == 9 && f.size == 4 -> metrics.copy(stiffness = dataBuf.getFloat(off).takeIf { !it.isNaN() }?.toDouble())
                                    f.num == 11 -> metrics.copy(airWatts = u8)
                                    f.num == 15 -> metrics.copy(humidity = u8)
                                    f.num == 16 && f.size == 1 -> metrics.copy(temperatureC = dataBuf.get(off).toInt().takeIf { it != 0x7F })
                                    f.num == 24 -> metrics.copy(impact = u8)
                                    else -> metrics
                                }
                                off += f.size
                            }
                            metrics
                        }
                        // Without GPS a record has neither, half a position is not ours.
                        if (lat.isNaN() == lon.isNaN()) {
                            records.add(FitRecord(ts, lat, lon, alt, dist, spd, hr, cad, pwr, temp, msgStart.toLong(), stryd))
                        } else status = FitReadStatus.UNSUPPORTED
                    }
                    18, 19 -> { // session or lap
                        wasFinalized = true
                        if (def.globalMesg == 19) laps += readLap(def, dataBuf, laps.lastOrNull()?.endMeters ?: 0.0)
                        var off = 0
                        for (f in def.fields) {
                            if (def.globalMesg == 18 && f.num == 8 && f.size == 4) {
                                sessionTimer = dataBuf.getInt(off).toLong() and 0xFFFFFFFFL
                            }
                            if ((def.globalMesg == 18 && f.num == 5 || def.globalMesg == 19 && f.num == 25) && f.size == 1) {
                                sport = WorkoutSport.fromFitSport(dataBuf.get(off).toInt() and 0xFF)
                            }
                            off += f.size
                        }
                    }
                }
                pos += def.dataSize
                if (!wasFinalized) {
                    appendOffset = pos.toLong()
                }
            }
        }

        if (status == FitReadStatus.COMPLETE && pos != expectedEnd.toInt()) status = FitReadStatus.CORRUPT
        val climb = ClimbCounter()
        records.forEach { climb.add(it.altitudeMeters) }

        if (startTimeMs == 0L) startTimeMs = records.firstOrNull()?.timestampMs ?: System.currentTimeMillis()
        return FitSummary(
            sport = sport,
            startTimeMs = startTimeMs,
            records = records,
            totalDistanceMeters = records.lastOrNull()?.distanceMeters ?: 0.0,
            totalAscentMeters = climb.ascentMeters,
            totalDescentMeters = climb.descentMeters,
            appendOffset = appendOffset,
            wasFinalized = wasFinalized,
            crcValid = crcValid,
            timerMs = sessionTimer?.takeIf { hasSportMessage } ?: if (events.isEmpty()) recordsTimerMs(records)
                else timer.value(records.lastOrNull()?.timestampMs ?: startTimeMs),
            timerEvents = events, status = status, stopOffset = stopOffset,
            indoor = subSport != 0 && subSport == sport.indoorSubSport,
            track = sport == WorkoutSport.RUN && subSport == TRACK_SUB_SPORT,
            laps = laps
        )
    }

    private fun readLap(def: Def, data: ByteBuffer, startMeters: Double): FitLap {
        var start = 0L
        var end = 0L
        var timer = 0L
        var meters = 0.0
        var heart: Int? = null
        var off = 0
        for (f in def.fields) {
            val value = when (f.size) {
                4 -> (data.getInt(off).toLong() and 0xFFFFFFFFL).takeIf { it != 0xFFFFFFFFL }
                1 -> (data.get(off).toLong() and 0xFF).takeIf { it != 0xFFL }
                else -> null
            }
            if (value != null) when (f.num) {
                253 -> end = FitProtocol.fromFitTimestamp(value)
                2 -> start = FitProtocol.fromFitTimestamp(value)
                8 -> timer = value
                9 -> meters = value / 100.0
                15 -> heart = value.toInt()
            }
            off += f.size
        }
        return FitLap(start, end, timer, startMeters, meters, heart)
    }
}
