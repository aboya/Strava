package dev.stride.reader

import com.vpncore.VpnCore
import okhttp3.Cache
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * Общий HTTP-транспорт приложения: собирает все клиенты OkHttp и при включённом VPN
 * направляет их через [VpnTransport] (`VpnCore.socketFactory` + `VpnCore.lookup`).
 */
object HttpTransport {
    private object TunnelDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> = VpnCore.lookup(hostname)
    }

    @Volatile
    var config: NetworkConfig = NetworkConfig()
        private set

    val timeoutSeconds: Int get() = config.timeoutSeconds
    val vpnEnabled: Boolean get() = config.vpnEnabled

    @Volatile
    var http: OkHttpClient = buildBaseClient(config)
        private set

    @Volatile
    var profileHttp: OkHttpClient = buildProfileClient(http, config.timeoutSeconds)
        private set

    // Large collections are rendered server-side in one response. A tag filter over a long training
    // history takes Strava more than 30 seconds the first time; a repeated search answers at once.
    @Volatile
    var trophyHttp: OkHttpClient = buildTrophyClient(http, config.timeoutSeconds)
        private set

    @Volatile
    var uploadHttp: OkHttpClient = buildUploadClient(http)
        private set

    @Volatile
    var mediaHttp: OkHttpClient = http
        private set

    @Volatile
    var tileHttp: OkHttpClient = http
        private set

    private var mediaCache: Cache? = null
    private var tileCache: Cache? = null

    fun newBuilder(
        seconds: Int = config.timeoutSeconds,
        forConfig: NetworkConfig = config,
        configure: OkHttpClient.Builder.() -> Unit = {}
    ): OkHttpClient.Builder {
        val clamped = seconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
        val builder = OkHttpClient.Builder()
            .connectTimeout(clamped.toLong(), TimeUnit.SECONDS)
            .readTimeout(clamped.toLong(), TimeUnit.SECONDS)
            .writeTimeout(clamped.toLong(), TimeUnit.SECONDS)
            .callTimeout(clamped.toLong(), TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
        if (forConfig.vpnEnabled) {
            builder
                .proxy(Proxy.NO_PROXY)
                .socketFactory(VpnCore.socketFactory { VpnTransport.currentCore() })
                .dns(TunnelDns)
                .addInterceptor { chain ->
                    try {
                        chain.proceed(chain.request())
                    } catch (e: IOException) {
                        if (isStravaHost(chain.request().url.host)) VpnTransport.onStravaRequestFailed()
                        throw e
                    }
                }
                .addNetworkInterceptor { chain ->
                    val request = chain.request()
                    val response = chain.proceed(request)
                    if (request.isHttps && isStravaHost(request.url.host)) {
                        if (StravaRoute.blocked(response.code, response.header("X-Cache"))) {
                            VpnTransport.onStravaRequestFailed()
                        }
                    }
                    response
                }
        }
        builder.configure()
        return builder
    }

    private fun buildBaseClient(cfg: NetworkConfig): OkHttpClient =
        newBuilder(cfg.timeoutSeconds, cfg).build()

    private fun buildProfileClient(base: OkHttpClient, seconds: Int): OkHttpClient =
        base.newBuilder()
            .readTimeout(maxOf(40, seconds).toLong(), TimeUnit.SECONDS)
            .callTimeout(maxOf(50, seconds + 10).toLong(), TimeUnit.SECONDS)
            .build()

    private fun buildTrophyClient(base: OkHttpClient, seconds: Int): OkHttpClient =
        base.newBuilder()
            .readTimeout(maxOf(90, seconds).toLong(), TimeUnit.SECONDS)
            .callTimeout(maxOf(100, seconds + 10).toLong(), TimeUnit.SECONDS)
            .build()

    private fun buildUploadClient(base: OkHttpClient): OkHttpClient =
        base.newBuilder()
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.MINUTES)
            .build()

    private fun buildMediaClient(base: OkHttpClient, cache: Cache): OkHttpClient =
        base.newBuilder()
            .cache(cache)
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (!response.isSuccessful) response
                else response.newBuilder()
                    .header("Cache-Control", "public, max-age=2592000")
                    .removeHeader("Pragma")
                    .build()
            }
            .build()

    private fun buildTileClient(base: OkHttpClient, cache: Cache): OkHttpClient =
        base.newBuilder().cache(cache).build()

    @Synchronized
    fun configure(next: NetworkConfig) {
        val normalized = next.copy(
            timeoutSeconds = next.timeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
        )
        val previous = config
        if (normalized == previous) return

        if (!normalized.vpnEnabled) {
            VpnTransport.stop()
        }

        config = normalized
        val base = buildBaseClient(normalized)
        http = base
        profileHttp = buildProfileClient(base, normalized.timeoutSeconds)
        trophyHttp = buildTrophyClient(base, normalized.timeoutSeconds)
        uploadHttp = buildUploadClient(base)
        mediaHttp = mediaCache?.let { buildMediaClient(base, it) } ?: base
        tileHttp = tileCache?.let { buildTileClient(base, it) } ?: base
    }

    @Synchronized
    fun setTimeout(seconds: Int) {
        configure(config.copy(timeoutSeconds = seconds))
    }

    @Synchronized
    fun attachCache(cacheDir: File) {
        if (mediaCache != null) return
        val tiles = Cache(File(cacheDir, "tiles"), 48L * 1024 * 1024)
        val images = Cache(File(cacheDir, "images"), 64L * 1024 * 1024)
        tileCache = tiles
        mediaCache = images
        val base = http
        tileHttp = buildTileClient(base, tiles)
        mediaHttp = buildMediaClient(base, images)
    }

    fun evictCaches() {
        runCatching { mediaCache?.evictAll() }
        runCatching { tileCache?.evictAll() }
    }

    @Throws(IOException::class)
    inline fun <T> execute(
        request: Request,
        client: OkHttpClient = http,
        block: (Response) -> T
    ): T {
        awaitRoute(request)
        return client.newCall(request).execute().use(block)
    }

    /** Поднимает туннель до запроса: подключение бывает дольше таймаута вызова, который идёт с execute(). */
    fun awaitRoute(request: Request) {
        if (vpnEnabled && isStravaHost(request.url.host)) VpnTransport.currentCore()
    }

    fun isStravaHost(host: String): Boolean {
        val normalized = host.lowercase()
        return normalized == "strava.com" || normalized.endsWith(".strava.com")
    }
}
