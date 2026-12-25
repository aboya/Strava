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
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.stride.reader.localized
import java.util.Locale
import kotlin.math.roundToInt

data class RecordingNotificationContent(
    val title: String,
    val chips: List<ReadingChip>,
    val sensors: String
) {
    // The line as plain text, for places that do not show the layout. Its icons do not blink.
    val summaryText get() = (chips.map { "${it.reading.icon} ${it.value}" } + sensors).joinToString(" · ")
}

/** An icon with its value. A [hidden] icon is in the dark half of its blinking and keeps its place. */
data class ReadingChip(val reading: SensorReading, val value: String, val hidden: Boolean)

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
    power: Int?,
    connectedSensors: Set<SensorRole>,
    configuredSensors: Set<SensorRole>,
    blinkOff: Boolean = false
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
    // Second line: heart rate, power and the sensor count.
    val roles = configuredSensors + connectedSensors
    val searching = searchedReadings(connectedSensors, configuredSensors)
    val chips = SensorReading.entries.mapNotNull { reading ->
        val value = when (reading) {
            SensorReading.HEART_RATE -> heartRate?.toString()
            SensorReading.POWER -> power?.let { localized(R.string.recording_watts, it) }
        }
        if (value == null && reading.roles.none { it in roles }) return@mapNotNull null
        ReadingChip(reading, value ?: "—", hidden = blinkOff && reading in searching)
    }
    return RecordingNotificationContent(
        title = title,
        chips = chips,
        sensors = if (roles.isEmpty()) localized(R.string.recording_sensors_none)
            else localized(R.string.recording_sensors_short, connectedSensors.size, roles.size)
    )
}

/** A value with an icon in the notification, and the sensors that can bring it. */
enum class SensorReading(val icon: String, val roles: Set<SensorRole>) {
    HEART_RATE("♥", setOf(SensorRole.HEART_RATE)),
    // The yellow emoji, as in the numbers of a recorded track.
    POWER("⚡", setOf(SensorRole.BIKE_POWER_CADENCE, SensorRole.STRYD))
}

/** The readings with a paired sensor and none connected: their icons blink. */
fun searchedReadings(connected: Set<SensorRole>, configured: Set<SensorRole>): Set<SensorReading> =
    SensorReading.entries.filterTo(mutableSetOf()) { reading ->
        reading.roles.any { it in configured } && reading.roles.none { it in connected }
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

    // The icons of the sensors that are searched for are hidden in every other second.
    private var blinkOff = false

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
        RecorderDiagnostics.service(true, content.summaryText, content.chips.filter { it.hidden }.map { it.reading.name })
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

    private fun view(content: RecordingNotificationContent) =
        RemoteViews(service.packageName, R.layout.recording_notification).apply {
            setTextViewText(R.id.recording_title, content.title)
            setTextViewText(R.id.recording_sensors, content.sensors)
            for (reading in SensorReading.entries) {
                val (icon, value) = when (reading) {
                    SensorReading.HEART_RATE -> R.id.recording_heart_icon to R.id.recording_heart_value
                    SensorReading.POWER -> R.id.recording_power_icon to R.id.recording_power_value
                }
                val chip = content.chips.firstOrNull { it.reading == reading }
                setTextViewText(icon, reading.icon)
                setTextViewText(value, chip?.value.orEmpty())
                setViewVisibility(value, if (chip == null) View.GONE else View.VISIBLE)
                setViewVisibility(icon, when {
                    chip == null -> View.GONE
                    chip.hidden -> View.INVISIBLE
                    else -> View.VISIBLE
                })
            }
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
            power = state.power,
            connectedSensors = state.connectedSensors,
            configuredSensors = configuredRoles,
            blinkOff = blinkOff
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
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(view(content))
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

    /** Once a second while recording. */
    fun tick() {
        blinkOff = !blinkOff
        update()
    }

    /** Once a second during a pause, when nothing but the blinking changes with time. */
    fun tickPaused() {
        val searching = searchedReadings(TrackRecorder.state.value.connectedSensors, sensorStore.all().map { it.role }.toSet())
        if (searching.isNotEmpty()) tick()
    }

    fun update() {
        val nm = service.getSystemService(NotificationManager::class.java) ?: return
        val (notif, content) = build()
        RecorderDiagnostics.service(true, content.summaryText, content.chips.filter { it.hidden }.map { it.reading.name })
        nm.notify(NOTIF_ID, notif)
    }
}
