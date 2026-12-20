package hu.alb1.bottle.ble

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattConnectionSettings
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresPermission
import com.squareup.wire.AnyMessage
import com.squareup.wire.Message
import com.squareup.wire.ProtoAdapter
import hu.alb1.bottle.proto.CapAccelerometerState
import hu.alb1.bottle.proto.CapActivationLog
import hu.alb1.bottle.proto.CapAdcLog
import hu.alb1.bottle.proto.CapAmbientLightSensorState
import hu.alb1.bottle.proto.CapBleRequest
import hu.alb1.bottle.proto.CapBleResponse
import hu.alb1.bottle.proto.CapBottleSensorState
import hu.alb1.bottle.proto.CapDoNotDisturbSettings
import hu.alb1.bottle.proto.CapEnumLogQuerySearchAlgo
import hu.alb1.bottle.proto.CapEnumResponseCode
import hu.alb1.bottle.proto.CapEnumUvActivationMode
import hu.alb1.bottle.proto.CapFaultLog
import hu.alb1.bottle.proto.CapHallEffectSensorState
import hu.alb1.bottle.proto.CapHydroReminderSettings
import hu.alb1.bottle.proto.CapLogQuery
import hu.alb1.bottle.proto.CapPowerSavingMode
import hu.alb1.bottle.proto.CapSipSensorState
import hu.alb1.bottle.proto.CapStateLog
import hu.alb1.bottle.proto.CapTimeSettings
import hu.alb1.bottle.proto.CapTofLog
import hu.alb1.bottle.proto.CapTofSettings
import hu.alb1.bottle.proto.CapTofState
import hu.alb1.bottle.proto.RequestGetActivationCapAdcLog
import hu.alb1.bottle.proto.RequestGetCapAccelerometerState
import hu.alb1.bottle.proto.RequestGetCapActivationLog
import hu.alb1.bottle.proto.RequestGetCapAmbientLightSensorState
import hu.alb1.bottle.proto.RequestGetCapBottleSensorState
import hu.alb1.bottle.proto.RequestGetCapDoNotDisturbSettings
import hu.alb1.bottle.proto.RequestGetCapFaultLog
import hu.alb1.bottle.proto.RequestGetCapHallEffectSensorState
import hu.alb1.bottle.proto.RequestGetCapHydroReminderSettings
import hu.alb1.bottle.proto.RequestGetCapSipSensorState
import hu.alb1.bottle.proto.RequestGetCapStateLog
import hu.alb1.bottle.proto.RequestGetCapTimeSettings
import hu.alb1.bottle.proto.RequestGetCapTofLog
import hu.alb1.bottle.proto.RequestGetCapTofSettings
import hu.alb1.bottle.proto.RequestGetCapTofState
import hu.alb1.bottle.proto.RequestGetCapUiState
import hu.alb1.bottle.proto.RequestGetChargingCapAdcLog
import hu.alb1.bottle.proto.RequestSetCapDoNotDisturbSettings
import hu.alb1.bottle.proto.RequestSetCapHydroReminderSettings
import hu.alb1.bottle.proto.RequestSetCapPowerSavingMode
import hu.alb1.bottle.proto.RequestSetCapTimeSettings
import hu.alb1.bottle.proto.RequestSetCapUvActivate
import hu.alb1.bottle.proto.ResponseGetActivationCapAdcLog
import hu.alb1.bottle.proto.ResponseGetCapAccelerometerState
import hu.alb1.bottle.proto.ResponseGetCapActivationLog
import hu.alb1.bottle.proto.ResponseGetCapAmbientLightSensorState
import hu.alb1.bottle.proto.ResponseGetCapBottleSensorState
import hu.alb1.bottle.proto.ResponseGetCapDoNotDisturbSettings
import hu.alb1.bottle.proto.ResponseGetCapFaultLog
import hu.alb1.bottle.proto.ResponseGetCapHallEffectSensorState
import hu.alb1.bottle.proto.ResponseGetCapHydroReminderSettings
import hu.alb1.bottle.proto.ResponseGetCapSipSensorState
import hu.alb1.bottle.proto.ResponseGetCapStateLog
import hu.alb1.bottle.proto.ResponseGetCapTimeSettings
import hu.alb1.bottle.proto.ResponseGetCapTofLog
import hu.alb1.bottle.proto.ResponseGetCapTofSettings
import hu.alb1.bottle.proto.ResponseGetCapTofState
import hu.alb1.bottle.proto.ResponseGetCapUiState
import hu.alb1.bottle.proto.ResponseGetChargingCapAdcLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class GattConnectionState {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
}

data class CapSettingsSnapshot(
    val uiState: ResponseGetCapUiState? = null,
    val tofSettings: CapTofSettings? = null,
    val hydroReminder: CapHydroReminderSettings? = null,
    val doNotDisturb: CapDoNotDisturbSettings? = null,
    val capTimeMs: Long? = null,
    val phoneTimeMsAtRead: Long = System.currentTimeMillis(),
)

data class CapSensorSnapshot(
    val tofState: CapTofState? = null,
    val hall: CapHallEffectSensorState? = null,
    val bottleSensor: CapBottleSensorState? = null,
    val sipSensor: CapSipSensorState? = null,
    val ambientLight: CapAmbientLightSensorState? = null,
    val accelerometer: CapAccelerometerState? = null,
    val capturedAtEpochMs: Long = System.currentTimeMillis(),
)

/**
 * Fully async, leak-proof BLE GATT client for LARQ caps.
 *
 * Design guarantees:
 * - Always closes native [BluetoothGatt] handles via [close] (use with `.use { ... }`).
 * - Monitors disconnects continuously and immediately fails any pending GATT or RPC operation.
 * - Serializes GATT operations with a [Mutex] to obey Android's one-op-at-a-time GATT contract.
 * - Matches protobuf responses by `requestId` and checks `CapEnumResponseCode.RESPONSE_CODE_SUCCESS`.
 */
class BottleGattClient private constructor(
    private val gatt: BluetoothGatt,
    private val callback: InternalCallback,
) : AutoCloseable {

    private val closed = AtomicBoolean(false)
    private val gattOpMutex = Mutex()
    private val rpcMutex = Mutex()
    private val requestIdCounter = AtomicInteger(1)

    val connectionState: StateFlow<GattConnectionState> = callback.connectionState.asStateFlow()
    private val _currentActivity = MutableStateFlow<String?>(null)
    val currentActivity: StateFlow<String?> = _currentActivity.asStateFlow()
    @Volatile
    var negotiatedMtu: Int = 23
        private set
    val deviceAddress: String get() = gatt.device.address
    val isConnected: Boolean
        get() = !closed.get() && callback.connectionState.value == GattConnectionState.CONNECTED

    suspend fun awaitDisconnect(): GattStatus = callback.disconnectEvent.await()

    private lateinit var rxChar: BluetoothGattCharacteristic
    private lateinit var txChar: BluetoothGattCharacteristic

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    fun requestConnectionPriority(priority: Int): Boolean {
        if (!isConnected) return false
        return runCatching { gatt.requestConnectionPriority(priority) }.getOrDefault(false)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun initialize() {
        // Use high-priority connection interval (11.25-15ms vs 48.75ms default) for fast RPC bursts.
        runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }

        // Negotiate MTU > 182 bytes so multi-entry CapBleResponse protobufs fit in a single packet.
        _currentActivity.value = "MTU…"
        runCatching { requestMtu(TARGET_MTU) }
            .onSuccess { negotiatedMtu = it }
            .onFailure { Log.w(TAG, "MTU request skipped/failed: ${it.message}") }

        _currentActivity.value = "Services…"
        discoverServices()

        val nus = gatt.getService(BleIdentifiers.NORDIC_UART_SERVICE)
            ?: throw BleException.ProtocolError("Nordic UART Service not found on device")
        rxChar = nus.getCharacteristic(BleIdentifiers.UART_RX_CHAR)
            ?: throw BleException.ProtocolError("NUS RX characteristic not found")
        txChar = nus.getCharacteristic(BleIdentifiers.UART_TX_CHAR)
            ?: throw BleException.ProtocolError("NUS TX characteristic not found")

        _currentActivity.value = "CCCD…"
        enableNotifications(txChar)
        _currentActivity.value = null
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun requestMtu(mtu: Int): Int = gattOpMutex.withLock {
        ensureConnected()
        val deferred = CompletableDeferred<Int>()
        callback.pendingMtu.set(deferred)
        try {
            if (!gatt.requestMtu(mtu)) {
                throw BleException.OperationFailed("requestMtu", GattStatus(BluetoothGatt.GATT_FAILURE))
            }
            awaitWithTimeout("requestMtu", GATT_OP_TIMEOUT) { deferred.await() }
        } finally {
            callback.pendingMtu.compareAndSet(deferred, null)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun discoverServices() = gattOpMutex.withLock {
        ensureConnected()
        val deferred = CompletableDeferred<Unit>()
        callback.pendingServices.set(deferred)
        try {
            if (!gatt.discoverServices()) {
                throw BleException.OperationFailed("discoverServices", GattStatus(BluetoothGatt.GATT_FAILURE))
            }
            awaitWithTimeout("discoverServices", GATT_OP_TIMEOUT) { deferred.await() }
        } finally {
            callback.pendingServices.compareAndSet(deferred, null)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun enableNotifications(characteristic: BluetoothGattCharacteristic) =
        gattOpMutex.withLock {
            ensureConnected()
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                throw BleException.OperationFailed(
                    "setCharacteristicNotification",
                    GattStatus(BluetoothGatt.GATT_FAILURE)
                )
            }
            val cccd = characteristic.getDescriptor(BleIdentifiers.CCCD)
                ?: throw BleException.ProtocolError("CCCD descriptor missing on TX characteristic")

            val deferred = CompletableDeferred<Unit>()
            callback.pendingDescriptorWrite.set(deferred)
            try {
                val rc = gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (rc != BluetoothStatusCodes.SUCCESS) {
                    throw BleException.OperationFailed("writeDescriptor(CCCD)", GattStatus(rc))
                }
                awaitWithTimeout("writeDescriptor(CCCD)", GATT_OP_TIMEOUT) { deferred.await() }
            } finally {
                callback.pendingDescriptorWrite.compareAndSet(deferred, null)
            }
        }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readCharacteristic(serviceUuid: UUID, charUuid: UUID): ByteArray? =
        gattOpMutex.withLock {
            ensureConnected()
            val characteristic = gatt.getService(serviceUuid)?.getCharacteristic(charUuid)
                ?: return@withLock null
            val deferred = CompletableDeferred<ByteArray>()
            callback.pendingRead.set(deferred)
            try {
                if (!gatt.readCharacteristic(characteristic)) {
                    throw BleException.OperationFailed("readCharacteristic($charUuid)", GattStatus(BluetoothGatt.GATT_FAILURE))
                }
                awaitWithTimeout("readCharacteristic($charUuid)", GATT_OP_TIMEOUT) { deferred.await() }
            } finally {
                callback.pendingRead.compareAndSet(deferred, null)
            }
        }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readBatteryPercent(): Int? = withActivity("Read Batt") {
        runCatching {
            readCharacteristic(BleIdentifiers.BATTERY_SERVICE, BleIdentifiers.BATTERY_LEVEL_CHAR)
                ?.firstOrNull()
                ?.toInt()
                ?.and(0xFF)
        }.onFailure {
            Log.w(TAG, "Failed to read battery level: ${it.message}")
        }.getOrNull()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readFirmwareRevision(): String? = withActivity("Read FW") {
        runCatching {
            readCharacteristic(BleIdentifiers.DEVICE_INFORMATION_SERVICE, BleIdentifiers.FIRMWARE_REVISION_CHAR)
                ?.toString(Charsets.UTF_8)
                ?.trim('\u0000', ' ', '\r', '\n')
                ?.takeIf { it.isNotEmpty() }
        }.onFailure {
            Log.w(TAG, "Failed to read firmware revision: ${it.message}")
        }.getOrNull()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readSerialNumber(): String? = withActivity("Read SN") {
        runCatching {
            readCharacteristic(BleIdentifiers.DEVICE_INFORMATION_SERVICE, BleIdentifiers.SERIAL_NUMBER_CHAR)
                ?.toString(Charsets.UTF_8)
                ?.trim('\u0000', ' ', '\r', '\n')
                ?.takeIf { it.isNotEmpty() }
        }.onFailure {
            Log.w(TAG, "Failed to read serial number: ${it.message}")
        }.getOrNull()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun <Req : Message<Req, *>, Resp : Message<Resp, *>> rpc(
        request: Req,
        responseAdapter: ProtoAdapter<Resp>,
        timeout: Duration = RPC_TIMEOUT,
    ): Resp = rpcOrNull(request, responseAdapter, timeout)
        ?: throw BleException.ProtocolError("Cap returned empty body for ${responseAdapter.typeUrl}")

    /**
     * Executes a SET/action command over NUS that returns `RESPONSE_CODE_SUCCESS` with no body.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun <Req : Message<Req, *>> rpcCommand(
        request: Req,
        timeout: Duration = RPC_TIMEOUT,
    ) = rpcMutex.withLock {
        val response = sendRawRpcLocked(request, timeout)
        if (response.code != CapEnumResponseCode.RESPONSE_CODE_SUCCESS) {
            throw BleException.ProtocolError("Cap returned ${response.code} for ${request.javaClass.simpleName}")
        }
    }

    /**
     * Executes a protobuf RPC over NUS. Returns `null` if the cap replies with
     * `RESPONSE_CODE_SUCCESS` and an omitted/empty `body` (e.g., log query with 0 new items).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun <Req : Message<Req, *>, Resp : Message<Resp, *>> rpcOrNull(
        request: Req,
        responseAdapter: ProtoAdapter<Resp>,
        timeout: Duration = RPC_TIMEOUT,
    ): Resp? = rpcMutex.withLock {
        val response = sendRawRpcLocked(request, timeout)
        if (response.code != CapEnumResponseCode.RESPONSE_CODE_SUCCESS) {
            throw BleException.ProtocolError(
                "Cap returned ${response.code} for requestId=${response.requestId}"
            )
        }
        val body = response.body ?: return@withLock null
        try {
            body.unpack(responseAdapter)
        } catch (t: Throwable) {
            throw BleException.ProtocolError("Failed to unpack ${responseAdapter.typeUrl}", t)
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun <Req : Message<Req, *>> sendRawRpcLocked(
        request: Req,
        timeout: Duration,
    ): CapBleResponse = withActivity(shortRpcLabel(request.javaClass.simpleName)) {
        ensureConnected()
        val requestId = requestIdCounter.getAndIncrement()
        val payload = CapBleRequest(
            requestId = requestId,
            body = AnyMessage.pack(request),
        ).encode()

        val responseDeferred = CompletableDeferred<CapBleResponse>()
        supervisorScope {
            // UNDISPATCHED guarantees txNotifications is subscribed before writeRx() transmits.
            val collectorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    callback.txNotifications.first { bytes ->
                        val parsed = runCatching { CapBleResponse.ADAPTER.decode(bytes) }
                            .onFailure { Log.w(TAG, "Ignoring undecodable NUS packet: ${it.message}") }
                            .getOrNull()
                        if (parsed != null && parsed.requestId == requestId) {
                            responseDeferred.complete(parsed)
                            true
                        } else {
                            false
                        }
                    }
                } catch (t: Throwable) {
                    responseDeferred.completeExceptionally(t)
                }
            }

            val disconnectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                callback.disconnectEvent.await()
                responseDeferred.completeExceptionally(
                    BleException.Disconnected(callback.lastDisconnectStatus)
                )
            }

            try {
                writeRx(payload)
                awaitWithTimeout("RPC(id=$requestId)", timeout) {
                    responseDeferred.await()
                }
            } finally {
                collectorJob.cancel()
                disconnectJob.cancel()
            }
        }
    }

    private suspend inline fun <T> withActivity(label: String, block: () -> T): T {
        val previous = _currentActivity.value
        _currentActivity.value = label
        return try {
            block()
        } finally {
            _currentActivity.value = previous
        }
    }

    private fun shortRpcLabel(simpleName: String): String = when (simpleName) {
        "RequestGetCapTofLog" -> "RX ToF"
        "RequestGetCapStateLog" -> "RX State"
        "RequestGetCapActivationLog" -> "RX UV Log"
        "RequestGetCapFaultLog" -> "RX Faults"
        "RequestGetActivationCapAdcLog" -> "RX ADC UV"
        "RequestGetChargingCapAdcLog" -> "RX ADC Chg"
        "RequestGetCapTofState" -> "Measure ToF"
        "RequestGetCapTofSettings" -> "RX ToF Cfg"
        "RequestGetCapUiState" -> "RX State"
        "RequestSetCapUvActivate" -> "TX UV"
        "RequestSetCapPowerSavingMode" -> "TX Power"
        "RequestGetCapTimeSettings" -> "RX Clock"
        "RequestSetCapTimeSettings" -> "TX Clock"
        "RequestGetCapHydroReminderSettings" -> "RX Remind"
        "RequestSetCapHydroReminderSettings" -> "TX Remind"
        "RequestGetCapDoNotDisturbSettings" -> "RX DND"
        "RequestSetCapDoNotDisturbSettings" -> "TX DND"
        "RequestGetCapHallEffectSensorState" -> "RX Hall"
        "RequestGetCapBottleSensorState" -> "RX Bottle"
        "RequestGetCapSipSensorState" -> "RX Sip"
        "RequestGetCapAmbientLightSensorState" -> "RX ALS"
        "RequestGetCapAccelerometerState" -> "RX Accel"
        else -> simpleName.removePrefix("Request").take(12)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun writeRx(payload: ByteArray) = gattOpMutex.withLock {
        ensureConnected()
        val writeType = if (
            (rxChar.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        ) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        val deferred = if (writeType == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
            CompletableDeferred<Unit>().also { callback.pendingWrite.set(it) }
        } else {
            null
        }

        try {
            val rc = gatt.writeCharacteristic(rxChar, payload, writeType)
            if (rc != BluetoothStatusCodes.SUCCESS) {
                throw BleException.OperationFailed("writeCharacteristic(RX)", GattStatus(rc))
            }
            if (deferred != null) {
                awaitWithTimeout("writeCharacteristic(RX)", GATT_OP_TIMEOUT) { deferred.await() }
            }
        } finally {
            if (deferred != null) {
                callback.pendingWrite.compareAndSet(deferred, null)
            }
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun getTofSettings(): CapTofSettings? = runCatching {
        rpc(RequestGetCapTofSettings(), ResponseGetCapTofSettings.ADAPTER).settings
    }.onFailure {
        Log.w(TAG, "getTofSettings failed: ${it.message}")
    }.getOrNull()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun getTofState(): CapTofState? = runCatching {
        rpc(RequestGetCapTofState(), ResponseGetCapTofState.ADAPTER).state
    }.onFailure {
        Log.w(TAG, "getTofState failed: ${it.message}")
    }.getOrNull()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun getUiState(): ResponseGetCapUiState? = runCatching {
        rpc(RequestGetCapUiState(), ResponseGetCapUiState.ADAPTER)
    }.onFailure {
        Log.w(TAG, "getUiState failed: ${it.message}")
    }.getOrNull()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun setUvActivation(mode: CapEnumUvActivationMode) {
        rpcCommand(RequestSetCapUvActivate(mode = mode))
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun setPowerSavingMode(mode: CapPowerSavingMode) {
        rpcCommand(RequestSetCapPowerSavingMode(mode = mode))
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun getCapTimeMs(): Long? = runCatching {
        rpc(RequestGetCapTimeSettings(), ResponseGetCapTimeSettings.ADAPTER).settings?.timeInMillisec
    }.onFailure {
        Log.w(TAG, "getCapTimeMs failed: ${it.message}")
    }.getOrNull()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun setCapTimeMs(epochMs: Long) {
        rpcCommand(RequestSetCapTimeSettings(settings = CapTimeSettings(timeInMillisec = epochMs)))
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun getHydroReminderSettings(): CapHydroReminderSettings? = runCatching {
        rpc(RequestGetCapHydroReminderSettings(), ResponseGetCapHydroReminderSettings.ADAPTER).settings
    }.onFailure {
        Log.w(TAG, "getHydroReminderSettings failed: ${it.message}")
    }.getOrNull()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun setHydroReminderSettings(settings: CapHydroReminderSettings) {
        rpcCommand(RequestSetCapHydroReminderSettings(settings = settings))
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun getDoNotDisturbSettings(): CapDoNotDisturbSettings? = runCatching {
        rpc(RequestGetCapDoNotDisturbSettings(), ResponseGetCapDoNotDisturbSettings.ADAPTER).settings
    }.onFailure {
        Log.w(TAG, "getDoNotDisturbSettings failed: ${it.message}")
    }.getOrNull()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun setDoNotDisturbSettings(settings: CapDoNotDisturbSettings) {
        rpcCommand(RequestSetCapDoNotDisturbSettings(settings = settings))
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readSettingsSnapshot(): CapSettingsSnapshot {
        val ui = getUiState()
        val tof = getTofSettings()
        val hydro = getHydroReminderSettings()
        val dnd = getDoNotDisturbSettings()
        val capTime = getCapTimeMs()
        return CapSettingsSnapshot(
            uiState = ui,
            tofSettings = tof,
            hydroReminder = hydro,
            doNotDisturb = dnd,
            capTimeMs = capTime,
            phoneTimeMsAtRead = System.currentTimeMillis(),
        )
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun readSensorSnapshot(includeTofMeasurement: Boolean = false): CapSensorSnapshot {
        val tof = if (includeTofMeasurement) getTofState() else null
        val hall = runCatching {
            rpc(RequestGetCapHallEffectSensorState(), ResponseGetCapHallEffectSensorState.ADAPTER).state
        }.getOrNull()
        val bottle = runCatching {
            rpc(RequestGetCapBottleSensorState(), ResponseGetCapBottleSensorState.ADAPTER).state
        }.getOrNull()
        val sip = runCatching {
            rpc(RequestGetCapSipSensorState(), ResponseGetCapSipSensorState.ADAPTER).state
        }.getOrNull()
        val als = runCatching {
            rpc(RequestGetCapAmbientLightSensorState(), ResponseGetCapAmbientLightSensorState.ADAPTER).state
        }.getOrNull()
        val accel = runCatching {
            rpc(RequestGetCapAccelerometerState(), ResponseGetCapAccelerometerState.ADAPTER).state
        }.getOrNull()
        return CapSensorSnapshot(
            tofState = tof,
            hall = hall,
            bottleSensor = bottle,
            sipSensor = sip,
            ambientLight = als,
            accelerometer = accel,
        )
    }

    /**
     * Generic cursor-based incremental log fetcher for all `CapLogQuery`-backed cap endpoints.
     * Guards against non-advancing firmware timestamps to prevent infinite loops.
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    private suspend fun <Req : Message<Req, *>, Resp : Message<Resp, *>, Item> fetchPaginatedLogs(
        label: String,
        fromTimestamp: Long,
        batchSize: Int,
        buildRequest: (CapLogQuery) -> Req,
        responseAdapter: ProtoAdapter<Resp>,
        extractItems: (Resp) -> List<Item>,
        extractTimestamp: (Item) -> Long,
        onBatch: suspend (List<Item>) -> Unit,
    ): Int {
        var cursor = fromTimestamp
        var totalFetched = 0

        while (true) {
            val response = rpcOrNull(
                request = buildRequest(
                    CapLogQuery(
                        fromTimestamp = cursor,
                        limit = batchSize,
                        algo = CapEnumLogQuerySearchAlgo.SEARCH_ALGO_TIMESTAMP,
                    )
                ),
                responseAdapter = responseAdapter,
            ) ?: break

            val items = extractItems(response)
            if (items.isEmpty()) break

            onBatch(items)
            totalFetched += items.size

            if (items.size < batchSize) break

            val nextCursor = items.maxOf(extractTimestamp)
            if (nextCursor <= cursor) {
                Log.w(TAG, "$label cursor did not advance ($nextCursor <= $cursor); stopping pagination")
                break
            }
            cursor = nextCursor
        }

        return totalFetched
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun fetchTofLogs(
        fromTimestamp: Long,
        batchSize: Int = DEFAULT_TOF_BATCH_SIZE,
        onBatch: suspend (List<CapTofLog>) -> Unit,
    ): Int = fetchPaginatedLogs(
        label = "TofLog",
        fromTimestamp = fromTimestamp,
        batchSize = batchSize,
        buildRequest = ::RequestGetCapTofLog,
        responseAdapter = ResponseGetCapTofLog.ADAPTER,
        extractItems = { it.items },
        extractTimestamp = { it.timestamp },
        onBatch = onBatch,
    )

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun fetchStateLogs(
        fromTimestamp: Long,
        batchSize: Int = DEFAULT_STATE_BATCH_SIZE,
        onBatch: suspend (List<CapStateLog>) -> Unit,
    ): Int = fetchPaginatedLogs(
        label = "StateLog",
        fromTimestamp = fromTimestamp,
        batchSize = batchSize,
        buildRequest = ::RequestGetCapStateLog,
        responseAdapter = ResponseGetCapStateLog.ADAPTER,
        extractItems = { it.items },
        extractTimestamp = { it.timestamp },
        onBatch = onBatch,
    )

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun fetchActivationLogs(
        fromTimestamp: Long,
        batchSize: Int = DEFAULT_ACTIVATION_BATCH_SIZE,
        onBatch: suspend (List<CapActivationLog>) -> Unit,
    ): Int = fetchPaginatedLogs(
        label = "ActivationLog",
        fromTimestamp = fromTimestamp,
        batchSize = batchSize,
        buildRequest = ::RequestGetCapActivationLog,
        responseAdapter = ResponseGetCapActivationLog.ADAPTER,
        extractItems = { it.items },
        extractTimestamp = { it.timestamp },
        onBatch = onBatch,
    )

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun fetchFaultLogs(
        fromTimestamp: Long,
        batchSize: Int = DEFAULT_FAULT_BATCH_SIZE,
        onBatch: suspend (List<CapFaultLog>) -> Unit,
    ): Int = fetchPaginatedLogs(
        label = "FaultLog",
        fromTimestamp = fromTimestamp,
        batchSize = batchSize,
        buildRequest = ::RequestGetCapFaultLog,
        responseAdapter = ResponseGetCapFaultLog.ADAPTER,
        extractItems = { it.items },
        extractTimestamp = { it.timestamp },
        onBatch = onBatch,
    )

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun fetchActivationAdcLogs(
        fromTimestamp: Long,
        batchSize: Int = DEFAULT_ADC_BATCH_SIZE,
        onBatch: suspend (List<CapAdcLog>) -> Unit,
    ): Int = fetchPaginatedLogs(
        label = "ActivationAdcLog",
        fromTimestamp = fromTimestamp,
        batchSize = batchSize,
        buildRequest = ::RequestGetActivationCapAdcLog,
        responseAdapter = ResponseGetActivationCapAdcLog.ADAPTER,
        extractItems = { it.items },
        extractTimestamp = { it.timestamp },
        onBatch = onBatch,
    )

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun fetchChargingAdcLogs(
        fromTimestamp: Long,
        batchSize: Int = DEFAULT_ADC_BATCH_SIZE,
        onBatch: suspend (List<CapAdcLog>) -> Unit,
    ): Int = fetchPaginatedLogs(
        label = "ChargingAdcLog",
        fromTimestamp = fromTimestamp,
        batchSize = batchSize,
        buildRequest = ::RequestGetChargingCapAdcLog,
        responseAdapter = ResponseGetChargingCapAdcLog.ADAPTER,
        extractItems = { it.items },
        extractTimestamp = { it.timestamp },
        onBatch = onBatch,
    )

    private fun ensureConnected() {
        if (closed.get() || callback.connectionState.value != GattConnectionState.CONNECTED) {
            throw BleException.Disconnected(callback.lastDisconnectStatus)
        }
    }

    private suspend fun <T> awaitWithTimeout(op: String, timeout: Duration, block: suspend () -> T): T =
        try {
            withTimeout(timeout) { block() }
        } catch (_: TimeoutCancellationException) {
            throw BleException.Timeout(op)
        }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        _currentActivity.value = null
        callback.failAllPending(BleException.Disconnected(GattStatus(BluetoothGatt.GATT_SUCCESS)))
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
        Log.d(TAG, "Closed BluetoothGatt for ${gatt.device.address}")
    }

    private class InternalCallback : BluetoothGattCallback() {
        val connectionState = MutableStateFlow(GattConnectionState.CONNECTING)
        val connectedDeferred = CompletableDeferred<BluetoothGatt>()
        val disconnectEvent = CompletableDeferred<GattStatus>()
        @Volatile
        var lastDisconnectStatus: GattStatus = GattStatus(BluetoothGatt.GATT_SUCCESS)

        val pendingMtu = AtomicReference<CompletableDeferred<Int>?>(null)
        val pendingServices = AtomicReference<CompletableDeferred<Unit>?>(null)
        val pendingRead = AtomicReference<CompletableDeferred<ByteArray>?>(null)
        val pendingWrite = AtomicReference<CompletableDeferred<Unit>?>(null)
        val pendingDescriptorWrite = AtomicReference<CompletableDeferred<Unit>?>(null)

        val txNotifications = MutableSharedFlow<ByteArray>(
            replay = 0,
            extraBufferCapacity = 32,
            onBufferOverflow = BufferOverflow.SUSPEND,
        )

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val gattStatus = GattStatus(status)
            Log.d(TAG, "onConnectionStateChange state=$newState status=$gattStatus")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (gattStatus.isSuccess) {
                        connectionState.value = GattConnectionState.CONNECTED
                        connectedDeferred.complete(gatt)
                    } else {
                        connectionState.value = GattConnectionState.DISCONNECTED
                        lastDisconnectStatus = gattStatus
                        val ex = BleException.ConnectionFailed(gattStatus)
                        connectedDeferred.completeExceptionally(ex)
                        disconnectEvent.complete(gattStatus)
                        failAllPending(ex)
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectionState.value = GattConnectionState.DISCONNECTED
                    lastDisconnectStatus = gattStatus
                    val ex = if (!connectedDeferred.isCompleted) {
                        BleException.ConnectionFailed(gattStatus)
                    } else {
                        BleException.Disconnected(gattStatus)
                    }
                    connectedDeferred.completeExceptionally(ex)
                    disconnectEvent.complete(gattStatus)
                    failAllPending(ex)
                }

                else -> {
                    Log.v(TAG, "Ignoring transitional connection state $newState")
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            val gattStatus = GattStatus(status)
            Log.d(TAG, "onMtuChanged mtu=$mtu status=$gattStatus")
            val pending = pendingMtu.getAndSet(null) ?: return
            if (gattStatus.isSuccess) {
                pending.complete(mtu)
            } else {
                pending.completeExceptionally(BleException.OperationFailed("requestMtu", gattStatus))
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val gattStatus = GattStatus(status)
            val pending = pendingServices.getAndSet(null) ?: return
            if (gattStatus.isSuccess) {
                pending.complete(Unit)
            } else {
                pending.completeExceptionally(BleException.OperationFailed("discoverServices", gattStatus))
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            val gattStatus = GattStatus(status)
            val pending = pendingRead.getAndSet(null) ?: return
            if (gattStatus.isSuccess) {
                pending.complete(value)
            } else {
                pending.completeExceptionally(BleException.OperationFailed("readCharacteristic", gattStatus))
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val gattStatus = GattStatus(status)
            val pending = pendingWrite.getAndSet(null) ?: return
            if (gattStatus.isSuccess) {
                pending.complete(Unit)
            } else {
                pending.completeExceptionally(BleException.OperationFailed("writeCharacteristic", gattStatus))
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            val gattStatus = GattStatus(status)
            val pending = pendingDescriptorWrite.getAndSet(null) ?: return
            if (gattStatus.isSuccess) {
                pending.complete(Unit)
            } else {
                pending.completeExceptionally(BleException.OperationFailed("writeDescriptor", gattStatus))
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == BleIdentifiers.UART_TX_CHAR) {
                // Copy bytes defensively in case Android reuses the buffer across callbacks.
                if (!txNotifications.tryEmit(value.copyOf())) {
                    Log.w(TAG, "Dropped NUS TX notification due to full buffer")
                }
            }
        }

        fun failAllPending(ex: Throwable) {
            pendingMtu.getAndSet(null)?.completeExceptionally(ex)
            pendingServices.getAndSet(null)?.completeExceptionally(ex)
            pendingRead.getAndSet(null)?.completeExceptionally(ex)
            pendingWrite.getAndSet(null)?.completeExceptionally(ex)
            pendingDescriptorWrite.getAndSet(null)?.completeExceptionally(ex)
        }
    }

    companion object {
        private const val TAG = "BottleGattClient"
        private const val TARGET_MTU = 247
        const val DEFAULT_TOF_BATCH_SIZE = 6
        const val DEFAULT_STATE_BATCH_SIZE = 4
        const val DEFAULT_ACTIVATION_BATCH_SIZE = 8
        const val DEFAULT_FAULT_BATCH_SIZE = 10
        const val DEFAULT_ADC_BATCH_SIZE = 4
        private val CONNECT_TIMEOUT = 15.seconds
        private val GATT_OP_TIMEOUT = 8.seconds
        private val RPC_TIMEOUT = 6.seconds

        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val gattCallbackExecutor = Dispatchers.IO.limitedParallelism(1).asExecutor()

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        suspend fun connect(
            context: Context,
            device: BluetoothDevice,
            timeout: Duration = CONNECT_TIMEOUT,
            maxAttempts: Int = 3,
        ): BottleGattClient {
            var lastError: Throwable? = null
            for (attempt in 1..maxAttempts) {
                if (attempt > 1) {
                    delay(350L * attempt)
                }
                try {
                    return connectOnce(context, device, timeout)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (be: BleException.ConnectionFailed) {
                    lastError = be
                    Log.w(TAG, "connectGatt attempt $attempt/$maxAttempts failed (${be.status}); retrying")
                } catch (te: BleException.Timeout) {
                    lastError = te
                    Log.w(TAG, "connectGatt attempt $attempt/$maxAttempts timed out; retrying")
                }
            }
            throw lastError ?: BleException.ConnectionFailed(GattStatus(BluetoothGatt.GATT_FAILURE))
        }

        @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
        private suspend fun connectOnce(
            context: Context,
            device: BluetoothDevice,
            timeout: Duration,
        ): BottleGattClient {
            val callback = InternalCallback()
            val gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
                device.connectGatt(
                    BluetoothGattConnectionSettings.Builder().build(),
                    gattCallbackExecutor,
                    callback,
                )
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(
                    context.applicationContext,
                    false,
                    callback,
                    BluetoothDevice.TRANSPORT_LE,
                )
            } ?: throw BleException.ConnectionFailed(GattStatus(BluetoothGatt.GATT_FAILURE))

            val client = BottleGattClient(gatt, callback)
            try {
                withTimeout(timeout) {
                    callback.connectedDeferred.await()
                }
                client.initialize()
                return client
            } catch (t: Throwable) {
                client.close()
                if (t is TimeoutCancellationException) {
                    throw BleException.Timeout("connectGatt")
                }
                throw t
            }
        }
    }
}
