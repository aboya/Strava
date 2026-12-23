package dev.stride.reader.record

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * What the record screen shows before the start: the cursor on the map, the compass and the values of the
 * configured sensors. The service takes the sensors over while the preview still holds them, see [SensorLinks].
 */
class RecordingPreview(private val context: Context) {
    private val compass = MotionSensors(context)
    private val locations = LocationSources(context, SensorStore(context)::gpsPollIntervalMs, { null }, preview = true) { location, _, _ ->
        TrackRecorder.update {
            it.previewed(location.latitude, location.longitude, location.speed, if (location.hasBearing()) location.bearing else null)
        }
    }
    private var values: Job? = null

    // Apart from the rest: the GPS button must not drop the links to the sensors.
    fun startGps() {
        // The provider may be gone or the permission taken back; the map then works without the cursor.
        runCatching { locations.start() }
    }

    fun stopGps() = locations.stop()

    fun start(scope: CoroutineScope) {
        TrackRecorder.update { it.copy(hasCompass = compass.hasCompass) }
        compass.startCompass()
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (allowed && SensorStore(context).all().isNotEmpty()) SensorLinks.hold(context, this)
        values = scope.launch {
            SensorLinks.manager(context).info.collect { info ->
                TrackRecorder.update { if (it.phase != RecordingPhase.IDLE) it else it.withSensors(info) }
            }
        }
    }

    fun stop() {
        values?.cancel()
        compass.stop()
        SensorLinks.release(this)
    }
}
