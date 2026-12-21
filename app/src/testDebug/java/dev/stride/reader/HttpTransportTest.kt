package dev.stride.reader

import com.vpncore.hysteria2.Hysteria2Protocol
import com.vpncore.vless.VlessProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.Proxy
import java.util.Base64
import javax.net.SocketFactory

class HttpTransportTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun configureSwitchesBetweenDirectAndVpnClients() {
        val previous = HttpTransport.config
        try {
            HttpTransport.configure(NetworkConfig(timeoutSeconds = 25, vpnEnabled = false))
            assertEquals(25, HttpTransport.timeoutSeconds)
            assertEquals(false, HttpTransport.vpnEnabled)
            assertNull(HttpTransport.http.proxy)
            assertEquals(SocketFactory.getDefault(), HttpTransport.http.socketFactory)

            HttpTransport.configure(NetworkConfig(timeoutSeconds = 40, vpnEnabled = true))
            assertEquals(40, HttpTransport.timeoutSeconds)
            assertEquals(true, HttpTransport.vpnEnabled)
            assertEquals(Proxy.NO_PROXY, HttpTransport.http.proxy)
            assertNotEquals(SocketFactory.getDefault(), HttpTransport.http.socketFactory)
            assertNotEquals(okhttp3.Dns.SYSTEM, HttpTransport.http.dns)
            assertNotEquals(okhttp3.Dns.SYSTEM, HttpTransport.profileHttp.dns)
            assertNotEquals(okhttp3.Dns.SYSTEM, HttpTransport.trophyHttp.dns)
            assertNotEquals(okhttp3.Dns.SYSTEM, HttpTransport.uploadHttp.dns)
            assertNotEquals(okhttp3.Dns.SYSTEM, HttpTransport.mediaHttp.dns)
            assertNotEquals(okhttp3.Dns.SYSTEM, HttpTransport.tileHttp.dns)
        } finally {
            HttpTransport.configure(previous)
        }
    }

    @Test
    fun defaultListsExcludeVpnObratnoAndDuplicates() {
        val lists = CombinedVpnSource.DEFAULT_LISTS
        assertTrue(lists.size >= 8)
        lists.forEach { list ->
            assertTrue(list.urls.isNotEmpty())
            list.urls.forEach { url ->
                assertTrue("Unexpected URL $url", "vpnobratno" !in url.lowercase())
            }
        }
        val allUrls = lists.flatMap { it.urls }
        assertEquals(allUrls.size, allUrls.distinct().size)
    }

    @Test
    fun combinedSourceMergesVlessAndHysteria2InterleavedWithMirrors() {
        val vless1 = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?type=tcp&security=tls#DE-1"
        val vless2 = "vless://22222222-2222-2222-2222-222222222222@5.6.7.8:443?type=ws&security=tls#NL-1"
        val dummyVless = "vless://00000000-0000-0000-0000-000000000000@0.0.0.0:1?type=tcp&security=none#Banner"
        val hy2 = "hysteria2://secret@9.10.11.12:443/?sni=example.com#FI-1"
        val hy2Duplicate = "hy2://other@9.10.11.12:443/?sni=example.com#FI-dup"
        val sameIpVless = "vless://33333333-3333-3333-3333-333333333333@9.10.11.12:443?type=tcp&security=tls#FI-vless"

        val base64Sub = Base64.getEncoder().encodeToString("$dummyVless\n$vless1\n$vless2\n".toByteArray())
        val plainSub = "# comment\n$hy2\n$hy2Duplicate\n$sameIpVless\n"

        val source = CombinedVpnSource(
            lists = listOf(
                VpnSubscriptionList("sub1", listOf("https://primary.test/1", "https://mirror.test/1")),
                VpnSubscriptionList("sub2", listOf("https://primary.test/2")),
                VpnSubscriptionList("down", listOf("https://down.test/3"))
            ),
            http = { url ->
                when (url) {
                    "https://primary.test/1" -> throw IOException("blocked")
                    "https://mirror.test/1" -> base64Sub
                    "https://primary.test/2" -> plainSub
                    else -> throw IOException("timeout")
                }
            }
        )

        val candidates = source.list()
        assertEquals(4, candidates.size)
        // Round-robin: sub1[0], sub2[0], sub1[1], sub2[1] (with hy2Duplicate dropped and dummy 0.0.0.0 filtered).
        assertEquals("vless:1.2.3.4:443", candidates[0].id)
        assertEquals("hy2:9.10.11.12:443", candidates[1].id)
        assertEquals("vless:5.6.7.8:443", candidates[2].id)
        assertEquals("vless:9.10.11.12:443", candidates[3].id)

        assertEquals(VlessProtocol.ID, candidates[0].load().protocolId)
        assertEquals(Hysteria2Protocol.ID, candidates[1].load().protocolId)
    }

    @Test(expected = IOException::class)
    fun combinedSourceThrowsWhenAllListsFailWithoutCache() {
        val source = CombinedVpnSource(
            lists = listOf(VpnSubscriptionList("down", listOf("https://down.test/1"))),
            http = { throw IOException("offline") }
        )
        source.list()
    }

    @Test
    fun cacheSavesOnlyAfterStravaSuccessAndServesFallbackWhenGithubDown() {
        val cacheFile = File(tempFolder.root, "vpn_lists.txt")
        val cache = VpnListCache(cacheFile)
        val vless1 = "vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?type=tcp&security=tls#DE-1"
        val hy2 = "hysteria2://secret@9.10.11.12:443/?sni=example.com#FI-1"

        var online = true
        val firstRun = CombinedVpnSource(
            lists = listOf(VpnSubscriptionList("sub", listOf("https://sub.test/1"))),
            http = {
                if (!online) throw IOException("github blocked")
                "$vless1\n$hy2\n"
            },
            cacheProvider = { cache }
        )

        val fresh = firstRun.list()
        assertEquals(2, fresh.size)
        // Fetching or even connecting without a Strava response must NOT write the cache yet.
        assertNull(cache.read())
        firstRun.connected("hy2:9.10.11.12:443")
        assertNull(cache.read())

        // Once Strava responds through the tunnel, the cache is persisted with the winning node first.
        firstRun.commitVerifiedCache()
        val stored = cache.read()!!
        assertEquals(listOf(hy2, vless1), stored)

        // Now GitHub is completely blocked on a fresh CombinedVpnSource instance -> fallback to cache.
        online = false
        val offlineRun = CombinedVpnSource(
            lists = listOf(VpnSubscriptionList("sub", listOf("https://sub.test/1"))),
            http = { throw IOException("github blocked") },
            cacheProvider = { cache }
        )
        val fallback = offlineRun.list()
        assertEquals(2, fallback.size)
        assertEquals("hy2:9.10.11.12:443", fallback[0].id)
        assertEquals("vless:1.2.3.4:443", fallback[1].id)
    }

    @Test
    fun cacheExpiresOldEntriesAndRecognizesStravaHosts() {
        val cacheFile = File(tempFolder.root, "vpn_lists.txt")
        var clock = 1_000_000L
        val cache = VpnListCache(cacheFile, now = { clock })
        cache.write(listOf("vless://11111111-1111-1111-1111-111111111111@1.2.3.4:443?type=tcp&security=tls#DE-1"))
        assertEquals(1, cache.count())

        clock += VpnListCache.KEEP_MS + 1L
        assertNull(cache.read())
        assertFalse(cacheFile.exists())

        assertTrue(HttpTransport.isStravaHost("www.strava.com"))
        assertTrue(HttpTransport.isStravaHost("cdn-1.strava.com"))
        assertTrue(HttpTransport.isStravaHost("strava.com"))
        assertFalse(HttpTransport.isStravaHost("evilstrava.com"))
        assertFalse(HttpTransport.isStravaHost("cp.cloudflare.com"))
    }
}
