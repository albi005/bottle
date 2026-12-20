package hu.alb1.bottle.ble

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import hu.alb1.bottle.data.AppPreferences
import hu.alb1.bottle.data.BottleDao
import hu.alb1.bottle.sync.BlePresenceReceiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages hardware-offloaded background BLE scanning via `BluetoothLeScanner.startScan(..., PendingIntent)`.
 *
 * Unlike MAC-based CompanionDeviceManager presence, this matches paired bottles by
 * `(ServiceUuid 0x180A, ManufacturerData 0x0059:"CAP", DeviceName "LARQ_<base62>")` directly
 * inside the Bluetooth controller, surviving RPA MAC rotations with no foreground service.
 */
class BackgroundBleScanManager(
    private val appContext: Context,
    private val bluetoothManager: BluetoothManager?,
    private val bottleDao: BottleDao,
    private val appPreferences: AppPreferences,
) {
    private val _isRegistered = MutableStateFlow(false)
    val isRegistered: StateFlow<Boolean> = _isRegistered.asStateFlow()

    private fun buildPendingIntent(): PendingIntent {
        val intent = Intent(appContext, BlePresenceReceiver::class.java).apply {
            action = BlePresenceReceiver.ACTION_BOTTLE_FOUND
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun syncRegistration() {
        val enabled = appPreferences.state.value.instantBackgroundScanEnabled
        if (!enabled) {
            stop()
            return
        }

        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_SCAN,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            _isRegistered.value = false
            return
        }

        val adapter = bluetoothManager?.adapter
        val scanner = if (adapter != null && adapter.isEnabled) adapter.bluetoothLeScanner else null
        if (scanner == null) {
            _isRegistered.value = false
            return
        }

        val bottles = bottleDao.getAll()
        if (bottles.isEmpty()) {
            stop()
            return
        }

        val filters = bottles.map { bottle ->
            ScanFilter.Builder()
                .setManufacturerData(
                    BleIdentifiers.NORDIC_MANUFACTURER_ID,
                    BleIdentifiers.LARQ_MANUFACTURER_DATA,
                )
                .setServiceUuid(ParcelUuid(BleIdentifiers.DEVICE_INFORMATION_SERVICE))
                .setDeviceName(bottle.bleName)
                .build()
        }

        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            settingsBuilder.setScanType(ScanSettings.SCAN_TYPE_PASSIVE)
        }
        val settings = settingsBuilder.build()

        val pendingIntent = buildPendingIntent()
        // Stop any previous registration cleanly before updating the filter list.
        runCatching { scanner.stopScan(pendingIntent) }

        val rc = runCatching {
            scanner.startScan(filters, settings, pendingIntent)
        }.getOrElse { err ->
            Log.w(TAG, "Failed to start PendingIntent background scan: ${err.message}")
            -1
        }

        if (rc == 0) {
            _isRegistered.value = true
            Log.i(TAG, "Registered hardware-offloaded background BLE scan for ${bottles.map { it.bleName }}")
        } else {
            _isRegistered.value = false
            Log.w(TAG, "PendingIntent startScan returned error code=$rc")
        }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_SCAN,
        ) == PackageManager.PERMISSION_GRANTED
        val adapter = bluetoothManager?.adapter
        if (hasPerm && adapter != null && adapter.isEnabled) {
            runCatching {
                adapter.bluetoothLeScanner?.stopScan(buildPendingIntent())
            }
        }
        _isRegistered.value = false
        Log.d(TAG, "Stopped PendingIntent background BLE scan")
    }

    companion object {
        private const val TAG = "BackgroundBleScanMgr"
        private const val REQUEST_CODE = 4201
    }
}
