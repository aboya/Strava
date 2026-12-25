package dev.stride.reader.record

import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dev.stride.reader.Debug
import dev.stride.reader.localized
import dev.stride.reader.optional
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

object TrackRecorder {
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    /** Set by the app: this module makes no requests. */
    @Volatile
    var map: MapPictures? = null

    // The file a resume-file request targets, read once by the service (same process).
    @Volatile
    private var resumeTarget: FitFileRef? = null

    internal fun takeResumeTarget(): FitFileRef? = resumeTarget.also { resumeTarget = null }

    fun update(transform: (RecordingState) -> RecordingState) {
        _state.update(transform)
    }

    fun setMode(mode: RecordMode) {
        update {
            if (it.phase != RecordingPhase.IDLE) it
            else if (mode == RecordMode.STADIUM) it.copy(sport = mode.sport, onStadium = true, gps = true)
            else it.copy(sport = mode.sport, onStadium = false)
        }
    }

    /** While recording only another lane of the same stadium can be chosen, the track goes on in it at once. */
    fun setStadium(context: Context, lane: StadiumLane) {
        val now = _state.value
        if (now.phase != RecordingPhase.IDLE) {
            if (now.lane == null || lane == now.lane || lane.type != now.stadium.type) return
            context.startService(Intent(context, TrackRecorderService::class.java).apply {
                action = TrackRecorderService.ACTION_LANE
                putExtra(TrackRecorderService.EXTRA_STADIUM, lane.type.name)
                putExtra(TrackRecorderService.EXTRA_LANE, lane.lane)
            })
        }
        update { it.copy(stadium = lane) }
        stadiumPrefs(context).edit().putString("type", lane.type.name).putInt("lane", lane.lane).apply()
    }

    /** Counts for the running recording too: its laps are cut at the end. */
    fun setAutoLap(context: Context, autoLap: AutoLap) {
        update { it.copy(autoLap = autoLap) }
        stadiumPrefs(context).edit().putString("autolap", autoLap.name).apply()
    }

    /** The lane and the laps chosen last time, also before the app has shown its screen. */
    fun loadStadium(context: Context) {
        val prefs = stadiumPrefs(context)
        AutoLap.entries.find { it.name == prefs.getString("autolap", null) }?.let { saved -> update { it.copy(autoLap = saved) } }
        val saved = StadiumLane.of(prefs.getString("type", null), prefs.getInt("lane", 1)) ?: return
        update { if (it.phase == RecordingPhase.IDLE) it.copy(stadium = saved) else it }
    }

    private fun stadiumPrefs(context: Context) =
        context.applicationContext.getSharedPreferences("stadium", Context.MODE_PRIVATE)

    fun toggleGps() {
        update { if (it.phase == RecordingPhase.IDLE) it.copy(gps = !it.gps) else it }
    }

    suspend fun refreshLastFile(context: Context) {
        val latest = withContext(Dispatchers.IO) { optional("Последний файл") { FitStorage.findLatest(context) } }
        update { it.copy(lastFile = latest) }
    }

    suspend fun uses(context: Context, ref: FitFileRef): Boolean = withContext(Dispatchers.IO) {
        RecordingMarker.of(context).read()?.uses(ref) == true
    }

    suspend fun delete(context: Context, ref: FitFileRef) {
        withContext(Dispatchers.IO) {
            FitStorage.delete(context, ref)
            // Left when the walk could not be finished.
            optional("walk trace") { FitStorage.findWalkTrace(context, ref.displayName)?.let { FitStorage.delete(context, it) } }
        }
        refreshLastFile(context)
    }

    /** Replaces a finished track with its points [start]..[end], the way Strava's crop keeps a middle stretch. */
    suspend fun crop(context: Context, ref: FitFileRef, start: Int, end: Int): FitSummary = withContext(Dispatchers.IO) {
        check(!uses(context, ref)) { localized(R.string.recording_fit_check_failed) }
        val productName = "$DEFAULT_PRODUCT_NAME ${android.os.Build.MODEL.orEmpty()}".trim()
        FitCopies(context).cropFinish(ref, start, end, productName).also { refreshLastFile(context) }
    }

    /** [lane] lays the run on a stadium. */
    fun start(context: Context, sport: WorkoutSport, gps: Boolean = true, lane: StadiumLane? = null) {
        val intent = Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_START
            putExtra(TrackRecorderService.EXTRA_SPORT, sport.name)
            putExtra(TrackRecorderService.EXTRA_GPS, gps)
            if (lane != null) {
                putExtra(TrackRecorderService.EXTRA_STADIUM, lane.type.name)
                putExtra(TrackRecorderService.EXTRA_LANE, lane.lane)
            }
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

    /** Continues recording into a chosen, already finished track. */
    fun resumeFile(context: Context, ref: FitFileRef) {
        if (_state.value.phase != RecordingPhase.IDLE) return
        resumeTarget = ref
        val intent = Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_RESUME_FILE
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
