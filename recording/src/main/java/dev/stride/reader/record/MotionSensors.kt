package dev.stride.reader.record

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock

/**
 * Compass and motion sensors of a recording. The compass goes to TrackRecorder's state; motion tells
 * TrackFilter whether the phone moves; [turns] go to the smoothing at the end. Gyroscope and barometer are read only for the
 * summaries in the debug log; the samples themselves are written by [ImuLogger].
 */
class MotionSensors(context: Context) : SensorEventListener {
    private val sensorManager: SensorManager = context.getSystemService(SensorManager::class.java)
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val linearAccelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val magSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val gyroSensor: Sensor? = if (BuildConfig.DEBUG) sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) else null
    private val pressureSensor: Sensor? = if (BuildConfig.DEBUG) sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) else null
    private val turnSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    val turns = TurnTracker()
    // Time in ms and the matrix from the phone's axes to east, north and up.
    var onAttitude: ((Long, FloatArray) -> Unit)? = null
    val hasCompass = rotationSensor != null || (accelSensor != null && magSensor != null)
    private val motion = MotionDetector(linear = linearAccelSensor != null, available = linearAccelSensor != null || accelSensor != null)
    val imuTracker = ImuIntervalTracker()
    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false

    // Android delivers at the rate of the fastest listener, and in debug ImuLogger asks for 200 Hz.
    private var lastRotationNs = 0L
    private var lastMagNs = 0L

    // For the map before a recording.
    fun startCompass() {
        if (rotationSensor != null) {
            sensorManager.registerListener(this, rotationSensor, SensorManager.SENSOR_DELAY_UI)
        } else if (hasCompass) {
            sensorManager.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_UI)
            sensorManager.registerListener(this, magSensor, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun start() {
        turns.clear()
        turnSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        linearAccelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        magSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (BuildConfig.DEBUG) {
            gyroSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            pressureSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
    }

    fun stop() {
        runCatching { sensorManager.unregisterListener(this) }
    }

    fun moving(nowMs: Long): Boolean? = motion.moving(nowMs)

    fun lastMotionAgeMs(nowMs: Long): Long? = if (BuildConfig.DEBUG) motion.ageMs(nowMs) else null

    fun hardware(): Map<String, Any?> {
        fun sensorMeta(s: Sensor?): Map<String, Any?>? = s?.let {
            mapOf(
                "name" to it.name,
                "vendor" to it.vendor,
                "minDelayUs" to it.minDelay,
                "maxDelayUs" to it.maxDelay,
                "resolution" to it.resolution,
                "maxRange" to it.maximumRange
            )
        }
        return mapOf(
            "rotationVector" to sensorMeta(rotationSensor),
            "accelerometer" to sensorMeta(accelSensor),
            "linearAcceleration" to sensorMeta(linearAccelSensor),
            "magneticField" to sensorMeta(magSensor),
            "gyroscope" to sensorMeta(gyroSensor),
            "pressure" to sensorMeta(pressureSensor)
        )
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                if (event.timestamp - lastRotationNs < COMPASS_PERIOD_NS) return
                lastRotationNs = event.timestamp
                val rot = FloatArray(9)
                val ori = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rot, event.values)
                SensorManager.getOrientation(rot, ori)
                onAttitude?.invoke(now - (SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L, rot)
                val deg = ((Math.toDegrees(ori[0].toDouble()) + 360.0) % 360.0).toFloat()
                TrackRecorder.update { it.copy(compassAzimuthDeg = deg, hasCompass = true) }
            }
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                val q = event.values
                val x = q[0].toDouble()
                val y = q[1].toDouble()
                val z = q[2].toDouble()
                val at = now - (SystemClock.elapsedRealtimeNanos() - event.timestamp) / 1_000_000L
                if (q.size > 3) turns.add(at, x, y, z, q[3].toDouble()) else turns.add(at, x, y, z)
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val magnitude = MotionDetector.magnitude(event.values)
                val triggered = motion.linear(magnitude, now)
                if (BuildConfig.DEBUG) imuTracker.recordLinearAccel(magnitude, triggered)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, lastAccel, 0, 3)
                hasAccel = true
                val deviation = MotionDetector.deviationFromG(lastAccel)
                val triggered = motion.raw(deviation, now)
                if (BuildConfig.DEBUG) imuTracker.recordAccel(deviation, triggered)
                if (rotationSensor == null && hasMag) updateFallbackCompass()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                if (event.timestamp - lastMagNs < COMPASS_PERIOD_NS) return
                lastMagNs = event.timestamp
                System.arraycopy(event.values, 0, lastMag, 0, 3)
                hasMag = true
                if (rotationSensor == null && hasAccel) updateFallbackCompass()
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (!BuildConfig.DEBUG) return
                imuTracker.recordGyro(MotionDetector.magnitude(event.values))
            }
            Sensor.TYPE_PRESSURE -> {
                if (!BuildConfig.DEBUG) return
                val hpa = event.values[0]
                imuTracker.recordBaro(hpa)
            }
        }
    }

    private fun updateFallbackCompass() {
        val r = FloatArray(9)
        val i = FloatArray(9)
        val ori = FloatArray(3)
        if (SensorManager.getRotationMatrix(r, i, lastAccel, lastMag)) {
            SensorManager.getOrientation(r, ori)
            val deg = ((Math.toDegrees(ori[0].toDouble()) + 360.0) % 360.0).toFloat()
            TrackRecorder.update { it.copy(compassAzimuthDeg = deg, hasCompass = true) }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private companion object {
        const val COMPASS_PERIOD_NS = 50_000_000L
    }
}
