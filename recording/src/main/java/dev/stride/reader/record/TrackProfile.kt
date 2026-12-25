package dev.stride.reader.record

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.stride.reader.Profile
import dev.stride.reader.parseProfile

/**
 * The charts of a recorded file, counted as those of a workout from the site. The indices of [Profile.streams] are
 * those of the records. Time is of the timer, without pauses. Null when the distance did not grow.
 */
fun FitSummary.profile(): Profile? {
    val data = JsonObject()
    fun stream(name: String, values: List<Number?>) {
        // A sensor that was never there gives no chart.
        if (values.any { it != null }) data.add(name, JsonArray(values.size).apply {
            for (value in values) add(value?.let(::JsonPrimitive) ?: JsonNull.INSTANCE)
        })
    }
    stream("distance", records.map { it.distanceMeters })
    stream("time", activeTimes(records, timerEvents, startTimeMs).map { it / 1000.0 })
    stream("altitude", records.map { it.altitudeMeters })
    stream("heartrate", records.map { it.heartRate })
    stream("watts", records.map { it.power })
    stream("cadence", records.map { it.cadence })
    stream("temp", records.map { it.temperatureC })
    return parseProfile(data.toString(), keepStreams = true)
}
