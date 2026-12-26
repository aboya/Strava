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
import dev.stride.reader.localized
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
        const val ACTION_RESUME_FILE = "dev.stride.reader.record.RESUME_FILE"
        const val ACTION_RELOAD_SETTINGS = "dev.stride.reader.record.RELOAD_SETTINGS"
        const val ACTION_REFRESH_NOTIF = "dev.stride.reader.record.REFRESH_NOTIF"
        // A recording left by a killed process. The system asks for it with an empty intent.
        const val ACTION_RECOVER = "dev.stride.reader.record.RECOVER"
        const val EXTRA_SPORT = "sport"
        const val EXTRA_GPS = "gps"
        const val ACTION_LANE = "dev.stride.reader.record.LANE"
        const val EXTRA_STADIUM = "stadium"
        const val EXTRA_LANE = "lane"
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
    private lateinit var intake: TrackIntake
    @Volatile
    private var trackLog: TrackLogWriter? = null

    @Volatile
    private var imuLog: ImuLog? = null
    private var imuLogger: ImuLogger? = null
    @Volatile
    private var walkTrace: WalkTrace? = null
    @Volatile
    private var gyro: GyroListener? = null
    // The geoid offset outlives a recording; the selector and the filter start with each one.
    private val seaLevel = MslAltitude()
    private val mslSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    @Volatile
    private var gpsPollMs = 1_000L
    @Volatile
    private var fullTracking = true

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
        session = RecordingSession(this, StoredRecordings(this, ::event), marker, files) { resumed ->
            RecordingPipeline(mslSupported, seaLevel = seaLevel,
                filter = if (resumed != null) TrackFilter(resumed.records, resumed.totalDistanceMeters) else TrackFilter())
        }
        gpsPollMs = sensorStore.gpsPollIntervalMs()
        fullTracking = sensorStore.fullTracking()
        ble = SensorLinks.manager(this)
        if (BuildConfig.DEBUG) {
            ble.diagnosticListener = { ev -> trackLog?.logBleEvent(ev) }
        }
        locations = LocationSources(this, { gpsPollMs }, { trackLog }, fullTracking = { fullTracking }, onFix = ::handleLocation)
        motion = MotionSensors(this)
        motion.onAttitude = { atMs, matrix -> if (gyro == null) walkTrace?.attitude(atMs, matrix) }
        if (BuildConfig.DEBUG) imuLogger = ImuLogger(this) { imuLog }
        intake = TrackIntake(session, { TrackRecorder.state.value }, TrackRecorder::update, inputs)
        notification = RecordingNotification(this, sensorStore)
        TrackRecorder.update { it.copy(hasCompass = motion.hasCompass) }
        TrackRecorder.loadStadium(this)
        notification.createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val sport = intent.getStringExtra(EXTRA_SPORT)
                    ?.let { runCatching { WorkoutSport.valueOf(it) }.getOrNull() }
                    ?: TrackRecorder.state.value.sport
                val indoor = !intent.getBooleanExtra(EXTRA_GPS, true)
                val lane = StadiumLane.of(intent.getStringExtra(EXTRA_STADIUM), intent.getIntExtra(EXTRA_LANE, 1))
                if (enterForeground(sport, indoor)) session.start(sport, indoor, lane)
            }
            ACTION_RESUME_LAST -> {
                val active = marker.read()
                if (enterForeground(active?.sport, active?.indoor == true)) session.resumeLast(TrackRecorder.state.value.stadium)
            }
            ACTION_RESUME_FILE -> {
                val target = TrackRecorder.takeResumeTarget()
                if (target == null) stopSelf()
                else if (enterForeground(null, indoor = false)) session.resumeFile(target, TrackRecorder.state.value.stadium)
            }
            // Started again by the system after the process was killed. Since Android 14 it says at once whether
            // the location may be used now, see enterForeground. Before that GPS would silently stay empty.
            null -> recover(startId, location = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                granted(Manifest.permission.ACCESS_FINE_LOCATION))
            ACTION_RECOVER -> recover(startId, location = granted(Manifest.permission.ACCESS_FINE_LOCATION))
            ACTION_LANE -> if (session.stage == RecordingStage.IDLE) stopSelf(startId)
                else StadiumLane.of(intent.getStringExtra(EXTRA_STADIUM), intent.getIntExtra(EXTRA_LANE, 0))?.let(session::changeLane)
            ACTION_PAUSE -> session.pause()
            ACTION_RESUME -> session.resume()
            // A button of an old notification may be pressed when nothing is recorded.
            ACTION_STOP -> if (!session.stop()) stopSelf(startId)
            ACTION_RELOAD_SETTINGS -> {
                val updated = sensorStore.gpsPollIntervalMs()
                val full = sensorStore.fullTracking()
                if (updated != gpsPollMs || full != fullTracking) {
                    gpsPollMs = updated
                    fullTracking = full
                    logEvent("lifecycle") {
                        mapOf("event" to "reload_settings", "gpsPollMs" to gpsPollMs, "fullTracking" to fullTracking)
                    }
                    if (sensorsActive && TrackRecorder.state.value.gps) {
                        locations.restart()
                    }
                }
                // Sensors paired (or removed) in settings while recording: connect them now, without a stop.
                if (sensorsActive) {
                    val btGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                        granted(Manifest.permission.BLUETOOTH_CONNECT)
                    if (btGranted) {
                        logEvent("lifecycle") { mapOf("event" to "reload_sensors") }
                        ble.connectConfigured()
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
    private fun enterForeground(sport: WorkoutSport?, indoor: Boolean): Boolean {
        gpsPollMs = sensorStore.gpsPollIntervalMs()
        fullTracking = sensorStore.fullTracking()
        try {
            notification.startForeground(phaseOverride = RecordingPhase.RECORDING, sportOverride = sport, indoor = indoor)
        } catch (e: RuntimeException) {
            Debug.log("Запись: ${Debug.failure(e)}")
            if (session.stage != RecordingStage.IDLE) return true
            if (marker.read() != null) notification.askToContinue()
            else TrackRecorder.update { it.copy(error = localized(R.string.recording_start_denied)) }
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
            Recovery.RESUME -> requireNotNull(active).let { if (enterForeground(it.sport, it.indoor)) session.recover(it) }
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
        // A run on a stadium lies on its lane already.
        val run = recording.sport == WorkoutSport.RUN && recording.stadium == null
        if (recording.indoor || (recording.sport != WorkoutSport.WALK && !run)) return
        if (run) gyro = GyroListener(this) { atMs, radians -> walkTrace?.turn(atMs, radians) }.also { it.start() }
        openWalkTrace(recording)
    }

    // A walk or a run without it is saved uncorrected.
    private fun openWalkTrace(opened: OpenedRecording) {
        val name = (opened.replaces.lastOrNull() ?: opened.handle.ref).displayName
        walkTrace = try {
            WalkTrace(FitStorage.createOrOpenLog(this, name, System.currentTimeMillis(), FitStorage.WALK_EXT)) { write ->
                files.launch { write() }
            }
        } catch (e: Exception) {
            Debug.log("walk trace: ${Debug.failure(e)}")
            null
        }
    }

    private fun closeWalkTrace() {
        gyro?.stop()
        gyro = null
        walkTrace?.close()
        walkTrace = null
    }

    override fun turns() = motion.turns.track()

    override fun turns(fromMs: Long) = motion.turns.track(fromMs)

    override fun started(recording: OpenedRecording, elapsedMs: Long) {
        // Before the phase changes: the preview lets the sensors go when it does.
        ensureSensorsAndPollingActive(gps = !recording.indoor)
        TrackRecorder.update { it.begun(recording.handle.ref, recording.sport, recording.resumed, elapsedMs, recording.indoor, recording.stadium) }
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
        RecorderDiagnostics.stadium = { session.stadiumStatus }
        openImuLog(name)
        motion.imuTracker.snapshotAndReset()
        logSessionHeader(
            event = if (opened.resumed == null) "session_start" else "session_resume",
            sport = opened.sport,
            fitName = name,
            resumedRecords = opened.resumed?.records?.size ?: 0,
            resumedDistanceM = opened.resumed?.totalDistanceMeters ?: 0.0,
            gps = !opened.indoor,
            stadium = opened.stadium
        )
        if (BuildConfig.DEBUG) ble.openLinks().forEach { log?.logBleEvent(it) }
    }

    override fun autoLap() = TrackRecorder.state.value.autoLap

    override fun map() = TrackRecorder.map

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
        timerJob = scope.launch {
            while (TrackRecorder.state.value.phase == RecordingPhase.PAUSED) {
                delay(1_000L)
                notification.tickPaused()
            }
        }
    }

    override fun resumed() {
        acquireWakeLock()
        // The wheel may have turned during the pause.
        ble.restartWheel()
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
        closeWalkTrace()
        val state = TrackRecorder.state.value
        logEvent("lifecycle", endMs) {
            mapOf("event" to "stop", "elapsedMs" to activeMs, "distanceM" to state.distanceMeters, "pointsCount" to state.points.size)
        }
    }

    override fun fileClosed() {
        closeWalkTrace()
        closeLogQuietly()
    }

    override fun stopping() {
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
    }

    override fun finished(error: String?, latest: FitFileRef?, activeMs: Long?) {
        TrackRecorder.update { it.ended(error, latest, activeMs) }
        leave()
    }

    private fun leave() {
        releaseWakeLock()
        RecorderDiagnostics.service(false, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
        resumedDistanceM: Double,
        gps: Boolean,
        stadium: StadiumLane?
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
                "gps" to gps,
                "stadium" to stadium?.type?.name,
                "lane" to stadium?.lane,
                "gpsPollMs" to gpsPollMs,
                "fullTracking" to fullTracking,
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
    private fun ensureSensorsAndPollingActive(gps: Boolean) {
        if (sensorsActive) return
        sensorsActive = true
        if (gps) locations.start()
        motion.start()
        imuLogger?.start()?.let { started -> logEvent("imu_start") { started } }

        val btGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        if (btGranted) {
            SensorLinks.hold(this, this)
            // What the wheel did before the start is not part of the recording.
            ble.restartWheel()
        }
        bleCollectJob?.cancel()
        bleCollectJob = scope.launch {
            ble.info.collect { info ->
                TrackRecorder.update { it.withSensors(info) }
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
                intake.tick(System.currentTimeMillis(), SystemClock.elapsedRealtime())
                notification.tick()
                delay(1_000L)
            }
        }
    }

    private val inputs = object : TrackIntake.Inputs {
        override val pollMs get() = gpsPollMs
        override fun sensors() = ble.snapshotAndConsumeBikeDistance()
        override fun moving(nowMs: Long) = motion.moving(nowMs)

        override fun sourceChanged(from: String?, to: String, nowMs: Long) {
            if (!BuildConfig.DEBUG) return
            RecorderDiagnostics.trackSource = to
            logEvent("track_source", nowMs) { mapOf("from" to from, "to" to to) }
        }

        override fun filterLog(nowMs: Long): ((GpsSample, FilterInput, FilterTrace) -> Unit)? {
            if (!BuildConfig.DEBUG) return null
            val motionAgeMs = motion.lastMotionAgeMs(nowMs)
            val imu = motion.imuTracker.snapshotAndReset()
            val log = trackLog ?: return null
            return { sample, input, trace ->
                log.logFilter(sample, input.sport, input.pollMs, input.moving, motionAgeMs, imu, input.sensors, trace)
            }
        }
    }

    private fun handleLocation(location: Location, source: String, isPrimary: Boolean) {
        val nowMs = System.currentTimeMillis()
        val monoNs = SystemClock.elapsedRealtimeNanos()
        if (BuildConfig.DEBUG) {
            trackLog?.logLocation(source, isPrimary, TrackRecorder.state.value.phase, location, nowMs, monoNs)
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
        if (TrackRecorder.state.value.phase == RecordingPhase.RECORDING) walkTrace?.fix(fix)
        intake.offer(fix) { seaLevelOf(Location(location)) }
    }

    // The converter writes its answer into the location, so it gets a copy.
    private fun seaLevelOf(copy: Location): Double? {
        if (!mslSupported) return null
        return try {
            AltitudeConverter().addMslAltitudeToLocation(this, copy)
            if (copy.hasMslAltitude()) copy.mslAltitudeMeters else null
        } catch (e: Exception) {
            logEvent("geoid_failed") { mapOf("error" to e.javaClass.simpleName) }
            null
        }
    }

    override fun onDestroy() {
        timerJob?.cancel()
        bleCollectJob?.cancel()
        stopSensorsAndPolling()
        ble.diagnosticListener = null
        releaseWakeLock()
        RecorderDiagnostics.service(false, null)
        session.abandon { failure -> TrackRecorder.update { it.ended(failure ?: INTERRUPTED, null, null) } }
        scope.cancel()
        super.onDestroy()
    }
}

internal val INTERRUPTED get() = localized(R.string.recording_interrupted_by_system)
