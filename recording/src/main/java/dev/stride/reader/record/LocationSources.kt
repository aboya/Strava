package dev.stride.reader.record

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssMeasurementRequest
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Looper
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

/**
 * The location providers of a recording: the platform GPS as primary, Play Services fused (or the
 * platform fused provider without them) as secondary, and GNSS status for the debug log. Every fix goes
 * to [onFix] with its source; choosing the track source is RecordingPipeline's job. With [preview] only
 * the primary provider runs: that is the cursor on the map before a recording. [fullTracking] asks the GNSS chip
 * not to save power by listening in turns; the measurements that come with it are not used.
 */
class LocationSources(
    private val context: Context,
    private val pollMs: () -> Long,
    private val log: () -> TrackLogWriter?,
    private val preview: Boolean = false,
    private val fullTracking: () -> Boolean = { false },
    private val onFix: (Location, String, Boolean) -> Unit
) {
    private val locationManager: LocationManager = context.getSystemService(LocationManager::class.java)
    private val gmsFusedClient: FusedLocationProviderClient? =
        runCatching { LocationServices.getFusedLocationProviderClient(context) }.getOrNull()
    var active = false
        private set
    private var primarySourceLabel = TrackLogWriter.SOURCE_GPS
    private var secondaryLmActive = false
    private var secondaryGmsActive = false
    private var gnssCallbackRegistered = false
    private var lastGnssLogMs = 0L
    private var measurements: GnssMeasurementsEvent.Callback? = null

    private val locationListener = LocationListenerCompat { location ->
        onFix(location, primarySourceLabel, true)
    }

    private val secondaryLmListener = LocationListenerCompat { location ->
        onFix(location, TrackLogWriter.SOURCE_LM_FUSED, false)
    }

    private val gmsLocationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            for (loc in result.locations) {
                onFix(loc, TrackLogWriter.SOURCE_GMS_FUSED, false)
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
            log()?.logGnssStatus(
                svCount = count,
                usedInFix = used,
                avgCn0 = avgCn0,
                maxCn0 = if (cn0Max > 0f) cn0Max else null,
                constellations = byConstellation,
                tsMs = now
            )
        }
    }

    private inline fun logEvent(type: String, payload: () -> Map<String, Any?>) {
        if (!BuildConfig.DEBUG) return
        log()?.enqueue(type, payload(), System.currentTimeMillis())
    }

    // Refused, the recording goes on as without it.
    @SuppressLint("MissingPermission")
    private fun startFullTracking() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !fullTracking()) return
        val callback = object : GnssMeasurementsEvent.Callback() {
            private var reported: Boolean? = null

            override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
                if (!BuildConfig.DEBUG || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
                val now = if (event.hasIsFullTracking()) event.isFullTracking else return
                if (now == reported) return
                reported = now
                RecorderDiagnostics.chipFullTracking = now
                logEvent("gps_source_status") { mapOf("source" to "full_tracking", "status" to if (now) "on" else "off") }
            }
        }
        val request = GnssMeasurementRequest.Builder().setFullTracking(true).build()
        val started = try {
            locationManager.registerGnssMeasurementsCallback(request, ContextCompat.getMainExecutor(context), callback)
        } catch (e: RuntimeException) {
            logEvent("gps_source_status") { mapOf("source" to "full_tracking", "status" to "error", "detail" to e.javaClass.simpleName) }
            false
        }
        if (started) measurements = callback
        if (BuildConfig.DEBUG) RecorderDiagnostics.fullTracking = started
        logEvent("gps_source_status") { mapOf("source" to "full_tracking", "status" to if (started) "started" else "failed") }
    }

    // For the session header of the raw log.
    fun providers(): Pair<List<String>, List<String>> =
        runCatching { locationManager.allProviders }.getOrDefault(emptyList()) to
            runCatching { locationManager.getProviders(true) }.getOrDefault(emptyList())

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
    fun start() {
        if (active) return
        val fineGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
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
        val request = LocationRequestCompat.Builder(pollMs())
            .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
            .setMinUpdateIntervalMillis(pollMs())
            .setMinUpdateDistanceMeters(0f)
            .build()
        LocationManagerCompat.requestLocationUpdates(
            locationManager,
            provider,
            request,
            ContextCompat.getMainExecutor(context),
            locationListener
        )
        active = true
        if (preview) return
        startFullTracking()
        if (BuildConfig.DEBUG) {
            RecorderDiagnostics.primaryGpsSource = primarySourceLabel
            logEvent("gps_source_status") {
                mapOf(
                    "source" to primarySourceLabel,
                    "provider" to provider,
                    "isPrimary" to true,
                    "status" to "started",
                    "pollMs" to pollMs()
                )
            }

            // Register GNSS satellite status callback for raw constellation / Cn0 diagnostics
            if (!gnssCallbackRegistered) {
                val ok = runCatching {
                    locationManager.registerGnssStatusCallback(
                        ContextCompat.getMainExecutor(context),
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
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        }.getOrDefault(false)
        if (BuildConfig.DEBUG) RecorderDiagnostics.gmsAvailable = gmsAvail
        val client = gmsFusedClient
        if (gmsAvail && client != null) {
            val gmsReq = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, pollMs())
                .setMinUpdateIntervalMillis(pollMs())
                .setMinUpdateDistanceMeters(0f)
                .build()
            runCatching {
                client.requestLocationUpdates(gmsReq, gmsLocationCallback, Looper.getMainLooper())
                    .addOnSuccessListener {
                        secondaryGmsActive = true
                        if (BuildConfig.DEBUG) {
                            RecorderDiagnostics.secondaryGpsSource = TrackLogWriter.SOURCE_GMS_FUSED
                            logEvent("gps_source_status") {
                                mapOf(
                                    "source" to TrackLogWriter.SOURCE_GMS_FUSED,
                                    "isPrimary" to false,
                                    "status" to "started",
                                    "pollMs" to pollMs()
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
            val req = LocationRequestCompat.Builder(pollMs())
                .setQuality(LocationRequestCompat.QUALITY_HIGH_ACCURACY)
                .setMinUpdateIntervalMillis(pollMs())
                .setMinUpdateDistanceMeters(0f)
                .build()
            runCatching {
                LocationManagerCompat.requestLocationUpdates(
                    locationManager,
                    LocationManager.FUSED_PROVIDER,
                    req,
                    ContextCompat.getMainExecutor(context),
                    secondaryLmListener
                )
                secondaryLmActive = true
                if (BuildConfig.DEBUG) {
                    RecorderDiagnostics.secondaryGpsSource = TrackLogWriter.SOURCE_LM_FUSED
                    logEvent("gps_source_status") {
                        mapOf(
                            "source" to TrackLogWriter.SOURCE_LM_FUSED,
                            "provider" to LocationManager.FUSED_PROVIDER,
                            "isPrimary" to false,
                            "status" to "started",
                            "pollMs" to pollMs()
                        )
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!active) return
        active = false
        runCatching { LocationManagerCompat.removeUpdates(locationManager, locationListener) }
        if (preview) return
        measurements?.let { runCatching { locationManager.unregisterGnssMeasurementsCallback(it) } }
        measurements = null
        RecorderDiagnostics.fullTracking = false
        RecorderDiagnostics.chipFullTracking = null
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
        RecorderDiagnostics.primaryGpsSource = null
        RecorderDiagnostics.secondaryGpsSource = null
    }

    fun restart() {
        stop()
        start()
    }
}
