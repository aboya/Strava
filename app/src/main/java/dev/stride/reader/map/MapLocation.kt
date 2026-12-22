package dev.stride.reader.map

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import dev.stride.reader.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.coroutines.resume

internal data class MapFix(val point: MapPoint, val measuredMs: Long, val accuracyMeters: Float) {
    fun usable(now: Long) = now - measuredMs in 0L..120_000L && accuracyMeters in 0f..5_000f

    // Discount older readings by roughly a runner's travel distance.
    fun score(now: Long) = accuracyMeters + (now - measuredMs) * .003

    fun precise(now: Long) = now - measuredMs <= 5_000 && accuracyMeters <= 20f
}

private fun Location.fix(): MapFix? {
    if (!hasAccuracy() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
    return MapFix(geoPoint(latitude, longitude), elapsedRealtimeNanos / 1_000_000, accuracy)
}

@SuppressLint("MissingPermission")
private suspend fun LocationManager.current(context: Context, provider: String): MapFix? {
    val location = suspendCancellableCoroutine<Location?> { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        LocationManagerCompat.getCurrentLocation(this, provider, signal, ContextCompat.getMainExecutor(context)) {
            continuation.resume(it)
        }
    }
    return location?.fix()
}

@SuppressLint("MissingPermission")
internal suspend fun locate(context: Context, fine: Boolean, onFix: (MapPoint) -> Unit) {
    val manager = context.getSystemService(LocationManager::class.java) ?: return
    val (providers, cached) = withContext(Dispatchers.IO) {
        val enabled = manager.getProviders(true)
        val providers = listOfNotNull("fused", LocationManager.NETWORK_PROVIDER,
            LocationManager.GPS_PROVIDER.takeIf { fine }).filter { it in enabled }
        val fixes = (providers + LocationManager.PASSIVE_PROVIDER).mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider)?.fix() }.getOrNull()
        }
        val now = SystemClock.elapsedRealtime()
        providers to fixes.filter { it.usable(now) }.minByOrNull { it.score(now) }
    }
    if (cached != null) {
        onFix(cached.point)
        if (cached.precise(SystemClock.elapsedRealtime())) return
    }
    var best = cached
    val requests = providers.map { provider ->
        flow { emit(manager.current(context, provider)) }
            .catch { if (it !is SecurityException && it !is IllegalArgumentException) throw it }
    }
    withTimeoutOrNull(8_000) {
        requests.merge().flowOn(Dispatchers.IO).filterNotNull().firstOrNull { fix ->
            val now = SystemClock.elapsedRealtime()
            if (fix.usable(now) && fix.score(now) < (best?.score(now) ?: Double.MAX_VALUE)) {
                best = fix
                onFix(fix.point)
            }
            best?.precise(now) == true
        }
    }
}
