package dev.stride.reader

import com.vpncore.VpnCore
import com.vpncore.rotation.ProfileConnector
import com.vpncore.rotation.ProfileSource
import com.vpncore.rotation.TunnelCheck
import com.vpncore.tunnel.CancelSignal
import com.vpncore.tunnel.TunnelConfig
import dev.stride.reader.strava.R
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Жив ли VPN — это ответила ли через него Strava. Открытого TCP-соединения мало: VLESS подтверждает
 * поток сразу, не дожидаясь сервера, а узлу с российским выходом CloudFront отвечает 403.
 */
object StravaRoute {
    const val HOST = "www.strava.com"
    /** Медленные, но рабочие узлы отвечали из РФ за 3–13 с. */
    const val TIMEOUT_MS = 15_000

    private val base by lazy { OkHttpClient() }

    /** Проверка для гонки узлов. Половина времени — на поток, который открывает сам [TunnelCheck]. */
    val CHECK: TunnelCheck = TunnelCheck(
        listOf(TunnelCheck.Target(HOST, 443)), TIMEOUT_MS / 2, TunnelCheck.Probe { _, _, tunnel -> verify(tunnel) }
    )

    /** Почему такой ответ на `/login` не годится; null — годится. */
    fun refusal(status: Int, body: String): String? = when {
        status in 200..399 -> null
        status == 403 && "from your country" in body -> localized(R.string.site_vpn_route_country)
        else -> localized(R.string.site_vpn_route_status, status.toString())
    }

    /** 403 самого CloudFront, а не страницы Strava. */
    fun blocked(status: Int, xCache: String?): Boolean =
        status == 403 && xCache?.contains("error from cloudfront", ignoreCase = true) == true

    /** HTTPS-запрос к Strava через [core]: подробность для журнала или [IOException] с причиной. */
    fun verify(core: VpnCore): String {
        // Свободных соединений не держать: открытый сокет не даёт туннелю погаснуть по простою.
        val pool = ConnectionPool(0, 1, TimeUnit.SECONDS)
        val client = base.newBuilder()
            .connectionPool(pool)
            .proxy(Proxy.NO_PROXY)
            .socketFactory(core.socketFactory)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = VpnCore.lookup(hostname)
            })
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val request = Request.Builder().url("https://$HOST/login")
            .header("User-Agent", "Mozilla/5.0").header("Connection", "close").build()
        try {
            client.newCall(request).execute().use { response ->
                val body = if (response.code == 403) response.peekBody(4096).string() else ""
                refusal(response.code, body)?.let { throw IOException(it) }
                return "HTTP ${response.code}"
            }
        } finally {
            pool.evictAll()
        }
    }

    /** Есть ли у телефона сеть вообще. Yandex открыт в РФ всегда, Cloudflare — запасной. */
    fun deviceOnline(): Boolean = listOf("77.88.8.8", "1.1.1.1").any { opens(it, 443, 3_000) }

    fun opens(host: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
        true
    } catch (_: IOException) {
        false
    }
}

/**
 * Обёртка над коннектором NativeVpn, через которую узел можно забраковать после подключения. Простой
 * `close()` ротатор отказом не считает и снова начал бы с того же узла.
 */
class CondemningConnector<C : AutoCloseable>(private val inner: ProfileConnector<C>) : ProfileConnector<C> {
    private val endings: MutableMap<C, (String?) -> Unit> = ConcurrentHashMap()

    override fun forSource(source: ProfileSource): ProfileConnector<C> = Bound(inner.forSource(source))

    override fun connect(profile: TunnelConfig, cancel: CancelSignal, ended: (failure: String?) -> Unit): C =
        Bound(inner).connect(profile, cancel, ended)

    fun condemn(connection: C, why: String) {
        endings.remove(connection)?.invoke(why)
        connection.close()
    }

    private inner class Bound(private val target: ProfileConnector<C>) : ProfileConnector<C> {
        override fun connect(profile: TunnelConfig, cancel: CancelSignal, ended: (failure: String?) -> Unit): C {
            var mine: C? = null
            var over = false
            val lock = Any()
            val connection = target.connect(profile, cancel) { failure ->
                synchronized(lock) {
                    over = true
                    mine?.let { endings.remove(it) }
                }
                ended(failure)
            }
            synchronized(lock) {
                mine = connection
                if (!over) endings[connection] = ended
            }
            return connection
        }
    }
}
