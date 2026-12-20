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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Manages hardware-offloaded background BLE scanning via `BluetoothLeScanner.startScan(..., PendingIntent)`.
 *
 * Key LARQ hardware details verified against Pixel 6 + LARQ PureVis 2:
 * - The cap splits its 36-byte advertisement across legacy `ADV_IND` (29B: Flags + Appearance +
 *   ServiceUuid `0x180A` + Complete Local Name `LARQ_<base62>`) and `SCAN_RSP` (7B: Nordic
 *   ManufacturerData `0x0059:"CAP"`).
 * - Filtering on `ServiceUuid(0x180A)` + exact `DeviceName` (without `ManufacturerData`) matches
 *   purely on `ADV_IND` under `SCAN_TYPE_PASSIVE` (zero active `SCAN_REQ` transmissions) and
 *   survives every RPA MAC rotation.
 * - Uses `CALLBACK_TYPE_ALL_MATCHES` with hardware batching (`setReportDelay`) when supported so
 *   the Bluetooth controller buffers matches in SRAM and only wakes the AP periodically instead
 *   of every few seconds.
 */
class BackgroundBleScanManager(
    private val appContext: Context,
    private val bluetoothManager: BluetoothManager?,
    private val bottleDao: BottleDao,
    private val appPreferences: AppPreferences,
) {
    private val registrationMutex = Mutex()
    private var registeredConfig: Pair<Set<String>, Long>? = null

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
    suspend fun syncRegistration(force: Boolean = false) = registrationMutex.withLock {
        val prefs = appPreferences.state.value
        if (!prefs.instantBackgroundScanEnabled) {
            stopLocked()
            return@withLock
        }

        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_SCAN,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            _isRegistered.value = false
            registeredConfig = null
            return@withLock
        }

        val adapter = bluetoothManager?.adapter
        val scanner = if (adapter != null && adapter.isEnabled) adapter.bluetoothLeScanner else null
        if (scanner == null) {
            _isRegistered.value = false
            registeredConfig = null
            return@withLock
        }

        val bottles = bottleDao.getAll()
        if (bottles.isEmpty()) {
            stopLocked()
            return@withLock
        }

        val targetNames = bottles.map { it.bleName }.toSet()
        val reportDelayMs = if (adapter?.isOffloadedScanBatchingSupported == true) {
            computeBatchDelayMs(prefs.backgroundSyncIntervalMinutes)
        } else {
            0L
        }
        val desiredConfig = targetNames to reportDelayMs
        if (!force && _isRegistered.value && registeredConfig == desiredConfig) {
            return@withLock
        }

        val filters = bottles.map { bottle ->
            ScanFilter.Builder()
                .setServiceUuid(ParcelUuid(BleIdentifiers.DEVICE_INFORMATION_SERVICE))
                .setDeviceName(bottle.bleName)
                .build()
        }

        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setReportDelay(reportDelayMs)
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            settingsBuilder.setScanType(ScanSettings.SCAN_TYPE_PASSIVE)
        }
        val settings = settingsBuilder.build()

        val pendingIntent = buildPendingIntent()
        runCatching { scanner.stopScan(pendingIntent) }

        val rc = runCatching {
            scanner.startScan(filters, settings, pendingIntent)
        }.getOrElse { err ->
            Log.w(TAG, "Failed to start PendingIntent background scan: ${err.message}")
            -1
        }

        if (rc == 0) {
            _isRegistered.value = true
            registeredConfig = desiredConfig
            Log.i(
                TAG,
                "Registered hardware-offloaded passive BLE scan for $targetNames (batchDelayMs=$reportDelayMs)"
            )
        } else {
            _isRegistered.value = false
            registeredConfig = null
            Log.w(TAG, "PendingIntent startScan returned error code=$rc")
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun stop() = registrationMutex.withLock {
        stopLocked()
    }

    @SuppressLint("MissingPermission")
    private fun stopLocked() {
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
        registeredConfig = null
        Log.d(TAG, "Stopped PendingIntent background BLE scan")
    }

    companion object {
        private const val TAG = "BackgroundBleScanMgr"
        private const val REQUEST_CODE = 4201
        private const val MIN_HARDWARE_BATCH_DELAY_MIN = 5
        private const val MAX_HARDWARE_BATCH_DELAY_MIN = 15

        /**
         * Uses half the sync interval capped at 15 minutes for hardware SRAM batching so Android
         * Doze alarm deferral and phase mismatch after foreground syncs don't stretch a 60m
         * cooldown into 90–120 minutes, while keeping AP wakeups ultra-cheap.
         */
        internal fun computeBatchDelayMs(intervalMinutes: Int): Long =
            (intervalMinutes / 2).coerceIn(MIN_HARDWARE_BATCH_DELAY_MIN, MAX_HARDWARE_BATCH_DELAY_MIN) * 60_000L
    }
}
