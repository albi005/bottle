package hu.alb1.bottle.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import hu.alb1.bottle.BottleApplication
import hu.alb1.bottle.MainActivity
import hu.alb1.bottle.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Lightweight `connectedDevice` foreground service that keeps [BleAdvLogger] alive while the
 * screen is off so advertisements can be correlated against sip/ToF data over hours.
 */
class BleAdvLoggerService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? BottleApplication ?: run {
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    app.container.bleAdvLogger.stop()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            else -> {
                val targetName = intent?.getStringExtra(EXTRA_BOTTLE_NAME)
                val modeName = intent?.getStringExtra(EXTRA_SCAN_MODE)
                val typeName = intent?.getStringExtra(EXTRA_SCAN_TYPE)
                val mode = AdvLogScanMode.entries.firstOrNull { it.name == modeName }
                    ?: app.container.bleAdvLogger.state.value.scanMode
                val scanType = AdvLogScanType.entries.firstOrNull { it.name == typeName }
                    ?: app.container.bleAdvLogger.state.value.scanType

                ensureChannel()
                val notification = buildNotification(targetName, mode, scanType)
                try {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "startForeground failed: ${t.message}")
                    stopSelf()
                    return START_NOT_STICKY
                }

                serviceScope.launch {
                    app.container.bleAdvLogger.start(targetName, mode, scanType)
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        val app = application as? BottleApplication
        app?.container?.appScope?.launch {
            app.container.bleAdvLogger.stop()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService<NotificationManager>() ?: return
        val existing = nm.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "BLE Advertisement Logger",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the diagnostic BLE advertisement logger running with the screen off."
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(
        targetName: String?,
        mode: AdvLogScanMode,
        scanType: AdvLogScanType,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BleAdvLoggerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val targetLabel = targetName ?: "LARQ bottles"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ms_bluetooth_searching)
            .setContentTitle("Logging BLE ads ($targetLabel)")
            .setContentText("${mode.label} • ${scanType.label} • ble_adv_log.csv")
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "BleAdvLoggerService"
        private const val CHANNEL_ID = "ble_adv_logger"
        private const val NOTIFICATION_ID = 4209
        const val ACTION_START = "hu.alb1.bottle.action.START_ADV_LOGGER"
        const val ACTION_STOP = "hu.alb1.bottle.action.STOP_ADV_LOGGER"
        const val EXTRA_BOTTLE_NAME = "bottle_name"
        const val EXTRA_SCAN_MODE = "scan_mode"
        const val EXTRA_SCAN_TYPE = "scan_type"

        fun start(context: Context, bottleName: String?, mode: AdvLogScanMode, scanType: AdvLogScanType) {
            val intent = Intent(context, BleAdvLoggerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_BOTTLE_NAME, bottleName)
                putExtra(EXTRA_SCAN_MODE, mode.name)
                putExtra(EXTRA_SCAN_TYPE, scanType.name)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BleAdvLoggerService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
