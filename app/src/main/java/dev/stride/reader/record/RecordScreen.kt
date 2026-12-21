package dev.stride.reader.record

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import dev.stride.reader.Camera
import dev.stride.reader.MapButton
import dev.stride.reader.MapPoint
import dev.stride.reader.Orange
import dev.stride.reader.R
import dev.stride.reader.Route
import dev.stride.reader.RouteMap
import dev.stride.reader.geoPoint
import dev.stride.reader.isCompactLandscape
import dev.stride.reader.locate
import dev.stride.reader.rememberTileSource
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

@Composable
internal fun RecordScreen(modifier: Modifier = Modifier, bottomBar: Boolean = true) {
    val context = LocalContext.current
    val state by TrackRecorder.state.collectAsState()
    val tileSource = rememberTileSource()
    val density = LocalDensity.current.density

    LaunchedEffect(Unit) {
        TrackRecorder.refreshLastFile(context)
        if (state.currentLocation == null) {
            val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            if (coarse) {
                runCatching {
                    locate(context, fine) { pt ->
                        if (TrackRecorder.state.value.currentLocation == null) {
                            TrackRecorder.update { it.copy(currentLocation = pt) }
                        }
                    }
                }
            }
        }
    }

    // Keep IDLE location live on the map until TrackRecorderService takes over.
    DisposableEffect(context, state.phase) {
        if (state.phase != RecordingPhase.IDLE) {
            onDispose { }
        } else {
            val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            val lm = context.getSystemService(LocationManager::class.java)
            val listener = LocationListenerCompat { location ->
                if (TrackRecorder.state.value.phase == RecordingPhase.IDLE) {
                    val pt = geoPoint(location.latitude, location.longitude)
                    TrackRecorder.update { cur ->
                        val bearing = if (location.hasBearing() && location.speed > 0.5f) {
                            location.bearing
                        } else {
                            cur.trackBearingDeg
                        }
                        cur.copy(currentLocation = pt, trackBearingDeg = bearing)
                    }
                }
            }
            if (fineGranted && lm != null) {
                val provider = when {
                    lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) -> LocationManager.FUSED_PROVIDER
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                    else -> null
                }
                if (provider != null) {
                    val pollMs = SensorStore(context).gpsPollIntervalMs()
                    val req = LocationRequestCompat.Builder(pollMs)
                        .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
                        .setMinUpdateIntervalMillis(pollMs)
                        .setMinUpdateDistanceMeters(0f)
                        .build()
                    runCatching {
                        LocationManagerCompat.requestLocationUpdates(
                            lm, provider, req, ContextCompat.getMainExecutor(context), listener
                        )
                    }
                }
            }
            onDispose {
                if (lm != null) {
                    runCatching { LocationManagerCompat.removeUpdates(lm, listener) }
                }
            }
        }
    }

    // Preview configured BLE sensors while on the map in IDLE so HR/Power/Speed indicators appear before Start.
    val previewBle = remember(context) { BleSensorManager(context) }
    LaunchedEffect(previewBle, state.phase) {
        if (state.phase != RecordingPhase.IDLE) {
            previewBle.disconnectAll()
            return@LaunchedEffect
        }
        val btGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (!btGranted || SensorStore(context).all().isEmpty()) return@LaunchedEffect
        previewBle.connectConfigured()
        previewBle.info.collect { info ->
            if (TrackRecorder.state.value.phase == RecordingPhase.IDLE) {
                TrackRecorder.update {
                    it.copy(
                        connectedSensors = info.connectedRoles,
                        heartRate = info.heartRate,
                        cadence = info.cadence,
                        power = info.power,
                        temperatureC = info.temperatureC
                    )
                }
            }
        }
    }
    DisposableEffect(previewBle, state.phase) {
        onDispose {
            previewBle.disconnectAll()
        }
    }

    // Keep compass active on the map even while IDLE (before TrackRecorderService is started).
    DisposableEffect(context, state.phase) {
        if (state.phase != RecordingPhase.IDLE) {
            onDispose { }
        } else {
            val sm = context.getSystemService(SensorManager::class.java)
            val rotSensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val accSensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val magSensor = sm?.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            val hasCompass = rotSensor != null || (accSensor != null && magSensor != null)
            TrackRecorder.update { it.copy(hasCompass = hasCompass) }

            val accelVals = FloatArray(3)
            val magVals = FloatArray(3)
            var hasA = false
            var hasM = false
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    when (event.sensor.type) {
                        Sensor.TYPE_ROTATION_VECTOR -> {
                            val r = FloatArray(9)
                            val o = FloatArray(3)
                            SensorManager.getRotationMatrixFromVector(r, event.values)
                            SensorManager.getOrientation(r, o)
                            val deg = ((Math.toDegrees(o[0].toDouble()) + 360.0) % 360.0).toFloat()
                            TrackRecorder.update { it.copy(compassAzimuthDeg = deg, hasCompass = true) }
                        }
                        Sensor.TYPE_ACCELEROMETER -> {
                            System.arraycopy(event.values, 0, accelVals, 0, 3)
                            hasA = true
                            if (rotSensor == null && hasM) {
                                val r = FloatArray(9)
                                val i = FloatArray(9)
                                val o = FloatArray(3)
                                if (SensorManager.getRotationMatrix(r, i, accelVals, magVals)) {
                                    SensorManager.getOrientation(r, o)
                                    val deg = ((Math.toDegrees(o[0].toDouble()) + 360.0) % 360.0).toFloat()
                                    TrackRecorder.update { it.copy(compassAzimuthDeg = deg, hasCompass = true) }
                                }
                            }
                        }
                        Sensor.TYPE_MAGNETIC_FIELD -> {
                            System.arraycopy(event.values, 0, magVals, 0, 3)
                            hasM = true
                        }
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            if (sm != null && hasCompass) {
                if (rotSensor != null) {
                    sm.registerListener(listener, rotSensor, SensorManager.SENSOR_DELAY_UI)
                } else {
                    accSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
                    magSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
                }
            }
            onDispose {
                sm?.unregisterListener(listener)
            }
        }
    }

    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val fineOk = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (fineOk) {
            pendingAction?.invoke()
        } else {
            TrackRecorder.update { it.copy(error = "Для записи трека нужен точный доступ к геолокации") }
        }
        pendingAction = null
    }

    fun runWithPermissions(action: () -> Unit) {
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SensorStore(context).all().isNotEmpty() &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (needed.isEmpty()) action()
        else {
            pendingAction = action
            permLauncher.launch(needed.toTypedArray())
        }
    }

    val mapPoints = remember(state.points) {
        state.points.map { geoPoint(it.lat, it.lon) }
    }
    val mapRoute = remember(mapPoints.size, state.currentLocation) {
        when {
            mapPoints.size >= 2 -> Route(listOf(mapPoints))
            state.currentLocation != null -> {
                val c = state.currentLocation!!
                Route(listOf(listOf(
                    c.copy(x = c.x - 0.0001, y = c.y - 0.0001),
                    c.copy(x = c.x + 0.0001, y = c.y + 0.0001)
                )))
            }
            else -> {
                // Default fallback box (Moscow) until first GPS fix arrives
                Route(listOf(listOf(geoPoint(55.74, 37.60), geoPoint(55.77, 37.64))))
            }
        }
    }

    val arrowLocation = state.currentLocation ?: mapPoints.lastOrNull()
    val arrowAzimuth = if (state.hasCompass && state.compassAzimuthDeg != null) {
        state.compassAzimuthDeg!!
    } else {
        state.trackBearingDeg
    }

    val cameraState = remember { mutableStateOf<Camera?>(null) }
    var followCursor by remember { mutableStateOf(true) }
    var userDetached by remember { mutableStateOf(false) }
    var interactionTick by remember { mutableIntStateOf(0) }
    var hasCenteredLocation by remember { mutableStateOf(false) }

    fun centerOnLocation(loc: MapPoint) {
        val cur = cameraState.value
        val targetZoom = if (hasCenteredLocation && cur != null && cur.zoom >= 12.0) cur.zoom else 16.5
        val targetBearing = cur?.bearing ?: 0.0
        cameraState.value = Camera(loc.x, loc.y, targetZoom, targetBearing)
        hasCenteredLocation = true
    }

    LaunchedEffect(arrowLocation, followCursor, userDetached) {
        if (followCursor && !userDetached && arrowLocation != null) {
            centerOnLocation(arrowLocation)
        }
    }

    LaunchedEffect(followCursor, userDetached, interactionTick) {
        if (followCursor && userDetached) {
            delay(7_000L)
            userDetached = false
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val compact = isCompactLandscape(maxWidth, maxHeight)
        RouteMap(
            route = mapRoute,
            source = tileSource,
            expand = null,
            modifier = Modifier.fillMaxSize(),
            rotatable = true,
            cameraPosition = cameraState,
            onUserGesture = {
                if (followCursor) {
                    userDetached = true
                    interactionTick++
                }
            },
            onCenter = {
                if (mapPoints.size >= 2) {
                    // RouteMap cleared cameraState to fit the whole track; pause follow for 7s so user can view it.
                    if (followCursor) {
                        userDetached = true
                        interactionTick++
                    }
                } else {
                    arrowLocation?.let(::centerOnLocation)
                }
            },
            belowCenterControls = {
                val followDesc = if (followCursor) {
                    "Выключить следование за курсором"
                } else {
                    "Включить следование за курсором"
                }
                val followFill = when {
                    followCursor && !userDetached -> Orange
                    followCursor && userDetached -> Orange.copy(alpha = 0.65f)
                    else -> null
                }
                MapButton(
                    description = followDesc,
                    fill = followFill,
                    onClick = {
                        when {
                            followCursor && userDetached -> {
                                userDetached = false
                                arrowLocation?.let(::centerOnLocation)
                            }
                            followCursor -> {
                                followCursor = false
                                userDetached = false
                            }
                            else -> {
                                followCursor = true
                                userDetached = false
                                arrowLocation?.let(::centerOnLocation)
                            }
                        }
                    }
                ) {
                    FollowCursorIcon(
                        color = if (followCursor) Color.White else Orange,
                        modifier = Modifier.size(20.dp)
                    )
                }
            },
            routeLayer = { project ->
                Canvas(Modifier.fillMaxSize()) {
                    if (mapPoints.size >= 2) {
                        val path = Path()
                        var prev = project(mapPoints.first())
                        path.moveTo(prev.x, prev.y)
                        for (i in 1 until mapPoints.size) {
                            val pt = project(mapPoints[i])
                            if (i != mapPoints.lastIndex && abs(pt.x - prev.x) + abs(pt.y - prev.y) < 1f) continue
                            path.lineTo(pt.x, pt.y)
                            prev = pt
                        }
                        fun stroke(dp: Float) = Stroke(dp * density, cap = StrokeCap.Round, join = StrokeJoin.Round)
                        drawPath(path, Color.White, style = stroke(6f))
                        drawPath(path, Orange, style = stroke(3.5f))

                        val startAt = project(mapPoints.first())
                        drawCircle(Color.White, 7.dp.toPx(), startAt)
                        drawCircle(Color(0xFF16864E), 5.dp.toPx(), startAt)
                    }
                    arrowLocation?.let { loc ->
                        val at = project(loc)
                        val r = 13.dp.toPx()
                        rotate(arrowAzimuth, pivot = at) {
                            val arrow = Path().apply {
                                moveTo(at.x, at.y - r)
                                lineTo(at.x + r * 0.72f, at.y + r * 0.78f)
                                lineTo(at.x, at.y + r * 0.42f)
                                lineTo(at.x - r * 0.72f, at.y + r * 0.78f)
                                close()
                            }
                            drawPath(arrow, Color.White, style = Stroke(3.5.dp.toPx(), join = StrokeJoin.Round))
                            drawPath(arrow, Color(0xFF1976D2))
                        }
                    }
                }
            }
        )

        // Top live metrics overlay
        Surface(
            Modifier.align(if (compact) Alignment.TopStart else Alignment.TopCenter)
                .padding(if (compact) 8.dp else 12.dp)
                .then(if (compact) Modifier.widthIn(max = 460.dp) else Modifier.fillMaxWidth()),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            shadowElevation = 3.dp
        ) {
            Column(
                Modifier.padding(horizontal = if (compact) 12.dp else 14.dp, vertical = if (compact) 6.dp else 10.dp),
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetricItem("Время", formatDuration(state.elapsedMs))
                    MetricItem("Дистанция", String.format(Locale.US, "%.2f км", state.distanceMeters / 1000.0))
                    MetricItem("Скорость", String.format(Locale.US, "%.1f км/ч", state.speedMps * 3.6))
                }
                val hr = state.heartRate?.takeIf { SensorRole.HEART_RATE in state.connectedSensors || it > 0 }
                val hasSpeedSensor = SensorRole.BIKE_SPEED in state.connectedSensors ||
                    SensorRole.STRYD in state.connectedSensors
                if (state.power != null || state.cadence != null || hr != null || hasSpeedSensor) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            state.power?.let { pwr ->
                                Text(
                                    "⚡ $pwr Вт",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Orange
                                )
                            }
                            state.cadence?.let { cad ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    CrankIcon(Orange, Modifier.size(15.dp))
                                    Text(
                                        "$cad",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Bold,
                                        color = Orange
                                    )
                                }
                            }
                        }
                        if (hr != null) {
                            Text(
                                "♥ $hr",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFFD32F2F)
                            )
                        }
                        if (hasSpeedSensor) {
                            SpeedometerIcon(Color(0xFFD32F2F), Modifier.size(16.dp))
                        }
                    }
                }
                state.temperatureC?.let { temp ->
                    Text(
                        "Темп.: $temp°C",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = Orange
                    )
                }
                state.error?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // Compact single-row bottom controls pill (above FeedBottomBar when shown)
        Surface(
            Modifier.align(Alignment.BottomCenter).padding(bottom = if (bottomBar) 72.dp else 12.dp).wrapContentWidth(),
            shape = RoundedCornerShape(30.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
            shadowElevation = 4.dp
        ) {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Sport type circle button
                val sportIcon = when (state.sport) {
                    WorkoutSport.BIKE -> R.drawable.ic_ride
                    WorkoutSport.RUN -> R.drawable.ic_run
                    WorkoutSport.WALK -> R.drawable.ic_walk
                }
                Surface(
                    onClick = {
                        if (state.phase == RecordingPhase.IDLE) {
                            TrackRecorder.setSport(state.sport.next())
                        }
                    },
                    shape = CircleShape,
                    color = if (state.phase == RecordingPhase.IDLE) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    modifier = Modifier.size(42.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painterResource(sportIcon),
                            contentDescription = state.sport.label,
                            modifier = Modifier.size(22.dp),
                            tint = Orange
                        )
                    }
                }

                when (state.phase) {
                    RecordingPhase.IDLE -> {
                        val hasLast = state.lastFile != null
                        // Start (round orange icon)
                        Surface(
                            onClick = {
                                runWithPermissions {
                                    previewBle.disconnectAll()
                                    TrackRecorder.start(context, state.sport)
                                }
                            },
                            shape = CircleShape,
                            color = Orange,
                            modifier = Modifier.size(46.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                PlayIcon(Color.White, Modifier.size(20.dp))
                            }
                        }
                        // Resume last workout (round icon, gray when disabled)
                        Surface(
                            onClick = {
                                if (hasLast) {
                                    runWithPermissions {
                                        previewBle.disconnectAll()
                                        TrackRecorder.resumeLast(context)
                                    }
                                }
                            },
                            enabled = hasLast,
                            shape = CircleShape,
                            color = if (hasLast) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            },
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                ResumeLastIcon(
                                    color = if (hasLast) Orange else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f),
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        if (hasLast) {
                            Surface(
                                onClick = { state.lastFile?.let { FitStorage.share(context, it) } },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.size(42.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Default.Share, contentDescription = "Поделиться .fit", modifier = Modifier.size(19.dp))
                                }
                            }
                        }
                    }
                    RecordingPhase.RECORDING -> {
                        // Pause (round icon)
                        Surface(
                            onClick = { TrackRecorder.pause(context) },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.size(46.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                PauseIcon(Orange, Modifier.size(20.dp))
                            }
                        }
                        // Stop (round red icon)
                        Surface(
                            onClick = { TrackRecorder.stop(context) },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(46.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                StopIcon(Color.White, Modifier.size(18.dp))
                            }
                        }
                    }
                    RecordingPhase.PAUSED -> {
                        // Resume (round orange icon)
                        Surface(
                            onClick = { TrackRecorder.resume(context) },
                            shape = CircleShape,
                            color = Orange,
                            modifier = Modifier.size(46.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                PlayIcon(Color.White, Modifier.size(20.dp))
                            }
                        }
                        // Stop (round red icon)
                        Surface(
                            onClick = { TrackRecorder.stop(context) },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(46.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                StopIcon(Color.White, Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FollowCursorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.86f, h * 0.14f)
            lineTo(w * 0.10f, h * 0.44f)
            lineTo(w * 0.46f, h * 0.54f)
            lineTo(w * 0.56f, h * 0.90f)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
private fun PlayIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.25f, h * 0.14f)
            lineTo(w * 0.88f, h * 0.50f)
            lineTo(w * 0.25f, h * 0.86f)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
private fun PauseIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.24f
        drawRoundRect(color, topLeft = Offset(w * 0.20f, h * 0.16f), size = Size(barW, h * 0.68f), cornerRadius = CornerRadius(3f))
        drawRoundRect(color, topLeft = Offset(w * 0.56f, h * 0.16f), size = Size(barW, h * 0.68f), cornerRadius = CornerRadius(3f))
    }
}

@Composable
private fun StopIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRoundRect(color, topLeft = Offset(w * 0.18f, h * 0.18f), size = Size(w * 0.64f, h * 0.64f), cornerRadius = CornerRadius(4f))
    }
}

@Composable
private fun ResumeLastIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        // Circular arc with arrow head + small play triangle inside
        drawArc(
            color = color,
            startAngle = -50f,
            sweepAngle = 275f,
            useCenter = false,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
        val arrow = Path().apply {
            moveTo(w * 0.78f, h * 0.08f)
            lineTo(w * 0.92f, h * 0.28f)
            lineTo(w * 0.68f, h * 0.28f)
            close()
        }
        drawPath(arrow, color)
        val play = Path().apply {
            moveTo(w * 0.40f, h * 0.34f)
            lineTo(w * 0.68f, h * 0.50f)
            lineTo(w * 0.40f, h * 0.66f)
            close()
        }
        drawPath(play, color)
    }
}

@Composable
private fun CrankIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val stroke = 1.6.dp.toPx()
        // Chainring
        drawCircle(color, radius = w * 0.22f, center = Offset(cx, cy), style = Stroke(width = stroke))
        // Upper-left crank arm + horizontal pedal
        drawLine(color, Offset(cx, cy), Offset(w * 0.24f, h * 0.24f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.08f, h * 0.24f), Offset(w * 0.34f, h * 0.24f), strokeWidth = stroke, cap = StrokeCap.Round)
        // Lower-right crank arm + horizontal pedal
        drawLine(color, Offset(cx, cy), Offset(w * 0.76f, h * 0.76f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.76f), Offset(w * 0.92f, h * 0.76f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
private fun SpeedometerIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        // Gauge arc (220 deg)
        drawArc(
            color = color,
            startAngle = 160f,
            sweepAngle = 220f,
            useCenter = false,
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        // Needle pointing top-right
        val cx = w * 0.5f
        val cy = h * 0.56f
        drawLine(
            color = color,
            start = Offset(cx, cy),
            end = Offset(w * 0.78f, h * 0.28f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawCircle(color, radius = 1.8.dp.toPx(), center = Offset(cx, cy))
    }
}

@Composable
private fun MetricItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}
