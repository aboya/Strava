package dev.stride.reader

import com.vpncore.fastnode.FastNodeSource
import com.vpncore.vlesssub.VlessSubscriptionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Proxy
import javax.net.SocketFactory

class HttpTransportTest {

    @Test
    fun configureSwitchesBetweenDirectAndVpnClients() {
        val previous = HttpTransport.config
        try {
            HttpTransport.configure(NetworkConfig(timeoutSeconds = 25, vpnEnabled = false))
            assertEquals(25, HttpTransport.timeoutSeconds)
            assertEquals(false, HttpTransport.vpnEnabled)
            assertNull(HttpTransport.http.proxy)
            assertEquals(SocketFactory.getDefault(), HttpTransport.http.socketFactory)

            HttpTransport.configure(
                NetworkConfig(
                    timeoutSeconds = 40,
                    vpnEnabled = true,
                    vpnSource = VpnSourceOption.HY2_FASTNODES_RU
                )
            )
            assertEquals(40, HttpTransport.timeoutSeconds)
            assertEquals(true, HttpTransport.vpnEnabled)
            assertEquals(VpnSourceOption.HY2_FASTNODES_RU, HttpTransport.vpnSource)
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
    fun githubSourcesExcludeVpnObratno() {
        VpnSourceOption.entries.forEach { option ->
            val source = VpnTransport.sourceFor(option)
            val isGithubSource = source is VlessSubscriptionSource || source is FastNodeSource
            assertTrue("Expected GitHub source for $option, got ${source::class.java.simpleName}", isGithubSource)
        }
    }

    @Test
    fun vpnSourceOptionFallsBackToDefaultOnUnknownId() {
        assertEquals(VpnSourceOption.DEFAULT, VpnSourceOption.fromId(null))
        assertEquals(VpnSourceOption.DEFAULT, VpnSourceOption.fromId("vpnobratno"))
        assertEquals(VpnSourceOption.HY2_FASTNODES_RU, VpnSourceOption.fromId("hy2_fastnodes_ru"))
    }
}
