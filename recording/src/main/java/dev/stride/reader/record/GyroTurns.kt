package dev.stride.reader.record

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How far the phone has turned about the vertical, counter-clockwise in radians, from the gyroscope itself. The game
 * rotation vector of [TurnTracker] is useless on a run: the shaking of the steps throws it off by hundreds of degrees a
 * minute. Here the vertical is carried along in the phone's axes by the gyroscope and only slowly pulled to the
 * accelerometer. The shaking still adds a steady drift of a few degrees a second, [bendCorrections] takes it out.
 */
class GyroTurns {
    private var angle = 0.0
    // The vertical in the phone's axes. Zero before the first acceleration.
    private var gx = 0.0
    private var gy = 0.0
    private var gz = 0.0
    private var ax = 0.0
    private var ay = 0.0
    private var az = 0.0
    private var lastNs = 0L

    /** In m/s² with gravity. */
    fun acceleration(x: Double, y: Double, z: Double) {
        ax = x
        ay = y
        az = z
        if (gx == 0.0 && gy == 0.0 && gz == 0.0) settle(x, y, z)
    }

    /** In rad/s. Returns the turn since the start, null while the vertical is not known. */
    fun rotation(timeNs: Long, x: Double, y: Double, z: Double): Double? {
        if (gx == 0.0 && gy == 0.0 && gz == 0.0) return null
        val dt = if (lastNs == 0L) 0.0 else ((timeNs - lastNs) / 1e9).coerceIn(0.0, MAX_STEP_S)
        lastNs = timeNs
        angle += (x * gx + y * gy + z * gz) * dt
        // The vertical stands still, so in the phone's axes it turns the other way.
        val rate = sqrt(x * x + y * y + z * z)
        var vx = gx
        var vy = gy
        var vz = gz
        if (rate * dt > 1e-9) {
            val ux = x / rate
            val uy = y / rate
            val uz = z / rate
            val c = cos(rate * dt)
            val s = sin(rate * dt)
            val along = (ux * gx + uy * gy + uz * gz) * (1 - c)
            vx = gx * c - (uy * gz - uz * gy) * s + ux * along
            vy = gy * c - (uz * gx - ux * gz) * s + uy * along
            vz = gz * c - (ux * gy - uy * gx) * s + uz * along
        }
        val pull = dt / SETTLE_S
        settle(vx + pull * (ax / GRAVITY - vx), vy + pull * (ay / GRAVITY - vy), vz + pull * (az / GRAVITY - vz))
        return angle
    }

    private fun settle(x: Double, y: Double, z: Double) {
        val length = sqrt(x * x + y * y + z * z)
        if (length == 0.0) return
        gx = x / length
        gy = y / length
        gz = z / length
    }

    companion object {
        private const val SETTLE_S = 3.0
        private const val GRAVITY = 9.81
        private const val MAX_STEP_S = 0.1
        const val PERIOD_MS = 200L
    }
}

/** [GyroTurns] of the phone while an outdoor run is recorded, five values a second to [onTurn]. */
class GyroListener(context: Context, private val onTurn: (Long, Double) -> Unit) : SensorEventListener {
    private val manager: SensorManager = context.getSystemService(SensorManager::class.java)
    private val turns = GyroTurns()
    private var thread: HandlerThread? = null
    private var saidNs = 0L

    fun start() {
        if (thread != null) return
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        val acceleration = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val started = HandlerThread("StrideGyro").also { it.start() }
        thread = started
        val handler = Handler(started.looper)
        manager.registerListener(this, acceleration, PERIOD_US, handler)
        manager.registerListener(this, gyro, PERIOD_US, handler)
    }

    fun stop() {
        manager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val x = event.values[0].toDouble()
        val y = event.values[1].toDouble()
        val z = event.values[2].toDouble()
        if (event.sensor.type == Sensor.TYPE_ACCELEROMETER) return turns.acceleration(x, y, z)
        val angle = turns.rotation(event.timestamp, x, y, z) ?: return
        if (event.timestamp - saidNs < GyroTurns.PERIOD_MS * 1_000_000) return
        saidNs = event.timestamp
        onTurn(System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000, angle)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private companion object {
        // 200 Hz, the most without HIGH_SAMPLING_RATE_SENSORS. Slower the shaking is no longer followed.
        const val PERIOD_US = 5_000
    }
}
