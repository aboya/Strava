package dev.stride.reader.record

/**
 * Bike distance from the wheel sensor, with GPS while no packet has come. The counter of the sensor is a running
 * total, so its next packet brings the stretch already counted by GPS once more: those meters are subtracted.
 */
class WheelDistance {
    // Meters of the wheel not recorded yet.
    private var pending = 0.0
    // GPS meters recorded since the last packet.
    private var covered = 0.0
    private var seen = false
    private var anchored = false
    private var resumed = false

    /** The first point: nothing before it counts. */
    fun begin() {
        pending = 0.0
        covered = 0.0
        anchored = false
        resumed = false
    }

    /** From every fix, accepted or not. */
    fun add(sensors: SensorSnapshot) {
        if (sensors.wheelResumed) {
            forgetCovered()
            // GPS would add the way made during the pause.
            resumed = seen
        }
        sensors.bikeDistanceDeltaM?.let { pending += it }
        if (sensors.wheelAnchored) {
            forgetCovered()
            anchored = true
        }
        seen = seen || sensors.wheelAnchored || sensors.bikeDistanceDeltaM != null
    }

    /** What an accepted point adds, [gpsM] from the last one. */
    fun step(gpsM: Double): Double = when {
        resumed -> wheelM
        // The wheel may know only the end of this stretch.
        anchored -> maxOf(gpsM, wheelM)
        pending > 0.0 -> wheelM
        else -> gpsM
    }

    /** The point was recorded with [step] of the same [gpsM]. */
    fun taken(gpsM: Double) {
        covered = when {
            resumed || anchored -> 0.0
            pending > 0.0 -> (covered - pending).coerceAtLeast(0.0)
            else -> covered + gpsM
        }
        pending = 0.0
        anchored = false
        resumed = false
    }

    private val wheelM get() = (pending - covered).coerceAtLeast(0.0)

    private fun forgetCovered() {
        pending = wheelM
        covered = 0.0
    }
}
