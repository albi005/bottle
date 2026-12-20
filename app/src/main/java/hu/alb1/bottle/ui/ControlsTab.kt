package hu.alb1.bottle.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import hu.alb1.bottle.R
import hu.alb1.bottle.ble.CapSettingsSnapshot
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.UserPreferences
import hu.alb1.bottle.health.HealthPermissionState
import hu.alb1.bottle.proto.CapColor
import hu.alb1.bottle.proto.CapDoNotDisturbSettings
import hu.alb1.bottle.proto.CapEnumDoNotDisturbState
import hu.alb1.bottle.proto.CapEnumHydroReminderState
import hu.alb1.bottle.proto.CapHydroReminderSettings
import hu.alb1.bottle.proto.CapPowerSavingMode
import java.util.Locale
import kotlin.math.abs

private data class ColorPreset(val name: String, val color: Color, val capColor: CapColor)

private val LED_COLOR_PRESETS = listOf(
    ColorPreset("Cyan", Color(0xFF00D4FF), CapColor(red = 0f, green = 0.83f, blue = 1f, alpha = 1f)),
    ColorPreset("Blue", Color(0xFF2962FF), CapColor(red = 0.16f, green = 0.38f, blue = 1f, alpha = 1f)),
    ColorPreset("Mint", Color(0xFF00E676), CapColor(red = 0f, green = 0.9f, blue = 0.46f, alpha = 1f)),
    ColorPreset("Violet", Color(0xFFAA00FF), CapColor(red = 0.67f, green = 0f, blue = 1f, alpha = 1f)),
    ColorPreset("Amber", Color(0xFFFFAB00), CapColor(red = 1f, green = 0.67f, blue = 0f, alpha = 1f)),
    ColorPreset("White", Color(0xFFFFFFFF), CapColor(red = 1f, green = 1f, blue = 1f, alpha = 1f)),
)

@Composable
fun ControlsTab(
    bottle: BottleEntity,
    capSettings: CapSettingsSnapshot?,
    preferences: UserPreferences,
    isBgScanRegistered: Boolean,
    healthPermissions: HealthPermissionState,
    canSyncBle: Boolean,
    busy: Boolean,
    onRefreshCapSettings: () -> Unit,
    onSetPowerSaving: (Boolean) -> Unit,
    onSaveHydroReminder: (CapHydroReminderSettings) -> Unit,
    onSaveDoNotDisturb: (CapDoNotDisturbSettings) -> Unit,
    onSyncClock: () -> Unit,
    onSetDailyGoalMl: (Int) -> Unit,
    onSetInstantBgScan: (Boolean) -> Unit,
    onSetBgSyncIntervalMinutes: (Int) -> Unit,
    onSetQuietHoursEnabled: (Boolean) -> Unit,
    onRequestHealthPermissions: () -> Unit,
    onPushHealthConnect: () -> Unit,
    onUnpair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "power_and_clock") {
            PowerAndClockCard(
                bottle = bottle,
                capSettings = capSettings,
                enabled = canSyncBle && !busy,
                onRefresh = onRefreshCapSettings,
                onSetPowerSaving = onSetPowerSaving,
                onSyncClock = onSyncClock,
            )
        }

        item(key = "hydro_reminder") {
            HydrationReminderCard(
                current = capSettings?.hydroReminder,
                enabled = canSyncBle && !busy,
                onSave = onSaveHydroReminder,
            )
        }

        item(key = "dnd") {
            DoNotDisturbCard(
                current = capSettings?.doNotDisturb,
                enabled = canSyncBle && !busy,
                onSave = onSaveDoNotDisturb,
            )
        }

        item(key = "bg_and_health") {
            BackgroundAndHealthCard(
                preferences = preferences,
                isBgScanRegistered = isBgScanRegistered,
                healthPermissions = healthPermissions,
                busy = busy,
                onSetDailyGoalMl = onSetDailyGoalMl,
                onSetInstantBgScan = onSetInstantBgScan,
                onSetBgSyncIntervalMinutes = onSetBgSyncIntervalMinutes,
                onSetQuietHoursEnabled = onSetQuietHoursEnabled,
                onRequestHealthPermissions = onRequestHealthPermissions,
                onPushHealthConnect = onPushHealthConnect,
            )
        }

        item(key = "hardware") {
            HardwareInfoCard(
                bottle = bottle,
                capSettings = capSettings,
                onUnpair = onUnpair,
            )
        }
    }
}

@Composable
private fun PowerAndClockCard(
    bottle: BottleEntity,
    capSettings: CapSettingsSnapshot?,
    enabled: Boolean,
    onRefresh: () -> Unit,
    onSetPowerSaving: (Boolean) -> Unit,
    onSyncClock: () -> Unit,
) {
    val powerSavingOn = capSettings?.uiState?.powerSavingMode == CapPowerSavingMode.POWER_SAVING_MODE_ON

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionTitle(R.drawable.ms_eco, "Cap Mode & Clock")
                TextButton(onClick = onRefresh, enabled = enabled) {
                    Text("Refresh")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Power Saving / Travel Mode", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Pauses automatic 2-hour UV self-cleaning cycles.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = powerSavingOn,
                    onCheckedChange = onSetPowerSaving,
                    enabled = enabled,
                )
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Cap RTC Clock", style = MaterialTheme.typography.bodyMedium)
                    val driftText = capSettings?.capTimeMs?.let { capMs ->
                        val driftSec = (capMs - capSettings.phoneTimeMsAtRead) / 1000.0
                        val sign = if (driftSec >= 0) "+" else ""
                        if (abs(driftSec) < 2.0) "In sync (${String.format(Locale.US, "%s%.1fs", sign, driftSec)})"
                        else "Drift: ${String.format(Locale.US, "%s%.1fs", sign, driftSec)}"
                    } ?: "Tap Refresh to read cap clock"
                    Text(
                        driftText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                FilledTonalButton(onClick = onSyncClock, enabled = enabled) {
                    Icon(painter = painterResource(R.drawable.ms_schedule), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Sync Clock")
                }
            }

            capSettings?.tofSettings?.let { tof ->
                Text(
                    "ToF settings: ${tof.bottleSizeInMilliliter}ml • interval=${tof.triggerIntervalInSec}s • display=${tof.mode.name.removePrefix("DISPLAY_MODE_")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun HydrationReminderCard(
    current: CapHydroReminderSettings?,
    enabled: Boolean,
    onSave: (CapHydroReminderSettings) -> Unit,
) {
    var state by remember(current) { mutableStateOf(current?.state ?: CapEnumHydroReminderState.REMINDER_STATE_OFF) }
    var intervalSec by remember(current) { mutableIntStateOf(current?.intervalInSec?.takeIf { it > 0 } ?: 7200) }
    var startSec by remember(current) { mutableIntStateOf(current?.startTimeInSec?.takeIf { it > 0 } ?: (8 * 3600)) }
    var stopSec by remember(current) { mutableIntStateOf(current?.stopTimeInSec?.takeIf { it > 0 } ?: (22 * 3600)) }
    var selectedColorIdx by remember(current) {
        mutableIntStateOf(findClosestColorPresetIndex(current?.color))
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionTitle(R.drawable.ms_notifications_active, "Hydration Reminder Ring")

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    CapEnumHydroReminderState.REMINDER_STATE_OFF to "Off",
                    CapEnumHydroReminderState.REMINDER_STATE_INTERVAL_FIXED to "Fixed",
                    CapEnumHydroReminderState.REMINDER_STATE_INTERVAL_ADAPTIVE to "Adaptive",
                ).forEach { (option, label) ->
                    FilterChip(
                        selected = state == option,
                        onClick = { state = option },
                        label = { Text(label) },
                    )
                }
            }

            if (state != CapEnumHydroReminderState.REMINDER_STATE_OFF) {
                Text("Interval", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1800 to "30m", 3600 to "1h", 7200 to "2h", 10800 to "3h").forEach { (sec, label) ->
                        FilterChip(
                            selected = intervalSec == sec,
                            onClick = { intervalSec = sec },
                            label = { Text(label) },
                        )
                    }
                }

                Text("Active Window", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        Triple(7 * 3600, 21 * 3600, "07–21"),
                        Triple(8 * 3600, 22 * 3600, "08–22"),
                        Triple(9 * 3600, 23 * 3600, "09–23"),
                    ).forEach { (s, e, label) ->
                        FilterChip(
                            selected = startSec == s && stopSec == e,
                            onClick = {
                                startSec = s
                                stopSec = e
                            },
                            label = { Text(label) },
                        )
                    }
                }

                Text("LED Ring Color", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LED_COLOR_PRESETS.forEachIndexed { idx, preset ->
                        val isSelected = idx == selectedColorIdx
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(preset.color)
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                    shape = CircleShape,
                                )
                                .clickable { selectedColorIdx = idx },
                        )
                    }
                }
            }

            Button(
                onClick = {
                    onSave(
                        CapHydroReminderSettings(
                            state = state,
                            startTimeInSec = startSec,
                            stopTimeInSec = stopSec,
                            intervalInSec = intervalSec,
                            color = LED_COLOR_PRESETS[selectedColorIdx].capColor,
                        )
                    )
                },
                enabled = enabled,
            ) {
                Text("Apply to Cap")
            }
        }
    }
}

@Composable
private fun DoNotDisturbCard(
    current: CapDoNotDisturbSettings?,
    enabled: Boolean,
    onSave: (CapDoNotDisturbSettings) -> Unit,
) {
    var state by remember(current) { mutableStateOf(current?.state ?: CapEnumDoNotDisturbState.DO_NOT_DISTURB_STATE_OFF) }
    var startSec by remember(current) { mutableIntStateOf(current?.startTimeInSec?.takeIf { it > 0 } ?: (22 * 3600)) }
    var stopSec by remember(current) { mutableIntStateOf(current?.stopTimeInSec?.takeIf { it > 0 } ?: (8 * 3600)) }
    var snoozeMin by remember(current) { mutableIntStateOf(current?.snoozeTimeInMinutes ?: 0) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionTitle(R.drawable.ms_bedtime, "Do Not Disturb")

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    CapEnumDoNotDisturbState.DO_NOT_DISTURB_STATE_OFF to "Off",
                    CapEnumDoNotDisturbState.DO_NOT_DISTURB_STATE_AUTO to "Scheduled",
                    CapEnumDoNotDisturbState.DO_NOT_DISTURB_STATE_ON to "Always On",
                ).forEach { (option, label) ->
                    FilterChip(
                        selected = state == option,
                        onClick = { state = option },
                        label = { Text(label) },
                    )
                }
            }

            if (state == CapEnumDoNotDisturbState.DO_NOT_DISTURB_STATE_AUTO) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        Triple(21 * 3600, 7 * 3600, "21–07"),
                        Triple(22 * 3600, 8 * 3600, "22–08"),
                        Triple(23 * 3600, 8 * 3600, "23–08"),
                    ).forEach { (s, e, label) ->
                        FilterChip(
                            selected = startSec == s && stopSec == e,
                            onClick = {
                                startSec = s
                                stopSec = e
                            },
                            label = { Text(label) },
                        )
                    }
                }
            }

            Button(
                onClick = {
                    onSave(
                        CapDoNotDisturbSettings(
                            state = state,
                            startTimeInSec = startSec,
                            stopTimeInSec = stopSec,
                            snoozeTimeInMinutes = snoozeMin,
                        )
                    )
                },
                enabled = enabled,
            ) {
                Text("Save DND")
            }
        }
    }
}

@Composable
private fun BackgroundAndHealthCard(
    preferences: UserPreferences,
    isBgScanRegistered: Boolean,
    healthPermissions: HealthPermissionState,
    busy: Boolean,
    onSetDailyGoalMl: (Int) -> Unit,
    onSetInstantBgScan: (Boolean) -> Unit,
    onSetBgSyncIntervalMinutes: (Int) -> Unit,
    onSetQuietHoursEnabled: (Boolean) -> Unit,
    onRequestHealthPermissions: () -> Unit,
    onPushHealthConnect: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionTitle(R.drawable.ms_favorite, "App, Background & Health Connect")

            Text("Daily Hydration Goal", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1500, 2000, 2500, 3000).forEach { goal ->
                    FilterChip(
                        selected = preferences.dailyGoalMl == goal,
                        onClick = { onSetDailyGoalMl(goal) },
                        label = { Text("${goal}ml") },
                    )
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Passive Background BLE Sync", style = MaterialTheme.typography.bodyMedium)
                    val statusLine = buildString {
                        append(if (isBgScanRegistered) "Hardware batch filter active" else "Inactive")
                        preferences.lastBackgroundWakeEpochSec?.let {
                            append(" • Last wake ${formatShortTime(it)}")
                            preferences.lastBackgroundWakeStatus?.let { status ->
                                append(" ($status)")
                            }
                        }
                    }
                    Text(
                        statusLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = preferences.instantBackgroundScanEnabled,
                    onCheckedChange = onSetInstantBgScan,
                )
            }

            if (preferences.instantBackgroundScanEnabled) {
                Text(
                    "Sync Cooldown (while bottle is nearby)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    UserPreferences.BG_INTERVAL_OPTIONS_MINUTES.forEach { mins ->
                        val label = if (mins >= 60) "${mins / 60}h" else "${mins}m"
                        FilterChip(
                            selected = preferences.backgroundSyncIntervalMinutes == mins,
                            onClick = { onSetBgSyncIntervalMinutes(mins) },
                            label = { Text(label) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Quiet Hours (23:00–07:00)", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Pause passive background syncs overnight to save bottle battery.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = preferences.quietHoursEnabled,
                        onCheckedChange = onSetQuietHoursEnabled,
                    )
                }
            }

            Text(
                "Periodic WorkManager fallback: every 4 hours (battery not low).",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            Text("Health Connect Permissions", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "Core: ${ok(healthPermissions.hasCorePermissions)} • Background: ${ok(healthPermissions.hasBackgroundPermission)} • History: ${ok(healthPermissions.hasHistoryPermission)}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRequestHealthPermissions) {
                    Text("Permissions")
                }
                FilledTonalButton(
                    onClick = onPushHealthConnect,
                    enabled = healthPermissions.hasCorePermissions && !busy,
                ) {
                    Text("Re-sync HC Now")
                }
            }
        }
    }
}

@Composable
private fun HardwareInfoCard(
    bottle: BottleEntity,
    capSettings: CapSettingsSnapshot?,
    onUnpair: () -> Unit,
) {
    val isRpa = LarqDeviceIdentity.isResolvablePrivateAddress(bottle.lastMacAddress)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("Hardware", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("BLE Name: ${bottle.bleName}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            bottle.serialHex?.let {
                Text("Serial: $it", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            bottle.firmwareRevision?.let {
                Text("Firmware: $it", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            Text("Bottle Size: ${bottle.bottleSizeMl} ml", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            bottle.lastMacAddress?.let { mac ->
                Text(
                    "Last MAC: $mac${if (isRpa) " (RPA)" else ""}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
            bottle.companionAssociationId?.let { id ->
                Text("Companion Assoc ID: $id", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            capSettings?.uiState?.let { ui ->
                Text(
                    "UI State: ${ui.state.name} / ${ui.powerSavingMode.name}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Spacer(Modifier.size(4.dp))
            TextButton(onClick = onUnpair) {
                Icon(
                    painter = painterResource(R.drawable.ms_delete),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("Unpair Bottle", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun SectionTitle(iconRes: Int, title: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
        )
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

private fun ok(granted: Boolean): String = if (granted) "OK" else "Missing"

private fun findClosestColorPresetIndex(color: CapColor?): Int {
    if (color == null) return 0
    return LED_COLOR_PRESETS.indices.minByOrNull { idx ->
        val c = LED_COLOR_PRESETS[idx].capColor
        val dr = c.red - color.red
        val dg = c.green - color.green
        val db = c.blue - color.blue
        dr * dr + dg * dg + db * db
    } ?: 0
}
