package dev.stride.reader

import android.util.Log
import com.vpncore.VpnCore
import com.vpncore.fastnode.FastNodeSource
import com.vpncore.hysteria2.Hysteria2Protocol
import com.vpncore.net.DisconnectReason
import com.vpncore.rotation.ProfileRotator
import com.vpncore.rotation.ProfileSource
import com.vpncore.rotation.VpnCoreConnector
import com.vpncore.tunnel.TunnelLog
import com.vpncore.tunnel.TunnelProtocols
import com.vpncore.vless.VlessProtocol
import com.vpncore.vlesssub.VlessSubscriptionSource
import java.io.IOException

internal enum class VpnStage { OFF, CONNECTING, UP, ERROR }

internal data class VpnStatus(
    val stage: VpnStage = VpnStage.OFF,
    val message: String = "",
    val endpoint: String = ""
)

/**
 * Управляет встроенным туннелем NativeVpn поверх публичных списков GitHub
 * (igareck VLESS, FastNodes VLESS / Hysteria 2). Профиль vpnobratno намеренно не используется.
 */
internal object VpnTransport {
    private const val TAG = "StrideVpn"
    private const val IDLE_TIMEOUT_MS = 5 * 60_000L
    private const val FAILURE_COOLDOWN_MS = 15_000L

    private val registered: Boolean by lazy {
        TunnelProtocols.register(Hysteria2Protocol())
        TunnelProtocols.register(VlessProtocol())
        true
    }

    @Volatile
    var status: VpnStatus = VpnStatus()
        private set

    @Volatile
    private var core: VpnCore? = null

    @Volatile
    private var activeSource: VpnSourceOption? = null

    private var rotator: Pair<VpnSourceOption, ProfileRotator<VpnCore>>? = null
    private var lastFailureAt = 0L
    private var lastFailure: String? = null

    private val connector by lazy {
        VpnCoreConnector(
            log = TunnelLog { Log.d(TAG, it) },
            idleTimeoutMs = IDLE_TIMEOUT_MS
        )
    }

    fun sourceFor(option: VpnSourceOption): ProfileSource = when (option) {
        VpnSourceOption.IGARECK_BLACK ->
            VlessSubscriptionSource(listOf(VlessSubscriptionSource.IGARECK_BLACK_MOBILE))
        VpnSourceOption.IGARECK_WHITE ->
            VlessSubscriptionSource(listOf(VlessSubscriptionSource.IGARECK_WHITE_MOBILE))
        VpnSourceOption.VLESS_FASTNODES_RU ->
            VlessSubscriptionSource(listOf(VlessSubscriptionSource.FASTNODES_RU))
        VpnSourceOption.HY2_FASTNODES_RU ->
            FastNodeSource("RU")
        VpnSourceOption.VLESS_ALL_GITHUB ->
            VlessSubscriptionSource(
                listOf(
                    VlessSubscriptionSource.IGARECK_BLACK_MOBILE,
                    VlessSubscriptionSource.IGARECK_WHITE_MOBILE,
                    VlessSubscriptionSource.FASTNODES_RU
                )
            )
    }

    private fun rotatorFor(option: VpnSourceOption): ProfileRotator<VpnCore> {
        rotator?.let { (cachedOption, instance) ->
            if (cachedOption == option) return instance
        }
        val instance = ProfileRotator(
            source = sourceFor(option),
            connector = connector,
            poolSize = ProfileRotator.DEFAULT_POOL_SIZE,
            log = TunnelLog { Log.d(TAG, it) }
        )
        rotator = option to instance
        return instance
    }

    @Synchronized
    fun currentCore(option: VpnSourceOption): VpnCore {
        check(registered)
        core?.let { live ->
            if (live.isAlive && activeSource == option) return live
            runCatching { live.close() }
            core = null
        }
        if (activeSource != option) {
            lastFailure = null
            lastFailureAt = 0L
        }
        activeSource = option

        val sinceFailure = System.currentTimeMillis() - lastFailureAt
        lastFailure?.let { previous ->
            if (sinceFailure < FAILURE_COOLDOWN_MS) {
                throw IOException("VPN: $previous")
            }
        }

        status = VpnStatus(VpnStage.CONNECTING, "Подключение…")
        return try {
            val activeRotator = rotatorFor(option)
            val vpn = activeRotator.connect()
            core = vpn
            lastFailure = null
            lastFailureAt = 0L
            vpn.onDisconnected { reason, message -> onDown(vpn, reason, message) }
            val endpoint = activeRotator.status().current.orEmpty()
            status = VpnStatus(
                stage = VpnStage.UP,
                message = "Подключено (${vpn.description})",
                endpoint = endpoint
            )
            vpn
        } catch (e: Throwable) {
            core = null
            val message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            lastFailure = message
            lastFailureAt = System.currentTimeMillis()
            status = VpnStatus(VpnStage.ERROR, message)
            throw IOException("VPN: $message", e)
        }
    }

    @Synchronized
    fun stop() {
        runCatching { core?.close() }
        core = null
        activeSource = null
        rotator = null
        lastFailure = null
        lastFailureAt = 0L
        status = VpnStatus()
    }

    @Synchronized
    private fun onDown(dropped: VpnCore, reason: DisconnectReason, message: String) {
        if (core !== dropped) return
        core = null
        status = if (reason == DisconnectReason.IDLE) {
            VpnStatus(VpnStage.OFF, "Отключён по простою")
        } else {
            VpnStatus(VpnStage.ERROR, message)
        }
    }
}
