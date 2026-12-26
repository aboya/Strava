package dev.stride.reader.record

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * How far the phone has turned about the vertical since the start, counter-clockwise in radians, at [times] in ms of
 * wall clock. Only differences mean something: the zero is arbitrary. Between samples the turn is even.
 */
class TurnTrack(private val times: LongArray, private val angles: FloatArray) {
    val size get() = times.size

    /** Null where the sensor was silent around [from] or [to]. */
    fun between(from: Long, to: Long): Double? {
        val a = at(from) ?: return null
        val b = at(to) ?: return null
        return b - a
    }

    private fun at(time: Long): Double? {
        val i = times.binarySearch(time)
        if (i >= 0) return angles[i].toDouble()
        val next = -i - 1
        if (next == 0 || next == times.size) return null
        val gap = times[next] - times[next - 1]
        if (gap > MAX_GAP_MS) return null
        return angles[next - 1] + (angles[next] - angles[next - 1]).toDouble() * (time - times[next - 1]) / gap
    }

    companion object {
        private const val MAX_GAP_MS = 1_000L

        /** After the clock was set back only the samples later than all before it count. */
        fun of(samples: List<Pair<Long, Double>>): TurnTrack {
            val kept = ArrayList<Pair<Long, Double>>(samples.size)
            for (s in samples) if (kept.isEmpty() || s.first > kept.last().first) kept.add(s)
            return TurnTrack(LongArray(kept.size) { kept[it].first }, FloatArray(kept.size) { kept[it].second.toFloat() })
        }
    }
}

/**
 * Builds a [TurnTrack] from the game rotation vector, the phone's orientation from the gyroscope and gravity. It works
 * for any position of the phone: only the part of each rotation about the vertical counts. No compass, so no
 * disturbance from the bike; the slow drift does not matter over the seconds of a bend.
 */
class TurnTracker {
    private var times = LongArray(1024)
    private var angles = FloatArray(1024)
    private var size = 0
    private var angle = 0.0
    private var last: DoubleArray? = null

    @Synchronized fun clear() {
        size = 0
        angle = 0.0
        last = null
    }

    /** Vector part of a unit quaternion from the phone to the world, the sign does not matter. */
    @Synchronized fun add(timeMs: Long, x: Double, y: Double, z: Double, w: Double = sqrt((1 - x * x - y * y - z * z).coerceAtLeast(0.0))) {
        last?.let { (px, py, pz, pw) ->
            // The turn between the two about the world's vertical: the twist of q · p⁻¹.
            val dw = w * pw + x * px + y * py + z * pz
            val dz = -w * pz + z * pw - x * py + y * px
            angle += normal(2 * atan2(dz, dw))
        }
        last = doubleArrayOf(x, y, z, w)
        // The clock may be set back during a recording.
        if (size > 0 && timeMs - times[size - 1] < PERIOD_MS) return
        if (size == times.size) {
            times = times.copyOf(size * 2)
            angles = angles.copyOf(size * 2)
        }
        times[size] = timeMs
        angles[size++] = angle.toFloat()
    }

    @Synchronized fun track() = TurnTrack(times.copyOf(size), angles.copyOf(size))

    /** Only the tail from [fromMs] (with one sample before it for interpolation), so a live window stays cheap. */
    @Synchronized fun track(fromMs: Long): TurnTrack {
        var start = 0
        while (start < size && times[start] < fromMs) start++
        start = (start - 1).coerceAtLeast(0)
        return TurnTrack(times.copyOfRange(start, size), angles.copyOfRange(start, size))
    }

    companion object {
        private const val PERIOD_MS = 100L

        fun normal(radians: Double): Double {
            val turned = (radians + PI).mod(2 * PI) - PI
            return if (abs(turned) <= PI) turned else 0.0
        }
    }
}
