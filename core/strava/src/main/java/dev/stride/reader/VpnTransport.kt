package dev.stride.reader

import android.util.Log
import com.vpncore.VpnCore
import com.vpncore.catalog.VpnKind
import com.vpncore.catalog.VpnSettings
import com.vpncore.net.DisconnectReason
import com.vpncore.rotation.ProfileRotator
import com.vpncore.rotation.ProfileSource
import com.vpncore.rotation.TunnelCheck
import com.vpncore.rotation.VpnCoreConnector
import com.vpncore.tunnel.TunnelLog
import dev.stride.reader.strava.BuildConfig
import dev.stride.reader.strava.R
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean

enum class VpnStage { OFF, CONNECTING, UP, ERROR }

data class VpnStatus(val stage: VpnStage = VpnStage.OFF, val message: String = "")

/**
 * Встроенный туннель NativeVpn: тип и настройки — из [VpnProfiles], как их заполнил пользователь.
 * Протоколов здесь нет, их знает каталог NativeVpn. Туннель поднимается первым запросом.
 */
object VpnTransport {
    private const val TAG = "StrideVpn"
    private const val RECHECK_SPACING_MS = 20_000L
    private const val IDLE_TIMEOUT_MS = 5 * 60_000L
    private const val FAILURE_COOLDOWN_MS = 15_000L

    @Volatile
    var status: VpnStatus = VpnStatus()
        private set

    @Volatile
    private var core: VpnCore? = null

    @Volatile
    private var profiles: VpnProfiles? = null

    /** Поток, который сейчас подключает туннель: [stop] прерывает его, а не ждёт. */
    @Volatile
    private var connecting: Thread? = null

    private val rechecking = AtomicBoolean(false)

    @Volatile
    private var recheckedAt = 0L

    private var rotator: ProfileRotator<VpnCore>? = null
    private var lastFailureAt = 0L
    private var lastFailure: String? = null

    private val log = TunnelLog { if (BuildConfig.DEBUG) Log.d(TAG, it) }
    private val connector by lazy { CondemningConnector(VpnCoreConnector(log = log, idleTimeoutMs = IDLE_TIMEOUT_MS)) }

    fun attach(profiles: VpnProfiles) {
        this.profiles = profiles
    }

    /** Поднимает туннель, если его нет. Как [checkRoute], нужен модулям, которым VpnCore не виден. */
    fun connect() {
        currentCore()
    }

    /** Спрашивает Strava через туннель и возвращает её ответ. */
    fun checkRoute(): String = StravaRoute.verify(currentCore())

    /** Подключается с ещё не сохранёнными настройками, спрашивает Strava и закрывает туннель. */
    fun tryOut(kind: VpnKind, settings: VpnSettings) {
        rotator(kind, settings, VpnCoreConnector(log = log)).connect().close()
    }

    private fun <C : AutoCloseable> rotator(
        kind: VpnKind, settings: VpnSettings, connector: com.vpncore.rotation.ProfileConnector<C>
    ): ProfileRotator<C> {
        val store = profiles ?: throw IOException(localized(R.string.site_vpn_not_set_up))
        val source = try {
            kind.source(settings, store)
        } catch (e: IllegalStateException) {
            throw IOException(e.message?.removePrefix("VPN: "), e)
        }
        return ProfileRotator(ThroughStrava(source), connector, poolSize = kind.poolSize(settings), log = log)
    }

    /** Любой тип годен, только если через него отвечает Strava, какой бы ни была его собственная проверка. */
    private class ThroughStrava(source: ProfileSource) : ProfileSource by source {
        override val check: TunnelCheck = StravaRoute.CHECK
    }

    /**
     * Запрос к Strava не прошёл. Маршрут перепроверяется в фоне, и туннель поднимается заново, только
     * если Strava не ответила и на проверку, а у самого телефона сеть есть.
     */
    fun onStravaRequestFailed() {
        val suspect = core?.takeIf { it.isAlive } ?: return
        if (System.currentTimeMillis() - recheckedAt < RECHECK_SPACING_MS) return
        if (!rechecking.compareAndSet(false, true)) return
        Thread({
            try {
                val why = try {
                    StravaRoute.verify(suspect)
                    null
                } catch (e: IOException) {
                    e.message ?: e.javaClass.simpleName
                }
                if (why != null && suspect.isAlive && StravaRoute.deviceOnline()) condemn(suspect, why)
            } finally {
                recheckedAt = System.currentTimeMillis()
                rechecking.set(false)
            }
        }, "stride-vpn-recheck").apply { isDaemon = true }.start()
    }

    @Synchronized
    private fun condemn(suspect: VpnCore, why: String) {
        if (core !== suspect) return
        core = null
        status = VpnStatus(VpnStage.ERROR, localized(R.string.site_vpn_route_lost, why))
        connector.condemn(suspect, why)
    }

    @Synchronized
    fun currentCore(): VpnCore {
        core?.let { live ->
            if (live.isAlive) return live
            live.close()
            core = null
        }
        lastFailure?.let { previous ->
            if (System.currentTimeMillis() - lastFailureAt < FAILURE_COOLDOWN_MS) throw IOException("VPN: $previous")
        }

        status = VpnStatus(VpnStage.CONNECTING, localized(R.string.site_vpn_connecting))
        return try {
            val vpn = raise(rotator ?: chosen().also { rotator = it })
            core = vpn
            lastFailure = null
            vpn.onDisconnected { reason, message -> onDown(vpn, reason, message) }
            status = VpnStatus(VpnStage.UP, localized(R.string.site_vpn_connected, vpn.description))
            vpn
        } catch (e: Throwable) {
            val message = e.message?.removePrefix("VPN: ")?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            lastFailure = message
            lastFailureAt = System.currentTimeMillis()
            status = VpnStatus(VpnStage.ERROR, message)
            throw IOException("VPN: $message", e)
        }
    }

    private fun chosen(): ProfileRotator<VpnCore> {
        val (kind, settings) = profiles?.chosen() ?: throw IOException(localized(R.string.site_vpn_not_set_up))
        return rotator(kind, settings, connector)
    }

    private fun raise(rotator: ProfileRotator<VpnCore>): VpnCore {
        val task = FutureTask { rotator.connect() }
        connecting = Thread(task, "stride-vpn-connect").apply { isDaemon = true; start() }
        return try {
            task.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } finally {
            connecting = null
        }
    }

    /** Закрывает туннель и забывает настройки: следующий запрос прочитает их заново. */
    fun stop() {
        connecting?.interrupt()
        synchronized(this) {
            core?.close()
            core = null
            rotator = null
            lastFailure = null
            status = VpnStatus()
        }
    }

    @Synchronized
    private fun onDown(dropped: VpnCore, reason: DisconnectReason, message: String) {
        if (core !== dropped) return
        core = null
        status = if (reason == DisconnectReason.IDLE) VpnStatus(VpnStage.OFF, localized(R.string.site_vpn_idle_off))
        else VpnStatus(VpnStage.ERROR, message)
    }
}
