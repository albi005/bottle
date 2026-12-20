package hu.alb1.bottle.sync

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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

        val app = context.applicationContext as? BottleApplication ?: return
        val container = app.container

        val nowSec = Instant.now().epochSecond
        val candidates = results.mapNotNull { sr ->
            val dev = sr.device ?: return@mapNotNull null
            val name = sr.scanRecord?.deviceName ?: runCatching {
                @Suppress("MissingPermission")
                dev.name
            }.getOrNull()
            if (!LarqDeviceIdentity.isLarqName(name)) return@mapNotNull null
            name!! to dev
        }.distinctBy { it.first }

        if (candidates.isEmpty()) return

        val eligible = candidates.filter { (bleName, _) ->
            val lastAttempt = container.appPreferences.getLastBgSyncAttemptEpochSec(bleName)
            nowSec - lastAttempt >= COOLDOWN_SECONDS
        }
        if (eligible.isEmpty()) return

        val pendingResult = goAsync()
        container.appScope.launch {
            try {
                withTimeoutOrNull(25.seconds) {
                    for ((bleName, device) in eligible) {
                        if (container.database.bottleDao().getByName(bleName) == null) continue
                        container.appPreferences.recordBgSyncAttempt(bleName, nowSec)
                        Log.i(TAG, "Hardware BLE wake for $bleName (${device.address}); starting background sync")
                        container.syncCoordinator.syncBottle(
                            bleName = bleName,
                            knownDevice = device,
                            isBackground = true,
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
        const val COOLDOWN_SECONDS = 5 * 60L // 5 minutes between passive background wakes
    }
}
