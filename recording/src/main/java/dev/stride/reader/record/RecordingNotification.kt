package dev.stride.reader.record

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.stride.reader.localized
import java.util.Locale
import kotlin.math.roundToInt

data class RecordingNotificationContent(
    val title: String,
    val summaryText: String,
    val expandedText: String
)

fun formatRecordingClock(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

fun buildRecordingNotificationContent(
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
    val clock = formatRecordingClock(elapsedMs)
    val dist = localized(R.string.recording_km_value, String.format(Locale.US, "%.2f", distanceMeters / 1000.0))
    // First line: sport · time · pace-or-speed · distance. Running and walking show pace, cycling shows speed.
    val avgSpeedMps = if (elapsedMs > 0L) distanceMeters / (elapsedMs / 1000.0) else 0.0
    val metric = when (sport) {
        WorkoutSport.BIKE -> localized(R.string.recording_speed, String.format(Locale.US, "%.1f", avgSpeedMps * 3.6))
        else -> if (avgSpeedMps > 0.1) {
            val sec = (1000.0 / avgSpeedMps).roundToInt()
            localized(R.string.recording_pace, String.format(Locale.US, "%d:%02d", sec / 60, sec % 60))
        } else "—"
    }
    val head = when (phase) {
        RecordingPhase.RECORDING -> sport.label
        RecordingPhase.PAUSED -> "${sport.label} ⏸"
        RecordingPhase.IDLE -> "Stride"
    }
    val title = listOf(head, clock, metric, dist).joinToString(" · ")
    // Second line: heart rate and the sensor count.
    val hrChip = when {
        heartRate != null -> "♥ $heartRate"
        SensorRole.HEART_RATE in connectedSensors || SensorRole.HEART_RATE in configuredSensors -> "♥ —"
        else -> null
    }
    val roles = (configuredSensors + connectedSensors).toList()
    val sensorsShort = if (roles.isNotEmpty()) localized(R.string.recording_sensors_short, connectedSensors.size, roles.size) else null
    val line2 = listOfNotNull(hrChip, sensorsShort).joinToString(" · ").ifEmpty { localized(R.string.recording_sensors_none) }
    val sensorDetails = if (roles.isEmpty()) {
        localized(R.string.recording_sensors_none)
    } else {
        val items = roles.map { role ->
            val connected = role in connectedSensors
            when (role) {
                SensorRole.HEART_RATE -> if (connected) localized(R.string.recording_heart, heartRate?.toString() ?: "—") else localized(R.string.recording_heart_searching)
                SensorRole.BIKE_POWER_CADENCE -> if (connected) {
                    val p = power?.let { localized(R.string.recording_watts, it) } ?: "—"
                    val c = cadence?.let { localized(R.string.recording_revolutions, it) } ?: ""
                    localized(R.string.recording_power_cadence, p, c)
                } else localized(R.string.recording_power_searching)
                SensorRole.STRYD -> if (connected) {
                    val p = power?.let { localized(R.string.recording_watts, it) } ?: localized(R.string.recording_stryd_waiting)
                    "Stryd $p"
                } else localized(R.string.recording_stryd_searching)
                SensorRole.BIKE_SPEED -> if (connected) localized(R.string.recording_bike_speed) else localized(R.string.recording_bike_speed_searching)
                SensorRole.TEMPERATURE -> if (connected) localized(R.string.recording_temperature, temperatureC?.let { "$it°C" } ?: "—") else localized(R.string.recording_temperature_searching)
            }
        }
        localized(R.string.recording_sensors_list, items.joinToString(", "))
    }
    return RecordingNotificationContent(
        title = title,
        summaryText = line2,
        expandedText = "$line2\n$sensorDetails"
    )
}

/** The ongoing notification of a recording: metrics, pause, resume and stop. */
class RecordingNotification(private val service: Service, private val sensorStore: SensorStore) {
    companion object {
        private const val LEGACY_CHANNEL_ID = "stride_recording"
        private const val CHANNEL_ID = "stride_recording_live"
        private const val ASK_CHANNEL_ID = "stride_recording_interrupted"
        const val NOTIF_ID = 4101
        const val ASK_ID = 4102
    }

    fun startForeground(
        phaseOverride: RecordingPhase? = null,
        sportOverride: WorkoutSport? = null,
        indoor: Boolean = false
    ) {
        val (notif, content) = build(phaseOverride, sportOverride)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Without GPS the location permission may be missing, and since Android 14 the type demands it. So does
            // the type of the sensors with Bluetooth; a workout needs nothing the user has to grant.
            var type = when {
                !indoor -> ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val btGranted = ContextCompat.checkSelfPermission(service, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
                if (btGranted) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
            }
            service.startForeground(NOTIF_ID, notif, type)
        } else {
            service.startForeground(NOTIF_ID, notif)
        }
        RecorderDiagnostics.service(true, content.summaryText)
    }

    fun createChannel() {
        val nm = service.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, localized(R.string.recording_channel_name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = localized(R.string.recording_channel_description)
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
    }

    // The launcher activity: this module does not know its class.
    private fun openApp() = Intent()
        .setComponent(requireNotNull(service.packageManager.getLaunchIntentForPackage(service.packageName)).component)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /**
     * The recording cannot go on by itself, and the phone is probably in a pocket: with sound and vibration.
     * A tap on the button may start the location service again.
     */
    fun askToContinue() {
        val manager = service.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(ASK_CHANNEL_ID, localized(R.string.recording_ask_channel_name), NotificationManager.IMPORTANCE_HIGH).apply {
            description = localized(R.string.recording_ask_channel_description)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        })
        val go = PendingIntent.getForegroundService(service, 105,
            Intent(service, TrackRecorderService::class.java).setAction(TrackRecorderService.ACTION_RESUME_LAST),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(service, 0,
            openApp(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(ASK_ID,
            NotificationCompat.Builder(service, ASK_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_recording)
                .setContentTitle(localized(R.string.recording_interrupted_title))
                .setContentText(localized(R.string.recording_interrupted_text))
                .setCategory(NotificationCompat.CATEGORY_WORKOUT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setAutoCancel(true)
                .addAction(0, localized(R.string.recording_action_continue), go)
                .build())
    }

    fun cancelAsk() {
        service.getSystemService(NotificationManager::class.java)?.cancel(ASK_ID)
    }

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(service, TrackRecorderService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            service,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    private fun build(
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
            service, 0,
            openApp(),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val refreshPi = serviceActionPendingIntent(TrackRecorderService.ACTION_REFRESH_NOTIF, 104)
        val builder = NotificationCompat.Builder(service, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_recording)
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
                builder.addAction(0, localized(R.string.recording_action_pause), serviceActionPendingIntent(TrackRecorderService.ACTION_PAUSE, 101))
                builder.addAction(0, localized(R.string.recording_action_stop), serviceActionPendingIntent(TrackRecorderService.ACTION_STOP, 103))
            }
            RecordingPhase.PAUSED -> {
                builder.addAction(0, localized(R.string.recording_action_start), serviceActionPendingIntent(TrackRecorderService.ACTION_RESUME, 102))
                builder.addAction(0, localized(R.string.recording_action_stop), serviceActionPendingIntent(TrackRecorderService.ACTION_STOP, 103))
            }
            RecordingPhase.IDLE -> Unit
        }
        val notif = builder.build()
        notif.flags = notif.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        return notif to content
    }

    fun update() {
        val nm = service.getSystemService(NotificationManager::class.java) ?: return
        val (notif, content) = build()
        RecorderDiagnostics.service(true, content.summaryText)
        nm.notify(NOTIF_ID, notif)
    }
}
