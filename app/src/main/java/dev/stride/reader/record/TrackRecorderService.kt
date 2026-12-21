package dev.stride.reader.record

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.location.altitude.AltitudeConverter
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import dev.stride.reader.BuildConfig
import dev.stride.reader.MainActivity
import dev.stride.reader.MapPoint
import dev.stride.reader.R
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
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.sqrt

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
        _state.value = transform(_state.value)
    }

    fun setSport(sport: WorkoutSport) {
        if (_state.value.phase == RecordingPhase.IDLE) {
            _state.value = _state.value.copy(sport = sport)
        }
    }

    fun refreshLastFile(context: Context) {
        val latest = runCatching { FitStorage.findLatest(context) }.getOrNull()
        _state.value = _state.value.copy(lastFile = latest)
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

internal class TrackRecorderService : Service(), SensorEventListener {
    companion object {
        const val ACTION_START = "dev.stride.reader.record.START"
        const val ACTION_PAUSE = "dev.stride.reader.record.PAUSE"
        const val ACTION_RESUME = "dev.stride.reader.record.RESUME"
        const val ACTION_STOP = "dev.stride.reader.record.STOP"
        const val ACTION_RESUME_LAST = "dev.stride.reader.record.RESUME_LAST"
        const val ACTION_RELOAD_SETTINGS = "dev.stride.reader.record.RELOAD_SETTINGS"
        const val ACTION_REFRESH_NOTIF = "dev.stride.reader.record.REFRESH_NOTIF"
        const val EXTRA_SPORT = "sport"
        private const val LEGACY_CHANNEL_ID = "stride_recording"
        private const val CHANNEL_ID = "stride_recording_live"
        const val NOTIF_ID = 4101
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var timerJob: Job? = null
    private var bleCollectJob: Job? = null

    private lateinit var locationManager: LocationManager
    private lateinit var sensorManager: SensorManager
    private lateinit var sensorStore: SensorStore
    private lateinit var ble: BleSensorManager
    private var gmsFusedClient: FusedLocationProviderClient? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var fileHandle: FitFileHandle? = null
    private var fitWriter: FitWriter? = null
    private var filter = TrackFilter()
    private val fitLock = Any()
    @Volatile
    private var trackLog: TrackLogWriter? = null
    private val imuTracker = ImuIntervalTracker()
    @Volatile
    private var sourceSelector = TrackSourceSelector()
    private val seaLevel = MslAltitude()
    @OptIn(ExperimentalCoroutinesApi::class)
    private val trackDispatcher = Dispatchers.IO.limitedParallelism(1)

    private var activeStartWallMs = 0L
    private var accumulatedTimerMs = 0L
    @Volatile
    private var gpsPollMs = 1_000L

    // Compass, motion & environment sensors
    private var rotationSensor: Sensor? = null
    private var accelSensor: Sensor? = null
    private var linearAccelSensor: Sensor? = null
    private var magSensor: Sensor? = null
    private var gyroSensor: Sensor? = null
    private var pressureSensor: Sensor? = null
    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false
    private var lastAccelMotionMs = 0L
    private var hasMotionSensor = false
    private var sensorsActive = false
    private var locationActive = false
    private var primarySourceLabel = TrackLogWriter.SOURCE_GPS
    private var secondaryLmActive = false
    private var secondaryGmsActive = false
    private var gnssCallbackRegistered = false
    private var lastGnssLogMs = 0L

    // Per-sensor log throttle (10 Hz max per sensor type) + peak tracking
    private val lastSensorLogMs = HashMap<Int, Long>()
    private val peakSinceLastLog = HashMap<Int, Float>()

    private val locationListener = LocationListenerCompat { location ->
        handleLocation(location, primarySourceLabel, isPrimary = true)
    }

    private val secondaryLmListener = LocationListenerCompat { location ->
        handleLocation(location, TrackLogWriter.SOURCE_LM_FUSED, isPrimary = false)
    }

    private val gmsLocationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) {
                handleLocation(loc, TrackLogWriter.SOURCE_GMS_FUSED, isPrimary = false)
            }
        }
    }

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val now = System.currentTimeMillis()
            if (now - lastGnssLogMs < 1_000L) return
            lastGnssLogMs = now
            val count = status.satelliteCount
            var used = 0
            var cn0Sum = 0.0
            var cn0Max = 0f
            val byConstellation = LinkedHashMap<String, MutableMap<String, Int>>()
            for (i in 0 until count) {
                val cName = constellationName(status.getConstellationType(i))
                val bucket = byConstellation.getOrPut(cName) { mutableMapOf("seen" to 0, "used" to 0) }
                bucket["seen"] = (bucket["seen"] ?: 0) + 1
                val inFix = status.usedInFix(i)
                if (inFix) {
                    used++
                    bucket["used"] = (bucket["used"] ?: 0) + 1
                }
                val cn0 = status.getCn0DbHz(i)
                if (cn0 > 0f) {
                    cn0Sum += cn0
                    if (cn0 > cn0Max) cn0Max = cn0
                }
            }
            val avgCn0 = if (count > 0 && cn0Sum > 0.0) (cn0Sum / count).toFloat() else null
            trackLog?.logGnssStatus(
                svCount = count,
                usedInFix = used,
                avgCn0 = avgCn0,
                maxCn0 = if (cn0Max > 0f) cn0Max else null,
                constellations = byConstellation,
                tsMs = now
            )
        }
    }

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
        locationManager = getSystemService(LocationManager::class.java)
        sensorManager = getSystemService(SensorManager::class.java)
        sensorStore = SensorStore(this)
        gpsPollMs = sensorStore.gpsPollIntervalMs()
        ble = BleSensorManager(this)
        if (BuildConfig.DEBUG) {
            ble.diagnosticListener = { ev -> trackLog?.logBleEvent(ev) }
        }
        gmsFusedClient = runCatching { LocationServices.getFusedLocationProviderClient(this) }.getOrNull()
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        magSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (BuildConfig.DEBUG) {
            gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
        }
        val hasCompass = rotationSensor != null || (accelSensor != null && magSensor != null)
        hasMotionSensor = linearAccelSensor != null || accelSensor != null
        TrackRecorder.update { it.copy(hasCompass = hasCompass) }
        createNotificationChannel()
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
                startForegroundWithNotification(
                    phaseOverride = RecordingPhase.RECORDING,
                    sportOverride = sport
                )
                beginNewRecording(sport)
            }
            ACTION_RESUME_LAST -> {
                gpsPollMs = sensorStore.gpsPollIntervalMs()
                acquireWakeLock()
                startForegroundWithNotification(phaseOverride = RecordingPhase.RECORDING)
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
                        restartLocationUpdates()
                    }
                }
            }
            ACTION_REFRESH_NOTIF -> {
                if (TrackRecorder.state.value.phase != RecordingPhase.IDLE) {
                    updateNotification()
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

    private fun startForegroundWithNotification(
        phaseOverride: RecordingPhase? = null,
        sportOverride: WorkoutSport? = null
    ) {
        val (notif, content) = buildNotification(phaseOverride, sportOverride)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val btGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
                if (btGranted) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
            }
            startForeground(NOTIF_ID, notif, type)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        TrackRecorder.setServiceStatus(true, content.summaryText)
    }

    private fun beginNewRecording(sport: WorkoutSport) {
        val now = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                closeFileQuietly()
                closeLogQuietly()
                val handle = FitStorage.createNew(this@TrackRecorderService, sport, now)
                val writer = FitWriter(handle.channel, sport, now, resumeFrom = null)
                val log = if (BuildConfig.DEBUG) {
                    runCatching {
                        TrackLogWriter(FitStorage.createOrOpenLog(this@TrackRecorderService, handle.ref.displayName, now))
                    }.getOrNull()
                } else null
                Triple(handle, writer, log)
            }
            result.onSuccess { (handle, writer, log) ->
                synchronized(fitLock) {
                    fileHandle = handle
                    fitWriter = writer
                    filter = TrackFilter()
                }
                sourceSelector = TrackSourceSelector()
                if (BuildConfig.DEBUG) {
                    trackLog = log
                    TrackRecorder.activeLogWriter = log
                    imuTracker.snapshotAndReset()
                    logSessionHeader(
                        event = "session_start",
                        sport = sport,
                        fitName = handle.ref.displayName,
                        resumedRecords = 0,
                        resumedDistanceM = 0.0
                    )
                }
                accumulatedTimerMs = 0L
                activeStartWallMs = System.currentTimeMillis()
                TrackRecorder.update {
                    it.copy(
                        phase = RecordingPhase.RECORDING,
                        sport = sport,
                        points = emptyList(),
                        elapsedMs = 0L,
                        distanceMeters = 0.0,
                        speedMps = 0.0,
                        currentFile = handle.ref,
                        lastFile = handle.ref,
                        error = null
                    )
                }
                scope.launch(Dispatchers.Main.immediate) {
                    ensureSensorsAndPollingActive()
                    startTimerLoop()
                    updateNotification()
                }
            }.onFailure { err ->
                TrackRecorder.update { it.copy(error = err.message ?: "Ошибка создания FIT-файла") }
                TrackRecorder.setServiceStatus(false, null)
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun resumeLastRecording() {
        scope.launch(Dispatchers.IO) {
            val result = runCatching {
                closeFileQuietly()
                closeLogQuietly()
                val latest = FitStorage.findLatest(this@TrackRecorderService)
                    ?: error("Нет сохранённого FIT-файла")
                val handle = FitStorage.openForAppend(this@TrackRecorderService, latest)
                val summary = FitReader.read(handle.channel)
                val writer = FitWriter(handle.channel, summary.sport, summary.startTimeMs, resumeFrom = summary)
                val log = if (BuildConfig.DEBUG) {
                    runCatching {
                        TrackLogWriter(
                            FitStorage.createOrOpenLog(
                                this@TrackRecorderService,
                                handle.ref.displayName,
                                System.currentTimeMillis()
                            )
                        )
                    }.getOrNull()
                } else null
                listOf(handle, writer, summary, log)
            }
            result.onSuccess { parts ->
                val handle = parts[0] as FitFileHandle
                val writer = parts[1] as FitWriter
                val summary = parts[2] as FitSummary
                val log = parts[3] as TrackLogWriter?
                synchronized(fitLock) {
                    fileHandle = handle
                    fitWriter = writer
                    filter = TrackFilter(summary.records, summary.totalDistanceMeters)
                }
                sourceSelector = TrackSourceSelector()
                if (BuildConfig.DEBUG) {
                    trackLog = log
                    TrackRecorder.activeLogWriter = log
                    imuTracker.snapshotAndReset()
                    logSessionHeader(
                        event = "session_resume",
                        sport = summary.sport,
                        fitName = handle.ref.displayName,
                        resumedRecords = summary.records.size,
                        resumedDistanceM = summary.totalDistanceMeters
                    )
                }
                // Wall-clock span would count pauses (it showed 1:36:57 instead of 1:16:19 on 2026-12-19).
                val priorElapsed = recordsTimerMs(summary.records)
                accumulatedTimerMs = priorElapsed
                activeStartWallMs = System.currentTimeMillis()
                val lastPt = summary.records.lastOrNull()
                val bearing = if (summary.records.size >= 2) {
                    val prev = summary.records[summary.records.lastIndex - 1]
                    val curr = summary.records.last()
                    GeoMath.bearingDegrees(prev.lat, prev.lon, curr.lat, curr.lon)
                } else 0f
                TrackRecorder.update {
                    it.copy(
                        phase = RecordingPhase.RECORDING,
                        sport = summary.sport,
                        points = summary.records,
                        currentLocation = lastPt?.let { p -> geoPoint(p.lat, p.lon) },
                        trackBearingDeg = bearing,
                        elapsedMs = priorElapsed,
                        distanceMeters = summary.totalDistanceMeters,
                        speedMps = lastPt?.speedMps ?: 0.0,
                        currentFile = handle.ref,
                        lastFile = handle.ref,
                        error = null
                    )
                }
                scope.launch(Dispatchers.Main.immediate) {
                    ensureSensorsAndPollingActive()
                    startTimerLoop()
                    updateNotification()
                }
            }.onFailure { err ->
                TrackRecorder.update { it.copy(error = err.message ?: "Не удалось открыть последний файл") }
                TrackRecorder.setServiceStatus(false, null)
                releaseWakeLock()
                stopSelf()
            }
        }
    }

    private fun pauseRecording() {
        val state = TrackRecorder.state.value
        if (state.phase != RecordingPhase.RECORDING) return
        accumulatedTimerMs += (System.currentTimeMillis() - activeStartWallMs).coerceAtLeast(0L)
        timerJob?.cancel()
        if (BuildConfig.DEBUG) {
            logEvent("lifecycle") {
                mapOf("event" to "pause", "elapsedMs" to accumulatedTimerMs, "distanceM" to state.distanceMeters)
            }
            trackLog?.requestFlush()
        }
        scope.launch(Dispatchers.IO) {
            synchronized(fitLock) {
                fitWriter?.writeTimerEvent(System.currentTimeMillis(), start = false)
            }
        }
        // Keep foreground service, GPS, and BLE sensors hot!
        TrackRecorder.update { it.copy(phase = RecordingPhase.PAUSED, elapsedMs = accumulatedTimerMs) }
        updateNotification()
    }

    private fun resumeRecording() {
        val state = TrackRecorder.state.value
        if (state.phase != RecordingPhase.PAUSED) return
        acquireWakeLock()
        activeStartWallMs = System.currentTimeMillis()
        if (BuildConfig.DEBUG) {
            imuTracker.snapshotAndReset()
            logEvent("lifecycle") {
                mapOf("event" to "resume", "elapsedMs" to accumulatedTimerMs, "distanceM" to state.distanceMeters)
            }
        }
        scope.launch(Dispatchers.IO) {
            synchronized(fitLock) {
                fitWriter?.writeTimerEvent(System.currentTimeMillis(), start = true)
            }
        }
        TrackRecorder.update { it.copy(phase = RecordingPhase.RECORDING) }
        startTimerLoop()
        updateNotification()
    }

    private fun stopRecording() {
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
        releaseWakeLock()
        val endMs = System.currentTimeMillis()
        val stateSnap = TrackRecorder.state.value
        logEvent("lifecycle", endMs) {
            mapOf(
                "event" to "stop",
                "elapsedMs" to stateSnap.elapsedMs,
                "distanceM" to stateSnap.distanceMeters,
                "pointsCount" to stateSnap.points.size
            )
        }
        scope.launch(Dispatchers.IO) {
            synchronized(fitLock) {
                runCatching { fitWriter?.finalizeFile(endMs) }
                closeFileQuietly()
            }
            closeLogQuietly()
            val latest = runCatching { FitStorage.findLatest(this@TrackRecorderService) }.getOrNull()
            TrackRecorder.update {
                it.copy(
                    phase = RecordingPhase.IDLE,
                    currentFile = null,
                    lastFile = latest ?: it.lastFile,
                    connectedSensors = emptySet(),
                    heartRate = null,
                    cadence = null,
                    power = null,
                    temperatureC = null
                )
            }
            TrackRecorder.setServiceStatus(false, null)
            scope.launch(Dispatchers.Main.immediate) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun closeFileQuietly() {
        runCatching { fileHandle?.close() }
        fileHandle = null
        fitWriter = null
    }

    private fun closeLogQuietly() {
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

        val allProviders = runCatching { locationManager.allProviders }.getOrDefault(emptyList())
        val enabledProviders = runCatching { locationManager.getProviders(true) }.getOrDefault(emptyList())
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
                "hardwareSensors" to mapOf(
                    "rotationVector" to sensorMeta(rotationSensor),
                    "accelerometer" to sensorMeta(accelSensor),
                    "linearAcceleration" to sensorMeta(linearAccelSensor),
                    "magneticField" to sensorMeta(magSensor),
                    "gyroscope" to sensorMeta(gyroSensor),
                    "pressure" to sensorMeta(pressureSensor)
                )
            )
        )
    }

    private fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
        GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
        GnssStatus.CONSTELLATION_IRNSS -> "IRNSS"
        else -> "UNKNOWN_$type"
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (locationActive) return
        val fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fineGranted) {
            logEvent("gps_source_status") { mapOf("source" to "all", "status" to "no_permission") }
            return
        }
        val provider = when {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        }
        if (provider == null) {
            logEvent("gps_source_status") { mapOf("source" to "primary", "status" to "no_provider_enabled") }
            return
        }
        primarySourceLabel = when (provider) {
            LocationManager.GPS_PROVIDER -> TrackLogWriter.SOURCE_GPS
            LocationManager.NETWORK_PROVIDER -> TrackLogWriter.SOURCE_NETWORK
            else -> TrackLogWriter.SOURCE_LM_FUSED
        }
        val request = LocationRequestCompat.Builder(gpsPollMs)
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(gpsPollMs)
            .setMinUpdateDistanceMeters(0f)
            .build()
        LocationManagerCompat.requestLocationUpdates(
            locationManager,
            provider,
            request,
            ContextCompat.getMainExecutor(this),
            locationListener
        )
        locationActive = true
        if (BuildConfig.DEBUG) {
            TrackRecorder.activePrimaryGpsSource = primarySourceLabel
            logEvent("gps_source_status") {
                mapOf(
                    "source" to primarySourceLabel,
                    "provider" to provider,
                    "isPrimary" to true,
                    "status" to "started",
                    "pollMs" to gpsPollMs
                )
            }

            // Register GNSS satellite status callback for raw constellation / Cn0 diagnostics
            if (!gnssCallbackRegistered) {
                val ok = runCatching {
                    locationManager.registerGnssStatusCallback(
                        ContextCompat.getMainExecutor(this),
                        gnssStatusCallback
                    )
                }.getOrDefault(false)
                gnssCallbackRegistered = ok
                logEvent("gps_source_status") {
                    mapOf("source" to "gnss_status", "status" to if (ok) "started" else "failed")
                }
            }
        }

        // Start Google Play Services FusedLocationProviderClient in parallel for comparison logging
        startSecondaryFusedLocationUpdates(provider)
    }

    @SuppressLint("MissingPermission")
    private fun startSecondaryFusedLocationUpdates(primaryProvider: String) {
        val gmsAvail = runCatching {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (BuildConfig.DEBUG) TrackRecorder.gmsAvailableCached = gmsAvail
        val client = gmsFusedClient
        if (gmsAvail && client != null) {
            val gmsReq = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, gpsPollMs)
                .setMinUpdateIntervalMillis(gpsPollMs)
                .setMinUpdateDistanceMeters(0f)
                .build()
            runCatching {
                client.requestLocationUpdates(gmsReq, gmsLocationCallback, Looper.getMainLooper())
                    .addOnSuccessListener {
                        secondaryGmsActive = true
                        if (BuildConfig.DEBUG) {
                            TrackRecorder.activeSecondaryGpsSource = TrackLogWriter.SOURCE_GMS_FUSED
                            logEvent("gps_source_status") {
                                mapOf(
                                    "source" to TrackLogWriter.SOURCE_GMS_FUSED,
                                    "isPrimary" to false,
                                    "status" to "started",
                                    "pollMs" to gpsPollMs
                                )
                            }
                        }
                    }
                    .addOnFailureListener { err ->
                        secondaryGmsActive = false
                        logEvent("gps_source_status") {
                            mapOf(
                                "source" to TrackLogWriter.SOURCE_GMS_FUSED,
                                "isPrimary" to false,
                                "status" to "error",
                                "detail" to "${err.javaClass.simpleName}: ${err.message}"
                            )
                        }
                        startLmFusedFallback(primaryProvider)
                    }
            }.onFailure { err ->
                logEvent("gps_source_status") {
                    mapOf(
                        "source" to TrackLogWriter.SOURCE_GMS_FUSED,
                        "isPrimary" to false,
                        "status" to "error",
                        "detail" to "${err.javaClass.simpleName}: ${err.message}"
                    )
                }
                startLmFusedFallback(primaryProvider)
            }
        } else {
            logEvent("gps_source_status") {
                mapOf(
                    "source" to TrackLogWriter.SOURCE_GMS_FUSED,
                    "isPrimary" to false,
                    "status" to "unavailable"
                )
            }
            startLmFusedFallback(primaryProvider)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLmFusedFallback(primaryProvider: String) {
        if (secondaryLmActive) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            primaryProvider != LocationManager.FUSED_PROVIDER &&
            locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        ) {
            val req = LocationRequestCompat.Builder(gpsPollMs)
                .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
                .setMinUpdateIntervalMillis(gpsPollMs)
                .setMinUpdateDistanceMeters(0f)
                .build()
            runCatching {
                LocationManagerCompat.requestLocationUpdates(
                    locationManager,
                    LocationManager.FUSED_PROVIDER,
                    req,
                    ContextCompat.getMainExecutor(this),
                    secondaryLmListener
                )
                secondaryLmActive = true
                if (BuildConfig.DEBUG) {
                    TrackRecorder.activeSecondaryGpsSource = TrackLogWriter.SOURCE_LM_FUSED
                    logEvent("gps_source_status") {
                        mapOf(
                            "source" to TrackLogWriter.SOURCE_LM_FUSED,
                            "provider" to LocationManager.FUSED_PROVIDER,
                            "isPrimary" to false,
                            "status" to "started",
                            "pollMs" to gpsPollMs
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopLocationUpdates() {
        if (!locationActive) return
        locationActive = false
        runCatching { LocationManagerCompat.removeUpdates(locationManager, locationListener) }
        if (secondaryLmActive) {
            secondaryLmActive = false
            runCatching { LocationManagerCompat.removeUpdates(locationManager, secondaryLmListener) }
        }
        if (secondaryGmsActive) {
            secondaryGmsActive = false
            runCatching { gmsFusedClient?.removeLocationUpdates(gmsLocationCallback) }
        } else {
            runCatching { gmsFusedClient?.removeLocationUpdates(gmsLocationCallback) }
        }
        if (gnssCallbackRegistered) {
            gnssCallbackRegistered = false
            runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
        }
        TrackRecorder.activePrimaryGpsSource = null
        TrackRecorder.activeSecondaryGpsSource = null
    }

    private fun restartLocationUpdates() {
        stopLocationUpdates()
        startLocationUpdates()
    }

    @SuppressLint("MissingPermission")
    private fun ensureSensorsAndPollingActive() {
        if (sensorsActive) return
        sensorsActive = true
        startLocationUpdates()
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        linearAccelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        magSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (BuildConfig.DEBUG) {
            gyroSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
            pressureSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }

        val btGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        if (btGranted) {
            ble.connectConfigured()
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
                    updateNotification()
                }
            }
        }
    }

    private fun stopSensorsAndPolling() {
        if (!sensorsActive) return
        sensorsActive = false
        stopLocationUpdates()
        runCatching { sensorManager.unregisterListener(this) }
        ble.disconnectAll()
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (TrackRecorder.state.value.phase == RecordingPhase.RECORDING) {
                ble.refreshFreshness()
                val total = accumulatedTimerMs + (System.currentTimeMillis() - activeStartWallMs).coerceAtLeast(0L)
                TrackRecorder.update { it.copy(elapsedMs = total) }
                updateNotification()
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

        val altitude = if (location.hasAltitude()) location.altitude else null
        val mslAltitude = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && location.hasMslAltitude()) {
            location.mslAltitudeMeters
        } else null
        seaLevel.observe(altitude, mslAltitude)

        // Stamp the fix with its own time, not the delivery time (raw GPS arrives ~120 ms late).
        val fixAgeMs = if (location.elapsedRealtimeNanos > 0L) {
            ((monoNs - location.elapsedRealtimeNanos) / 1_000_000L).coerceIn(0L, 10_000L)
        } else 0L
        val fixMonoMs = monoNs / 1_000_000L - fixAgeMs
        val accuracy = if (location.hasAccuracy()) location.accuracy else 999f
        val previousSource = sourceSelector.current
        if (!sourceSelector.accept(source, fixMonoMs, accuracy)) return
        if (BuildConfig.DEBUG && previousSource != source) {
            TrackRecorder.activeTrackSource = source
            logEvent("track_source", nowMs) { mapOf("from" to previousSource, "to" to source) }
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

        val lastMotionAgeMs = if (BuildConfig.DEBUG && lastAccelMotionMs > 0L) {
            (nowMs - lastAccelMotionMs).coerceAtLeast(0L)
        } else null
        val accelMoving = if (hasMotionSensor) {
            (nowMs - lastAccelMotionMs) <= 2_500L
        } else null
        val imuSummary = if (BuildConfig.DEBUG) imuTracker.snapshotAndReset() else null

        val sample = GpsSample(
            timestampMs = nowMs - fixAgeMs,
            lat = location.latitude,
            lon = location.longitude,
            altitudeMeters = when {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> altitude
                else -> seaLevel.resolve(altitude, mslAltitude)
            },
            accuracyMeters = accuracy,
            gpsSpeedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing else null,
            source = source
        )
        val geoidFallback = if (sample.altitudeMeters == null && altitude != null &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) Location(location) else null
        val sensors = ble.snapshotAndConsumeBikeDistance()
        val pollMs = gpsPollMs
        val log = trackLog

        // One worker keeps fixes in arrival order even when the geoid lookup below blocks.
        scope.launch(trackDispatcher) {
            val resolvedSample = geoidFallback?.let { copy ->
                runCatching {
                    AltitudeConverter().addMslAltitudeToLocation(this@TrackRecorderService, copy)
                    sample.copy(altitudeMeters = seaLevel.resolve(copy.altitude, copy.mslAltitudeMeters))
                }.getOrNull()
            } ?: sample
            var updatedPoints: List<FitRecord>? = null
            var updatedDist = 0.0
            var speed = 0.0
            synchronized(fitLock) {
                val writer = fitWriter ?: return@synchronized
                val accepted: FitRecord?
                val splineUpdates: List<Pair<Int, FitRecord>>
                if (BuildConfig.DEBUG) {
                    val trace = filter.offerWithTrace(resolvedSample, state.sport, sensors, accelMoving, pollMs)
                    log?.logFilter(resolvedSample, state.sport, pollMs, accelMoving, lastMotionAgeMs, imuSummary, sensors, trace)
                    accepted = trace.accepted
                    splineUpdates = trace.splineUpdates
                } else {
                    val res = filter.offer(resolvedSample, state.sport, sensors, accelMoving, pollMs)
                    accepted = res.first
                    splineUpdates = res.second
                }
                if (accepted != null) {
                    writer.appendRecord(accepted)
                    for ((idx, fixed) in splineUpdates) {
                        writer.updateRecordInPlace(idx, fixed)
                    }
                    if (writer.currentRecords().size % 5 == 0 || splineUpdates.isNotEmpty()) {
                        writer.flushHeaderAndCrc()
                    }
                    updatedPoints = filter.currentPoints()
                    updatedDist = filter.totalDistanceMeters()
                    speed = accepted.speedMps
                } else {
                    speed = filter.smoothedSpeedMps()
                }
            }
            if (updatedPoints != null) {
                val pts = updatedPoints
                TrackRecorder.update {
                    it.copy(
                        points = pts,
                        distanceMeters = updatedDist,
                        speedMps = speed
                    )
                }
            } else {
                TrackRecorder.update { it.copy(speedMps = speed) }
            }
        }
    }

    private fun shouldLogSensor(type: Int, nowMs: Long, peakValue: Float? = null): Float? {
        if (!BuildConfig.DEBUG) return null
        val prevPeak = peakValue?.let { cur ->
            val old = peakSinceLastLog[type]
            val combined = if (old != null && old > cur) old else cur
            peakSinceLastLog[type] = combined
            combined
        }
        val last = lastSensorLogMs[type] ?: 0L
        if (nowMs - last < 100L) return null
        lastSensorLogMs[type] = nowMs
        peakSinceLastLog.remove(type)
        return prevPeak
    }

    override fun onSensorChanged(event: SensorEvent) {
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                val rot = FloatArray(9)
                val ori = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rot, event.values)
                SensorManager.getOrientation(rot, ori)
                val deg = ((Math.toDegrees(ori[0].toDouble()) + 360.0) % 360.0).toFloat()
                TrackRecorder.update { it.copy(compassAzimuthDeg = deg, hasCompass = true) }
                if (BuildConfig.DEBUG && shouldLogSensor(Sensor.TYPE_ROTATION_VECTOR, now) != null) {
                    trackLog?.logSensorSample(
                        "rot",
                        mapOf(
                            "v0" to event.values.getOrNull(0),
                            "v1" to event.values.getOrNull(1),
                            "v2" to event.values.getOrNull(2),
                            "azimuthDeg" to deg,
                            "eventTsNs" to event.timestamp,
                            "accuracy" to event.accuracy
                        ),
                        now
                    )
                }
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
                    val peak = shouldLogSensor(Sensor.TYPE_LINEAR_ACCELERATION, now, mag)
                    if (peak != null) {
                        trackLog?.logSensorSample(
                            "lin_acc",
                            mapOf(
                                "x" to x,
                                "y" to y,
                                "z" to z,
                                "mag" to mag,
                                "maxMagSinceLast" to peak,
                                "triggered" to triggered,
                                "eventTsNs" to event.timestamp,
                                "accuracy" to event.accuracy
                            ),
                            now
                        )
                    }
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
                    val peakDev = shouldLogSensor(Sensor.TYPE_ACCELEROMETER, now, devFromG)
                    if (peakDev != null) {
                        trackLog?.logSensorSample(
                            "acc",
                            mapOf(
                                "x" to lastAccel[0],
                                "y" to lastAccel[1],
                                "z" to lastAccel[2],
                                "mag" to mag,
                                "devFromG" to devFromG,
                                "maxDevSinceLast" to peakDev,
                                "triggered" to triggered,
                                "eventTsNs" to event.timestamp,
                                "accuracy" to event.accuracy
                            ),
                            now
                        )
                    }
                }
                if (rotationSensor == null && hasMag) updateFallbackCompass()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, lastMag, 0, 3)
                hasMag = true
                if (BuildConfig.DEBUG && shouldLogSensor(Sensor.TYPE_MAGNETIC_FIELD, now) != null) {
                    trackLog?.logSensorSample(
                        "mag",
                        mapOf(
                            "x" to lastMag[0],
                            "y" to lastMag[1],
                            "z" to lastMag[2],
                            "eventTsNs" to event.timestamp,
                            "accuracy" to event.accuracy
                        ),
                        now
                    )
                }
                if (rotationSensor == null && hasAccel) updateFallbackCompass()
            }
            Sensor.TYPE_GYROSCOPE -> {
                if (!BuildConfig.DEBUG) return
                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]
                val mag = sqrt(x * x + y * y + z * z)
                imuTracker.recordGyro(mag)
                val peak = shouldLogSensor(Sensor.TYPE_GYROSCOPE, now, mag)
                if (peak != null) {
                    trackLog?.logSensorSample(
                        "gyro",
                        mapOf(
                            "x" to x,
                            "y" to y,
                            "z" to z,
                            "mag" to mag,
                            "maxMagSinceLast" to peak,
                            "eventTsNs" to event.timestamp,
                            "accuracy" to event.accuracy
                        ),
                        now
                    )
                }
            }
            Sensor.TYPE_PRESSURE -> {
                if (!BuildConfig.DEBUG) return
                val hpa = event.values[0]
                imuTracker.recordBaro(hpa)
                if (shouldLogSensor(Sensor.TYPE_PRESSURE, now) != null) {
                    val baroAltM = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hpa)
                    trackLog?.logSensorSample(
                        "baro",
                        mapOf(
                            "hpa" to hpa,
                            "baroAltM" to baroAltM,
                            "eventTsNs" to event.timestamp,
                            "accuracy" to event.accuracy
                        ),
                        now
                    )
                }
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

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "Запись тренировки", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Постоянное уведомление с метриками и управлением во время записи трека"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, TrackRecorderService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun buildNotification(
        phaseOverride: RecordingPhase? = null,
        sportOverride: WorkoutSport? = null
    ): Pair<Notification, RecordingNotificationContent> {
        val state = TrackRecorder.state.value
        val phase = phaseOverride ?: state.phase
        val sport = sportOverride ?: state.sport
        val configuredRoles = sensorStore.all().map { it.role }.toSet()
        val content = buildRecordingNotificationContent(
            phase = phase,
            sport = sport,
            elapsedMs = state.elapsedMs,
            distanceMeters = state.distanceMeters,
            heartRate = state.heartRate,
            cadence = state.cadence,
            power = state.power,
            temperatureC = state.temperatureC,
            connectedSensors = state.connectedSensors,
            configuredSensors = configuredRoles
        )
        val openAppPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val refreshPi = serviceActionPendingIntent(ACTION_REFRESH_NOTIF, 104)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stride)
            .setContentTitle(content.title)
            .setContentText(content.summaryText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.expandedText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openAppPi)
            .setDeleteIntent(refreshPi)

        when (phase) {
            RecordingPhase.RECORDING -> {
                builder.addAction(0, "Пауза", serviceActionPendingIntent(ACTION_PAUSE, 101))
                builder.addAction(0, "Стоп", serviceActionPendingIntent(ACTION_STOP, 103))
            }
            RecordingPhase.PAUSED -> {
                builder.addAction(0, "Старт", serviceActionPendingIntent(ACTION_RESUME, 102))
                builder.addAction(0, "Стоп", serviceActionPendingIntent(ACTION_STOP, 103))
            }
            RecordingPhase.IDLE -> Unit
        }
        val notif = builder.build()
        notif.flags = notif.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        return notif to content
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val (notif, content) = buildNotification()
        TrackRecorder.setServiceStatus(true, content.summaryText)
        nm.notify(NOTIF_ID, notif)
    }

    override fun onDestroy() {
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
        closeLogQuietly()
        releaseWakeLock()
        TrackRecorder.setServiceStatus(false, null)
        scope.cancel()
        super.onDestroy()
    }
}
