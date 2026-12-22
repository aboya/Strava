package dev.stride.reader.record

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import dev.stride.reader.BuildConfig
import kotlin.math.sqrt

/**
 * Compass and motion sensors of a recording. The compass goes to TrackRecorder's state; motion tells
 * TrackFilter whether the phone moves. Gyroscope and barometer are read only for the
 * summaries in the debug log; the samples themselves are written by [ImuLogger].
 */
internal class MotionSensors(context: Context) : SensorEventListener {
    private val sensorManager: SensorManager = context.getSystemService(SensorManager::class.java)
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val linearAccelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val magSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
    private val gyroSensor: Sensor? = if (BuildConfig.DEBUG) sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) else null
    private val pressureSensor: Sensor? = if (BuildConfig.DEBUG) sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE) else null
    val hasCompass = rotationSensor != null || (accelSensor != null && magSensor != null)
    private val hasMotionSensor = linearAccelSensor != null || accelSensor != null
    val imuTracker = ImuIntervalTracker()
    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false
    @Volatile
    private var lastAccelMotionMs = 0L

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

    // Null without a motion sensor: the filter then decides by GPS alone.
    fun moving(nowMs: Long): Boolean? = if (hasMotionSensor) (nowMs - lastAccelMotionMs) <= 2_500L else null

    fun lastMotionAgeMs(nowMs: Long): Long? =
        if (BuildConfig.DEBUG && lastAccelMotionMs > 0L) (nowMs - lastAccelMotionMs).coerceAtLeast(0L) else null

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
                val deg = ((Math.toDegrees(ori[0].toDouble()) + 360.0) % 360.0).toFloat()
                TrackRecorder.update { it.copy(compassAzimuthDeg = deg, hasCompass = true) }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                val triggered = mag > 1.1f
                if (triggered) lastAccelMotionMs = now
                if (BuildConfig.DEBUG) {
                    imuTracker.recordLinearAccel(mag, triggered)
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, lastAccel, 0, 3)
                hasAccel = true
                val mag = sqrt(lastAccel[0] * lastAccel[0] + lastAccel[1] * lastAccel[1] + lastAccel[2] * lastAccel[2])
                val devFromG = kotlin.math.abs(mag - 9.81f)
                val triggered = linearAccelSensor == null && devFromG > 1.2f
                if (triggered) lastAccelMotionMs = now
                if (BuildConfig.DEBUG) {
                    imuTracker.recordAccel(devFromG, devFromG > 1.2f)
                }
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
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                imuTracker.recordGyro(mag)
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
