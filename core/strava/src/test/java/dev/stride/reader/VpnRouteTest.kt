package dev.stride.reader

import com.vpncore.catalog.VpnCatalog
import com.vpncore.catalog.VpnSettings
import com.vpncore.rotation.Candidate
import com.vpncore.rotation.ProfileConnector
import com.vpncore.rotation.ProfileRotator
import com.vpncore.rotation.ProfileSource
import com.vpncore.tunnel.TunnelConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnRouteTest {
    @Test fun onlyAnAnswerOfStravaCounts() {
        assertNull(StravaRoute.refusal(200, ""))
        assertNull(StravaRoute.refusal(302, ""))
        val country = StravaRoute.refusal(403, "The distribution is configured to block access from your country.")
        assertNotNull(country)
        assertTrue(country != StravaRoute.refusal(403, "other"))
        assertNotNull(StravaRoute.refusal(503, ""))
        assertTrue(StravaRoute.blocked(403, "Error from cloudfront"))
        assertFalse(StravaRoute.blocked(403, "Miss from cloudfront"))
        assertFalse(StravaRoute.blocked(404, "Error from cloudfront"))
    }

    private class Link(val name: String) : AutoCloseable {
        override fun close() = Unit
    }

    @Test fun condemnedNodeIsNotTheNextOne() {
        val source = object : ProfileSource {
            override val name = "test"
            override fun list(): List<Candidate> = listOf("a", "b").map { host ->
                object : Candidate {
                    override val id = host
                    override val label = host
                    override fun load() = TunnelConfig("test", host, 1)
                }
            }
        }
        val connector = CondemningConnector(ProfileConnector { profile, _, _ -> Link(profile.server) })
        val rotator = ProfileRotator(source, connector, poolSize = 2, parallel = 1)
        val first = rotator.connect()
        assertEquals("a", first.name)
        connector.condemn(first, "Strava is silent")
        assertEquals(listOf("a"), rotator.status().benched)
        assertEquals("b", rotator.connect().name)
    }

    private class Vault(var text: String? = null) : VpnVault {
        override fun read() = text
        override fun save(text: String) { this.text = text }
    }

    private fun kind(id: String) = checkNotNull(VpnCatalog.find(id))

    @Test fun eachKindKeepsItsOwnSettings() {
        val vault = Vault()
        VpnProfiles(vault).apply {
            assertNull(chosen())
            choose(kind("vless"), VpnSettings(mapOf("link" to "one")))
            choose(kind("hysteria2"), VpnSettings(mapOf("link" to "two")))
            save("warp_wg", "device")
        }
        val again = VpnProfiles(vault)
        assertEquals("hysteria2", again.kind?.id)
        assertEquals("one", again.settings(kind("vless"))["link"])
        assertEquals("two", again.chosen()?.second?.get("link"))
        assertEquals("device", again.load("warp_wg"))
        again.save("warp_wg", null)
        assertNull(VpnProfiles(vault).load("warp_wg"))
        assertEquals("443", again.settings(kind("sstp"))["port"])
    }

    @Test fun unreadableSettingsDoNotStopTheApplication() {
        val broken = object : VpnVault {
            override fun read(): String? = error("key is lost")
            override fun save(text: String) = Unit
        }
        assertNull(VpnProfiles(broken).chosen())
        assertNull(VpnProfiles(Vault("not json")).chosen())
    }
}
