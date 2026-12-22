package dev.stride.reader.record

import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dev.stride.reader.Debug
import dev.stride.reader.MapPoint
import dev.stride.reader.optional
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

enum class RecordingPhase { IDLE, RECORDING, PAUSED }

data class RecordingState(
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val sport: WorkoutSport = WorkoutSport.RUN,
    val points: List<FitRecord> = emptyList(),
    val currentLocation: MapPoint? = null,
    val compassAzimuthDeg: Float? = null,
    val hasCompass: Boolean = false,
    val trackBearingDeg: Float = 0f,
    val elapsedMs: Long = 0L,
    val distanceMeters: Double = 0.0,
    val speedMps: Double = 0.0,
    val heartRate: Int? = null,
    val cadence: Int? = null,
    val power: Int? = null,
    val temperatureC: Int? = null,
    val connectedSensors: Set<SensorRole> = emptySet(),
    val currentFile: FitFileRef? = null,
    val lastFile: FitFileRef? = null,
    val error: String? = null
)

object TrackRecorder {
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    fun update(transform: (RecordingState) -> RecordingState) {
        _state.update(transform)
    }

    fun setSport(sport: WorkoutSport) {
        update { if (it.phase == RecordingPhase.IDLE) it.copy(sport = sport) else it }
    }

    suspend fun refreshLastFile(context: Context) {
        val latest = withContext(Dispatchers.IO) { optional("Последний файл") { FitStorage.findLatest(context) } }
        update { it.copy(lastFile = latest) }
    }

    fun start(context: Context, sport: WorkoutSport) {
        val intent = Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_START
            putExtra(TrackRecorderService.EXTRA_SPORT, sport.name)
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun pause(context: Context) {
        context.startService(Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_PAUSE
        })
    }

    fun resume(context: Context) {
        context.startService(Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_RESUME
        })
    }

    fun stop(context: Context) {
        context.startService(Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_STOP
        })
    }

    fun resumeLast(context: Context) {
        val intent = Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_RESUME_LAST
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /** The app is open: a recording cut off not long ago goes on, an older one is offered. */
    suspend fun recover(context: Context) {
        val app = context.applicationContext
        val active = withContext(Dispatchers.IO) { RecordingMarker.of(app).read() } ?: return
        if (_state.value.phase != RecordingPhase.IDLE || RecorderDiagnostics.serviceRunning) return
        val allowed = ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        when (recoveryOf(active, System.currentTimeMillis(), allowed)) {
            Recovery.NONE -> Unit
            Recovery.ASK -> update { it.copy(error = INTERRUPTED) }
            Recovery.FINISH, Recovery.RESUME -> try {
                app.startService(Intent(app, TrackRecorderService::class.java).setAction(TrackRecorderService.ACTION_RECOVER))
            } catch (e: IllegalStateException) {
                // The app has left the screen meanwhile.
                Debug.log("Запись: ${Debug.failure(e)}")
            }
        }
    }

    fun reloadSettings(context: Context) {
        if (_state.value.phase == RecordingPhase.IDLE) return
        context.startService(Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_RELOAD_SETTINGS
        })
    }
}
