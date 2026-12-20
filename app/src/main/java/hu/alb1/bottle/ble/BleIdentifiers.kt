package hu.alb1.bottle.ble

import java.math.BigInteger
import java.util.UUID

object BleIdentifiers {
    // Device Information Service (0x180A)
    val DEVICE_INFORMATION_SERVICE: UUID = standardUuid("180A")
    val MODEL_NUMBER_CHAR: UUID = standardUuid("2A24")
    val SERIAL_NUMBER_CHAR: UUID = standardUuid("2A25")
    val FIRMWARE_REVISION_CHAR: UUID = standardUuid("2A26")
    val HARDWARE_REVISION_CHAR: UUID = standardUuid("2A27")
    val MANUFACTURER_NAME_CHAR: UUID = standardUuid("2A29")

    // Battery Service (0x180F)
    val BATTERY_SERVICE: UUID = standardUuid("180F")
    val BATTERY_LEVEL_CHAR: UUID = standardUuid("2A19")

    // Nordic UART Service (NUS)
    val NORDIC_UART_SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    val UART_RX_CHAR: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    val UART_TX_CHAR: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")

    // Client Characteristic Configuration Descriptor (0x2902)
    val CCCD: UUID = standardUuid("2902")

    // Advertisement identifiers used by LARQ caps
    const val NORDIC_MANUFACTURER_ID: Int = 0x0059
    val LARQ_MANUFACTURER_DATA: ByteArray = byteArrayOf(0x43, 0x41, 0x50) // ASCII "CAP"
    const val LARQ_NAME_PREFIX: String = "LARQ_"

    private fun standardUuid(shortId: String): UUID =
        UUID.fromString("0000$shortId-0000-1000-8000-00805f9b34fb")
}

/**
 * Helpers for LARQ cap identity encoded in BLE advertisement names (`LARQ_<base62>`).
 *
 * Example: `LARQ_0jMdSZS8blV` -> serial `0885C30335D4E7B5` (matches GATT 0x2A25).
 */
object LarqDeviceIdentity {
    private const val BASE62_ALPHABET =
        "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val SIXTY_TWO = BigInteger.valueOf(62L)

    fun isLarqName(name: String?): Boolean =
        !name.isNullOrBlank() &&
            name.startsWith(BleIdentifiers.LARQ_NAME_PREFIX) &&
            name.length > BleIdentifiers.LARQ_NAME_PREFIX.length

    fun decodeSerialHex(bleName: String): String? {
        if (!isLarqName(bleName)) return null
        val suffix = bleName.removePrefix(BleIdentifiers.LARQ_NAME_PREFIX)
        var acc = BigInteger.ZERO
        for (ch in suffix) {
            val digit = BASE62_ALPHABET.indexOf(ch)
            if (digit < 0) return null
            acc = acc.multiply(SIXTY_TWO).add(BigInteger.valueOf(digit.toLong()))
        }
        return acc.toString(16).uppercase().padStart(16, '0')
    }

    /**
     * Checks whether a BLE MAC address has the Resolvable Private Address (RPA) prefix
     * (top two bits of the most significant octet == `01`, i.e. `0x40..0x7F`).
     */
    fun isResolvablePrivateAddress(macAddress: String?): Boolean {
        if (macAddress.isNullOrBlank()) return false
        val firstOctet = macAddress.substringBefore(':').toIntOrNull(16) ?: return false
        return (firstOctet and 0xC0) == 0x40
    }
}
