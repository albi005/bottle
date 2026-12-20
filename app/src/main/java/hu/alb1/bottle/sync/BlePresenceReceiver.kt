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

        val currentHour = LocalTime.now().hour
        if (prefs.quietHoursEnabled && isQuietHour(currentHour)) {
            Log.d(TAG, "Skipping passive background wake during quiet hours ($currentHour:xx)")
            return
        }

        Log.d(TAG, "PendingIntent BLE broadcast received with ${results.size} scan result(s)")

        val nowSec = Instant.now().epochSecond
        val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
        val cooldownSec = effectiveCooldownSeconds(prefs.backgroundSyncIntervalMinutes)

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

        val eligible = freshestByName.filter { (bleName, _) ->
            val lastAttempt = container.appPreferences.getLastBgSyncAttemptEpochSec(bleName)
            nowSec - lastAttempt >= cooldownSec
        }
        if (eligible.isEmpty()) {
            Log.d(TAG, "Skipping background wake (within ${cooldownSec}s cooldown)")
            return
        }

        val pendingResult = goAsync()
        container.appScope.launch {
            try {
                // Stay safely within Android's ~10s BroadcastReceiver execution budget.
                withTimeoutOrNull(8.5.seconds) {
                    for ((bleName, freshestResult) in eligible) {
                        val bottle = container.database.bottleDao().getByName(bleName) ?: continue
                        val lastSynced = bottle.lastSyncedEpochSec ?: 0L
                        if (nowSec - lastSynced < cooldownSec) {
                            Log.d(TAG, "Skipping background wake for $bleName (synced ${nowSec - lastSynced}s ago)")
                            continue
                        }
                        val ageMs = ((nowElapsedNanos - freshestResult.timestampNanos) / 1_000_000L).coerceAtLeast(0L)
                        val directDevice = if (ageMs <= FRESH_RESULT_MAX_AGE_MS) freshestResult.device else null

                        container.appPreferences.recordBgSyncAttempt(bleName, nowSec)
                        Log.i(
                            TAG,
                            "Hardware BLE wake for $bleName (${freshestResult.device.address}, age=${ageMs}ms); starting background sync"
                        )
                        container.syncCoordinator.syncBottle(
                            bleName = bleName,
                            knownDevice = directDevice,
                            isBackground = true,
                            scanTimeout = 4.seconds,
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
