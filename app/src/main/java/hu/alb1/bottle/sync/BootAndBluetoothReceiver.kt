package hu.alb1.bottle.sync

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import hu.alb1.bottle.BottleApplication
import kotlinx.coroutines.launch

/**
 * Re-registers the hardware-offloaded background BLE scan after device reboot, app update,
 * or when the user turns Bluetooth back on.
 */
class BootAndBluetoothReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val shouldReRegister = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> true

            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) ==
                    BluetoothAdapter.STATE_ON
            }

            else -> false
        }

        if (!shouldReRegister) return
        val app = context.applicationContext as? BottleApplication ?: return
        val pendingResult = goAsync()
        app.container.appScope.launch {
            try {
                Log.i(TAG, "Re-registering background BLE scan on ${intent.action}")
                app.container.backgroundBleScanManager.syncRegistration(force = true)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootAndBtReceiver"
    }
}
