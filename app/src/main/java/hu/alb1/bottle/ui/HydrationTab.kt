package hu.alb1.bottle.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import hu.alb1.bottle.R
import hu.alb1.bottle.ble.CapSettingsSnapshot
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.health.HealthSyncResult
import hu.alb1.bottle.proto.CapEnumUiState
import hu.alb1.bottle.proto.CapEnumUvActivationMode
import hu.alb1.bottle.sync.BottleSyncStage
import kotlin.math.roundToInt

@Composable
fun HydrationTab(
    bottle: BottleEntity,
    stats: BottleDashboardStats,
    dailyGoalMl: Int,
    stage: BottleSyncStage,
    controlStatus: String?,
    capSettings: CapSettingsSnapshot?,
    isConnected: Boolean,
    canSyncBle: Boolean,
    onSyncNow: () -> Unit,
    onDisconnect: () -> Unit,
    onMeasureNow: () -> Unit,
    onTriggerUv: (CapEnumUvActivationMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val busy = stage.isActiveSync() || controlStatus != null

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "hero") {
            HydrationHeroCard(
                bottle = bottle,
                stats = stats,
                dailyGoalMl = dailyGoalMl,
                stage = stage,
                controlStatus = controlStatus,
                capSettings = capSettings,
                isConnected = isConnected,
                canSyncBle = canSyncBle,
                busy = busy,
                onSyncNow = onSyncNow,
                onDisconnect = onDisconnect,
                onMeasureNow = onMeasureNow,
            )
        }

        item(key = "uv_quick") {
            QuickUvCard(
                uiState = capSettings?.uiState?.state,
                enabled = canSyncBle && !busy,
                onTriggerUv = onTriggerUv,
            )
        }

        if (stats.last7Days.isNotEmpty()) {
            item(key = "chart_7d") {
                SevenDayHydrationCard(
                    bars = stats.last7Days,
                    dailyGoalMl = dailyGoalMl,
                )
            }
        }

        item(key = "sips_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Recent Sips",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${stats.recentSips.size} shown",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (stats.recentSips.isEmpty()) {
            item(key = "sips_empty") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "No sips detected yet. Sync your bottle after taking a drink.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else {
            items(stats.recentSips, key = { it.timestamp }) { sip ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp, horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        formatFullTime(sip.timestamp),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        "${sip.volumeMl.roundToInt()} ml",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
            }
        }
    }
}

@Composable
private fun HydrationHeroCard(
    bottle: BottleEntity,
    stats: BottleDashboardStats,
    dailyGoalMl: Int,
    stage: BottleSyncStage,
    controlStatus: String?,
    capSettings: CapSettingsSnapshot?,
    isConnected: Boolean,
    canSyncBle: Boolean,
    busy: Boolean,
    onSyncNow: () -> Unit,
    onDisconnect: () -> Unit,
    onMeasureNow: () -> Unit,
) {
    val goalFraction = (stats.todayTotalMl.toFloat() / dailyGoalMl.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
    val animatedGoal by animateFloatAsState(
        targetValue = goalFraction,
        animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
        label = "goalProgress",
    )

    val levelFraction = ((stats.estimatedCurrentMl ?: 0).toFloat() / bottle.bottleSizeMl.coerceAtLeast(1).toFloat())
        .coerceIn(0f, 1f)
    val animatedLevel by animateFloatAsState(
        targetValue = levelFraction,
        animationSpec = tween(durationMillis = 600, easing = FastOutSlowInEasing),
        label = "bottleLevel",
    )

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            bottle.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (isConnected) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    "● Live",
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                    val meta = buildList {
                        bottle.lastSyncedEpochSec?.let { add("Synced ${formatShortTime(it)}") } ?: add("Not synced yet")
                        capSettings?.uiState?.state?.let { add(formatUiState(it)) }
                    }.joinToString(" • ")
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                bottle.batteryPercent?.let { pct ->
                    AssistChip(
                        onClick = {},
                        leadingIcon = {
                            Icon(
                                painter = painterResource(batteryIconFor(pct)),
                                contentDescription = "Battery",
                                modifier = Modifier.size(16.dp),
                            )
                        },
                        label = { Text("$pct%") },
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HydrationRing(
                    progress = animatedGoal,
                    todayMl = stats.todayTotalMl,
                    goalMl = dailyGoalMl,
                    sipCount = stats.todaySipCount,
                    modifier = Modifier.size(132.dp),
                )

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Bottle Level",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stats.estimatedCurrentMl?.let { "~$it / ${bottle.bottleSizeMl} ml" } ?: "—",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    LinearProgressIndicator(
                        progress = { animatedLevel },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(999.dp)),
                    )
                    OutlinedButton(
                        onClick = onMeasureNow,
                        enabled = canSyncBle && !busy,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ms_straighten),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Measure Now", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }

            SyncStatusBanner(stage = stage, controlStatus = controlStatus)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onSyncNow,
                    enabled = canSyncBle && !busy,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ms_sync),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (stage.isActiveSync()) "Syncing…" else "Sync Now")
                }
                if (isConnected && !busy) {
                    TextButton(onClick = onDisconnect) {
                        Icon(
                            painter = painterResource(R.drawable.ms_link_off),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Disconnect")
                    }
                }
            }
        }
    }
}

@Composable
private fun HydrationRing(
    progress: Float,
    todayMl: Int,
    goalMl: Int,
    sipCount: Int,
    modifier: Modifier = Modifier,
) {
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val activeColor = MaterialTheme.colorScheme.primary
    val pct = ((todayMl.toFloat() / goalMl.coerceAtLeast(1).toFloat()) * 100f).roundToInt()

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = 12.dp.toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            drawArc(
                color = activeColor,
                startAngle = -90f,
                sweepAngle = 360f * progress,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "$todayMl",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                "ml ($pct%)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "$sipCount sips",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QuickUvCard(
    uiState: CapEnumUiState?,
    enabled: Boolean,
    onTriggerUv: (CapEnumUvActivationMode) -> Unit,
) {
    val isUvRunning = uiState == CapEnumUiState.UI_STATE_UV_NORMAL ||
        uiState == CapEnumUiState.UI_STATE_UV_ADVENTURE ||
        uiState == CapEnumUiState.UI_STATE_UV_MAINTENANCE

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("UV-C Purification", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (uiState != null) {
                    Text(
                        formatUiState(uiState),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isUvRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = { onTriggerUv(CapEnumUvActivationMode.UV_ACTIVATION_STANDARD) },
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Icon(painter = painterResource(R.drawable.ms_flare), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Normal", style = MaterialTheme.typography.labelMedium)
                }
                FilledTonalButton(
                    onClick = { onTriggerUv(CapEnumUvActivationMode.UV_ACTIVATION_ADVENTURE) },
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Icon(painter = painterResource(R.drawable.ms_bolt), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Adventure", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedButton(
                    onClick = { onTriggerUv(CapEnumUvActivationMode.UV_ACTIVATION_STOP) },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(painter = painterResource(R.drawable.ms_stop_circle), contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Stop", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun SevenDayHydrationCard(
    bars: List<DailyHydrationBar>,
    dailyGoalMl: Int,
) {
    var selectedIdx by remember(bars) { mutableIntStateOf(bars.lastIndex.coerceAtLeast(0)) }
    val selectedBar = bars.getOrNull(selectedIdx)
    val maxVal = maxOf(dailyGoalMl, bars.maxOfOrNull { it.totalMl } ?: 0, 500)

    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondaryContainer
    val goalLineColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f)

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
                Text("Last 7 Days", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                if (selectedBar != null) {
                    Text(
                        "${selectedBar.date}: ${selectedBar.totalMl} ml (${selectedBar.sipCount} sips)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(110.dp),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val goalY = size.height * (1f - (dailyGoalMl.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f))
                    drawLine(
                        color = goalLineColor,
                        start = Offset(0f, goalY),
                        end = Offset(size.width, goalY),
                        strokeWidth = 1.5.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                    )

                    val slotW = size.width / bars.size.coerceAtLeast(1)
                    val barW = slotW * 0.52f
                    val radius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
                    bars.forEachIndexed { idx, bar ->
                        val frac = (bar.totalMl.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
                        val barH = (size.height * frac).coerceAtLeast(if (bar.totalMl > 0) 4.dp.toPx() else 2.dp.toPx())
                        val left = idx * slotW + (slotW - barW) / 2f
                        val top = size.height - barH
                        drawRoundRect(
                            color = if (idx == selectedIdx || bar.isToday) primaryColor else secondaryColor,
                            topLeft = Offset(left, top),
                            size = Size(barW, barH),
                            cornerRadius = radius,
                        )
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth()) {
                bars.forEachIndexed { idx, bar ->
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clickable { selectedIdx = idx },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            bar.shortLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (idx == selectedIdx) FontWeight.Bold else FontWeight.Normal,
                            color = if (idx == selectedIdx) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SyncStatusBanner(stage: BottleSyncStage, controlStatus: String?) {
    if (controlStatus != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(controlStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        return
    }
    when (stage) {
        BottleSyncStage.Idle -> {}
        BottleSyncStage.Scanning -> SyncProgressLine("Scanning for bottle…")
        BottleSyncStage.Connecting -> SyncProgressLine("Connecting over BLE…")
        BottleSyncStage.ReadingInfo -> SyncProgressLine("Reading battery & bottle settings…")
        is BottleSyncStage.DownloadingLogs -> SyncProgressLine("Downloading ToF logs (${stage.fetchedCount})…")
        is BottleSyncStage.DownloadingDebugLogs -> SyncProgressLine("Downloading debug logs (${stage.fetchedCount})…")
        BottleSyncStage.SyncingHealthConnect -> SyncProgressLine("Syncing sips to Health Connect…")
        is BottleSyncStage.Done -> {
            val hcSummary = when (val r = stage.healthSyncResult) {
                is HealthSyncResult.Synced -> "HC: +${r.inserted} ~${r.updated} -${r.deleted}"
                HealthSyncResult.MissingPermissions -> "HC skipped (grant permissions)"
                HealthSyncResult.Unavailable -> "HC unavailable"
                is HealthSyncResult.Failed -> "HC error: ${r.message}"
            }
            Text(
                "Synced ${stage.fetchedLogs} ToF, ${stage.fetchedDebugLogs} debug • $hcSummary",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        is BottleSyncStage.Failed -> {
            Text(
                stage.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun SyncProgressLine(text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
}

private fun batteryIconFor(percent: Int): Int = when {
    percent >= 90 -> R.drawable.ms_battery_full
    percent >= 60 -> R.drawable.ms_battery_5_bar
    percent >= 30 -> R.drawable.ms_battery_3_bar
    else -> R.drawable.ms_battery_1_bar
}

internal fun formatUiState(state: CapEnumUiState): String = when (state) {
    CapEnumUiState.UI_STATE_ON -> "Idle"
    CapEnumUiState.UI_STATE_UV_NORMAL -> "UV Normal"
    CapEnumUiState.UI_STATE_UV_ADVENTURE -> "UV Adventure"
    CapEnumUiState.UI_STATE_UV_MAINTENANCE -> "UV Self-Clean"
    CapEnumUiState.UI_STATE_CHARGING -> "Charging"
    CapEnumUiState.UI_STATE_CHARGED -> "Charged"
    CapEnumUiState.UI_STATE_BATTERY_LOW -> "Battery Low"
    CapEnumUiState.UI_STATE_UV_INTERLOCK -> "Cap Off (Interlock)"
    CapEnumUiState.UI_STATE_LOCKED -> "Travel Locked"
    CapEnumUiState.UI_STATE_TOF_MEASUREMENT -> "Measuring ToF"
    CapEnumUiState.UI_STATE_HYDRATION_REMINDER -> "Reminder Active"
    CapEnumUiState.UI_STATE_FAULT -> "Fault"
    else -> state.name.removePrefix("UI_STATE_").replace('_', ' ')
}
