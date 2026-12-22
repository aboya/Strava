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
import dev.stride.reader.MainActivity
import dev.stride.reader.R

/** The ongoing notification of a recording: metrics, pause, resume and stop. */
internal class RecordingNotification(private val service: Service, private val sensorStore: SensorStore) {
    companion object {
        private const val LEGACY_CHANNEL_ID = "stride_recording"
        private const val CHANNEL_ID = "stride_recording_live"
        const val NOTIF_ID = 4101
    }

    fun startForeground(
        phaseOverride: RecordingPhase? = null,
        sportOverride: WorkoutSport? = null
    ) {
        val (notif, content) = build(phaseOverride, sportOverride)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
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
        TrackRecorder.setServiceStatus(true, content.summaryText)
    }

    fun createChannel() {
        val nm = service.getSystemService(NotificationManager::class.java) ?: return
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
            Intent(service, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val refreshPi = serviceActionPendingIntent(TrackRecorderService.ACTION_REFRESH_NOTIF, 104)
        val builder = NotificationCompat.Builder(service, CHANNEL_ID)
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
                builder.addAction(0, "Пауза", serviceActionPendingIntent(TrackRecorderService.ACTION_PAUSE, 101))
                builder.addAction(0, "Стоп", serviceActionPendingIntent(TrackRecorderService.ACTION_STOP, 103))
            }
            RecordingPhase.PAUSED -> {
                builder.addAction(0, "Старт", serviceActionPendingIntent(TrackRecorderService.ACTION_RESUME, 102))
                builder.addAction(0, "Стоп", serviceActionPendingIntent(TrackRecorderService.ACTION_STOP, 103))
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
        TrackRecorder.setServiceStatus(true, content.summaryText)
        nm.notify(NOTIF_ID, notif)
    }
}
