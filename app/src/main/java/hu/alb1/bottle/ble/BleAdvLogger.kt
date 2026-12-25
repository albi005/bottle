package hu.alb1.bottle.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.util.Locale

enum class AdvLogScanMode(
    val label: String,
    val androidScanMode: Int,
) {
    LOW_LATENCY("Low Latency", ScanSettings.SCAN_MODE_LOW_LATENCY),
    BALANCED("Balanced", ScanSettings.SCAN_MODE_BALANCED),
}

enum class AdvLogScanType(
    val label: String,
    val isPassive: Boolean,
) {
    PASSIVE("Passive", true),
    ACTIVE("Active", false),
}

data class AdvLogPacket(
    val seq: Long,
    val epochMs: Long,
    val timestampNanos: Long,
    val deltaMs: Long?,
    val bleName: String,
    val macAddress: String,
    val rssi: Int,
    val txPower: Int,
    val isConnectable: Boolean,
    val dataStatus: Int,
    val primaryPhy: Int,
    val rawHex: String,
    val differsFromBaseline: Boolean,
)

data class AdvLoggerState(
    val isRunning: Boolean = false,
    val targetBottleName: String? = null,
    val scanMode: AdvLogScanMode = AdvLogScanMode.LOW_LATENCY,
    val scanType: AdvLogScanType = AdvLogScanType.PASSIVE,
    val packetCount: Long = 0L,
    val uniquePayloadCount: Int = 0,
    val uniqueMacCount: Int = 0,
    val baselinePayloadHex: String? = null,
    val lastPacketEpochMs: Long? = null,
    val lastDeltaMs: Long? = null,
    val lastRssi: Int? = null,
    val lastMac: String? = null,
    val fileSizeBytes: Long = 0L,
    val lastError: String? = null,
    val recentPackets: List<AdvLogPacket> = emptyList(),
)

/**
 * Continuous BLE advertisement sniffer for correlating LARQ cap advertisements with sip/ToF data.
 *
 * Records every received advertisement packet (with controller-level `timestampNanos`, wall-clock
 * `epochMs`, exact trimmed `ADV_IND + SCAN_RSP` hex payload, RPA MAC, and RSSI) asynchronously to
 * `files/ble_adv_log.csv` and cycles the underlying Android scan every 25 minutes to avoid
 * Android's 30-minute continuous-scan throttling.
 */
class BleAdvLogger(
    private val appContext: Context,
    private val appScope: CoroutineScope,
    private val bluetoothManager: BluetoothManager?,
) {
    val logFile: File = File(appContext.filesDir, LOG_FILE_NAME)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val lifecycleMutex = Mutex()
    private var scanLoopJob: Job? = null
    private var writerJob: Job? = null
    private var packetChannel: Channel<AdvLogPacket>? = null
    private var activeCallback: ScanCallback? = null

    private var seqCounter: Long = 0L
    private var lastTimestampNanos: Long? = null
    private val baselineByScanType = mutableMapOf<AdvLogScanType, String>()
    private val seenPayloads = LinkedHashSet<String>()
    private val seenMacs = LinkedHashSet<String>()

    private val _state = MutableStateFlow(loadInitialFileStats())
    val state: StateFlow<AdvLoggerState> = _state.asStateFlow()

    private fun loadInitialFileStats(): AdvLoggerState {
        if (!logFile.exists()) return AdvLoggerState()
        val lines = runCatching {
            logFile.useLines { seq -> (seq.count() - 1).coerceAtLeast(0).toLong() }
        }.getOrDefault(0L)
        return AdvLoggerState(
            packetCount = lines,
            fileSizeBytes = logFile.length(),
        )
    }

    fun setScanMode(mode: AdvLogScanMode) {
        val prev = _state.value
        if (prev.scanMode == mode) return
        _state.update { it.copy(scanMode = mode) }
        if (prev.isRunning) {
            appScope.launch {
                start(prev.targetBottleName, mode, prev.scanType)
            }
        }
    }

    fun setScanType(scanType: AdvLogScanType) {
        val prev = _state.value
        if (prev.scanType == scanType) return
        _state.update {
            it.copy(
                scanType = scanType,
                baselinePayloadHex = baselineByScanType[scanType],
            )
        }
        if (prev.isRunning) {
            appScope.launch {
                start(prev.targetBottleName, prev.scanMode, scanType)
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun start(
        targetBottleName: String?,
        mode: AdvLogScanMode = _state.value.scanMode,
        scanType: AdvLogScanType = _state.value.scanType,
    ) = lifecycleMutex.withLock {
        stopLocked()

        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.BLUETOOTH_SCAN,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            _state.update { it.copy(isRunning = false, lastError = "Missing BLUETOOTH_SCAN permission") }
            return@withLock
        }

        val adapter = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled || adapter.bluetoothLeScanner == null) {
            _state.update { it.copy(isRunning = false, lastError = "Bluetooth is turned off") }
            return@withLock
        }

        // Preserve existing count/file on resume, reset delta baseline so there is no bogus gap.
        val existingCount = withContext(ioDispatcher) {
            if (logFile.exists()) {
                runCatching { logFile.useLines { seq -> (seq.count() - 1).coerceAtLeast(0).toLong() } }
                    .getOrDefault(0L)
            } else {
                0L
            }
        }
        seqCounter = existingCount
        lastTimestampNanos = null

        val channel = Channel<AdvLogPacket>(capacity = 256)
        packetChannel = channel

        writerJob = appScope.launch(ioDispatcher) {
            runWriterLoop(channel)
        }

        _state.update {
            it.copy(
                isRunning = true,
                targetBottleName = targetBottleName,
                scanMode = mode,
                scanType = scanType,
                baselinePayloadHex = baselineByScanType[scanType],
                packetCount = existingCount,
                fileSizeBytes = if (logFile.exists()) logFile.length() else 0L,
                lastError = null,
            )
        }

        scanLoopJob = appScope.launch(Dispatchers.Default) {
            try {
                while (isActive) {
                    val started = startNativeScan(targetBottleName, mode, scanType, channel)
                    if (!started) {
                        delay(5_000L)
                        continue
                    }
                    delay(SCAN_CYCLE_MS)
                    stopNativeScan()
                    // Brief pause so the BT stack settles cleanly before the next 25m cycle.
                    delay(250L)
                }
            } finally {
                stopNativeScan()
            }
        }
        Log.i(TAG, "Started BLE advertisement logger target=${targetBottleName ?: "any"} mode=$mode type=$scanType")
    }

    suspend fun stop() = lifecycleMutex.withLock {
        stopLocked()
    }

    @SuppressLint("MissingPermission")
    private suspend fun stopLocked() {
        scanLoopJob?.cancel()
        scanLoopJob?.join()
        scanLoopJob = null

        stopNativeScan()

        packetChannel?.close()
        writerJob?.join()
        writerJob = null
        packetChannel = null

        _state.update {
            it.copy(
                isRunning = false,
                fileSizeBytes = if (logFile.exists()) logFile.length() else 0L,
            )
        }
    }

    suspend fun clearLog() = lifecycleMutex.withLock {
        val wasRunning = _state.value.isRunning
        val target = _state.value.targetBottleName
        val mode = _state.value.scanMode
        val scanType = _state.value.scanType
        if (wasRunning) {
            stopLocked()
        }
        withContext(ioDispatcher) {
            runCatching { logFile.delete() }
        }
        seqCounter = 0L
        lastTimestampNanos = null
        baselineByScanType.clear()
        seenPayloads.clear()
        seenMacs.clear()
        _state.value = AdvLoggerState(
            isRunning = false,
            targetBottleName = target,
            scanMode = mode,
            scanType = scanType,
        )
        if (wasRunning) {
            appScope.launch { start(target, mode, scanType) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startNativeScan(
        targetBottleName: String?,
        mode: AdvLogScanMode,
        scanType: AdvLogScanType,
        channel: Channel<AdvLogPacket>,
    ): Boolean {
        val adapter = bluetoothManager?.adapter
        val scanner = if (adapter != null && adapter.isEnabled) adapter.bluetoothLeScanner else null
        if (scanner == null) {
            _state.update { it.copy(lastError = "Bluetooth unavailable") }
            return false
        }

        val filterBuilder = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleIdentifiers.DEVICE_INFORMATION_SERVICE))
        if (!targetBottleName.isNullOrBlank()) {
            filterBuilder.setDeviceName(targetBottleName)
        }
        val filters = listOf(filterBuilder.build())

        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(mode.androidScanMode)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setReportDelay(0L)
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            settingsBuilder.setScanType(
                if (scanType.isPassive) ScanSettings.SCAN_TYPE_PASSIVE else ScanSettings.SCAN_TYPE_ACTIVE
            )
        }
        val settings = settingsBuilder.build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (result != null) handleResult(result, targetBottleName, scanType, channel)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                results?.forEach { handleResult(it, targetBottleName, scanType, channel) }
            }

            override fun onScanFailed(errorCode: Int) {
                val failure = ScanFailure.fromErrorCode(errorCode)
                Log.w(TAG, "Ad logger scan failed: $failure ($errorCode)")
                _state.update { it.copy(lastError = "Scan failed: $failure") }
            }
        }

        return try {
            scanner.startScan(filters, settings, callback)
            activeCallback = callback
            _state.update { it.copy(lastError = null) }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start ad logger scan: ${t.message}")
            _state.update { it.copy(lastError = t.message ?: "Scan error") }
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopNativeScan() {
        val cb = activeCallback ?: return
        activeCallback = null
        val adapter = bluetoothManager?.adapter
        if (adapter != null && adapter.isEnabled) {
            runCatching { adapter.bluetoothLeScanner?.stopScan(cb) }
        }
    }

    private fun handleResult(
        result: ScanResult,
        targetBottleName: String?,
        scanType: AdvLogScanType,
        channel: Channel<AdvLogPacket>,
    ) {
        val device = result.device ?: return
        val name = result.scanRecord?.deviceName ?: runCatching {
            @Suppress("MissingPermission")
            device.name
        }.getOrNull()
        if (!LarqDeviceIdentity.isLarqName(name)) return
        val bleName = name!!
        if (targetBottleName != null && bleName != targetBottleName) return

        val nowMs = System.currentTimeMillis()
        val tsNanos = result.timestampNanos
        val prevNanos = lastTimestampNanos
        val deltaMs = if (prevNanos != null && tsNanos >= prevNanos) {
            (tsNanos - prevNanos) / 1_000_000L
        } else {
            null
        }
        lastTimestampNanos = tsNanos

        val rawBytes = result.scanRecord?.bytes?.let(::trimBleAdvBytes) ?: ByteArray(0)
        val rawHex = rawBytes.toHexLower()

        val baseline = if (rawHex.isNotEmpty()) {
            baselineByScanType.getOrPut(scanType) { rawHex }
        } else {
            baselineByScanType[scanType]
        }
        val differs = baseline != null && rawHex.isNotEmpty() && rawHex != baseline
        if (rawHex.isNotEmpty()) {
            seenPayloads.add(rawHex)
        }
        seenMacs.add(device.address)

        seqCounter += 1L
        val packet = AdvLogPacket(
            seq = seqCounter,
            epochMs = nowMs,
            timestampNanos = tsNanos,
            deltaMs = deltaMs,
            bleName = bleName,
            macAddress = device.address,
            rssi = result.rssi,
            txPower = result.txPower,
            isConnectable = result.isConnectable,
            dataStatus = result.dataStatus,
            primaryPhy = result.primaryPhy,
            rawHex = rawHex,
            differsFromBaseline = differs,
        )

        channel.trySend(packet)

        _state.update { prev ->
            val updatedRecent = buildList(minOf(prev.recentPackets.size + 1, MAX_RECENT_IN_MEMORY)) {
                add(packet)
                val keep = prev.recentPackets
                val limit = minOf(keep.size, MAX_RECENT_IN_MEMORY - 1)
                for (i in 0 until limit) add(keep[i])
            }
            prev.copy(
                packetCount = seqCounter,
                uniquePayloadCount = seenPayloads.size,
                uniqueMacCount = seenMacs.size,
                baselinePayloadHex = baseline,
                lastPacketEpochMs = nowMs,
                lastDeltaMs = deltaMs,
                lastRssi = result.rssi,
                lastMac = device.address,
                recentPackets = updatedRecent,
            )
        }
    }

    private suspend fun runWriterLoop(channel: Channel<AdvLogPacket>) {
        try {
            val needsHeader = !logFile.exists() || logFile.length() == 0L
            BufferedWriter(FileWriter(logFile, true)).use { writer ->
                if (needsHeader) {
                    writer.write(CSV_HEADER)
                    writer.newLine()
                    writer.flush()
                }
                var pendingSinceFlush = 0
                var lastFlushMs = System.currentTimeMillis()
                for (pkt in channel) {
                    writer.write(formatCsvRow(pkt))
                    writer.newLine()
                    pendingSinceFlush++
                    val now = System.currentTimeMillis()
                    if (pendingSinceFlush >= 10 || now - lastFlushMs >= 2_000L) {
                        writer.flush()
                        pendingSinceFlush = 0
                        lastFlushMs = now
                        val size = logFile.length()
                        _state.update { it.copy(fileSizeBytes = size) }
                    }
                }
                writer.flush()
            }
            _state.update { it.copy(fileSizeBytes = if (logFile.exists()) logFile.length() else 0L) }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed writing BLE advertisement CSV log", t)
            _state.update { it.copy(lastError = "Write error: ${t.message}") }
        }
    }

    companion object {
        private const val TAG = "BleAdvLogger"
        const val LOG_FILE_NAME = "ble_adv_log.csv"
        private const val MAX_RECENT_IN_MEMORY = 100
        private const val SCAN_CYCLE_MS = 25 * 60_000L

        const val CSV_HEADER =
            "epoch_ms,timestamp_nanos,dt_ms,ble_name,mac_address,rssi,tx_power,is_connectable,data_status,primary_phy,raw_hex"

        /**
         * Walks the BLE AD-structure TLV chain (`[length][type][data...]`) to strip Android's
         * trailing zero padding from `ScanRecord.getBytes()` (which is typically fixed at 62 bytes),
         * preserving both legacy `ADV_IND` (up to 31B) and `SCAN_RSP` (following it).
         */
        internal fun trimBleAdvBytes(bytes: ByteArray): ByteArray {
            var pos = 0
            while (pos < bytes.size) {
                val len = bytes[pos].toInt() and 0xFF
                if (len == 0) {
                    // Android concatenates ADV_IND + SCAN_RSP; occasionally there is zero padding
                    // at the end of the 31-byte ADV_IND block before SCAN_RSP starts at offset 31.
                    if (pos < 31 && bytes.size > 31 && (bytes[31].toInt() and 0xFF) != 0) {
                        pos = 31
                        continue
                    }
                    break
                }
                val next = pos + 1 + len
                if (next > bytes.size) {
                    return bytes.copyOf(bytes.size)
                }
                pos = next
            }
            return bytes.copyOf(pos)
        }

        internal fun formatCsvRow(pkt: AdvLogPacket): String = buildString(140) {
            append(pkt.epochMs).append(',')
            append(pkt.timestampNanos).append(',')
            append(pkt.deltaMs?.toString() ?: "").append(',')
            append(pkt.bleName).append(',')
            append(pkt.macAddress).append(',')
            append(pkt.rssi).append(',')
            append(pkt.txPower).append(',')
            append(if (pkt.isConnectable) 1 else 0).append(',')
            append(pkt.dataStatus).append(',')
            append(pkt.primaryPhy).append(',')
            append(pkt.rawHex)
        }

        private fun ByteArray.toHexLower(): String {
            if (isEmpty()) return ""
            val sb = StringBuilder(size * 2)
            for (b in this) {
                sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }
    }
}
