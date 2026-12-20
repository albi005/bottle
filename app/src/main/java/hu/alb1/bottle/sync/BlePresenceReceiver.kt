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

        Log.d(TAG, "PendingIntent BLE broadcast received with ${results.size} scan result(s)")

        val app = context.applicationContext as? BottleApplication ?: return
        val container = app.container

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

        val eligible = freshestByName.filter { (bleName, _) ->
            val lastAttempt = container.appPreferences.getLastBgSyncAttemptEpochSec(bleName)
            nowSec - lastAttempt >= COOLDOWN_SECONDS
        }
        if (eligible.isEmpty()) {
            Log.d(TAG, "Skipping background wake (within ${COOLDOWN_SECONDS}s cooldown)")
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
                        if (nowSec - lastSynced < COOLDOWN_SECONDS) {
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
        // 4 min cooldown (< 5 min hardware batch delay) avoids skipping cycles due to alarm jitter.
        const val COOLDOWN_SECONDS = 4 * 60L
        private const val FRESH_RESULT_MAX_AGE_MS = 60_000L
    }
}
