package hu.alb1.bottle

import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.health.HealthConnectSyncer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class LarqDeviceIdentityAndHealthTest {

    @Test
    fun `decodes user bottle name to expected 16-hex serial number`() {
        assertTrue(LarqDeviceIdentity.isLarqName("LARQ_0jMdSZS8blV"))
        assertEquals("0885C30335D4E7B5", LarqDeviceIdentity.decodeSerialHex("LARQ_0jMdSZS8blV"))
    }

    @Test
    fun `rejects non-LARQ device names`() {
        assertFalse(LarqDeviceIdentity.isLarqName(null))
        assertFalse(LarqDeviceIdentity.isLarqName(""))
        assertFalse(LarqDeviceIdentity.isLarqName("LARQ_"))
        assertFalse(LarqDeviceIdentity.isLarqName("OtherDevice"))
        assertNull(LarqDeviceIdentity.decodeSerialHex("OtherDevice"))
        assertNull(LarqDeviceIdentity.decodeSerialHex("LARQ_bad!char"))
    }

    @Test
    fun `identifies BLE Resolvable Private Address correctly`() {
        // 0x49 = 0100_1001 -> top two bits 01 -> RPA
        assertTrue(LarqDeviceIdentity.isResolvablePrivateAddress("49:31:41:60:61:DE"))
        // 0xC1 = 1100_0001 -> Static Random Address (not RPA)
        assertFalse(LarqDeviceIdentity.isResolvablePrivateAddress("C1:31:41:60:61:DE"))
        // 0x00 = 0000_0000 -> Non-resolvable Private Address
        assertFalse(LarqDeviceIdentity.isResolvablePrivateAddress("00:11:22:33:44:55"))
    }

    @Test
    fun `computeEndTime clamps to now and guarantees endTime after startTime`() {
        val now = Instant.ofEpochSecond(1_750_000_100L)

        // Historical sip -> +60s
        val oldStart = Instant.ofEpochSecond(1_750_000_000L)
        assertEquals(oldStart.plusSeconds(60), HealthConnectSyncer.computeEndTime(oldStart, now))

        // Sip 10s ago -> clamped to now
        val recentStart = Instant.ofEpochSecond(1_750_000_090L)
        assertEquals(now, HealthConnectSyncer.computeEndTime(recentStart, now))

        // Sip at exactly now -> startTime + 1s (Health Connect requires endTime > startTime)
        assertEquals(now.plusSeconds(1), HealthConnectSyncer.computeEndTime(now, now))
    }
}
