package hu.alb1.bottle

import hu.alb1.bottle.ble.AdvLogPacket
import hu.alb1.bottle.ble.BackgroundBleScanManager
import hu.alb1.bottle.ble.BleAdvLogger
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.health.HealthConnectSyncer
import hu.alb1.bottle.proto.CapActivationLog
import hu.alb1.bottle.proto.CapAdcLog
import hu.alb1.bottle.proto.CapEnumFaultType
import hu.alb1.bottle.proto.CapEnumTofTriggerType
import hu.alb1.bottle.proto.CapEnumUvActivationMode
import hu.alb1.bottle.proto.CapFaultLog
import hu.alb1.bottle.proto.CapStateLog
import hu.alb1.bottle.sync.BlePresenceReceiver
import hu.alb1.bottle.sync.BottleSyncCoordinator
import hu.alb1.bottle.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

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

    @Test
    fun `debug log formatters produce readable entries for all cap log types`() {
        val stateEntry = BottleSyncCoordinator.formatStateLog(
            "LARQ_0jMdSZS8blV",
            CapStateLog(
                timestamp = 1000L,
                hall = true,
                bottleDetection = true,
                ambientLight = false,
                sipDetection = true,
                bottleDetectionCapacitorValue = 12.5f,
                ambientLightSensorValue = 3.0f,
                sipDetectionCapacitorSensorValue = 4.2f,
            ),
        )
        assertEquals(DebugLogCategory.STATE, stateEntry.category)
        assertEquals("hall=1 bottle=1 sip=1 als=0", stateEntry.summary)
        assertTrue(stateEntry.details.contains("capBottle=12.5"))

        val uvEntry = BottleSyncCoordinator.formatActivationLog(
            "LARQ_0jMdSZS8blV",
            CapActivationLog(
                timestamp = 1001L,
                mode = CapEnumUvActivationMode.UV_ACTIVATION_STANDARD,
                batterySocInPercentage = 84,
            ),
        )
        assertEquals(DebugLogCategory.ACTIVATION, uvEntry.category)
        assertEquals("STANDARD • SoC 84%", uvEntry.summary)

        val faultEntry = BottleSyncCoordinator.formatFaultLog(
            "LARQ_0jMdSZS8blV",
            CapFaultLog(timestamp = 1002L, type = CapEnumFaultType.TYPE_UV_OVERTEMP),
        )
        assertEquals(DebugLogCategory.FAULT, faultEntry.category)
        assertEquals("UV_OVERTEMP", faultEntry.summary)

        val adcEntry = BottleSyncCoordinator.formatAdcLog(
            "LARQ_0jMdSZS8blV",
            DebugLogCategory.ADC_CHARGING,
            CapAdcLog(
                timestamp = 1003L,
                batteryInVolt = 4.12f,
                batteryTempInOhm = 10000f,
                uvLedInVolt = 0f,
                uvLedCurrentInMilliamps = 0f,
                uvLedTempInOhm = 10200f,
                cPcbTempInOhm = 9800f,
            ),
        )
        assertEquals(DebugLogCategory.ADC_CHARGING, adcEntry.category)
        assertTrue(adcEntry.summary.contains("bat=4.12V"))
        assertTrue(adcEntry.details.contains("pcbT=9800Ω"))
    }

    @Test
    fun `computeStats aggregates 7-day hydration bars accurately`() {
        val zone = ZoneOffset.UTC
        val today = LocalDate.of(2026, 12, 20)
        val yesterdayNoon = today.minusDays(1).atTime(12, 0).toEpochSecond(zone)
        val todayNoon = today.atTime(12, 0).toEpochSecond(zone)

        val bottle = BottleEntity(bleName = "LARQ_0jMdSZS8blV", bottleSizeMl = 1000)
        val logs = listOf(
            TofLogEntry(1, bottle.bleName, yesterdayNoon, CapEnumTofTriggerType.TYPE_INTERVAL, 0, 100, 0f),
            TofLogEntry(2, bottle.bleName, yesterdayNoon + 60, CapEnumTofTriggerType.TYPE_INTERVAL, 80, 100, 0f),
            TofLogEntry(3, bottle.bleName, todayNoon, CapEnumTofTriggerType.TYPE_INTERVAL, 0, 100, 0f),
            TofLogEntry(4, bottle.bleName, todayNoon + 60, CapEnumTofTriggerType.TYPE_INTERVAL, 55, 100, 0f),
        )

        val stats = MainViewModel.computeStats(bottle, logs, debugCount = 42, zone = zone, today = today)
        assertEquals(7, stats.last7Days.size)
        assertTrue(stats.last7Days.last().isToday)
        assertEquals(1, stats.todaySipCount)
        assertTrue(stats.todayTotalMl in 150..250)
        assertEquals(1, stats.last7Days[5].sipCount) // yesterday
        assertTrue(stats.last7Days[5].totalMl > 250)
        assertEquals(42, stats.totalDebugLogCount)
    }

    @Test
    fun `background sync interval, batch delay, and quiet hours behave as expected`() {
        assertEquals(7 * 60_000L, BackgroundBleScanManager.computeBatchDelayMs(15))
        assertEquals(15 * 60_000L, BackgroundBleScanManager.computeBatchDelayMs(30))
        assertEquals(15 * 60_000L, BackgroundBleScanManager.computeBatchDelayMs(60))
        assertEquals(15 * 60_000L, BackgroundBleScanManager.computeBatchDelayMs(120))

        assertEquals(14 * 60L, BlePresenceReceiver.effectiveCooldownSeconds(15))
        assertEquals(59 * 60L, BlePresenceReceiver.effectiveCooldownSeconds(60))
        assertEquals(5 * 60L, BlePresenceReceiver.FAILED_ATTEMPT_BACKOFF_SEC)

        assertTrue(BlePresenceReceiver.isQuietHour(23))
        assertTrue(BlePresenceReceiver.isQuietHour(0))
        assertTrue(BlePresenceReceiver.isQuietHour(6))
        assertFalse(BlePresenceReceiver.isQuietHour(7))
        assertFalse(BlePresenceReceiver.isQuietHour(14))
        assertFalse(BlePresenceReceiver.isQuietHour(22))
    }

    @Test
    fun `trimBleAdvBytes strips trailing zero padding from 62-byte Android scan record`() {
        // Real LARQ 36-byte ADV_IND + SCAN_RSP packet padded to 62 bytes with 0x00
        val larqHex = "0319000002010603030a1811094c4152515f306a4d64535a5338626c5606ff5900434150"
        val raw = larqHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(36, raw.size)
        val padded = raw.copyOf(62)

        val trimmed = BleAdvLogger.trimBleAdvBytes(padded)
        assertEquals(36, trimmed.size)
        assertEquals(larqHex, trimmed.joinToString("") { "%02x".format(it) })

        val csv = BleAdvLogger.formatCsvRow(
            AdvLogPacket(
                seq = 1L,
                epochMs = 1_798_000_000_123L,
                timestampNanos = 99_000_000_000L,
                deltaMs = 1520L,
                bleName = "LARQ_0jMdSZS8blV",
                macAddress = "47:1A:7C:1C:79:7E",
                rssi = -58,
                txPower = 127,
                isConnectable = true,
                dataStatus = 0,
                primaryPhy = 1,
                rawHex = larqHex,
                differsFromBaseline = false,
            )
        )
        assertEquals(
            "1798000000123,99000000000,1520,LARQ_0jMdSZS8blV,47:1A:7C:1C:79:7E,-58,127,1,0,1,$larqHex",
            csv,
        )
    }
}
