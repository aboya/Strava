package dev.stride.reader

import dev.stride.reader.map.MapSettings
import org.junit.Assert.*
import org.junit.Test
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

class AccountTest {
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val sample = Account("one@example.org", "тест 123 !")

    @Test fun encryptedAccountRoundTrip() {
        val bytes = AccountCodec.encode(sample, key)
        assertFalse(bytes.contentEquals(AccountCodec.encode(sample, key)))
        assertFalse(String(bytes).contains(sample.email))
        assertFalse(String(bytes).contains(sample.password))
        val result = AccountCodec.decode(bytes, key)
        assertEquals(sample.email, result.email)
        assertEquals(sample.password, result.password)
    }

    @Test fun rejectCorruptionAndOtherKeys() {
        val bytes = AccountCodec.encode(sample, key)
        val otherKey = KeyGenerator.getInstance("AES").generateKey()
        assertThrows(GeneralSecurityException::class.java) { AccountCodec.decode(bytes, otherKey) }
        bytes[13] = bytes[13].inc()
        assertThrows(GeneralSecurityException::class.java) { AccountCodec.decode(bytes, key) }
    }

    @Test fun preservePasswordOnlyForSameEmail() {
        assertEquals(sample.password, sample.updated(sample.email, "").password)
        assertEquals("", sample.updated("two@example.org", "").password)
        assertEquals("new", sample.updated(sample.email, "new").password)
    }

    @Test fun existingMapyKeyCanBeDisabledAndReenabledWithoutReentry() {
        val tile = MapTile(5, 12, 17)
        val existing = MapSettings(Account("api.mapy.com", "test-only"))
        assertTrue(existing.source().mapy)
        val disabled = existing.updated(false, "", false)
        val bytes = AccountCodec.encode(requireNotNull(disabled.record), key)
        val restored = MapSettings(AccountCodec.decode(bytes, key))
        assertTrue(restored.hasKey)
        assertFalse(restored.enabled)
        val osm = restored.source().request(tile)
        assertEquals("tile.openstreetmap.org", osm.url.host)
        assertNull(osm.header("X-Mapy-Api-Key"))
        val enabled = restored.updated(true, "", false)
        assertEquals("test-only", enabled.source().request(tile).header("X-Mapy-Api-Key"))
    }

    @Test fun mapyRequiresAValidKeyAndSupportsReplacementAndRemoval() {
        val empty = MapSettings()
        assertFalse(empty.source().mapy)
        assertThrows(IllegalArgumentException::class.java) { empty.updated(true, "", false) }
        assertThrows(IllegalArgumentException::class.java) { empty.updated(true, "bad key", false) }
        val saved = empty.updated(false, "test-only", false)
        assertFalse(saved.source().mapy)
        val changed = saved.updated(true, "new-test-key", false)
        assertEquals("new-test-key", changed.source().request(MapTile(5, 12, 17)).header("X-Mapy-Api-Key"))
        assertNull(changed.updated(false, "", true).record)
    }

    @Test fun allowOnlyLoginForm() {
        assertTrue(Navigation.loginPage("$LOGIN?redirect=dashboard"))
        for (page in listOf(null, "https://strava.com/login", DASHBOARD, "$LOGIN/other",
            "https://www.strava.com.evil.example/login", "http://www.strava.com/login")) {
            assertFalse(Navigation.loginPage(page))
        }
    }
}
