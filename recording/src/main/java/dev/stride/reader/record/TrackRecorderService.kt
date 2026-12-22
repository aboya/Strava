package dev.stride.reader.record

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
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
import dev.stride.reader.Debug
import dev.stride.reader.geoPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while [RecordingSession] records, and brings it the fixes and sensor values. The order of
 * a recording's steps is decided there; here are the notification, the wake lock, the sensors and the raw logs.
 */
class TrackRecorderService : Service(), RecordingSession.Host {
    companion object {
        const val ACTION_START = "dev.stride.reader.record.START"
        const val ACTION_PAUSE = "dev.stride.reader.record.PAUSE"
        const val ACTION_RESUME = "dev.stride.reader.record.RESUME"
        const val ACTION_STOP = "dev.stride.reader.record.STOP"
        const val ACTION_RESUME_LAST = "dev.stride.reader.record.RESUME_LAST"
        const val ACTION_RELOAD_SETTINGS = "dev.stride.reader.record.RELOAD_SETTINGS"
        const val ACTION_REFRESH_NOTIF = "dev.stride.reader.record.REFRESH_NOTIF"
        // A recording left by a killed process. The system asks for it with an empty intent.
        const val ACTION_RECOVER = "dev.stride.reader.record.RECOVER"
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private val files = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private lateinit var marker: RecordingMarker
    private lateinit var session: RecordingSession
    @Volatile
    private var trackLog: TrackLogWriter? = null

    @Volatile
    private var imuLog: ImuLog? = null
    private var imuLogger: ImuLogger? = null
    // The geoid offset outlives a recording; the selector and the filter start with each one.
    private val seaLevel = MslAltitude()
    private val mslSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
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
        marker = RecordingMarker.of(this)
        session = RecordingSession(this, StoredRecordings(this), marker, files) { resumed ->
            RecordingPipeline(mslSupported, seaLevel = seaLevel,
                filter = if (resumed != null) TrackFilter(resumed.records, resumed.totalDistanceMeters) else TrackFilter())
        }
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
                if (enterForeground(sport)) session.start(sport)
            }
            ACTION_RESUME_LAST -> {
                if (enterForeground(marker.read()?.sport)) session.resumeLast()
            }
            // Started again by the system after the process was killed. Since Android 14 it says at once whether
            // the location may be used now, see enterForeground. Before that GPS would silently stay empty.
            null -> recover(startId, location = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                granted(Manifest.permission.ACCESS_FINE_LOCATION))
            ACTION_RECOVER -> recover(startId, location = granted(Manifest.permission.ACCESS_FINE_LOCATION))
            ACTION_PAUSE -> session.pause()
            ACTION_RESUME -> session.resume()
            // A button of an old notification may be pressed when nothing is recorded.
            ACTION_STOP -> if (!session.stop()) stopSelf(startId)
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

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    // The system may refuse a start from the background. Then the notification asks the user.
    private fun enterForeground(sport: WorkoutSport?): Boolean {
        gpsPollMs = sensorStore.gpsPollIntervalMs()
        try {
            notification.startForeground(phaseOverride = RecordingPhase.RECORDING, sportOverride = sport)
        } catch (e: RuntimeException) {
            Debug.log("Запись: ${Debug.failure(e)}")
            if (session.stage != RecordingStage.IDLE) return true
            if (marker.read() != null) notification.askToContinue()
            else TrackRecorder.update { it.copy(error = "Система не разрешила начать запись. Откройте Stride и повторите.") }
            stopSelf()
            return false
        }
        acquireWakeLock()
        notification.cancelAsk()
        return true
    }

    private fun recover(startId: Int, location: Boolean) {
        if (session.stage != RecordingStage.IDLE) return
        val active = marker.read()
        when (recoveryOf(active, System.currentTimeMillis(), location)) {
            Recovery.NONE -> stopSelf(startId)
            Recovery.FINISH -> session.finishInterrupted(requireNotNull(active))
            Recovery.RESUME -> if (enterForeground(active?.sport)) session.recover(requireNotNull(active))
            Recovery.ASK -> {
                notification.askToContinue()
                TrackRecorder.update { it.copy(error = INTERRUPTED) }
                stopSelf(startId)
            }
        }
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

    override fun openFailed(message: String) {
        TrackRecorder.update { it.copy(error = message) }
        leave()
    }

    override fun fileOpened(recording: OpenedRecording) {
        if (BuildConfig.DEBUG) openLogs(recording)
    }

    override fun started(recording: OpenedRecording, elapsedMs: Long) {
        val summary = recording.resumed
        val records = summary?.records.orEmpty()
        val last = records.lastOrNull()
        // Before the phase changes: the preview lets the sensors go when it does.
        ensureSensorsAndPollingActive()
        TrackRecorder.update {
            it.copy(
                phase = RecordingPhase.RECORDING,
                sport = recording.sport,
                points = records,
                currentLocation = last?.let { p -> geoPoint(p.lat, p.lon) } ?: it.currentLocation,
                trackBearingDeg = if (records.size >= 2) {
                    val prev = records[records.lastIndex - 1]
                    GeoMath.bearingDegrees(prev.lat, prev.lon, records.last().lat, records.last().lon)
                } else if (summary != null) 0f else it.trackBearingDeg,
                elapsedMs = elapsedMs,
                distanceMeters = summary?.totalDistanceMeters ?: 0.0,
                speedMps = last?.speedMps ?: 0.0,
                currentFile = recording.handle.ref,
                lastFile = recording.handle.ref,
                error = null
            )
        }
        startTimerLoop()
        notification.update()
    }

    // A recording goes on without the event log.
    private fun openLogs(opened: OpenedRecording) {
        val name = (opened.replaces.lastOrNull() ?: opened.handle.ref).displayName
        val log = runCatching {
            TrackLogWriter(FitStorage.createOrOpenLog(this, name, System.currentTimeMillis()))
        }.getOrNull()
        trackLog = log
        RecorderDiagnostics.log = log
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

    // The foreground service, GPS and the sensors stay on during a pause.
    override fun paused(elapsedMs: Long) {
        timerJob?.cancel()
        if (BuildConfig.DEBUG) {
            logEvent("lifecycle") {
                mapOf("event" to "pause", "elapsedMs" to elapsedMs, "distanceM" to TrackRecorder.state.value.distanceMeters)
            }
            trackLog?.requestFlush()
            imuLog?.flush()
        }
        TrackRecorder.update { it.copy(phase = RecordingPhase.PAUSED, elapsedMs = elapsedMs) }
        notification.update()
    }

    override fun resumed() {
        acquireWakeLock()
        // The wheel may have turned during the pause.
        ble.snapshotAndConsumeBikeDistance()
        if (BuildConfig.DEBUG) {
            motion.imuTracker.snapshotAndReset()
            logEvent("lifecycle") {
                mapOf("event" to "resume", "elapsedMs" to session.elapsedMs(), "distanceM" to TrackRecorder.state.value.distanceMeters)
            }
        }
        TrackRecorder.update { it.copy(phase = RecordingPhase.RECORDING) }
        startTimerLoop()
        notification.update()
    }

    override fun event(type: String, payload: Map<String, Any?>) = logEvent(type) { payload }

    override fun writeFailed(message: String?) = TrackRecorder.update { it.copy(error = message) }

    override fun fileClosing(activeMs: Long, endMs: Long) {
        val state = TrackRecorder.state.value
        logEvent("lifecycle", endMs) {
            mapOf("event" to "stop", "elapsedMs" to activeMs, "distanceM" to state.distanceMeters, "pointsCount" to state.points.size)
        }
    }

    override fun fileClosed() = closeLogQuietly()

    override fun stopping() {
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
    }

    override fun finished(error: String?, latest: FitFileRef?, activeMs: Long?) {
        showIdle(error, latest, activeMs)
        leave()
    }

    private fun leave() {
        releaseWakeLock()
        RecorderDiagnostics.service(false, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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

    // A recording goes on without the sensor file; the event log then says why it is missing.
    private fun openImuLog(fitName: String) {
        if (!BuildConfig.DEBUG) return
        try {
            val opened = ImuLog(FitStorage.createOrOpenLog(this, fitName, System.currentTimeMillis(), FitStorage.IMU_EXT))
            imuLog = opened
            RecorderDiagnostics.imuLog = opened
        } catch (e: Exception) {
            logEvent("imu_error") { mapOf("error" to e.javaClass.simpleName, "message" to e.message) }
        }
    }

    private fun closeImuLog() {
        val log = imuLog ?: return
        imuLog = null
        log.close()
        logEvent("imu_stop") { mapOf("samples" to log.samples, "bytes" to log.bytesWritten, "error" to log.lastError) }
    }

    private fun closeLogQuietly() {
        closeImuLog()
        val log = trackLog
        trackLog = null
        RecorderDiagnostics.fileClosed()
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
        RecorderDiagnostics.gmsAvailable = (gmsCode == ConnectionResult.SUCCESS)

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
                val total = session.elapsedMs()
                session.alive()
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
        val current = session.pipeline
        val decision = current.select(fix)
        if (!decision.taken) return
        if (BuildConfig.DEBUG && decision.switched(source)) {
            RecorderDiagnostics.trackSource = source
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
        session.withFile { writer ->
            // The platform geoid model reads files and may block; without it the altitude stays empty.
            val resolvedSample = geoidFallback?.let { copy ->
                runCatching {
                    AltitudeConverter().addMslAltitudeToLocation(this@TrackRecorderService, copy)
                    current.withSeaLevel(sample, copy.altitude, copy.mslAltitudeMeters)
                }.onFailure { logEvent("geoid_failed", nowMs) { mapOf("error" to it.javaClass.simpleName) } }.getOrNull()
            } ?: sample
            // A new recording may have replaced the pipeline since the fix was selected.
            val active = session.pipeline
            val filter = active.filter
            val trace = active.offer(resolvedSample, state.sport, sensors, accelMoving, pollMs)
            if (BuildConfig.DEBUG) {
                log?.logFilter(resolvedSample, state.sport, pollMs, accelMoving, lastMotionAgeMs, imuSummary, sensors, trace)
            }
            val accepted = trace.accepted
            if (accepted == null) {
                TrackRecorder.update { it.copy(speedMps = filter.smoothedSpeedMps()) }
                return@withFile
            }
            session.writing {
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
        RecorderDiagnostics.service(false, null)
        session.abandon { failure -> showIdle(failure ?: INTERRUPTED, null) }
        scope.cancel()
        super.onDestroy()
    }
}

internal const val INTERRUPTED = "Запись прервана системой. Запись можно продолжить."
