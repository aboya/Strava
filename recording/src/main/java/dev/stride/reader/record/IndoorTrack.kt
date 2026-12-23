package dev.stride.reader.record

/**
 * The points of a recording without GPS: one for every tick of the timer, with the values of the sensors and without
 * a position. The distance of a ride is what the wheel turned, on foot it is the speed of the footpod over time.
 * Without such a sensor it stays where it was.
 */
class IndoorTrack(initialRecords: List<FitRecord> = emptyList(), private var totalDistance: Double = 0.0) {
    private val points = initialRecords.toMutableList()
    private var lastMonoMs: Long? = null

    fun currentPoints(): List<FitRecord> = points.toList()

    /** [monoMs] does not jump when the phone's clock is set. */
    fun add(wallMs: Long, monoMs: Long, sport: WorkoutSport, sensors: SensorSnapshot): FitRecord {
        // The time of a pause does not count.
        val since = lastMonoMs.takeIf { !sensors.wheelResumed }
        lastMonoMs = monoMs
        val speed = (if (sport == WorkoutSport.BIKE) sensors.bikeSpeedMps else sensors.runSpeedMps) ?: 0.0
        totalDistance += if (sport == WorkoutSport.BIKE) sensors.bikeDistanceDeltaM ?: 0.0
            // A late tick must not stretch a speed past its lifetime.
            else speed * (since?.let { monoMs - it } ?: 0L).coerceIn(0L, SensorReadings.FRESH_MS) / 1000.0
        val record = FitRecord(
            timestampMs = wallMs,
            lat = Double.NaN,
            lon = Double.NaN,
            altitudeMeters = null,
            distanceMeters = totalDistance,
            speedMps = speed,
            heartRate = sensors.heartRate,
            cadence = sensors.cadence,
            power = sensors.power,
            temperatureC = sensors.temperatureC,
            stryd = sensors.stryd.takeIf { sport != WorkoutSport.BIKE }
        )
        points.add(record)
        return record
    }
}
