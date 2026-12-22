package dev.stride.reader.record

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.altitude.AltitudeConverter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import dev.stride.reader.BuildConfig
import dev.stride.reader.MapPoint
import dev.stride.reader.geoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal data class RecordingNotificationContent(
    val title: String,
    val summaryText: String,
    val expandedText: String
)

internal fun formatRecordingClock(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

internal fun buildRecordingNotificationContent(
    phase: RecordingPhase,
    sport: WorkoutSport,
    elapsedMs: Long,
    distanceMeters: Double,
    heartRate: Int?,
    cadence: Int?,
    power: Int?,
    temperatureC: Int?,
    connectedSensors: Set<SensorRole>,
    configuredSensors: Set<SensorRole>
): RecordingNotificationContent {
    val title = when (phase) {
        RecordingPhase.RECORDING -> "Запись · ${sport.label}"
        RecordingPhase.PAUSED -> "Пауза · ${sport.label}"
        RecordingPhase.IDLE -> "Stride"
    }
    val clock = formatRecordingClock(elapsedMs)
    val dist = String.format(Locale.US, "%.2f км", distanceMeters / 1000.0)
    val hrChip = when {
        heartRate != null -> "♥ $heartRate"
        SensorRole.HEART_RATE in connectedSensors || SensorRole.HEART_RATE in configuredSensors -> "♥ —"
        else -> null
    }
    val roles = (configuredSensors + connectedSensors).toList()
    val summaryParts = buildList {
        add(clock)
        add(dist)
        if (hrChip != null) add(hrChip)
        if (roles.isNotEmpty()) add("датч. ${connectedSensors.size}/${roles.size}")
    }
    val sensorDetails = if (roles.isEmpty()) {
        "Датчики: нет"
    } else {
        val items = roles.map { role ->
            val connected = role in connectedSensors
            when (role) {
                SensorRole.HEART_RATE -> if (connected) "Пульс ${heartRate?.toString() ?: "—"}" else "Пульс (поиск)"
                SensorRole.BIKE_POWER_CADENCE -> if (connected) {
                    val p = power?.let { "$it Вт" } ?: "—"
                    val c = cadence?.let { " / $it об" } ?: ""
                    "Мощность $p$c"
                } else "Мощность (поиск)"
                SensorRole.STRYD -> if (connected) {
                    val p = power?.let { "$it Вт" } ?: "ожидание"
                    "Stryd $p"
                } else "Stryd (поиск)"
                SensorRole.BIKE_SPEED -> if (connected) "Велоскорость" else "Велоскорость (поиск)"
                SensorRole.TEMPERATURE -> if (connected) "Темп. ${temperatureC?.let { "$it°C" } ?: "—"}" else "Темп. (поиск)"
            }
        }
        "Датчики: ${items.joinToString(", ")}"
    }
    val expandedLine1 = listOfNotNull(clock, dist, hrChip?.let { "Пульс: ${heartRate?.toString() ?: "—"}" }).joinToString(" · ")
    return RecordingNotificationContent(
        title = title,
        summaryText = summaryParts.joinToString(" · "),
        expandedText = "$expandedLine1\n$sensorDetails"
    )
}

/** Moving time of a recording. Counts on the monotonic clock, so setting the phone's time does not change it. */
internal class RecordingClock(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var counted = 0L
    private var since: Long? = null

    fun start(countedMs: Long) {
        counted = countedMs
        since = now()
    }

    fun resume() {
        if (since == null) since = now()
    }

    fun pause(): Long {
        counted = elapsedMs()
        since = null
        return counted
    }

    fun elapsedMs(): Long = counted + (since?.let { now() - it } ?: 0L)
}

// A later successful write cannot restore a point lost earlier in this recording.
internal class FitWriteStatus {
    var firstFailure: String? = null
        private set

    fun attempt(block: () -> Unit): IOException? = try {
        block()
        null
    } catch (e: IOException) {
        failed("Ошибка записи FIT. Часть данных могла не сохраниться.")
        e
    }

    fun failed(reason: String) {
        if (firstFailure == null) firstFailure = reason
    }

    fun result(finishError: String?): String? = listOfNotNull(
        firstFailure,
        finishError?.let { "FIT-файл не завершён: $it" }
    ).joinToString("\n").ifBlank { null }
}

internal enum class RecordingPhase { IDLE, RECORDING, PAUSED }

internal data class RecordingState(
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

internal object TrackRecorder {
    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    @Volatile
    internal var serviceRunning: Boolean = false
        private set

    @Volatile
    internal var lastNotificationSummary: String? = null
        private set

    @Volatile
    internal var activeLogWriter: TrackLogWriter? = null

    @Volatile
    internal var activeImuLog: ImuLog? = null

    @Volatile
    internal var activePrimaryGpsSource: String? = null

    @Volatile
    internal var activeSecondaryGpsSource: String? = null

    @Volatile
    internal var activeTrackSource: String? = null

    @Volatile
    internal var gmsAvailableCached: Boolean? = null

    internal fun activeLogStats(): TrackLogStats? = activeLogWriter?.snapshotStats()

    internal fun setServiceStatus(running: Boolean, summary: String? = lastNotificationSummary) {
        serviceRunning = running
        lastNotificationSummary = if (running) summary else null
    }

    internal fun update(transform: (RecordingState) -> RecordingState) {
        _state.update(transform)
    }

    fun setSport(sport: WorkoutSport) {
        update { if (it.phase == RecordingPhase.IDLE) it.copy(sport = sport) else it }
    }

    suspend fun refreshLastFile(context: Context) {
        val latest = withContext(Dispatchers.IO) { runCatching { FitStorage.findLatest(context) }.getOrNull() }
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

    fun reloadSettings(context: Context) {
        if (_state.value.phase == RecordingPhase.IDLE) return
        context.startService(Intent(context, TrackRecorderService::class.java).apply {
            action = TrackRecorderService.ACTION_RELOAD_SETTINGS
        })
    }
}

internal class TrackRecorderService : Service() {
    companion object {
        const val ACTION_START = "dev.stride.reader.record.START"
        const val ACTION_PAUSE = "dev.stride.reader.record.PAUSE"
        const val ACTION_RESUME = "dev.stride.reader.record.RESUME"
        const val ACTION_STOP = "dev.stride.reader.record.STOP"
        const val ACTION_RESUME_LAST = "dev.stride.reader.record.RESUME_LAST"
        const val ACTION_RELOAD_SETTINGS = "dev.stride.reader.record.RELOAD_SETTINGS"
        const val ACTION_REFRESH_NOTIF = "dev.stride.reader.record.REFRESH_NOTIF"
        const val EXTRA_SPORT = "sport"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null
    private var bleCollectJob: Job? = null

    private lateinit var sensorStore: SensorStore
    private lateinit var ble: BleSensorManager
    private lateinit var locations: LocationSources
    private lateinit var motion: MotionSensors
    private lateinit var notification: RecordingNotification
    private var wakeLock: PowerManager.WakeLock? = null

    // Everything that touches the file runs here, in the order it was asked for: a stop waits for the last
    // point. Not cancelled with the service, so a started finalization finishes.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val files = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var fileHandle: FitFileHandle? = null
    private var fitWriter: FitWriter? = null
    private var predecessor: FitFileRef? = null
    private var writes = FitWriteStatus()
    @Volatile
    private var trackLog: TrackLogWriter? = null

    @Volatile
    private var imuLog: ImuLog? = null
    private var imuLogger: ImuLogger? = null
    // The geoid offset outlives a recording; the selector and the filter start with each one.
    private val seaLevel = MslAltitude()
    private val mslSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    // Replaced in files. The same pipeline replays raw logs in the recordreplay probe.
    @Volatile
    private var pipeline = RecordingPipeline(mslSupported, seaLevel = seaLevel)

    // On the main thread.
    private val clock = RecordingClock()
    @Volatile
    private var gpsPollMs = 1_000L

    private var sensorsActive = false

    private inline fun logEvent(
        type: String,
        tsMs: Long = System.currentTimeMillis(),
        payload: () -> Map<String, Any?>
    ) {
        if (!BuildConfig.DEBUG) return
        trackLog?.enqueue(type, payload(), tsMs)
    }

    override fun onCreate() {
        super.onCreate()
        sensorStore = SensorStore(this)
        gpsPollMs = sensorStore.gpsPollIntervalMs()
        ble = SensorLinks.manager(this)
        if (BuildConfig.DEBUG) {
            ble.diagnosticListener = { ev -> trackLog?.logBleEvent(ev) }
        }
        locations = LocationSources(this, { gpsPollMs }, { trackLog }, onFix = ::handleLocation)
        motion = MotionSensors(this)
        if (BuildConfig.DEBUG) imuLogger = ImuLogger(this) { imuLog }
        notification = RecordingNotification(this, sensorStore)
        TrackRecorder.update { it.copy(hasCompass = motion.hasCompass) }
        notification.createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val sport = intent.getStringExtra(EXTRA_SPORT)
                    ?.let { runCatching { WorkoutSport.valueOf(it) }.getOrNull() }
                    ?: TrackRecorder.state.value.sport
                gpsPollMs = sensorStore.gpsPollIntervalMs()
                acquireWakeLock()
                notification.startForeground(
                    phaseOverride = RecordingPhase.RECORDING,
                    sportOverride = sport
                )
                beginNewRecording(sport)
            }
            ACTION_RESUME_LAST -> {
                gpsPollMs = sensorStore.gpsPollIntervalMs()
                acquireWakeLock()
                notification.startForeground(phaseOverride = RecordingPhase.RECORDING)
                resumeLastRecording()
            }
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
            ACTION_RELOAD_SETTINGS -> {
                val updated = sensorStore.gpsPollIntervalMs()
                if (updated != gpsPollMs) {
                    gpsPollMs = updated
                    logEvent("lifecycle") {
                        mapOf("event" to "reload_settings", "gpsPollMs" to gpsPollMs)
                    }
                    if (sensorsActive) {
                        locations.restart()
                    }
                }
            }
            ACTION_REFRESH_NOTIF -> {
                if (TrackRecorder.state.value.phase != RecordingPhase.IDLE) {
                    notification.update()
                }
            }
        }
        return START_STICKY
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Stride:TrackRecorder").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private class Opened(
        val handle: FitFileHandle,
        val writer: FitWriter,
        val sport: WorkoutSport,
        val resumed: FitSummary? = null,
        val previous: FitFileRef? = null
    )

    private fun beginNewRecording(sport: WorkoutSport) {
        val now = System.currentTimeMillis()
        openRecording("Ошибка создания FIT-файла") {
            val handle = FitStorage.createNew(this, sport, now)
            closingOnError(handle) { Opened(handle, FitWriter(handle.channel, sport, now, resumeFrom = null), sport) }
        }
    }

    private fun resumeLastRecording() = openRecording("Не удалось открыть последний файл") {
        val latest = FitStorage.findLatest(this) ?: error("Нет сохранённого FIT-файла")
        val copy = FitCopies(this).resume(latest)
        Opened(copy.handle, copy.writer, copy.previous.sport, copy.previous, latest)
    }

    private inline fun <T> closingOnError(handle: FitFileHandle, block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        runCatching { handle.close() }
        throw e
    }

    private fun openRecording(failed: String, open: () -> Opened) {
        files.launch {
            // Start was pressed twice.
            if (fitWriter != null) return@launch
            val opened = try {
                open()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    TrackRecorder.update { it.copy(error = e.message ?: failed) }
                    TrackRecorder.setServiceStatus(false, null)
                    releaseWakeLock()
                    stopSelf()
                }
                return@launch
            }
            val summary = opened.resumed
            val records = summary?.records.orEmpty()
            predecessor = opened.previous
            fileHandle = opened.handle
            fitWriter = opened.writer
            writes = FitWriteStatus()
            pipeline = RecordingPipeline(mslSupported, seaLevel = seaLevel,
                filter = if (summary != null) TrackFilter(records, summary.totalDistanceMeters) else TrackFilter())
            if (BuildConfig.DEBUG) openLogs(opened)
            val elapsed = summary?.timerMs ?: 0L
            val last = records.lastOrNull()
            withContext(Dispatchers.Main) {
                clock.start(elapsed)
                // Before the phase changes: the preview lets the sensors go when it does.
                ensureSensorsAndPollingActive()
                TrackRecorder.update {
                    it.copy(
                        phase = RecordingPhase.RECORDING,
                        sport = opened.sport,
                        points = records,
                        currentLocation = last?.let { p -> geoPoint(p.lat, p.lon) } ?: it.currentLocation,
                        trackBearingDeg = if (records.size >= 2) {
                            val prev = records[records.lastIndex - 1]
                            GeoMath.bearingDegrees(prev.lat, prev.lon, records.last().lat, records.last().lon)
                        } else if (summary != null) 0f else it.trackBearingDeg,
                        elapsedMs = elapsed,
                        distanceMeters = summary?.totalDistanceMeters ?: 0.0,
                        speedMps = last?.speedMps ?: 0.0,
                        currentFile = opened.handle.ref,
                        lastFile = opened.handle.ref,
                        error = null
                    )
                }
                startTimerLoop()
                notification.update()
            }
        }
    }

    // A recording goes on without the event log.
    private fun openLogs(opened: Opened) {
        val name = (opened.previous ?: opened.handle.ref).displayName
        val log = runCatching {
            TrackLogWriter(FitStorage.createOrOpenLog(this, name, System.currentTimeMillis()))
        }.getOrNull()
        trackLog = log
        TrackRecorder.activeLogWriter = log
        openImuLog(name)
        motion.imuTracker.snapshotAndReset()
        logSessionHeader(
            event = if (opened.resumed == null) "session_start" else "session_resume",
            sport = opened.sport,
            fitName = name,
            resumedRecords = opened.resumed?.records?.size ?: 0,
            resumedDistanceM = opened.resumed?.totalDistanceMeters ?: 0.0
        )
    }

    private fun pauseRecording() {
        val state = TrackRecorder.state.value
        if (state.phase != RecordingPhase.RECORDING) return
        val elapsed = clock.pause()
        timerJob?.cancel()
        if (BuildConfig.DEBUG) {
            logEvent("lifecycle") {
                mapOf("event" to "pause", "elapsedMs" to elapsed, "distanceM" to state.distanceMeters)
            }
            trackLog?.requestFlush()
            imuLog?.flush()
        }
        writeTimerEvent(start = false)
        // Keep foreground service, GPS, and BLE sensors hot!
        TrackRecorder.update { it.copy(phase = RecordingPhase.PAUSED, elapsedMs = elapsed) }
        notification.update()
    }

    private fun resumeRecording() {
        val state = TrackRecorder.state.value
        if (state.phase != RecordingPhase.PAUSED) return
        acquireWakeLock()
        clock.resume()
        // The wheel may have turned during the pause.
        ble.snapshotAndConsumeBikeDistance()
        if (BuildConfig.DEBUG) {
            motion.imuTracker.snapshotAndReset()
            logEvent("lifecycle") {
                mapOf("event" to "resume", "elapsedMs" to clock.elapsedMs(), "distanceM" to state.distanceMeters)
            }
        }
        writeTimerEvent(start = true)
        TrackRecorder.update { it.copy(phase = RecordingPhase.RECORDING) }
        startTimerLoop()
        notification.update()
    }

    private fun writeTimerEvent(start: Boolean) {
        val at = System.currentTimeMillis()
        files.launch { writing { fitWriter?.writeTimerEvent(at, start) } }
    }

    // A full disk must not take the recording down: the track goes on in memory and the screen says why
    // the file does not grow.
    private fun writing(block: () -> Unit) {
        val error = writes.attempt(block) ?: return
        logEvent("fit_write_failed") { mapOf("error" to error.javaClass.simpleName) }
        TrackRecorder.update { it.copy(error = writes.firstFailure) }
    }

    private fun stopRecording() {
        val activeMs = clock.pause()
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
        val endMs = System.currentTimeMillis()
        // After the points that are still on their way to the file.
        files.launch {
            if (fitWriter == null) {
                // Stop was pressed twice, or there was nothing to stop.
                withContext(Dispatchers.Main) { stopSelf() }
                return@launch
            }
            val stateSnap = TrackRecorder.state.value
            logEvent("lifecycle", endMs) {
                mapOf(
                    "event" to "stop",
                    "elapsedMs" to activeMs,
                    "distanceM" to stateSnap.distanceMeters,
                    "pointsCount" to stateSnap.points.size
                )
            }
            val raw = requireNotNull(fileHandle).ref
            val writer = requireNotNull(fitWriter)
            val flushError = finishFile { it.flushHeaderAndCrc() }
            val failure = writes.result(flushError) ?: try {
                val completed = FitCopies(this@TrackRecorderService).finish(raw, endMs, activeMs,
                    writer.smoothFrom, writer.recordCount, predecessor)
                logEvent("track_smooth", endMs) {
                    mapOf("distanceBeforeM" to stateSnap.distanceMeters, "distanceAfterM" to completed.totalDistanceMeters)
                }
                null
            } catch (e: Exception) {
                logEvent("fit_finish_failed", endMs) { mapOf("error" to e.javaClass.simpleName) }
                writes.result(e.message ?: e.javaClass.simpleName)
            }
            predecessor = null
            closeLogQuietly()
            val latest = runCatching { FitStorage.findLatest(this@TrackRecorderService) }.getOrNull()
            withContext(Dispatchers.Main) {
                showIdle(failure, latest, activeMs)
                releaseWakeLock()
                TrackRecorder.setServiceStatus(false, null)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun showIdle(error: String?, latest: FitFileRef?, activeMs: Long? = null) = TrackRecorder.update {
        it.copy(
            phase = RecordingPhase.IDLE,
            elapsedMs = activeMs ?: it.elapsedMs,
            currentFile = null,
            lastFile = latest ?: it.lastFile,
            connectedSensors = emptySet(),
            heartRate = null,
            cadence = null,
            power = null,
            temperatureC = null,
            error = error
        )
    }

    /** Runs [last] and closes the file. Returns what went wrong. */
    private fun finishFile(last: (FitWriter) -> Unit): String? {
        val writer = fitWriter
        val handle = fileHandle
        fitWriter = null
        fileHandle = null
        val steps = listOf({ writer?.let(last) }, { handle?.close() })
        return steps.mapNotNull { step -> runCatching { step() }.exceptionOrNull() }.firstOrNull()?.let { e ->
            logEvent("fit_finish_failed") { mapOf("error" to e.javaClass.simpleName, "message" to e.message) }
            e.message ?: e.javaClass.simpleName
        }
    }

    // A recording goes on without the sensor file; the event log then says why it is missing.
    private fun openImuLog(fitName: String) {
        if (!BuildConfig.DEBUG) return
        try {
            val opened = ImuLog(FitStorage.createOrOpenLog(this, fitName, System.currentTimeMillis(), FitStorage.IMU_EXT))
            imuLog = opened
            TrackRecorder.activeImuLog = opened
        } catch (e: Exception) {
            logEvent("imu_error") { mapOf("error" to e.javaClass.simpleName, "message" to e.message) }
        }
    }

    private fun closeImuLog() {
        val log = imuLog ?: return
        imuLog = null
        TrackRecorder.activeImuLog = null
        log.close()
        logEvent("imu_stop") { mapOf("samples" to log.samples, "bytes" to log.bytesWritten, "error" to log.lastError) }
    }

    private fun closeLogQuietly() {
        closeImuLog()
        val log = trackLog
        trackLog = null
        TrackRecorder.activeLogWriter = null
        TrackRecorder.activePrimaryGpsSource = null
        TrackRecorder.activeSecondaryGpsSource = null
        TrackRecorder.activeTrackSource = null
        runCatching { log?.closeAndFlush() }
    }

    private fun logSessionHeader(
        event: String,
        sport: WorkoutSport,
        fitName: String,
        resumedRecords: Int,
        resumedDistanceM: Double
    ) {
        val log = trackLog ?: return
        val gmsCode = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this)
        }.getOrElse { -1 }
        TrackRecorder.gmsAvailableCached = (gmsCode == ConnectionResult.SUCCESS)

        val (allProviders, enabledProviders) = locations.providers()
        val configuredBle = sensorStore.all().map {
            mapOf("role" to it.role.name, "name" to it.name)
        }
        log.enqueue(
            event,
            mapOf(
                "sport" to sport.name,
                "fitFile" to fitName,
                "logFile" to log.snapshotStats().fileName,
                "resumedRecords" to resumedRecords,
                "resumedDistanceM" to resumedDistanceM,
                "gpsPollMs" to gpsPollMs,
                "wheelCircumferenceMm" to sensorStore.wheelCircumferenceMm(),
                "sdkInt" to Build.VERSION.SDK_INT,
                "manufacturer" to Build.MANUFACTURER,
                "model" to Build.MODEL,
                "allProviders" to allProviders,
                "enabledProviders" to enabledProviders,
                "gmsStatusCode" to gmsCode,
                "gmsAvailable" to (gmsCode == ConnectionResult.SUCCESS),
                "configuredBle" to configuredBle,
                "hardwareSensors" to motion.hardware()
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun ensureSensorsAndPollingActive() {
        if (sensorsActive) return
        sensorsActive = true
        locations.start()
        motion.start()
        imuLogger?.start()?.let { started -> logEvent("imu_start") { started } }

        val btGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        if (btGranted) {
            SensorLinks.hold(this, this)
            // What the wheel did before the start is not part of the recording.
            ble.snapshotAndConsumeBikeDistance()
        }
        bleCollectJob?.cancel()
        bleCollectJob = scope.launch {
            ble.info.collect { info ->
                TrackRecorder.update {
                    it.copy(
                        connectedSensors = info.connectedRoles,
                        heartRate = info.heartRate,
                        cadence = info.cadence,
                        power = info.power,
                        temperatureC = info.temperatureC
                    )
                }
                if (TrackRecorder.state.value.phase == RecordingPhase.PAUSED) {
                    notification.update()
                }
            }
        }
    }

    private fun stopSensorsAndPolling() {
        if (!sensorsActive) return
        sensorsActive = false
        locations.stop()
        motion.stop()
        imuLogger?.stop()
        SensorLinks.release(this)
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (TrackRecorder.state.value.phase == RecordingPhase.RECORDING) {
                ble.refreshFreshness()
                val total = clock.elapsedMs()
                TrackRecorder.update { it.copy(elapsedMs = total) }
                notification.update()
                delay(1_000L)
            }
        }
    }

    private fun handleLocation(location: Location, source: String, isPrimary: Boolean) {
        val nowMs = System.currentTimeMillis()
        val monoNs = SystemClock.elapsedRealtimeNanos()
        val state = TrackRecorder.state.value
        if (BuildConfig.DEBUG) {
            trackLog?.logLocation(source, isPrimary, state.phase, location, nowMs, monoNs)
        }

        val fix = LocationFix(
            source = source,
            lat = location.latitude,
            lon = location.longitude,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else LocationFix.UNKNOWN_ACCURACY,
            wallMs = nowMs,
            monoMs = monoNs / 1_000_000L,
            ageMs = LocationFix.ageMs(monoNs, location.elapsedRealtimeNanos),
            altitudeMeters = if (location.hasAltitude()) location.altitude else null,
            mslAltitudeMeters = if (mslSupported && location.hasMslAltitude()) location.mslAltitudeMeters else null,
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing else null
        )
        val current = pipeline
        val decision = current.select(fix)
        if (!decision.taken) return
        if (BuildConfig.DEBUG && decision.switched(source)) {
            TrackRecorder.activeTrackSource = source
            logEvent("track_source", nowMs) { mapOf("from" to decision.previous, "to" to source) }
        }

        val currentMapPoint = geoPoint(location.latitude, location.longitude)
        val prevLoc = state.points.lastOrNull()
        val bearing = when {
            location.hasBearing() && location.speed > 0.8f -> location.bearing
            prevLoc != null && location.speed > 0.8f &&
                GeoMath.distanceMeters(prevLoc.lat, prevLoc.lon, location.latitude, location.longitude) > 3.5 ->
                GeoMath.bearingDegrees(prevLoc.lat, prevLoc.lon, location.latitude, location.longitude)
            else -> state.trackBearingDeg
        }
        TrackRecorder.update {
            it.copy(currentLocation = currentMapPoint, trackBearingDeg = bearing)
        }

        if (state.phase != RecordingPhase.RECORDING) return

        val lastMotionAgeMs = motion.lastMotionAgeMs(nowMs)
        val accelMoving = motion.moving(nowMs)
        val imuSummary = if (BuildConfig.DEBUG) motion.imuTracker.snapshotAndReset() else null

        val sample = current.sample(fix)
        val geoidFallback = if (current.needsGeoid(sample, fix)) Location(location) else null
        val sensors = ble.snapshotAndConsumeBikeDistance()
        val pollMs = gpsPollMs
        val log = trackLog

        // In arrival order even when the geoid lookup below blocks.
        files.launch {
            // The platform geoid model reads files and may block; without it the altitude stays empty.
            val resolvedSample = geoidFallback?.let { copy ->
                runCatching {
                    AltitudeConverter().addMslAltitudeToLocation(this@TrackRecorderService, copy)
                    current.withSeaLevel(sample, copy.altitude, copy.mslAltitudeMeters)
                }.onFailure { logEvent("geoid_failed", nowMs) { mapOf("error" to it.javaClass.simpleName) } }.getOrNull()
            } ?: sample
            val writer = fitWriter ?: return@launch
            // A new recording may have replaced the pipeline since the fix was selected.
            val active = pipeline
            val filter = active.filter
            val trace = active.offer(resolvedSample, state.sport, sensors, accelMoving, pollMs)
            if (BuildConfig.DEBUG) {
                log?.logFilter(resolvedSample, state.sport, pollMs, accelMoving, lastMotionAgeMs, imuSummary, sensors, trace)
            }
            val accepted = trace.accepted
            if (accepted == null) {
                TrackRecorder.update { it.copy(speedMps = filter.smoothedSpeedMps()) }
                return@launch
            }
            writing {
                writer.appendRecord(accepted)
                for ((idx, fixed) in trace.splineUpdates) {
                    writer.updateRecordInPlace(idx, fixed)
                }
                if (writer.recordCount % 5 == 0 || trace.splineUpdates.isNotEmpty()) {
                    writer.flushHeaderAndCrc()
                }
            }
            val points = filter.currentPoints()
            TrackRecorder.update {
                it.copy(
                    points = points,
                    distanceMeters = filter.totalDistanceMeters(),
                    speedMps = accepted.speedMps
                )
            }
        }
    }

    override fun onDestroy() {
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
        ble.diagnosticListener = null
        releaseWakeLock()
        TrackRecorder.setServiceStatus(false, null)
        // Without a stop: the system took the service away in the middle of a recording.
        files.launch {
            if (fitWriter == null) return@launch
            val failure = writes.result(finishFile { it.flushHeaderAndCrc() })
            closeLogQuietly()
            showIdle(failure ?: "Запись прервана системой. Запись можно продолжить.", null)
        }
        scope.cancel()
        super.onDestroy()
    }
}
