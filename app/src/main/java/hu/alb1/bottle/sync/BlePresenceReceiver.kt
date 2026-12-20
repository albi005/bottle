package hu.alb1.bottle.sync

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import hu.alb1.bottle.BottleApplication
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScanProfile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalTime
import kotlin.time.Duration.Companion.seconds

/**
 * Receives hardware-offloaded BLE scan matches from [android.bluetooth.le.BluetoothLeScanner]
 * whenever a paired LARQ bottle advertises nearby — even when the app is killed and even after
 * the cap rotates its Resolvable Private Address (RPA).
 */
class BlePresenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_BOTTLE_FOUND) return

        val errorCode = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, -1)
        if (errorCode != -1) {
            Log.w(TAG, "PendingIntent BLE scan reported errorCode=$errorCode")
            return
        }

        val results = intent.getParcelableArrayListExtra(
            BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
            ScanResult::class.java,
        ) ?: return

        val app = context.applicationContext as? BottleApplication ?: return
        val container = app.container
        val prefs = container.appPreferences.state.value

        if (!prefs.instantBackgroundScanEnabled) return

        val nowSec = Instant.now().epochSecond
        val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()

        // Keep the newest ScanResult per bottle so batched results always use the latest RPA MAC.
        val freshestByName = results
            .mapNotNull { sr ->
                val dev = sr.device ?: return@mapNotNull null
                val name = sr.scanRecord?.deviceName ?: runCatching {
                    @Suppress("MissingPermission")
                    dev.name
                }.getOrNull()
                if (!LarqDeviceIdentity.isLarqName(name)) return@mapNotNull null
                name!! to sr
            }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, list) -> list.maxBy { it.timestampNanos } }

        if (freshestByName.isEmpty()) return

        val currentHour = LocalTime.now().hour
        if (prefs.quietHoursEnabled && isQuietHour(currentHour)) {
            Log.d(TAG, "Skipping passive background wake during quiet hours ($currentHour:xx)")
            container.appPreferences.recordBgWakeTelemetry(
                bleName = freshestByName.keys.first(),
                epochSec = nowSec,
                status = "skipped (quiet hours)",
            )
            return
        }

        Log.d(TAG, "PendingIntent BLE broadcast received with ${results.size} scan result(s)")

        val cooldownSec = effectiveCooldownSeconds(prefs.backgroundSyncIntervalMinutes)
        val pendingResult = goAsync()
        container.appScope.launch {
            try {
                for ((bleName, freshestResult) in freshestByName) {
                    val bottle = container.database.bottleDao().getByName(bleName) ?: continue
                    val lastSynced = bottle.lastSyncedEpochSec ?: 0L
                    val sinceSyncSec = nowSec - lastSynced
                    if (sinceSyncSec < cooldownSec) {
                        val minsAgo = (sinceSyncSec / 60L).coerceAtLeast(0L)
                        Log.d(TAG, "Skipping background wake for $bleName (synced ${sinceSyncSec}s ago)")
                        container.appPreferences.recordBgWakeTelemetry(
                            bleName = bleName,
                            epochSec = nowSec,
                            status = "skipped (synced ${minsAgo}m ago)",
                        )
                        continue
                    }

                    val lastAttempt = container.appPreferences.getLastBgSyncAttemptEpochSec(bleName)
                    if (nowSec - lastAttempt < FAILED_ATTEMPT_BACKOFF_SEC) {
                        Log.d(TAG, "Skipping background wake for $bleName (within ${FAILED_ATTEMPT_BACKOFF_SEC}s retry backoff)")
                        container.appPreferences.recordBgWakeTelemetry(
                            bleName = bleName,
                            epochSec = nowSec,
                            status = "skipped (retry backoff)",
                        )
                        continue
                    }

                    val ageMs = ((nowElapsedNanos - freshestResult.timestampNanos) / 1_000_000L).coerceAtLeast(0L)
                    val directDevice = if (ageMs <= FRESH_RESULT_MAX_AGE_MS) freshestResult.device else null

                    container.appPreferences.recordBgSyncAttempt(bleName, nowSec)
                    Log.i(
                        TAG,
                        "Hardware BLE wake for $bleName (${freshestResult.device.address}, age=${ageMs}ms, direct=${directDevice != null}); starting background sync"
                    )

                    // Stay safely within Android's ~10s BroadcastReceiver execution budget.
                    // Use a fast LOW_LATENCY scan (3.5s) when the batched RPA is stale so we grab
                    // the cap's current address in ~1.6s instead of burning 15s+ in LOW_POWER.
                    val outcome = withTimeoutOrNull(8.5.seconds) {
                        container.syncCoordinator.syncBottle(
                            bleName = bleName,
                            knownDevice = directDevice,
                            isBackground = true,
                            scanTimeout = 3.5.seconds,
                            scanProfile = ScanProfile.LOW_LATENCY,
                            connectTimeout = 4.seconds,
                            connectAttempts = 1,
                        )
                    }

                    if (outcome == null) {
                        Log.w(TAG, "Background sync for $bleName hit 8.5s receiver budget; cancelling cleanly")
                        container.syncCoordinator.cancelInFlightSync(bleName)
                        container.appPreferences.recordBgWakeTelemetry(
                            bleName = bleName,
                            epochSec = nowSec,
                            status = "timed out (will retry)",
                        )
                    } else {
                        val summary = when (outcome) {
                            is SyncOutcome.Success ->
                                if (outcome.fetchedLogs > 0) "synced (+${outcome.fetchedLogs} ToF)"
                                else "synced (up to date)"
                            SyncOutcome.NotFound -> "bottle busy/away (will retry)"
                            SyncOutcome.BluetoothDisabled -> "BT off"
                            SyncOutcome.MissingPermissions -> "missing perms"
                            is SyncOutcome.Failed -> "failed (will retry)"
                        }
                        container.appPreferences.recordBgWakeTelemetry(
                            bleName = bleName,
                            epochSec = nowSec,
                            status = summary,
                        )
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BlePresenceReceiver"
        const val ACTION_BOTTLE_FOUND = "hu.alb1.bottle.action.BLE_BOTTLE_FOUND"
        private const val FRESH_RESULT_MAX_AGE_MS = 60_000L
        internal const val FAILED_ATTEMPT_BACKOFF_SEC = 5 * 60L
        const val QUIET_START_HOUR = 23
        const val QUIET_END_HOUR = 7

        /** Returns true during overnight quiet hours (`23:00` through `06:59` local time). */
        internal fun isQuietHour(hourOfDay: Int): Boolean =
            hourOfDay >= QUIET_START_HOUR || hourOfDay < QUIET_END_HOUR

        /**
         * Subtracts a 60s jitter margin from the configured interval so hardware batch alarms
         * firing a few seconds early don't skip an entire sync cycle.
         */
        internal fun effectiveCooldownSeconds(intervalMinutes: Int): Long =
            (intervalMinutes.coerceAtLeast(15) * 60L) - 60L
    }
}
