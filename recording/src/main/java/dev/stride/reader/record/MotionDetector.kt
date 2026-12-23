package dev.stride.reader.record

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Tells from the accelerometer whether the phone moves. Linear acceleration is without gravity and is preferred;
 * without that sensor the raw accelerometer is compared with gravity.
 */
class MotionDetector(private val linear: Boolean, private val available: Boolean) {
    @Volatile
    private var lastMotionMs = 0L

    // True when this sample is motion.
    fun linear(magnitude: Float, nowMs: Long): Boolean = (magnitude > 1.1f).also { if (it) lastMotionMs = nowMs }

    fun raw(deviationFromG: Float, nowMs: Long): Boolean = (deviationFromG > 1.2f).also { if (it && !linear) lastMotionMs = nowMs }

    // Null without a motion sensor: the filter then decides by GPS alone.
    fun moving(nowMs: Long): Boolean? = if (available) nowMs - lastMotionMs <= FRESH_MS else null

    fun ageMs(nowMs: Long): Long? = if (lastMotionMs > 0L) (nowMs - lastMotionMs).coerceAtLeast(0L) else null

    companion object {
        private const val FRESH_MS = 2_500L
        fun magnitude(v: FloatArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        fun deviationFromG(v: FloatArray) = abs(magnitude(v) - 9.81f)
    }
}
