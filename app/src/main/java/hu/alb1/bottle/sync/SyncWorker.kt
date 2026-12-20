package hu.alb1.bottle.sync

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import hu.alb1.bottle.BottleApplication
import java.time.LocalTime
import java.util.concurrent.TimeUnit

class SyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as BottleApplication).container
        if (!container.syncCoordinator.hasBlePermissions()) {
            Log.w(TAG, "Skipping background sync: missing BLE permissions")
            return Result.failure()
        }

        val prefs = container.appPreferences.state.value
        val currentHour = LocalTime.now().hour
        if (prefs.quietHoursEnabled && BlePresenceReceiver.isQuietHour(currentHour)) {
            Log.d(TAG, "Skipping periodic WorkManager sync during quiet hours ($currentHour:xx)")
            return Result.success()
        }

        val outcomes = container.syncCoordinator.syncAllPairedBottles(isBackground = true)
        if (outcomes.isEmpty()) {
            return Result.success()
        }

        val hasTransientFailure = outcomes.values.any { outcome ->
            outcome is SyncOutcome.Failed && outcome.isTransient
        }
        val anySucceeded = outcomes.values.any { it is SyncOutcome.Success }

        Log.i(TAG, "Background sync finished (attempt=$runAttemptCount): $outcomes")

        return when {
            anySucceeded || !hasTransientFailure -> Result.success()
            runAttemptCount < MAX_RETRIES -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        private const val TAG = "SyncWorker"
        private const val MAX_RETRIES = 3
        const val UNIQUE_WORK_NAME = "bottle_periodic_sync"

        fun schedulePeriodic(context: Context, intervalHours: Long = 4L) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(intervalHours, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
