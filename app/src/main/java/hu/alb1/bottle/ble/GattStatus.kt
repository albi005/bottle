package hu.alb1.bottle.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.le.ScanCallback

@JvmInline
value class GattStatus(val code: Int) {
    val isSuccess: Boolean get() = code == BluetoothGatt.GATT_SUCCESS

    fun label(): String = when (code) {
        BluetoothGatt.GATT_SUCCESS -> "GATT_SUCCESS(0)"
        0x08 -> "GATT_CONN_TIMEOUT(8)"
        0x13 -> "GATT_CONN_TERMINATE_PEER_USER(19)"
        0x16 -> "GATT_CONN_TERMINATE_LOCAL_HOST(22)"
        0x22 -> "GATT_CONN_LMP_TIMEOUT(34)"
        0x3E -> "GATT_CONN_FAIL_ESTABLISH(62)"
        BluetoothGatt.GATT_READ_NOT_PERMITTED -> "GATT_READ_NOT_PERMITTED(2)"
        BluetoothGatt.GATT_WRITE_NOT_PERMITTED -> "GATT_WRITE_NOT_PERMITTED(3)"
        BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION -> "GATT_INSUFFICIENT_AUTHENTICATION(5)"
        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED -> "GATT_REQUEST_NOT_SUPPORTED(6)"
        BluetoothGatt.GATT_INVALID_OFFSET -> "GATT_INVALID_OFFSET(7)"
        BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION -> "GATT_INSUFFICIENT_AUTHORIZATION(8)"
        BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH -> "GATT_INVALID_ATTRIBUTE_LENGTH(13)"
        BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION -> "GATT_INSUFFICIENT_ENCRYPTION(15)"
        BluetoothGatt.GATT_CONNECTION_CONGESTED -> "GATT_CONNECTION_CONGESTED(143)"
        0x93 -> "GATT_CONNECTION_TIMEOUT(147)"
        0x85 -> "GATT_ERROR(133)"
        BluetoothGatt.GATT_FAILURE -> "GATT_FAILURE(257)"
        else -> "GATT_STATUS($code)"
    }

    override fun toString(): String = label()
}

enum class ScanFailure(val errorCode: Int) {
    ALREADY_STARTED(ScanCallback.SCAN_FAILED_ALREADY_STARTED),
    APPLICATION_REGISTRATION_FAILED(ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED),
    INTERNAL_ERROR(ScanCallback.SCAN_FAILED_INTERNAL_ERROR),
    FEATURE_UNSUPPORTED(ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED),
    OUT_OF_HARDWARE_RESOURCES(ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES),
    SCANNING_TOO_FREQUENTLY(ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY),
    UNKNOWN(-1);

    companion object {
        fun fromErrorCode(errorCode: Int): ScanFailure =
            entries.find { it.errorCode == errorCode } ?: UNKNOWN
    }
}

sealed class BleException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class BluetoothDisabled : BleException("Bluetooth is turned off or unavailable")
    class MissingPermission(permission: String) : BleException("Missing permission: $permission")
    class ScanFailed(val failure: ScanFailure) : BleException("BLE scan failed: $failure")
    class ConnectionFailed(val status: GattStatus) : BleException("GATT connection failed: $status")
    class Disconnected(val status: GattStatus) : BleException("GATT disconnected: $status")
    class OperationFailed(op: String, val status: GattStatus) : BleException("$op failed: $status")
    class ProtocolError(message: String, cause: Throwable? = null) : BleException(message, cause)
    class Timeout(op: String) : BleException("Timed out during $op")
}
