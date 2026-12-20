package hu.alb1.bottle.health

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Volume
import hu.alb1.bottle.domain.Sip
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt

enum class HealthConnectAvailability {
    AVAILABLE,
    UPDATE_REQUIRED,
    UNAVAILABLE,
}

data class HealthPermissionState(
    val availability: HealthConnectAvailability,
    val hasCorePermissions: Boolean,
    val hasBackgroundPermission: Boolean,
    val hasHistoryPermission: Boolean,
)

sealed interface HealthSyncResult {
    data class Synced(
        val inserted: Int,
        val updated: Int,
        val deleted: Int,
    ) : HealthSyncResult

    data object MissingPermissions : HealthSyncResult
    data object Unavailable : HealthSyncResult
    data class Failed(val message: String) : HealthSyncResult
}

/**
 * Fully async Health Connect synchronization for hydration sips.
 *
 * Handles:
 * - Lazy SDK availability checks (no crash on devices without Health Connect).
 * - Permission gating (including graceful 30-day fallback when history permission isn't granted).
 * - Per-bottle namespaced `clientRecordId` (`bottle:<bleName>:<epochSec>`).
 * - Epsilon comparison to prevent IEEE-754 liter/ml round-trip churn.
 * - Safe timestamp/endTime clamping and batch chunking.
 */
class HealthConnectSyncer(
    private val context: Context,
) {
    private val appContext = context.applicationContext

    fun getAvailability(): HealthConnectAvailability =
        when (HealthConnectClient.getSdkStatus(appContext)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> HealthConnectAvailability.UPDATE_REQUIRED
            else -> HealthConnectAvailability.UNAVAILABLE
        }

    private fun clientOrNull(): HealthConnectClient? =
        if (getAvailability() == HealthConnectAvailability.AVAILABLE) {
            runCatching { HealthConnectClient.getOrCreate(appContext) }.getOrNull()
        } else {
            null
        }

    suspend fun getPermissionState(): HealthPermissionState {
        val availability = getAvailability()
        val client = clientOrNull()
            ?: return HealthPermissionState(
                availability = availability,
                hasCorePermissions = false,
                hasBackgroundPermission = false,
                hasHistoryPermission = false,
            )

        val granted = runCatching {
            client.permissionController.getGrantedPermissions()
        }.getOrElse { emptySet() }

        return HealthPermissionState(
            availability = availability,
            hasCorePermissions = granted.containsAll(CORE_PERMISSIONS),
            hasBackgroundPermission = PERMISSION_READ_BACKGROUND in granted,
            hasHistoryPermission = PERMISSION_READ_HISTORY in granted,
        )
    }

    suspend fun syncBottleSips(
        bottleName: String,
        sips: List<Sip>,
        isBackground: Boolean,
    ): HealthSyncResult {
        val client = clientOrNull() ?: return HealthSyncResult.Unavailable
        val perms = getPermissionState()
        if (!perms.hasCorePermissions) return HealthSyncResult.MissingPermissions
        if (isBackground && !perms.hasBackgroundPermission) return HealthSyncResult.MissingPermissions

        return try {
            val now = Instant.now()
            val minReasonableEpochSec = MIN_VALID_EPOCH_SEC
            val maxReasonableEpochSec = now.epochSecond + MAX_FUTURE_SKEW_SEC

            val historyFloor = if (perms.hasHistoryPermission) {
                Instant.ofEpochSecond(minReasonableEpochSec)
            } else {
                // Without READ_HEALTH_DATA_HISTORY, Health Connect restricts reads to 30 days.
                now.minus(29, ChronoUnit.DAYS)
            }

            val eligibleSips = sips.filter { sip ->
                sip.timestamp in minReasonableEpochSec..maxReasonableEpochSec &&
                    Instant.ofEpochSecond(sip.timestamp) >= historyFloor &&
                    sip.volumeMl.roundToInt() > 0
            }

            if (eligibleSips.isEmpty()) {
                return HealthSyncResult.Synced(inserted = 0, updated = 0, deleted = 0)
            }

            val oldestSipInstant = Instant.ofEpochSecond(eligibleSips.minOf { it.timestamp })
            val queryStart = maxOf(oldestSipInstant.minusSeconds(60), historyFloor)
            val queryEnd = now.plusSeconds(MAX_FUTURE_SKEW_SEC)

            val existingRecords = readOwnRecords(client, queryStart, queryEnd)

            val prefix = clientIdPrefix(bottleName)
            val existingForBottle = existingRecords.filter { rec ->
                val cid = rec.metadata.clientRecordId ?: return@filter false
                cid.startsWith(prefix) || cid.all(Char::isDigit) // also reconcile legacy v1 IDs
            }

            val existingByClientId = existingForBottle
                .mapNotNull { rec -> rec.metadata.clientRecordId?.let { it to rec } }
                .toMap()

            val zone = ZoneId.systemDefault()
            val device = Device(type = Device.TYPE_UNKNOWN)

            val toInsert = mutableListOf<HydrationRecord>()
            val toUpdate = mutableListOf<HydrationRecord>()
            val activeRecordIds = mutableSetOf<String>()

            for (sip in eligibleSips) {
                val roundedMl = sip.volumeMl.roundToInt().toDouble()
                val clientId = "$prefix${sip.timestamp}"
                val legacyId = sip.timestamp.toString()

                val startTime = Instant.ofEpochSecond(sip.timestamp)
                val endTime = computeEndTime(startTime, now)
                val zoneOffset = zone.rules.getOffset(startTime)

                val existing = existingByClientId[clientId] ?: existingByClientId[legacyId]
                if (existing != null) {
                    activeRecordIds.add(existing.metadata.id)
                    val deltaMl = abs(existing.volume.inMilliliters - roundedMl)
                    if (deltaMl > VOLUME_EPSILON_ML) {
                        toUpdate.add(
                            HydrationRecord(
                                volume = Volume.milliliters(roundedMl),
                                startTime = startTime,
                                startZoneOffset = zoneOffset,
                                endTime = endTime,
                                endZoneOffset = zone.rules.getOffset(endTime),
                                metadata = existing.metadata,
                            )
                        )
                    }
                } else {
                    toInsert.add(
                        HydrationRecord(
                            volume = Volume.milliliters(roundedMl),
                            startTime = startTime,
                            startZoneOffset = zoneOffset,
                            endTime = endTime,
                            endZoneOffset = zone.rules.getOffset(endTime),
                            metadata = Metadata.autoRecorded(
                                device = device,
                                clientRecordId = clientId,
                                clientRecordVersion = 1L,
                            ),
                        )
                    )
                }
            }

            val orphanedIds = existingForBottle
                .map { it.metadata.id }
                .filter { it !in activeRecordIds }

            orphanedIds.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                client.deleteRecords(
                    recordType = HydrationRecord::class,
                    recordIdsList = chunk,
                    clientRecordIdsList = emptyList(),
                )
            }
            toUpdate.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                client.updateRecords(chunk)
            }
            toInsert.chunked(BATCH_CHUNK_SIZE).forEach { chunk ->
                client.insertRecords(chunk)
            }

            Log.i(
                TAG,
                "Health Connect sync for $bottleName: +${toInsert.size} ~${toUpdate.size} -${orphanedIds.size}"
            )
            HealthSyncResult.Synced(
                inserted = toInsert.size,
                updated = toUpdate.size,
                deleted = orphanedIds.size,
            )
        } catch (se: SecurityException) {
            Log.w(TAG, "Health Connect permission denied: ${se.message}")
            HealthSyncResult.MissingPermissions
        } catch (t: Throwable) {
            Log.e(TAG, "Health Connect sync failed", t)
            HealthSyncResult.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    private suspend fun readOwnRecords(
        client: HealthConnectClient,
        start: Instant,
        end: Instant,
    ): List<HydrationRecord> {
        val result = mutableListOf<HydrationRecord>()
        var pageToken: String? = null
        do {
            val response = client.readRecords(
                ReadRecordsRequest(
                    recordType = HydrationRecord::class,
                    timeRangeFilter = TimeRangeFilter.between(start, end),
                    dataOriginFilter = setOf(DataOrigin(appContext.packageName)),
                    pageToken = pageToken,
                )
            )
            result.addAll(response.records)
            pageToken = response.pageToken
        } while (pageToken != null)
        return result
    }

    companion object {
        private const val TAG = "HealthConnectSyncer"
        private const val BATCH_CHUNK_SIZE = 200
        private const val VOLUME_EPSILON_ML = 0.5
        private const val MIN_VALID_EPOCH_SEC = 1_577_836_800L // 2020-01-01T00:00:00Z
        private const val MAX_FUTURE_SKEW_SEC = 300L

        val PERMISSION_READ_HYDRATION: String =
            HealthPermission.getReadPermission(HydrationRecord::class)
        val PERMISSION_WRITE_HYDRATION: String =
            HealthPermission.getWritePermission(HydrationRecord::class)
        const val PERMISSION_READ_BACKGROUND: String =
            HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
        const val PERMISSION_READ_HISTORY: String =
            HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY

        val CORE_PERMISSIONS: Set<String> = setOf(
            PERMISSION_READ_HYDRATION,
            PERMISSION_WRITE_HYDRATION,
        )

        val ALL_PERMISSIONS: Set<String> = setOf(
            PERMISSION_READ_HYDRATION,
            PERMISSION_WRITE_HYDRATION,
            PERMISSION_READ_BACKGROUND,
            PERMISSION_READ_HISTORY,
        )

        fun clientIdPrefix(bottleName: String): String = "bottle:$bottleName:"

        internal fun computeEndTime(startTime: Instant, now: Instant): Instant {
            val nominalEnd = startTime.plusSeconds(60)
            val clamped = if (nominalEnd.isAfter(now)) now else nominalEnd
            return if (clamped.isAfter(startTime)) clamped else startTime.plusSeconds(1)
        }
    }
}
