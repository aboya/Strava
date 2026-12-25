package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun recognizesStravaHosts() {
        assertTrue(HttpTransport.isStravaHost("www.strava.com"))
        assertTrue(HttpTransport.isStravaHost("cdn-1.strava.com"))
        assertTrue(HttpTransport.isStravaHost("strava.com"))
        assertFalse(HttpTransport.isStravaHost("evilstrava.com"))
        assertFalse(HttpTransport.isStravaHost("cp.cloudflare.com"))
    }
}
