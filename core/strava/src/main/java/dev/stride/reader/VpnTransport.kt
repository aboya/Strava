package dev.stride.reader

import android.util.Log
import com.vpncore.VpnCore
import dev.stride.reader.strava.BuildConfig
import com.vpncore.hysteria2.Hy2Uri
import com.vpncore.hysteria2.Hysteria2Protocol
import com.vpncore.net.DisconnectReason
import com.vpncore.rotation.Candidate
import com.vpncore.rotation.ProfileRotator
import com.vpncore.rotation.ProfileSource
import com.vpncore.rotation.TunnelCheck
import com.vpncore.rotation.VpnCoreConnector
import com.vpncore.tunnel.TunnelConfig
import com.vpncore.tunnel.TunnelLog
import com.vpncore.tunnel.TunnelProtocols
import com.vpncore.vless.VlessProtocol
import com.vpncore.vless.VlessUri
import dev.stride.reader.strava.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class VpnStage { OFF, CONNECTING, UP, ERROR }

data class VpnStatus(
    val stage: VpnStage = VpnStage.OFF,
    val message: String = "",
    val endpoint: String = ""
)

data class VpnSubscriptionList(
    val name: String,
    val urls: List<String>
)

/**
 * Дисковый кеш проверенных списков VLESS / Hysteria 2.
 * Записывается только после успешного HTTP-запроса к Strava через туннель.
 */
class VpnListCache(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis
) {
    @Synchronized
    fun read(): List<String>? {
        if (!file.isFile) return null
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return null
        val savedAt = lines.firstOrNull()?.removePrefix(HEADER_PREFIX)?.toLongOrNull()
        if (savedAt == null || now() - savedAt > KEEP_MS) {
            file.delete()
            return null
        }
        return lines.drop(1).map(String::trim).filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
    }

    @Synchronized
    fun write(links: List<String>) {
        val kept = links.take(MAX_LINKS)
        if (kept.isEmpty()) return
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writer(Charsets.UTF_8).use { out ->
            out.append(HEADER_PREFIX).append(now().toString()).append('\n')
            kept.forEach { link -> out.append(link).append('\n') }
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            if (!tmp.renameTo(file)) tmp.delete()
        }
    }

    fun count(): Int = read()?.size ?: 0

    companion object {
        private const val HEADER_PREFIX = "# savedAt="
        const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
        const val MAX_LINKS = 1500
    }
}

/**
 * Единый источник VLESS и Hysteria 2 из актуальных публичных списков GitHub,
 * адаптированных для обхода блокировок в РФ. Списки загружаются параллельно,
 * а узлы чередуются по кругу (round-robin) с дедупликацией. При недоступности
 * всех источников и зеркал использует дисковый кеш ранее работавших со Strava узлов.
 */
class CombinedVpnSource(
    private val lists: List<VpnSubscriptionList> = DEFAULT_LISTS,
    private val http: (String) -> String = ::fetch,
    private val cacheProvider: () -> VpnListCache? = { null }
) : ProfileSource {

    internal interface RawCandidate : Candidate {
        val rawLink: String
    }

    private val stateLock = Any()
    private var snapshotGeneration = 0L
    private var snapshotEntries: List<Pair<String, String>> = emptyList()
    private var lastConnectedId: String? = null
    private var committedGeneration = -1L
    private var committedConnectedId: String? = null

    override val name: String = "GitHub VLESS + Hysteria 2"
    override val check: TunnelCheck = CHECK

    override fun list(): List<Candidate> {
        val errors = Collections.synchronizedList(ArrayList<String>())
        val perList: List<List<RawCandidate>> = if (lists.isEmpty()) {
            emptyList()
        } else {
            val pool = Executors.newFixedThreadPool(minOf(MAX_FETCH_THREADS, lists.size))
            try {
                val futures = lists.map { sub ->
                    pool.submit(Callable<List<RawCandidate>?> {
                        val text = sub.urls.firstNotNullOfOrNull { url ->
                            runCatching { http(url) }
                                .onFailure { errors += "${sub.name}: ${it.message}" }
                                .getOrNull()
                        } ?: return@Callable null
                        parseSubscription(text)
                    })
                }
                futures.mapNotNull { it.get() }
            } finally {
                pool.shutdown()
                runCatching { pool.awaitTermination(1, TimeUnit.SECONDS) }
            }
        }

        val merged = if (perList.isNotEmpty()) interleaveUnique(perList) else emptyList()
        if (merged.isNotEmpty()) {
            synchronized(stateLock) {
                snapshotGeneration++
                snapshotEntries = merged.map { it.id to it.rawLink }
            }
            return merged
        }

        val cached = cacheProvider()?.read()?.let { lines ->
            parseSubscription(lines.joinToString("\n")).distinctBy { it.id }
        }.orEmpty()
        if (cached.isNotEmpty()) {
            synchronized(stateLock) {
                snapshotGeneration++
                snapshotEntries = cached.map { it.id to it.rawLink }
            }
            return cached
        }

        if (lists.isEmpty()) throw IOException(localized(R.string.site_vpn_no_lists))
        if (perList.isEmpty()) throw IOException(localized(R.string.site_vpn_lists_unavailable, errors.joinToString("; ")))
        throw IOException(localized(R.string.site_vpn_no_nodes))
    }

    override fun connected(id: String) {
        synchronized(stateLock) {
            lastConnectedId = id
        }
    }

    /**
     * Записывает текущий список в кеш только после подтверждённого ответа Strava через туннель,
     * поднимая сработавший узел на первое место.
     */
    fun commitVerifiedCache() {
        val cache = cacheProvider() ?: return
        val linksToSave: List<String> = synchronized(stateLock) {
            if (snapshotEntries.isEmpty()) return
            if (committedGeneration == snapshotGeneration && committedConnectedId == lastConnectedId) return
            committedGeneration = snapshotGeneration
            committedConnectedId = lastConnectedId
            val winnerId = lastConnectedId
            val winnerLink = winnerId?.let { id -> snapshotEntries.firstOrNull { it.first == id }?.second }
            if (winnerLink == null) {
                snapshotEntries.map { it.second }
            } else {
                buildList(snapshotEntries.size) {
                    add(winnerLink)
                    for ((id, link) in snapshotEntries) {
                        if (id != winnerId) add(link)
                    }
                }
            }
        }
        runCatching { cache.write(linksToSave) }
    }

    private class VlessCandidate(private val uri: VlessUri, override val rawLink: String) : RawCandidate {
        override val id: String = "vless:${uri.server}"
        override val label: String = listOfNotNull(
            uri.name.substringBefore(" | ").trim().takeIf { it.isNotEmpty() },
            uri.server,
            uri.transport
        ).joinToString(" · ")

        override fun load(): TunnelConfig = uri.toConfig(ATTEMPT_TIMEOUT_SEC)
    }

    private class Hy2Candidate(private val uri: Hy2Uri, override val rawLink: String) : RawCandidate {
        override val id: String = "hy2:${uri.server}"
        override val label: String = listOfNotNull(
            uri.name.substringBefore(" | ").trim().takeIf { it.isNotEmpty() },
            uri.server,
            "hysteria2"
        ).joinToString(" · ")

        override fun load(): TunnelConfig = uri.toConfig(ATTEMPT_TIMEOUT_SEC)
    }

    companion object {
        const val ATTEMPT_TIMEOUT_SEC = 10
        private const val MAX_FETCH_THREADS = 6
        private const val CONNECT_TIMEOUT_MS = 6_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val MAX_BYTES = 4 shl 20

        private const val IGARECK = "igareck/vpn-configs-for-russia"
        private const val FASTNODES = "rtwo2/FastNodes"
        private const val KORT0881 = "kort0881/vpn-vless-configs-russia"
        private const val ZIENG2 = "zieng2/wl"
        private const val AVIAMASTERS = "aviamastersgh/vpn-free-russia"
        private const val AU1RXX = "Au1rxx/free-vpn-subscriptions"

        private fun igareck(file: String) = listOf(
            "https://raw.githubusercontent.com/$IGARECK/main/$file",
            "https://codeberg.org/$IGARECK/raw/branch/main/$file",
            "https://cdn.jsdelivr.net/gh/$IGARECK@main/$file"
        )

        private fun githubWithCdn(repo: String, branch: String, path: String) = listOf(
            "https://raw.githubusercontent.com/$repo/$branch/$path",
            "https://cdn.jsdelivr.net/gh/$repo@$branch/$path"
        )

        val DEFAULT_LISTS: List<VpnSubscriptionList> = listOf(
            VpnSubscriptionList(localized(R.string.site_vpn_list_igareck_black_mobile), igareck("BLACK_VLESS_RUS_mobile.txt")),
            VpnSubscriptionList(localized(R.string.site_vpn_list_igareck_white_mobile), igareck("Vless-Reality-White-Lists-Rus-Mobile.txt")),
            VpnSubscriptionList("FastNodes · Hysteria 2", githubWithCdn(FASTNODES, "outputs", "sub/protocols/hysteria2.txt")),
            VpnSubscriptionList("FastNodes · VLESS top", githubWithCdn(FASTNODES, "outputs", "sub/top.txt")),
            VpnSubscriptionList("kort0881 · RU-SNI VLESS", githubWithCdn(KORT0881, "main", "data/githubmirror/ru-sni/vless.txt")),
            VpnSubscriptionList("kort0881 · Hysteria 2", githubWithCdn(KORT0881, "main", "data/githubmirror/clean/hysteria2.txt")),
            VpnSubscriptionList(localized(R.string.site_vpn_list_zieng2), githubWithCdn(ZIENG2, "main", "vless_universal.txt")),
            VpnSubscriptionList(localized(R.string.site_vpn_list_aviamasters), githubWithCdn(AVIAMASTERS, "main", "verified_configs.txt")),
            VpnSubscriptionList(localized(R.string.site_vpn_list_igareck_black_all), igareck("BLACK_VLESS_RUS.txt")),
            VpnSubscriptionList(localized(R.string.site_vpn_list_au1rxx), githubWithCdn(AU1RXX, "main", "output/protocol/vless/v2ray-base64-0001.txt"))
        )

        private val ANY_ANSWER = TunnelCheck.HttpProbe("/") { response, _ -> "HTTP ${response.status}" }

        // Проверяем реальный HTTP-обмен через Cloudflare и доступность Strava (отсекает RU-выходы с блокировками).
        val CHECK: TunnelCheck =
            TunnelCheck(listOf(TunnelCheck.Target("cp.cloudflare.com", 80)), TunnelCheck.DEFAULT_TIMEOUT_MS, ANY_ANSWER) and
                TunnelCheck(listOf(TunnelCheck.Target("www.strava.com", 443)), TunnelCheck.DEFAULT_TIMEOUT_MS)

        internal fun parseSubscription(text: String): List<RawCandidate> {
            val plain = if ("://" in text) text else decodeBase64(text) ?: return emptyList()
            val out = ArrayList<RawCandidate>()
            for (rawLine in plain.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                when {
                    VlessUri.isLink(line) -> {
                        val uri = VlessUri.parseOrNull(line) ?: continue
                        if (!isInvalidHost(uri.host)) out += VlessCandidate(uri, line)
                    }
                    Hy2Uri.isLink(line) -> {
                        val uri = Hy2Uri.parseOrNull(line) ?: continue
                        if (!isInvalidHost(uri.host)) out += Hy2Candidate(uri, line)
                    }
                }
            }
            return out
        }

        internal fun interleaveUnique(perList: List<List<RawCandidate>>): List<RawCandidate> {
            val merged = ArrayList<RawCandidate>()
            val seen = HashSet<String>()
            var index = 0
            while (true) {
                var advanced = false
                for (items in perList) {
                    if (index < items.size) {
                        advanced = true
                        val candidate = items[index]
                        if (seen.add(candidate.id)) merged += candidate
                    }
                }
                if (!advanced) break
                index++
            }
            return merged
        }

        private fun isInvalidHost(host: String): Boolean {
            val normalized = host.trim().lowercase()
            return normalized.isEmpty() ||
                normalized == "0.0.0.0" ||
                normalized == "127.0.0.1" ||
                normalized == "::1" ||
                normalized == "::" ||
                normalized == "localhost"
        }

        private fun decodeBase64(text: String): String? = runCatching {
            String(Base64.getMimeDecoder().decode(text.trim()), Charsets.UTF_8)
        }.getOrNull()?.takeIf { "://" in it }

        private fun fetch(url: String): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "StrideReader")
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code — $url")
                val bytes = conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) {
                            throw IOException(localized(R.string.site_vpn_response_too_large, MAX_BYTES shr 20, url))
                        }
                    }
                    out.toByteArray()
                }
                return String(bytes, Charsets.UTF_8)
            } catch (_: UnknownHostException) {
                throw IOException(localized(R.string.site_vpn_host_unreachable, conn.url.host))
            } finally {
                conn.disconnect()
            }
        }
    }
}

/**
 * Управляет встроенным туннелем NativeVpn поверх всех настроенных списков GitHub
 * (VLESS + Hysteria 2). Профиль vpnobratno намеренно не используется.
 */
object VpnTransport {
    private const val TAG = "StrideVpn"
    private const val POOL_SIZE = 6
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
    private var listCache: VpnListCache? = null

    @Volatile
    private var activeSource: CombinedVpnSource? = null

    private var rotator: ProfileRotator<VpnCore>? = null
    private var lastFailureAt = 0L
    private var lastFailure: String? = null

    private val connector by lazy {
        VpnCoreConnector(
            log = TunnelLog { if (BuildConfig.DEBUG) Log.d(TAG, it) },
            idleTimeoutMs = IDLE_TIMEOUT_MS
        )
    }

    fun attachCache(cacheDir: File) {
        if (listCache == null) {
            listCache = VpnListCache(File(cacheDir, "vpn_lists.txt"))
        }
    }

    fun cachedCount(): Int = listCache?.count() ?: 0

    fun onStravaRequestSucceeded() {
        activeSource?.commitVerifiedCache()
    }

    fun source(): ProfileSource = CombinedVpnSource(cacheProvider = { listCache })

    private fun rotator(): ProfileRotator<VpnCore> {
        rotator?.let { return it }
        val src = CombinedVpnSource(cacheProvider = { listCache }).also { activeSource = it }
        return ProfileRotator(
            source = src,
            connector = connector,
            poolSize = POOL_SIZE,
            log = TunnelLog { if (BuildConfig.DEBUG) Log.d(TAG, it) }
        ).also { rotator = it }
    }

    @Synchronized
    fun currentCore(): VpnCore {
        check(registered)
        core?.let { live ->
            if (live.isAlive) return live
            runCatching { live.close() }
            core = null
        }

        val sinceFailure = System.currentTimeMillis() - lastFailureAt
        lastFailure?.let { previous ->
            if (sinceFailure < FAILURE_COOLDOWN_MS) {
                throw IOException("VPN: $previous")
            }
        }

        status = VpnStatus(VpnStage.CONNECTING, localized(R.string.site_vpn_connecting))
        return try {
            val activeRotator = rotator()
            val vpn = activeRotator.connect()
            core = vpn
            lastFailure = null
            lastFailureAt = 0L
            vpn.onDisconnected { reason, message -> onDown(vpn, reason, message) }
            val endpoint = activeRotator.status().current.orEmpty()
            status = VpnStatus(
                stage = VpnStage.UP,
                message = localized(R.string.site_vpn_connected, vpn.description),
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
        rotator = null
        activeSource = null
        lastFailure = null
        lastFailureAt = 0L
        status = VpnStatus()
    }

    @Synchronized
    private fun onDown(dropped: VpnCore, reason: DisconnectReason, message: String) {
        if (core !== dropped) return
        core = null
        status = if (reason == DisconnectReason.IDLE) {
            VpnStatus(VpnStage.OFF, localized(R.string.site_vpn_idle_off))
        } else {
            VpnStatus(VpnStage.ERROR, message)
        }
    }
}
