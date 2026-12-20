package hu.alb1.bottle.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserPreferences(
    val dailyGoalMl: Int = DEFAULT_DAILY_GOAL_ML,
    val instantBackgroundScanEnabled: Boolean = true,
    val backgroundSyncIntervalMinutes: Int = DEFAULT_BG_INTERVAL_MINUTES,
    val quietHoursEnabled: Boolean = true,
    val lastBackgroundWakeEpochSec: Long? = null,
    val lastBackgroundWakeBottle: String? = null,
    val lastBackgroundWakeStatus: String? = null,
) {
    companion object {
        const val DEFAULT_DAILY_GOAL_ML = 2000
        const val DEFAULT_BG_INTERVAL_MINUTES = 60
        val BG_INTERVAL_OPTIONS_MINUTES = listOf(15, 30, 60, 120)
    }
}

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<UserPreferences> = _state.asStateFlow()

    fun setDailyGoalMl(goalMl: Int) {
        val clamped = goalMl.coerceIn(500, 6000)
        prefs.edit().putInt(KEY_DAILY_GOAL_ML, clamped).apply()
        _state.value = loadState()
    }

    fun setInstantBackgroundScanEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INSTANT_BG_SCAN, enabled).apply()
        _state.value = loadState()
    }

    fun setBackgroundSyncIntervalMinutes(minutes: Int) {
        val clamped = minutes.coerceIn(15, 240)
        prefs.edit().putInt(KEY_BG_INTERVAL_MIN, clamped).apply()
        _state.value = loadState()
    }

    fun setQuietHoursEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_QUIET_HOURS_ENABLED, enabled).apply()
        _state.value = loadState()
    }

    fun getLastBgSyncAttemptEpochSec(bleName: String): Long =
        prefs.getLong("$KEY_LAST_BG_ATTEMPT_PREFIX$bleName", 0L)

    fun recordBgSyncAttempt(bleName: String, epochSec: Long) {
        prefs.edit()
            .putLong("$KEY_LAST_BG_ATTEMPT_PREFIX$bleName", epochSec)
            .apply()
    }

    fun recordBgWakeTelemetry(bleName: String, epochSec: Long, status: String) {
        prefs.edit()
            .putLong(KEY_LAST_BG_WAKE_EPOCH, epochSec)
            .putString(KEY_LAST_BG_WAKE_BOTTLE, bleName)
            .putString(KEY_LAST_BG_WAKE_STATUS, status)
            .apply()
        _state.value = loadState()
    }

    private fun loadState(): UserPreferences {
        val wakeSec = prefs.getLong(KEY_LAST_BG_WAKE_EPOCH, 0L).takeIf { it > 0L }
        return UserPreferences(
            dailyGoalMl = prefs.getInt(KEY_DAILY_GOAL_ML, UserPreferences.DEFAULT_DAILY_GOAL_ML),
            instantBackgroundScanEnabled = prefs.getBoolean(KEY_INSTANT_BG_SCAN, true),
            backgroundSyncIntervalMinutes = prefs.getInt(
                KEY_BG_INTERVAL_MIN,
                UserPreferences.DEFAULT_BG_INTERVAL_MINUTES,
            ),
            quietHoursEnabled = prefs.getBoolean(KEY_QUIET_HOURS_ENABLED, true),
            lastBackgroundWakeEpochSec = wakeSec,
            lastBackgroundWakeBottle = prefs.getString(KEY_LAST_BG_WAKE_BOTTLE, null),
            lastBackgroundWakeStatus = prefs.getString(KEY_LAST_BG_WAKE_STATUS, null),
        )
    }

    companion object {
        private const val PREFS_NAME = "bottle_prefs"
        private const val KEY_DAILY_GOAL_ML = "daily_goal_ml"
        private const val KEY_INSTANT_BG_SCAN = "instant_bg_scan"
        private const val KEY_BG_INTERVAL_MIN = "bg_sync_interval_min"
        private const val KEY_QUIET_HOURS_ENABLED = "bg_quiet_hours_enabled"
        private const val KEY_LAST_BG_ATTEMPT_PREFIX = "last_bg_attempt_"
        private const val KEY_LAST_BG_WAKE_EPOCH = "last_bg_wake_epoch"
        private const val KEY_LAST_BG_WAKE_BOTTLE = "last_bg_wake_bottle"
        private const val KEY_LAST_BG_WAKE_STATUS = "last_bg_wake_status"
    }
}
