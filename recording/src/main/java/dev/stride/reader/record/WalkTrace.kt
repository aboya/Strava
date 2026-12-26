package dev.stride.reader.record

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * What [compassCorrections] of a walk and [bendCorrections] of a run need and the FIT file does not keep, on disk while
 * they are recorded: fused and raw GNSS fixes and the attitude of the phone, or on a run its turns. About 0.4 MB an hour
 * for a walk and 0.9 MB for a run. It lies next to the FIT file under the name
 * of the first one, so a recording continued after the process was killed goes on in the same file. Deleted once the
 * finished FIT file is in place.
 *
 * Little-endian records of [RECORD_BYTES]: `int64` time in ms, `int32` kind, 24 bytes of values. The first is a header.
 * [later] takes the writes off the caller's thread, in order.
 */
class WalkTrace(private val handle: FitFileHandle, private val later: (() -> Unit) -> Unit) {
    private var buffer = newBuffer()
    private var closed = false
    private var second = Long.MIN_VALUE
    private val rows = DoubleArray(6)
    private var samples = 0

    init {
        // A killed process may leave a torn record at the end.
        val size = handle.channel.size()
        val whole = size - size % RECORD_BYTES
        if (whole != size) handle.channel.truncate(whole)
        handle.channel.position(whole)
        if (whole == 0L) {
            put(MAGIC, HEADER) { putInt(VERSION) }
            write(take())
        }
    }

    @Synchronized fun fix(fix: LocationFix) {
        if (closed) return
        if (TrackSourceSelector.isFused(fix.source)) put(fix.fixWallMs, FUSED) {
            putDouble(fix.lat).putDouble(fix.lon)
            putFloat(fix.speedMps?.toFloat() ?: Float.NaN).putFloat(fix.bearingDeg ?: Float.NaN)
        } else if (fix.source == TrackLogWriter.SOURCE_GPS) put(fix.fixWallMs, RAW) {
            putFloat(fix.accuracyMeters).putDouble(fix.lat).putDouble(fix.lon)
        }
    }

    /** [matrix] turns the phone's axes to east, north and up, row by row. Written as one average a second. */
    @Synchronized fun attitude(timeMs: Long, matrix: FloatArray) {
        if (closed) return
        val now = Math.floorDiv(timeMs, 1000L)
        if (now != second) putAttitude()
        second = now
        for (i in rows.indices) rows[i] += matrix[i].toDouble()
        samples++
    }

    /** The turn of the phone from [GyroTurns], only on a run: by it the reader knows one. */
    @Synchronized fun turn(timeMs: Long, radians: Double) {
        if (!closed) put(timeMs, TURN) { putDouble(radians) }
    }

    private fun putAttitude() {
        if (samples > 0) put(second * 1000, ATTITUDE) { for (sum in rows) putFloat((sum / samples).toFloat()) }
        rows.fill(0.0)
        samples = 0
    }

    private fun put(timeMs: Long, kind: Int, values: ByteBuffer.() -> Unit) {
        val end = buffer.position() + RECORD_BYTES
        buffer.putLong(timeMs).putInt(kind).values()
        while (buffer.position() < end) buffer.put(0)
        if (buffer.remaining() < RECORD_BYTES) {
            val full = take()
            later { write(full) }
        }
    }

    private fun take(): ByteBuffer = buffer.also {
        it.flip()
        buffer = newBuffer()
    }

    // A full disk leaves the walk without the correction, not without the track.
    private fun write(full: ByteBuffer) {
        runCatching { while (full.hasRemaining()) handle.channel.write(full) }
    }

    /** On the thread of [later], after everything handed to it. */
    @Synchronized fun close() {
        if (closed) return
        putAttitude()
        write(take())
        closed = true
        handle.close()
    }

    companion object {
        const val RECORD_BYTES = 36
        // "STRWALK1" as a little-endian number.
        const val MAGIC = 0x314B4C4157525453L
        const val VERSION = 1
        const val HEADER = 0
        const val FUSED = 1
        const val RAW = 2
        const val ATTITUDE = 3
        const val TURN = 4
        // Ten seconds of a walk, four of a run: that much is lost with the process.
        private const val BUFFERED = 30

        private fun newBuffer() = ByteBuffer.allocate(RECORD_BYTES * BUFFERED).order(ByteOrder.LITTLE_ENDIAN)

        /** How many records of each kind are on disk, for the probe. */
        fun counts(stream: InputStream): Map<String, Int> {
            val bytes = stream.readBytes()
            val records = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val kinds = (1 until bytes.size / RECORD_BYTES).groupingBy { records.getInt(it * RECORD_BYTES + 8) }.eachCount()
            return mapOf("fused" to FUSED, "raw" to RAW, "attitude" to ATTITUDE, "turn" to TURN).mapValues { kinds[it.value] ?: 0 }
        }

        /** The corrections for the walk or run whose trace this is. */
        fun corrections(stream: InputStream): CompassResult {
            val bytes = stream.readBytes()
            val records = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bytes.size >= RECORD_BYTES && records.getLong(0) == MAGIC && records.getInt(12) == VERSION) { "walk_header" }
            val fused = mutableListOf<CourseFix>()
            val raw = mutableListOf<TrackObservation>()
            val turns = mutableListOf<Pair<Long, Double>>()
            val attitude = PhoneAttitude()
            for (i in 1 until bytes.size / RECORD_BYTES) {
                val at = i * RECORD_BYTES
                val time = records.getLong(at)
                val values = at + 12
                when (records.getInt(at + 8)) {
                    FUSED -> fused.add(CourseFix(time, records.getDouble(values), records.getDouble(values + 8),
                        records.getFloat(values + 16).takeUnless { it.isNaN() }?.toDouble(),
                        records.getFloat(values + 20).takeUnless { it.isNaN() }?.toDouble()))
                    RAW -> raw.add(TrackObservation(time, records.getDouble(values + 4), records.getDouble(values + 12),
                        records.getFloat(values).toDouble()))
                    TURN -> turns.add(time to records.getDouble(values))
                    ATTITUDE -> attitude.addRows(time, FloatArray(6) { records.getFloat(values + it * 4) })
                }
            }
            if (turns.isNotEmpty()) return bendCorrections(fused.map { TrackObservation(it.timeMs, it.lat, it.lon, 0.0) }, raw,
                TurnTrack.of(turns))
            return compassCorrections(fused, raw.map { it.timeMs to it.sigmaM }, attitude, WorkoutSport.WALK)
        }
    }
}
