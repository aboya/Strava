package dev.stride.reader

import dev.stride.reader.record.SavedSensor
import dev.stride.reader.record.SensorRole
import dev.stride.reader.record.connectsAsRandom
import org.junit.Assert.assertEquals
import org.junit.Test

class SensorAddressTest {
    private fun attempts(address: String, scanned: Boolean? = null) =
        (0..5).map { connectsAsRandom(SavedSensor(SensorRole.STRYD, address, "pod", scanned), it) }

    @Test fun staticRandomAddressIsRecognised() =
        assertEquals(listOf(true, true, false, true, true, false), attempts("D5:00:00:00:00:01"))

    @Test fun otherAddressIsPublicFirst() =
        assertEquals(listOf(false, false, true, false, false, true), attempts("00:11:22:33:44:55"))

    @Test fun scannedTypeIsNotDoubted() {
        assertEquals(List(6) { false }, attempts("D5:00:00:00:00:01", scanned = false))
        assertEquals(List(6) { true }, attempts("00:11:22:33:44:55", scanned = true))
    }
}
