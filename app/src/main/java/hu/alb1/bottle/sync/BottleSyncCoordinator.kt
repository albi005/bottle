package hu.alb1.bottle.sync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import hu.alb1.bottle.ble.BackgroundBleScanManager
import hu.alb1.bottle.ble.BleException
import hu.alb1.bottle.ble.BleScanner
import hu.alb1.bottle.ble.BottleGattClient
import hu.alb1.bottle.ble.CapSensorSnapshot
import hu.alb1.bottle.ble.CapSettingsSnapshot
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScanProfile
import hu.alb1.bottle.ble.ScannedBottle
import hu.alb1.bottle.data.BottleDao
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.DebugLogDao
import hu.alb1.bottle.data.DebugLogEntry
import hu.alb1.bottle.data.TofLogDao
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.domain.TofAlgorithm
import hu.alb1.bottle.health.HealthConnectSyncer
import hu.alb1.bottle.health.HealthSyncResult
import hu.alb1.bottle.proto.CapActivationLog
import hu.alb1.bottle.proto.CapAdcLog
import hu.alb1.bottle.proto.CapDoNotDisturbSettings
import hu.alb1.bottle.proto.CapEnumUvActivationMode
import hu.alb1.bottle.proto.CapFaultLog
import hu.alb1.bottle.proto.CapHydroReminderSettings
import hu.alb1.bottle.proto.CapPowerSavingMode
import hu.alb1.bottle.proto.CapStateLog
import hu.alb1.bottle.proto.CapTofState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface BottleSyncStage {
    data object Idle : BottleSyncStage
    data object Scanning : BottleSyncStage
    data object Connecting : BottleSyncStage
    data object ReadingInfo : BottleSyncStage
    data class DownloadingLogs(val fetchedCount: Int) : BottleSyncStage
    data class DownloadingDebugLogs(val fetchedCount: Int) : BottleSyncStage
    data object SyncingHealthConnect : BottleSyncStage
    data class Done(
        val fetchedLogs: Int,
        val fetchedDebugLogs: Int,
        val healthSyncResult: HealthSyncResult,
        val completedAtEpochSec: Long,
    ) : BottleSyncStage

    data class Failed(val message: String, val isTransient: Boolean = true) : BottleSyncStage
}

sealed interface SyncOutcome {
    data class Success(
        val fetchedLogs: Int,
        val fetchedDebugLogs: Int,
        val healthSyncResult: HealthSyncResult,
    ) : SyncOutcome

    data object NotFound : SyncOutcome
    data object BluetoothDisabled : SyncOutcome
    data object MissingPermissions : SyncOutcome
    data class Failed(val message: String, val isTransient: Boolean) : SyncOutcome
}

/**
 * Single-flight, fully async orchestrator for BLE discovery, warm GATT session reuse,
 * ToF + debug log ingestion, Room persistence, and Health Connect synchronization.
 *
 * Foreground syncs keep the GATT link open for [FOREGROUND_KEEP_ALIVE] after completion so
 * switching away and returning avoids re-scanning and reconnecting. Background syncs always
 * close GATT immediately after finishing.
 */
class BottleSyncCoordinator(
    private val appContext: Context,
    private val appScope: CoroutineScope,
    private val bleScanner: BleScanner,
    private val backgroundBleScanManager: BackgroundBleScanManager,
    private val bottleDao: BottleDao,
    private val tofLogDao: TofLogDao,
    private val debugLogDao: DebugLogDao,
    private val healthConnectSyncer: HealthConnectSyncer,
) {
    private val inFlightMutex = Mutex()
    private val inFlightSyncs = mutableMapOf<String, Deferred<SyncOutcome>>()

    private val sessionMutex = Mutex()
    private val warmSessions = mutableMapOf<String, WarmSession>()

    private val _syncStages = MutableStateFlow<Map<String, BottleSyncStage>>(emptyMap())
    val syncStages: StateFlow<Map<String, BottleSyncStage>> = _syncStages.asStateFlow()

    private val _connectedBottles = MutableStateFlow<Set<String>>(emptySet())
    val connectedBottles: StateFlow<Set<String>> = _connectedBottles.asStateFlow()

    private val _capSettings = MutableStateFlow<Map<String, CapSettingsSnapshot>>(emptyMap())
    val capSettings: StateFlow<Map<String, CapSettingsSnapshot>> = _capSettings.asStateFlow()

    private val _capSensors = MutableStateFlow<Map<String, CapSensorSnapshot>>(emptyMap())
    val capSensors: StateFlow<Map<String, CapSensorSnapshot>> = _capSensors.asStateFlow()

    private val _controlActionStatus = MutableStateFlow<Map<String, String>>(emptyMap())
    val controlActionStatus: StateFlow<Map<String, String>> = _controlActionStatus.asStateFlow()

    private val _bleActivity = MutableStateFlow<Map<String, String>>(emptyMap())
    val bleActivity: StateFlow<Map<String, String>> = _bleActivity.asStateFlow()

    private val _negotiatedMtus = MutableStateFlow<Map<String, Int>>(emptyMap())
    val negotiatedMtus: StateFlow<Map<String, Int>> = _negotiatedMtus.asStateFlow()

    private class WarmSession(
        val client: BottleGattClient,
        var idleCloseJob: Job? = null,
        var disconnectWatchJob: Job? = null,
    )

    fun hasBlePermissions(): Boolean {
        val scan = ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN)
        val connect = ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT)
        return scan == PackageManager.PERMISSION_GRANTED && connect == PackageManager.PERMISSION_GRANTED
    }

    suspend fun pairBottle(
        bleName: String,
        macAddress: String?,
        companionAssociationId: Int? = null,
    ): BottleEntity {
        val existing = bottleDao.getByName(bleName)
        val entity = (existing ?: BottleEntity(
            bleName = bleName,
            serialHex = LarqDeviceIdentity.decodeSerialHex(bleName),
            displayName = bleName,
        )).copy(
            lastMacAddress = macAddress ?: existing?.lastMacAddress,
            companionAssociationId = companionAssociationId ?: existing?.companionAssociationId,
            lastSeenEpochSec = Instant.now().epochSecond,
        )
        bottleDao.upsert(entity)
        tofLogDao.claimUnassignedLogs(bleName)

        if (companionAssociationId != null) {
            startCompanionPresenceObservation(companionAssociationId)
        }
        backgroundBleScanManager.syncRegistration()
        return entity
    }

    @SuppressLint("MissingPermission")
    suspend fun disconnectBottle(bleName: String) {
        val session = sessionMutex.withLock {
            warmSessions.remove(bleName).also {
                _connectedBottles.value = warmSessions.keys.toSet()
            }
        }
        if (session != null) {
            session.idleCloseJob?.cancel()
            session.disconnectWatchJob?.cancel()
            session.client.close()
            Log.d(TAG, "Disconnected warm session for $bleName")
        }
    }

    suspend fun unpairBottle(bleName: String) {
        disconnectBottle(bleName)
        val existing = bottleDao.getByName(bleName)
        existing?.companionAssociationId?.let { assocId ->
            stopAndDisassociateCompanion(assocId)
        }
        bottleDao.deleteByName(bleName)
        tofLogDao.deleteForBottle(bleName)
        debugLogDao.deleteForBottle(bleName)
        _syncStages.update { it - bleName }
        _capSettings.update { it - bleName }
        _capSensors.update { it - bleName }
        _controlActionStatus.update { it - bleName }
        _bleActivity.update { it - bleName }
        _negotiatedMtus.update { it - bleName }
        backgroundBleScanManager.syncRegistration()
    }

    suspend fun syncBottle(
        bleName: String,
        knownDevice: BluetoothDevice? = null,
        isBackground: Boolean = false,
        scanTimeout: Duration = 20.seconds,
        scanProfile: ScanProfile? = null,
        connectTimeout: Duration = 15.seconds,
        connectAttempts: Int = 3,
    ): SyncOutcome {
        val deferred = inFlightMutex.withLock {
            inFlightSyncs[bleName]?.takeIf { it.isActive } ?: appScope.async(Dispatchers.IO) {
                try {
                    performBottleSync(
                        bleName = bleName,
                        knownDevice = knownDevice,
                        isBackground = isBackground,
                        scanTimeout = scanTimeout,
                        scanProfile = scanProfile,
                        connectTimeout = connectTimeout,
                        connectAttempts = connectAttempts,
                    )
                } finally {
                    inFlightMutex.withLock {
                        inFlightSyncs.remove(bleName)
                    }
                }
            }.also { inFlightSyncs[bleName] = it }
        }
        return deferred.await()
    }

    suspend fun cancelInFlightSync(bleName: String) {
        val job = inFlightMutex.withLock { inFlightSyncs[bleName] }
        job?.cancel()
    }

    suspend fun syncAllPairedBottles(isBackground: Boolean): Map<String, SyncOutcome> {
        val bottles = bottleDao.getAll()
        if (bottles.isEmpty()) return emptyMap()
        return coroutineScope {
            bottles.map { bottle ->
                async {
                    bottle.bleName to syncBottle(
                        bleName = bottle.bleName,
                        isBackground = isBackground,
                    )
                }
            }.awaitAll().toMap()
        }
    }

    /**
     * Pushes already-stored Room logs to Health Connect without connecting to the bottle.
     */
    suspend fun syncHealthConnectOnly(bleName: String, isBackground: Boolean = false): HealthSyncResult =
        withContext(Dispatchers.IO) {
            val bottle = bottleDao.getByName(bleName) ?: return@withContext HealthSyncResult.Failed("Bottle not found")
            setStage(bleName, BottleSyncStage.SyncingHealthConnect)
            val allLogs = tofLogDao.getAllForBottle(bleName)
            val algo = TofAlgorithm.forBottleSize(bottle.bottleSizeMl)
            val sips = algo.processLogs(allLogs)
            val result = healthConnectSyncer.syncBottleSips(
                bottleName = bleName,
                sips = sips,
                isBackground = isBackground,
            )
            setStage(
                bleName,
                BottleSyncStage.Done(
                    fetchedLogs = 0,
                    fetchedDebugLogs = 0,
                    healthSyncResult = result,
                    completedAtEpochSec = Instant.now().epochSecond,
                ),
            )
            result
        }

    /**
     * Runs an interactive BLE command against [bleName], reusing a parked warm GATT session
     * if available (or connecting on demand), and keeping it warm afterwards.
     */
    @SuppressLint("MissingPermission")
    private suspend fun <T> withInteractiveClient(
        bleName: String,
        actionLabel: String,
        block: suspend (BottleGattClient) -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        if (!hasBlePermissions()) {
            return@withContext Result.failure(BleException.MissingPermission(Manifest.permission.BLUETOOTH_CONNECT))
        }
        if (!bleScanner.isBluetoothEnabled()) {
            return@withContext Result.failure(BleException.BluetoothDisabled())
        }

        // Wait for any active sync on this bottle to finish first so GATT ops never collide.
        inFlightMutex.withLock { inFlightSyncs[bleName] }?.let { runCatching { it.await() } }

        _controlActionStatus.update { it + (bleName to actionLabel) }
        try {
            val warm = takeWarmClient(bleName)
            var result: Result<T>? = null
            if (warm != null) {
                try {
                    val value = runWithActivityMirror(bleName, warm) { block(warm) }
                    parkWarmClient(bleName, warm)
                    result = Result.success(value)
                } catch (_: BleException.Disconnected) {
                    warm.close()
                }
            }

            if (result == null) {
                setBleActivity(bleName, "Scanning…")
                val scanned = bleScanner.findBottle(
                    targetBleName = bleName,
                    timeout = 15.seconds,
                    profile = ScanProfile.LOW_LATENCY,
                ) ?: return@withContext Result.failure(BleException.Timeout("findBottle($bleName)"))
                delay(150)
                setBleActivity(bleName, "Connecting…")
                val fresh = BottleGattClient.connect(appContext, scanned.device)
                _connectedBottles.update { it + bleName }
                _negotiatedMtus.update { it + (bleName to fresh.negotiatedMtu) }
                var parked = false
                try {
                    val value = runWithActivityMirror(bleName, fresh) { block(fresh) }
                    if (fresh.isConnected) {
                        parked = true
                        parkWarmClient(bleName, fresh)
                    }
                    result = Result.success(value)
                } finally {
                    if (!parked) {
                        fresh.close()
                        sessionMutex.withLock { _connectedBottles.value = warmSessions.keys.toSet() }
                    }
                }
            }

            result
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Interactive action '$actionLabel' failed for $bleName: ${t.message}")
            Result.failure(t)
        } finally {
            setBleActivity(bleName, null)
            _controlActionStatus.update { it - bleName }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun triggerUv(bleName: String, mode: CapEnumUvActivationMode): Result<Unit> {
        val label = when (mode) {
            CapEnumUvActivationMode.UV_ACTIVATION_STANDARD -> "Starting UV Standard…"
            CapEnumUvActivationMode.UV_ACTIVATION_ADVENTURE -> "Starting UV Adventure…"
            CapEnumUvActivationMode.UV_ACTIVATION_STOP -> "Stopping UV…"
            CapEnumUvActivationMode.UV_ACTIVATION_MAINTENANCE -> "Starting UV Maintenance…"
        }
        return withInteractiveClient(bleName, label) { client ->
            client.setUvActivation(mode)
            delay(250)
            val ui = client.getUiState()
            if (ui != null) {
                _capSettings.update { map ->
                    val prev = map[bleName] ?: CapSettingsSnapshot()
                    map + (bleName to prev.copy(uiState = ui))
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun setPowerSavingMode(bleName: String, enabled: Boolean): Result<Unit> {
        val mode = if (enabled) CapPowerSavingMode.POWER_SAVING_MODE_ON else CapPowerSavingMode.POWER_SAVING_MODE_OFF
        return withInteractiveClient(bleName, "Updating Power Saving…") { client ->
            client.setPowerSavingMode(mode)
            val ui = client.getUiState()
            if (ui != null) {
                _capSettings.update { map ->
                    val prev = map[bleName] ?: CapSettingsSnapshot()
                    map + (bleName to prev.copy(uiState = ui))
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun syncCapClock(bleName: String): Result<Long> =
        withInteractiveClient(bleName, "Syncing cap clock…") { client ->
            val nowMs = System.currentTimeMillis()
            client.setCapTimeMs(nowMs)
            val readBack = client.getCapTimeMs() ?: nowMs
            _capSettings.update { map ->
                val prev = map[bleName] ?: CapSettingsSnapshot()
                map + (bleName to prev.copy(capTimeMs = readBack, phoneTimeMsAtRead = System.currentTimeMillis()))
            }
            readBack
        }

    @SuppressLint("MissingPermission")
    suspend fun updateHydroReminder(bleName: String, settings: CapHydroReminderSettings): Result<Unit> =
        withInteractiveClient(bleName, "Saving reminder…") { client ->
            client.setHydroReminderSettings(settings)
            val confirmed = client.getHydroReminderSettings() ?: settings
            _capSettings.update { map ->
                val prev = map[bleName] ?: CapSettingsSnapshot()
                map + (bleName to prev.copy(hydroReminder = confirmed))
            }
        }

    @SuppressLint("MissingPermission")
    suspend fun updateDoNotDisturb(bleName: String, settings: CapDoNotDisturbSettings): Result<Unit> =
        withInteractiveClient(bleName, "Saving Do Not Disturb…") { client ->
            client.setDoNotDisturbSettings(settings)
            val confirmed = client.getDoNotDisturbSettings() ?: settings
            _capSettings.update { map ->
                val prev = map[bleName] ?: CapSettingsSnapshot()
                map + (bleName to prev.copy(doNotDisturb = confirmed))
            }
        }

    @SuppressLint("MissingPermission")
    suspend fun measureWaterLevelNow(bleName: String): Result<CapTofState?> =
        withInteractiveClient(bleName, "Measuring water level…") { client ->
            val tof = client.getTofState()
            if (tof != null) {
                bottleDao.getByName(bleName)?.let { bottle ->
                    bottleDao.upsert(
                        bottle.copy(
                            lastDistanceMm = tof.distanceInMillimeter,
                            lastSeenEpochSec = Instant.now().epochSecond,
                        )
                    )
                }
                _capSensors.update { map ->
                    val prev = map[bleName] ?: CapSensorSnapshot()
                    map + (bleName to prev.copy(tofState = tof, capturedAtEpochMs = System.currentTimeMillis()))
                }
            }
            tof
        }

    @SuppressLint("MissingPermission")
    suspend fun readLiveSensors(bleName: String): Result<CapSensorSnapshot> =
        withInteractiveClient(bleName, "Reading sensors…") { client ->
            val snapshot = client.readSensorSnapshot(includeTofMeasurement = false)
            _capSensors.update { it + (bleName to snapshot) }
            snapshot
        }

    @SuppressLint("MissingPermission")
    suspend fun refreshCapSettings(bleName: String): Result<CapSettingsSnapshot> =
        withInteractiveClient(bleName, "Reading cap settings…") { client ->
            val snapshot = client.readSettingsSnapshot()
            _capSettings.update { it + (bleName to snapshot) }
            snapshot
        }

    @SuppressLint("MissingPermission")
    private suspend fun takeWarmClient(bleName: String): BottleGattClient? {
        val session = sessionMutex.withLock {
            warmSessions.remove(bleName)
        } ?: return null

        session.idleCloseJob?.cancel()
        session.disconnectWatchJob?.cancel()

        return if (session.client.isConnected) {
            Log.d(TAG, "Reusing warm GATT connection for $bleName")
            session.client.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            session.client
        } else {
            session.client.close()
            sessionMutex.withLock {
                _connectedBottles.value = warmSessions.keys.toSet()
            }
            null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun parkWarmClient(bleName: String, client: BottleGattClient) {
        if (!client.isConnected) {
            client.close()
            return
        }
        // Balanced interval while parked: low overhead for 90s yet wakes in <50ms on app return.
        client.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        val session = WarmSession(client)
        val previous = sessionMutex.withLock {
            val prev = warmSessions.put(bleName, session)
            _connectedBottles.value = warmSessions.keys.toSet()
            prev
        }
        previous?.let {
            it.idleCloseJob?.cancel()
            it.disconnectWatchJob?.cancel()
            it.client.close()
        }

        // Release immediately if the cap disconnects on its own while parked.
        session.disconnectWatchJob = appScope.launch(Dispatchers.IO) {
            client.awaitDisconnect()
            evictSessionIfSame(bleName, session, reason = "peer disconnected")
        }

        // Close after idle timeout if no foreground activity reuses the link.
        session.idleCloseJob = appScope.launch(Dispatchers.IO) {
            delay(FOREGROUND_KEEP_ALIVE)
            evictSessionIfSame(bleName, session, reason = "idle timeout ($FOREGROUND_KEEP_ALIVE)")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun evictSessionIfSame(bleName: String, target: WarmSession, reason: String) {
        val removed = sessionMutex.withLock {
            if (warmSessions[bleName] === target) {
                warmSessions.remove(bleName)
                _connectedBottles.value = warmSessions.keys.toSet()
                true
            } else {
                false
            }
        }
        if (removed) {
            target.idleCloseJob?.cancel()
            target.disconnectWatchJob?.cancel()
            target.client.close()
            Log.d(TAG, "Closed warm GATT session for $bleName ($reason)")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun performBottleSync(
        bleName: String,
        knownDevice: BluetoothDevice?,
        isBackground: Boolean,
        scanTimeout: Duration,
        scanProfile: ScanProfile?,
        connectTimeout: Duration,
        connectAttempts: Int,
    ): SyncOutcome {
        if (!hasBlePermissions()) {
            setStage(bleName, BottleSyncStage.Failed("Bluetooth permissions not granted", isTransient = false))
            return SyncOutcome.MissingPermissions
        }
        if (!bleScanner.isBluetoothEnabled()) {
            setStage(bleName, BottleSyncStage.Failed("Bluetooth is turned off", isTransient = true))
            return SyncOutcome.BluetoothDisabled
        }

        val initialBottle = bottleDao.getByName(bleName)
            ?: BottleEntity(
                bleName = bleName,
                serialHex = LarqDeviceIdentity.decodeSerialHex(bleName),
                displayName = bleName,
            )

        return try {
            var warmClient = takeWarmClient(bleName)
            var bleResult: BleSyncData? = null

            // Fast path: reuse an already-connected warm GATT session if available.
            if (warmClient != null) {
                try {
                    bleResult = executeBleExchange(
                        bleName = bleName,
                        baseBottle = initialBottle,
                        client = warmClient,
                        isWarmReuse = true,
                        isBackground = isBackground,
                        keepAliveAfter = !isBackground,
                    )
                } catch (disconnected: BleException.Disconnected) {
                    Log.i(TAG, "Warm session dropped mid-sync for $bleName (${disconnected.message}); reconnecting")
                    warmClient.close()
                    warmClient = null
                }
            }

            // Standard path: connect directly if a fresh device handle was given (with RPA-rotation
            // fallback to a quick scan), otherwise scan and open a fresh GATT connection.
            if (bleResult == null) {
                var freshClient: BottleGattClient? = null
                if (knownDevice != null) {
                    setStage(bleName, BottleSyncStage.Connecting)
                    setBleActivity(bleName, "Connecting…")
                    freshClient = try {
                        BottleGattClient.connect(
                            context = appContext,
                            device = knownDevice,
                            timeout = minOf(connectTimeout, 3.5.seconds),
                            maxAttempts = 1,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (be: BleException) {
                        Log.i(
                            TAG,
                            "Direct connect to cached RPA ${knownDevice.address} failed (${be.message}); falling back to quick scan"
                        )
                        null
                    }
                }

                if (freshClient == null) {
                    setStage(bleName, BottleSyncStage.Scanning)
                    setBleActivity(bleName, "Scanning…")
                    val scanned: ScannedBottle? = when {
                        scanProfile != null -> bleScanner.findBottle(
                            targetBleName = bleName,
                            timeout = scanTimeout,
                            profile = scanProfile,
                        )
                        isBackground -> bleScanner.findBottleBackground(bleName)
                        else -> bleScanner.findBottle(
                            targetBleName = bleName,
                            timeout = scanTimeout,
                            profile = ScanProfile.LOW_LATENCY,
                        )
                    }
                    if (scanned == null) {
                        setBleActivity(bleName, null)
                        setStage(bleName, BottleSyncStage.Failed("Bottle not found nearby", isTransient = true))
                        return SyncOutcome.NotFound
                    }
                    // Brief settle after stopScan avoids transient GATT 133/147 on Android BT stacks.
                    delay(150)

                    setStage(bleName, BottleSyncStage.Connecting)
                    setBleActivity(bleName, "Connecting…")
                    freshClient = BottleGattClient.connect(
                        context = appContext,
                        device = scanned.device,
                        timeout = connectTimeout,
                        maxAttempts = connectAttempts,
                    )
                }

                _connectedBottles.update { it + bleName }
                _negotiatedMtus.update { it + (bleName to freshClient.negotiatedMtu) }
                bleResult = executeBleExchange(
                    bleName = bleName,
                    baseBottle = initialBottle,
                    client = freshClient,
                    isWarmReuse = false,
                    isBackground = isBackground,
                    keepAliveAfter = !isBackground,
                )
            }

            val nowSec = Instant.now().epochSecond
            bottleDao.upsert(
                bleResult.bottle.copy(
                    lastSyncedEpochSec = nowSec,
                )
            )

            setStage(
                bleName,
                BottleSyncStage.Done(
                    fetchedLogs = bleResult.fetchedTofLogs,
                    fetchedDebugLogs = bleResult.fetchedDebugLogs,
                    healthSyncResult = bleResult.healthSyncResult,
                    completedAtEpochSec = nowSec,
                ),
            )
            Log.i(
                TAG,
                "Sync finished for $bleName: tof=${bleResult.fetchedTofLogs} debug=${bleResult.fetchedDebugLogs} health=${bleResult.healthSyncResult} keepAlive=${!isBackground}"
            )
            SyncOutcome.Success(
                fetchedLogs = bleResult.fetchedTofLogs,
                fetchedDebugLogs = bleResult.fetchedDebugLogs,
                healthSyncResult = bleResult.healthSyncResult,
            )
        } catch (ce: CancellationException) {
            setBleActivity(bleName, null)
            setStage(bleName, BottleSyncStage.Idle)
            throw ce
        } catch (be: BleException) {
            setBleActivity(bleName, null)
            val isTransient = be !is BleException.MissingPermission
            val msg = be.message ?: be.javaClass.simpleName
            Log.w(TAG, "BLE sync failed for $bleName: $msg")
            setStage(bleName, BottleSyncStage.Failed(msg, isTransient))
            when (be) {
                is BleException.BluetoothDisabled -> SyncOutcome.BluetoothDisabled
                is BleException.MissingPermission -> SyncOutcome.MissingPermissions
                else -> SyncOutcome.Failed(msg, isTransient)
            }
        } catch (t: Throwable) {
            setBleActivity(bleName, null)
            val msg = t.message ?: t.javaClass.simpleName
            Log.e(TAG, "Unexpected sync error for $bleName", t)
            setStage(bleName, BottleSyncStage.Failed(msg, isTransient = true))
            SyncOutcome.Failed(msg, isTransient = true)
        }
    }

    private data class BleSyncData(
        val bottle: BottleEntity,
        val fetchedTofLogs: Int,
        val fetchedDebugLogs: Int,
        val healthSyncResult: HealthSyncResult,
    )

    @SuppressLint("MissingPermission")
    private suspend fun executeBleExchange(
        bleName: String,
        baseBottle: BottleEntity,
        client: BottleGattClient,
        isWarmReuse: Boolean,
        isBackground: Boolean,
        keepAliveAfter: Boolean,
    ): BleSyncData = runWithActivityMirror(bleName, client) {
        var keepOpen = false
        try {
            setStage(bleName, BottleSyncStage.ReadingInfo)

            val battery = client.readBatteryPercent()
            val hasStaticMetadata = baseBottle.firmwareRevision != null &&
                baseBottle.serialHex != null &&
                baseBottle.bottleSizeMl > 0
            val needsStaticMetadata = (!isWarmReuse && !isBackground) || !hasStaticMetadata
            val firmware = if (needsStaticMetadata) client.readFirmwareRevision() else null
            val serial = if (needsStaticMetadata) client.readSerialNumber() else null
            val tofSettings = if (needsStaticMetadata) client.getTofSettings() else null

            val detectedSizeMl = tofSettings?.bottleSizeInMilliliter
                ?.takeIf { it > 0 }
                ?: baseBottle.bottleSizeMl

            var updatedBottle = baseBottle.copy(
                lastMacAddress = client.deviceAddress,
                serialHex = serial ?: baseBottle.serialHex,
                batteryPercent = battery ?: baseBottle.batteryPercent,
                firmwareRevision = firmware ?: baseBottle.firmwareRevision,
                bottleSizeMl = detectedSizeMl,
                lastSeenEpochSec = Instant.now().epochSecond,
            )
            bottleDao.upsert(updatedBottle)

            // 1) Incremental ToF logs (hydration)
            val latestTofTimestamp = tofLogDao.getLatestTimestamp(bleName) ?: 0L
            setStage(bleName, BottleSyncStage.DownloadingLogs(0))

            var streamedTofCount = 0
            val fetchedTof = client.fetchTofLogs(fromTimestamp = latestTofTimestamp) { batch ->
                val entities = batch.map { item ->
                    TofLogEntry(
                        bottleName = bleName,
                        timestamp = item.timestamp,
                        triggerType = item.triggerType,
                        distanceInMillimeter = item.distanceInMillimeter,
                        kcps = item.kcps,
                        uvLedTempInOhm = item.uvLedTempInOhm,
                    )
                }
                tofLogDao.insertAll(entities)
                streamedTofCount += entities.size
                setStage(bleName, BottleSyncStage.DownloadingLogs(streamedTofCount))
            }

            // 2) Push hydration to Health Connect immediately (don't block on debug log backfill!)
            setStage(bleName, BottleSyncStage.SyncingHealthConnect)
            setBleActivity(bleName, "Syncing HC…")
            val allLogs = tofLogDao.getAllForBottle(bleName)
            val algo = TofAlgorithm.forBottleSize(updatedBottle.bottleSizeMl)
            val sips = algo.processLogs(allLogs)
            val healthResult = healthConnectSyncer.syncBottleSips(
                bottleName = bleName,
                sips = sips,
                isBackground = isBackground,
            )
            setBleActivity(bleName, null)
            updatedBottle = updatedBottle.copy(
                lastDistanceMm = allLogs.lastOrNull()?.distanceInMillimeter ?: updatedBottle.lastDistanceMm,
            )

            // 3) Incremental cap debug logs & settings snapshot (foreground only so background exits fast)
            val fetchedDebug = if (!isBackground) {
                val dbg = syncDebugLogs(bleName, client)
                if (!isWarmReuse || _capSettings.value[bleName] == null) {
                    runCatching { client.readSettingsSnapshot() }.getOrNull()?.let { snap ->
                        _capSettings.update { it + (bleName to snap) }
                    }
                } else {
                    client.getUiState()?.let { ui ->
                        _capSettings.update { map ->
                            val prev = map[bleName] ?: CapSettingsSnapshot()
                            map + (bleName to prev.copy(uiState = ui))
                        }
                    }
                }
                dbg
            } else {
                0
            }

            if (keepAliveAfter && client.isConnected) {
                keepOpen = true
                parkWarmClient(bleName, client)
            }

            BleSyncData(
                bottle = updatedBottle,
                fetchedTofLogs = fetchedTof,
                fetchedDebugLogs = fetchedDebug,
                healthSyncResult = healthResult,
            )
        } finally {
            if (!keepOpen) {
                client.close()
                sessionMutex.withLock {
                    _connectedBottles.value = warmSessions.keys.toSet()
                }
            }
        }
    }

    private suspend fun <T> runWithActivityMirror(
        bleName: String,
        client: BottleGattClient,
        block: suspend () -> T,
    ): T = coroutineScope {
        val mirrorJob = launch {
            client.currentActivity.collect { label ->
                setBleActivity(bleName, label)
            }
        }
        try {
            block()
        } finally {
            mirrorJob.cancel()
            setBleActivity(bleName, null)
        }
    }

    private fun setBleActivity(bleName: String, label: String?) {
        _bleActivity.update { map ->
            if (label == null) map - bleName else map + (bleName to label)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun syncDebugLogs(bleName: String, client: BottleGattClient): Int {
        var total = 0
        setStage(bleName, BottleSyncStage.DownloadingDebugLogs(0))

        suspend fun fetchStream(category: DebugLogCategory, block: suspend (Long) -> Int) {
            val cursor = debugLogDao.getLatestTimestamp(bleName, category) ?: 0L
            try {
                total += block(cursor)
                setStage(bleName, BottleSyncStage.DownloadingDebugLogs(total))
            } catch (ce: CancellationException) {
                throw ce
            } catch (de: BleException.Disconnected) {
                throw de
            } catch (t: Throwable) {
                Log.w(TAG, "Debug stream $category skipped/failed for $bleName: ${t.message}")
            }
        }

        fetchStream(DebugLogCategory.STATE) { cursor ->
            client.fetchStateLogs(fromTimestamp = cursor) { batch ->
                debugLogDao.insertAll(batch.map { formatStateLog(bleName, it) })
            }
        }
        fetchStream(DebugLogCategory.ACTIVATION) { cursor ->
            client.fetchActivationLogs(fromTimestamp = cursor) { batch ->
                debugLogDao.insertAll(batch.map { formatActivationLog(bleName, it) })
            }
        }
        fetchStream(DebugLogCategory.FAULT) { cursor ->
            client.fetchFaultLogs(fromTimestamp = cursor) { batch ->
                debugLogDao.insertAll(batch.map { formatFaultLog(bleName, it) })
            }
        }
        fetchStream(DebugLogCategory.ADC_ACTIVATION) { cursor ->
            client.fetchActivationAdcLogs(fromTimestamp = cursor) { batch ->
                debugLogDao.insertAll(batch.map { formatAdcLog(bleName, DebugLogCategory.ADC_ACTIVATION, it) })
            }
        }
        fetchStream(DebugLogCategory.ADC_CHARGING) { cursor ->
            client.fetchChargingAdcLogs(fromTimestamp = cursor) { batch ->
                debugLogDao.insertAll(batch.map { formatAdcLog(bleName, DebugLogCategory.ADC_CHARGING, it) })
            }
        }

        return total
    }

    private fun startCompanionPresenceObservation(associationId: Int) {
        val cdm = appContext.getSystemService<CompanionDeviceManager>() ?: return
        runCatching {
            val request = ObservingDevicePresenceRequest.Builder()
                .setAssociationId(associationId)
                .build()
            cdm.startObservingDevicePresence(request)
            Log.i(TAG, "Started CompanionDeviceManager presence observation for associationId=$associationId")
        }.onFailure { err ->
            Log.w(TAG, "Could not start CDM presence observation: ${err.message}")
        }
    }

    private fun stopAndDisassociateCompanion(associationId: Int) {
        val cdm = appContext.getSystemService<CompanionDeviceManager>() ?: return
        runCatching {
            val request = ObservingDevicePresenceRequest.Builder()
                .setAssociationId(associationId)
                .build()
            cdm.stopObservingDevicePresence(request)
        }
        runCatching {
            cdm.disassociate(associationId)
        }
    }

    private fun setStage(bleName: String, stage: BottleSyncStage) {
        _syncStages.update { it + (bleName to stage) }
    }

    companion object {
        private const val TAG = "BottleSyncCoordinator"
        val FOREGROUND_KEEP_ALIVE: Duration = 90.seconds

        internal fun formatStateLog(bleName: String, log: CapStateLog): DebugLogEntry =
            DebugLogEntry(
                bottleName = bleName,
                category = DebugLogCategory.STATE,
                timestamp = log.timestamp,
                summary = "hall=${flag(log.hall)} bottle=${flag(log.bottleDetection)} sip=${flag(log.sipDetection)} als=${flag(log.ambientLight)}",
                details = String.format(
                    Locale.US,
                    "capBottle=%.1f capSip=%.1f als=%.1f",
                    log.bottleDetectionCapacitorValue,
                    log.sipDetectionCapacitorSensorValue,
                    log.ambientLightSensorValue,
                ),
            )

        internal fun formatActivationLog(bleName: String, log: CapActivationLog): DebugLogEntry =
            DebugLogEntry(
                bottleName = bleName,
                category = DebugLogCategory.ACTIVATION,
                timestamp = log.timestamp,
                summary = "${log.mode.name.removePrefix("UV_ACTIVATION_")} • SoC ${log.batterySocInPercentage}%",
                details = "",
            )

        internal fun formatFaultLog(bleName: String, log: CapFaultLog): DebugLogEntry =
            DebugLogEntry(
                bottleName = bleName,
                category = DebugLogCategory.FAULT,
                timestamp = log.timestamp,
                summary = log.type.name.removePrefix("TYPE_"),
                details = "",
            )

        internal fun formatAdcLog(
            bleName: String,
            category: DebugLogCategory,
            log: CapAdcLog,
        ): DebugLogEntry =
            DebugLogEntry(
                bottleName = bleName,
                category = category,
                timestamp = log.timestamp,
                summary = String.format(
                    Locale.US,
                    "bat=%.2fV uv=%.2fV %.0fmA",
                    log.batteryInVolt,
                    log.uvLedInVolt,
                    log.uvLedCurrentInMilliamps,
                ),
                details = String.format(
                    Locale.US,
                    "batT=%.0fΩ uvT=%.0fΩ pcbT=%.0fΩ",
                    log.batteryTempInOhm,
                    log.uvLedTempInOhm,
                    log.cPcbTempInOhm,
                ),
            )

        private fun flag(value: Boolean): String = if (value) "1" else "0"
    }
}
