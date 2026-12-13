package dev.stride.reader

import javax.crypto.KeyGenerator
import java.security.GeneralSecurityException
import org.junit.Assert.*
import org.junit.Test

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

    @Test fun allowOnlyLoginForm() {
        assertTrue(Navigation.loginPage("$LOGIN?redirect=dashboard"))
        for (page in listOf(null, "https://strava.com/login", DASHBOARD, "$LOGIN/other",
            "https://www.strava.com.evil.example/login", "http://www.strava.com/login")) {
            assertFalse(Navigation.loginPage(page))
        }
    }
}
