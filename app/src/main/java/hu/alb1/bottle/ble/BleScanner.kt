package hu.alb1.bottle.ble

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.regex.Pattern
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class ScanProfile {
    LOW_LATENCY,
    BALANCED,
    LOW_POWER,
    PASSIVE,
}

data class ScannedBottle(
    val device: BluetoothDevice,
    val bleName: String,
    val serialHex: String?,
    val macAddress: String,
    val rssi: Int,
    val seenAtEpochMs: Long,
)

/**
 * Stateless, leak-free coroutine BLE scanner for LARQ caps.
 *
 * Always fetches [android.bluetooth.le.BluetoothLeScanner] lazily (never crashes when Bluetooth
 * is off) and passes the exact same [ScanCallback] instance to `startScan` and `stopScan`.
 */
class BleScanner(
    private val bluetoothManager: BluetoothManager?,
) {
    fun isBluetoothEnabled(): Boolean = bluetoothManager?.adapter?.isEnabled == true

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    fun scanForBottles(
        profile: ScanProfile = ScanProfile.LOW_LATENCY,
        targetBleName: String? = null,
    ): Flow<ScannedBottle> = callbackFlow {
        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            close(BleException.BluetoothDisabled())
            return@callbackFlow
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            close(BleException.BluetoothDisabled())
            return@callbackFlow
        }

        val filters = listOf(buildHardwareScanFilter(profile, targetBleName))
        val settings = buildScanSettings(profile)

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (result != null) handleResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach(::handleResult)
            }

            override fun onScanFailed(errorCode: Int) {
                val failure = ScanFailure.fromErrorCode(errorCode)
                Log.w(TAG, "BLE scan failed: $failure ($errorCode)")
                close(BleException.ScanFailed(failure))
            }

            private fun handleResult(result: ScanResult) {
                val device = result.device ?: return
                val advertisedName = result.scanRecord?.deviceName ?: runCatching {
                    @Suppress("MissingPermission")
                    device.name
                }.getOrNull()

                if (!LarqDeviceIdentity.isLarqName(advertisedName)) return
                val name = advertisedName!!
                if (targetBleName != null && name != targetBleName) return

                trySend(
                    ScannedBottle(
                        device = device,
                        bleName = name,
                        serialHex = LarqDeviceIdentity.decodeSerialHex(name),
                        macAddress = device.address,
                        rssi = result.rssi,
                        seenAtEpochMs = System.currentTimeMillis(),
                    )
                )
            }
        }

        try {
            Log.d(TAG, "Starting BLE scan profile=$profile target=${targetBleName ?: "any"}")
            scanner.startScan(filters, settings, callback)
        } catch (se: SecurityException) {
            close(BleException.MissingPermission(Manifest.permission.BLUETOOTH_SCAN))
            return@callbackFlow
        } catch (t: Throwable) {
            close(t)
            return@callbackFlow
        }

        awaitClose {
            Log.d(TAG, "Stopping BLE scan profile=$profile target=${targetBleName ?: "any"}")
            runCatching {
                if (adapter.isEnabled) {
                    scanner.stopScan(callback)
                }
            }.onFailure { err ->
                Log.w(TAG, "stopScan failed: ${err.message}")
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    suspend fun findBottle(
        targetBleName: String,
        timeout: Duration = 20.seconds,
        profile: ScanProfile = ScanProfile.LOW_LATENCY,
    ): ScannedBottle? = withTimeoutOrNull(timeout) {
        scanForBottles(profile = profile, targetBleName = targetBleName).first()
    }

    /**
     * Background scan strategy: tries passive low-power first (zero active scan requests),
     * then falls back to active low-power scan if the bottle wasn't heard passively.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    suspend fun findBottleBackground(
        targetBleName: String,
        passiveTimeout: Duration = 15.seconds,
        activeTimeout: Duration = 15.seconds,
    ): ScannedBottle? {
        findBottle(targetBleName, timeout = passiveTimeout, profile = ScanProfile.PASSIVE)
            ?.let { return it }
        return findBottle(targetBleName, timeout = activeTimeout, profile = ScanProfile.LOW_POWER)
    }

    companion object {
        private const val TAG = "BleScanner"

        fun buildHardwareScanFilter(
            profile: ScanProfile = ScanProfile.LOW_LATENCY,
            targetBleName: String? = null,
        ): ScanFilter {
            val builder = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(BleIdentifiers.DEVICE_INFORMATION_SERVICE))
            // Nordic ManufacturerData ("CAP") is placed in SCAN_RSP on LARQ caps, so passive
            // scans never see it. Omit ManufacturerData for PASSIVE scans (and use DeviceName
            // when targeting a known bottle).
            if (profile != ScanProfile.PASSIVE) {
                builder.setManufacturerData(
                    BleIdentifiers.NORDIC_MANUFACTURER_ID,
                    BleIdentifiers.LARQ_MANUFACTURER_DATA,
                )
            } else if (targetBleName != null) {
                builder.setDeviceName(targetBleName)
            }
            return builder.build()
        }

        fun buildCompanionAssociationRequest(): AssociationRequest {
            val leFilter = BluetoothLeDeviceFilter.Builder()
                .setScanFilter(buildHardwareScanFilter())
                .setNamePattern(Pattern.compile("^${BleIdentifiers.LARQ_NAME_PREFIX}.+"))
                .build()
            return AssociationRequest.Builder()
                .addDeviceFilter(leFilter)
                .setSingleDevice(false)
                .build()
        }

        private fun buildScanSettings(profile: ScanProfile): ScanSettings = when (profile) {
            ScanProfile.LOW_LATENCY -> ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .build()

            ScanProfile.BALANCED -> ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .build()

            ScanProfile.LOW_POWER -> ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .build()

            ScanProfile.PASSIVE -> {
                val builder = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                    builder.setScanType(ScanSettings.SCAN_TYPE_PASSIVE)
                }
                builder.build()
            }
        }
    }
}
