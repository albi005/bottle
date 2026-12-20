package hu.alb1.bottle.sync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.companion.CompanionDeviceManager
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import hu.alb1.bottle.ble.BleException
import hu.alb1.bottle.ble.BleScanner
import hu.alb1.bottle.ble.BottleGattClient
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScanProfile
import hu.alb1.bottle.ble.ScannedBottle
import hu.alb1.bottle.data.BottleDao
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.TofLogDao
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.domain.TofAlgorithm
import hu.alb1.bottle.health.HealthConnectSyncer
import hu.alb1.bottle.health.HealthSyncResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface BottleSyncStage {
    data object Idle : BottleSyncStage
    data object Scanning : BottleSyncStage
    data object Connecting : BottleSyncStage
    data object ReadingInfo : BottleSyncStage
    data class DownloadingLogs(val fetchedCount: Int) : BottleSyncStage
    data object SyncingHealthConnect : BottleSyncStage
    data class Done(
        val fetchedLogs: Int,
        val healthSyncResult: HealthSyncResult,
        val completedAtEpochSec: Long,
    ) : BottleSyncStage

    data class Failed(val message: String, val isTransient: Boolean = true) : BottleSyncStage
}

sealed interface SyncOutcome {
    data class Success(
        val fetchedLogs: Int,
        val healthSyncResult: HealthSyncResult,
    ) : SyncOutcome

    data object NotFound : SyncOutcome
    data object BluetoothDisabled : SyncOutcome
    data object MissingPermissions : SyncOutcome
    data class Failed(val message: String, val isTransient: Boolean) : SyncOutcome
}

/**
 * Single-flight, fully async orchestrator for BLE discovery, GATT sync, Room persistence,
 * and Health Connect synchronization.
 *
 * Guarantees at most one active GATT sync per bottle at any time across UI, WorkManager,
 * and CompanionDeviceService triggers.
 */
class BottleSyncCoordinator(
    private val appContext: Context,
    private val appScope: CoroutineScope,
    private val bleScanner: BleScanner,
    private val bottleDao: BottleDao,
    private val tofLogDao: TofLogDao,
    private val healthConnectSyncer: HealthConnectSyncer,
) {
    private val inFlightMutex = Mutex()
    private val inFlightSyncs = mutableMapOf<String, Deferred<SyncOutcome>>()

    private val _syncStages = MutableStateFlow<Map<String, BottleSyncStage>>(emptyMap())
    val syncStages: StateFlow<Map<String, BottleSyncStage>> = _syncStages.asStateFlow()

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
        return entity
    }

    suspend fun unpairBottle(bleName: String) {
        val existing = bottleDao.getByName(bleName)
        existing?.companionAssociationId?.let { assocId ->
            stopAndDisassociateCompanion(assocId)
        }
        bottleDao.deleteByName(bleName)
        tofLogDao.deleteForBottle(bleName)
        _syncStages.update { it - bleName }
    }

    suspend fun syncBottle(
        bleName: String,
        knownDevice: BluetoothDevice? = null,
        isBackground: Boolean = false,
        scanTimeout: Duration = 20.seconds,
    ): SyncOutcome {
        val deferred = inFlightMutex.withLock {
            inFlightSyncs[bleName]?.takeIf { it.isActive } ?: appScope.async(Dispatchers.IO) {
                try {
                    performBottleSync(
                        bleName = bleName,
                        knownDevice = knownDevice,
                        isBackground = isBackground,
                        scanTimeout = scanTimeout,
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
                    healthSyncResult = result,
                    completedAtEpochSec = Instant.now().epochSecond,
                ),
            )
            result
        }

    @SuppressLint("MissingPermission")
    private suspend fun performBottleSync(
        bleName: String,
        knownDevice: BluetoothDevice?,
        isBackground: Boolean,
        scanTimeout: Duration,
    ): SyncOutcome {
        if (!hasBlePermissions()) {
            setStage(bleName, BottleSyncStage.Failed("Bluetooth permissions not granted", isTransient = false))
            return SyncOutcome.MissingPermissions
        }
        if (!bleScanner.isBluetoothEnabled()) {
            setStage(bleName, BottleSyncStage.Failed("Bluetooth is turned off", isTransient = true))
            return SyncOutcome.BluetoothDisabled
        }

        val currentBottle = bottleDao.getByName(bleName)
            ?: BottleEntity(
                bleName = bleName,
                serialHex = LarqDeviceIdentity.decodeSerialHex(bleName),
                displayName = bleName,
            )

        return try {
            val targetDevice: BluetoothDevice
            val scanned: ScannedBottle?

            if (knownDevice != null) {
                targetDevice = knownDevice
                scanned = null
            } else {
                setStage(bleName, BottleSyncStage.Scanning)
                scanned = if (isBackground) {
                    bleScanner.findBottleBackground(bleName)
                } else {
                    bleScanner.findBottle(
                        targetBleName = bleName,
                        timeout = scanTimeout,
                        profile = ScanProfile.LOW_LATENCY,
                    )
                }
                if (scanned == null) {
                    setStage(bleName, BottleSyncStage.Failed("Bottle not found nearby", isTransient = true))
                    return SyncOutcome.NotFound
                }
                targetDevice = scanned.device
            }

            setStage(bleName, BottleSyncStage.Connecting)
            var updatedBottle = currentBottle.copy(
                lastMacAddress = targetDevice.address,
                lastSeenEpochSec = Instant.now().epochSecond,
            )
            var fetchedLogs = 0

            // Guaranteed disconnect + close immediately after BLE phase finishes,
            // before Health Connect sync begins.
            BottleGattClient.connect(appContext, targetDevice).use { client ->
                setStage(bleName, BottleSyncStage.ReadingInfo)

                val battery = client.readBatteryPercent()
                val firmware = client.readFirmwareRevision()
                val serial = client.readSerialNumber() ?: updatedBottle.serialHex
                val tofSettings = client.getTofSettings()
                val tofState = client.getTofState()

                val detectedSizeMl = tofSettings?.bottleSizeInMilliliter
                    ?.takeIf { it > 0 }
                    ?: updatedBottle.bottleSizeMl

                updatedBottle = updatedBottle.copy(
                    serialHex = serial,
                    batteryPercent = battery ?: updatedBottle.batteryPercent,
                    firmwareRevision = firmware ?: updatedBottle.firmwareRevision,
                    bottleSizeMl = detectedSizeMl,
                    lastDistanceMm = tofState?.distanceInMillimeter ?: updatedBottle.lastDistanceMm,
                    lastSeenEpochSec = Instant.now().epochSecond,
                )
                bottleDao.upsert(updatedBottle)

                val latestTimestamp = tofLogDao.getLatestTimestamp(bleName) ?: 0L
                setStage(bleName, BottleSyncStage.DownloadingLogs(0))

                var streamedCount = 0
                fetchedLogs = client.fetchTofLogs(fromTimestamp = latestTimestamp) { batch ->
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
                    streamedCount += entities.size
                    setStage(bleName, BottleSyncStage.DownloadingLogs(streamedCount))
                }
            }

            // Recompute sips & sync to Health Connect after BLE link is closed.
            setStage(bleName, BottleSyncStage.SyncingHealthConnect)
            val allLogs = tofLogDao.getAllForBottle(bleName)
            val algo = TofAlgorithm.forBottleSize(updatedBottle.bottleSizeMl)
            val sips = algo.processLogs(allLogs)
            val healthResult = healthConnectSyncer.syncBottleSips(
                bottleName = bleName,
                sips = sips,
                isBackground = isBackground,
            )

            val nowSec = Instant.now().epochSecond
            val lastDist = allLogs.lastOrNull()?.distanceInMillimeter ?: updatedBottle.lastDistanceMm
            bottleDao.upsert(
                updatedBottle.copy(
                    lastDistanceMm = lastDist,
                    lastSyncedEpochSec = nowSec,
                )
            )

            setStage(
                bleName,
                BottleSyncStage.Done(
                    fetchedLogs = fetchedLogs,
                    healthSyncResult = healthResult,
                    completedAtEpochSec = nowSec,
                ),
            )
            Log.i(TAG, "Sync finished for $bleName: fetchedLogs=$fetchedLogs health=$healthResult")
            SyncOutcome.Success(fetchedLogs = fetchedLogs, healthSyncResult = healthResult)
        } catch (ce: CancellationException) {
            setStage(bleName, BottleSyncStage.Idle)
            throw ce
        } catch (be: BleException) {
            val isTransient = be !is BleException.MissingPermission
            val msg = be.message ?: be.javaClass.simpleName
            Log.w(TAG, "BLE sync failed for $bleName: $msg")
            setStage(bleName, BottleSyncStage.Failed(msg, isTransient))
            if (be is BleException.BluetoothDisabled) {
                SyncOutcome.BluetoothDisabled
            } else if (be is BleException.MissingPermission) {
                SyncOutcome.MissingPermissions
            } else {
                SyncOutcome.Failed(msg, isTransient)
            }
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            Log.e(TAG, "Unexpected sync error for $bleName", t)
            setStage(bleName, BottleSyncStage.Failed(msg, isTransient = true))
            SyncOutcome.Failed(msg, isTransient = true)
        }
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
    }
}
