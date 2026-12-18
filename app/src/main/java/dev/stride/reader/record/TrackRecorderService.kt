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
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import dev.stride.reader.MainActivity
import dev.stride.reader.MapPoint
import dev.stride.reader.R
import dev.stride.reader.geoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    private var wakeLock: PowerManager.WakeLock? = null

    private var fileHandle: FitFileHandle? = null
    private var fitWriter: FitWriter? = null
    private var filter = TrackFilter()
    private val fitLock = Any()

    private var activeStartWallMs = 0L
    private var accumulatedTimerMs = 0L
    @Volatile
    private var gpsPollMs = 1_000L

    // Compass & Accelerometer state
    private var rotationSensor: Sensor? = null
    private var accelSensor: Sensor? = null
    private var linearAccelSensor: Sensor? = null
    private var magSensor: Sensor? = null
    private val lastAccel = FloatArray(3)
    private val lastMag = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false
    private var lastAccelMotionMs = 0L
    private var hasMotionSensor = false
    private var sensorsActive = false
    private var locationActive = false

    private val locationListener = LocationListenerCompat { location ->
        handleLocation(location)
    }

    override fun onCreate() {
        super.onCreate()
        locationManager = getSystemService(LocationManager::class.java)
        sensorManager = getSystemService(SensorManager::class.java)
        sensorStore = SensorStore(this)
        gpsPollMs = sensorStore.gpsPollIntervalMs()
        ble = BleSensorManager(this)
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        magSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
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
                val handle = FitStorage.createNew(this@TrackRecorderService, sport, now)
                val writer = FitWriter(handle.channel, sport, now, resumeFrom = null)
                handle to writer
            }
            result.onSuccess { (handle, writer) ->
                synchronized(fitLock) {
                    fileHandle = handle
                    fitWriter = writer
                    filter = TrackFilter()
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
                val latest = FitStorage.findLatest(this@TrackRecorderService)
                    ?: error("Нет сохранённого FIT-файла")
                val handle = FitStorage.openForAppend(this@TrackRecorderService, latest)
                val summary = FitReader.read(handle.channel)
                val writer = FitWriter(handle.channel, summary.sport, summary.startTimeMs, resumeFrom = summary)
                Triple(handle, writer, summary)
            }
            result.onSuccess { (handle, writer, summary) ->
                synchronized(fitLock) {
                    fileHandle = handle
                    fitWriter = writer
                    filter = TrackFilter(summary.records, summary.totalDistanceMeters)
                }
                val priorElapsed = if (summary.records.size >= 2) {
                    (summary.records.last().timestampMs - summary.records.first().timestampMs).coerceAtLeast(0L)
                } else 0L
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
        scope.launch(Dispatchers.IO) {
            synchronized(fitLock) {
                runCatching { fitWriter?.finalizeFile(endMs) }
                closeFileQuietly()
            }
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

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (locationActive) return
        val fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fineGranted) return
        val provider = when {
            locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                locationManager.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
            locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> null
        } ?: return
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
    }

    @SuppressLint("MissingPermission")
    private fun stopLocationUpdates() {
        if (!locationActive) return
        locationActive = false
        runCatching { LocationManagerCompat.removeUpdates(locationManager, locationListener) }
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

    private fun handleLocation(location: Location) {
        val currentMapPoint = geoPoint(location.latitude, location.longitude)
        val state = TrackRecorder.state.value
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

        val accelMoving = if (hasMotionSensor) {
            (System.currentTimeMillis() - lastAccelMotionMs) <= 2_500L
        } else null

        val sample = GpsSample(
            timestampMs = System.currentTimeMillis(),
            lat = location.latitude,
            lon = location.longitude,
            altitudeMeters = if (location.hasAltitude()) location.altitude else null,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else 999f,
            gpsSpeedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            bearingDeg = if (location.hasBearing()) location.bearing else null
        )
        val sensors = ble.snapshotAndConsumeBikeDistance()
        val pollMs = gpsPollMs

        scope.launch(Dispatchers.IO) {
            var updatedPoints: List<FitRecord>? = null
            var updatedDist = 0.0
            var speed = 0.0
            synchronized(fitLock) {
                val writer = fitWriter ?: return@synchronized
                val (accepted, splineUpdates) = filter.offer(sample, state.sport, sensors, accelMoving, pollMs)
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
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val mag = sqrt(
                    event.values[0] * event.values[0] +
                        event.values[1] * event.values[1] +
                        event.values[2] * event.values[2]
                )
                if (mag > 1.1f) lastAccelMotionMs = now
            }
            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, lastAccel, 0, 3)
                hasAccel = true
                if (linearAccelSensor == null) {
                    val mag = sqrt(lastAccel[0] * lastAccel[0] + lastAccel[1] * lastAccel[1] + lastAccel[2] * lastAccel[2])
                    if (kotlin.math.abs(mag - 9.81f) > 1.2f) lastAccelMotionMs = now
                }
                if (rotationSensor == null && hasMag) updateFallbackCompass()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, lastMag, 0, 3)
                hasMag = true
                if (rotationSensor == null && hasAccel) updateFallbackCompass()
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
        releaseWakeLock()
        TrackRecorder.setServiceStatus(false, null)
        scope.cancel()
        super.onDestroy()
    }
}
