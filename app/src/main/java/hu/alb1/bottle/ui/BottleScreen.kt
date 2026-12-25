package hu.alb1.bottle.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.compose.LazyPagingItems
import hu.alb1.bottle.R
import hu.alb1.bottle.ble.AdvLogScanMode
import hu.alb1.bottle.ble.AdvLogScanType
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScannedBottle
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.DebugLogEntry
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.health.HealthConnectAvailability
import hu.alb1.bottle.proto.CapDoNotDisturbSettings
import hu.alb1.bottle.proto.CapEnumUvActivationMode
import hu.alb1.bottle.proto.CapHydroReminderSettings
import hu.alb1.bottle.sync.BottleSyncStage
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class MainTab(
    val label: String,
    val iconRes: Int,
    val selectedIconRes: Int,
) {
    HYDRATION("Hydration", R.drawable.ms_water_drop, R.drawable.ms_water_drop_filled),
    CONTROLS("Controls", R.drawable.ms_tune, R.drawable.ms_tune),
    LOGS("Logs", R.drawable.ms_receipt_long, R.drawable.ms_receipt_long_filled),
}

private val DATE_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm:ss")

private val TIME_ONLY_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("MM.dd HH:mm")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BottleScreen(
    uiState: MainUiState,
    pagedLogs: LazyPagingItems<TofLogEntry>,
    pagedDebugLogs: LazyPagingItems<DebugLogEntry>,
    onClearBanner: () -> Unit,
    onRequestBlePermissions: () -> Unit,
    onRequestHealthPermissions: () -> Unit,
    onLaunchCompanionPicker: () -> Unit,
    onStartDiscoveryScan: () -> Unit,
    onStopDiscoveryScan: () -> Unit,
    onPairScannedBottle: (ScannedBottle) -> Unit,
    onSelectBottle: (String) -> Unit,
    onSelectDebugCategory: (DebugLogCategory?) -> Unit,
    onSyncBottle: (String) -> Unit,
    onDisconnectBottle: (String) -> Unit,
    onSyncHealthConnectOnly: (String) -> Unit,
    onUnpairBottle: (String) -> Unit,
    onMeasureWaterLevel: (String) -> Unit,
    onTriggerUv: (String, CapEnumUvActivationMode) -> Unit,
    onSetPowerSaving: (String, Boolean) -> Unit,
    onSyncClock: (String) -> Unit,
    onSaveHydroReminder: (String, CapHydroReminderSettings) -> Unit,
    onSaveDoNotDisturb: (String, CapDoNotDisturbSettings) -> Unit,
    onReadLiveSensors: (String) -> Unit,
    onRefreshCapSettings: (String) -> Unit,
    onSetDailyGoalMl: (Int) -> Unit,
    onSetInstantBgScan: (Boolean) -> Unit,
    onSetBgSyncIntervalMinutes: (Int) -> Unit,
    onSetQuietHoursEnabled: (Boolean) -> Unit,
    onSetAdvLoggerEnabled: (String?, Boolean) -> Unit,
    onSetAdvLoggerMode: (String?, AdvLogScanMode) -> Unit,
    onSetAdvLoggerScanType: (String?, AdvLogScanType) -> Unit,
    onClearAdvLog: () -> Unit,
    onShareAdvLog: () -> Unit,
) {
    var showAddSheet by rememberSaveable { mutableStateOf(false) }
    var showBleInspector by rememberSaveable { mutableStateOf(false) }
    var bottleToUnpair by rememberSaveable { mutableStateOf<String?>(null) }
    var activeTab by rememberSaveable { mutableStateOf(MainTab.HYDRATION) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.transientBanner) {
        val msg = uiState.transientBanner ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        onClearBanner()
    }

    val selectedBottle = uiState.selectedBottle
    val selectedStage = selectedBottle?.let { uiState.syncStages[it.bleName] } ?: BottleSyncStage.Idle
    val selectedControlStatus = selectedBottle?.let { uiState.controlStatus[it.bleName] }
    val selectedBleActivity = selectedBottle?.let { uiState.bleActivity[it.bleName] }
    val selectedMtu = selectedBottle?.let { uiState.negotiatedMtus[it.bleName] }
    val selectedCapSettings = selectedBottle?.let { uiState.capSettings[it.bleName] }
    val selectedCapSensors = selectedBottle?.let { uiState.capSensors[it.bleName] }
    val isWarmConnected = selectedBottle != null && selectedBottle.bleName in uiState.connectedBottles
    val canSyncBle = uiState.hasBlePermissions && uiState.isBluetoothEnabled
    val busy = selectedStage.isActiveSync() || selectedControlStatus != null

    val topBarBleStatus = resolveTopBarBleStatus(
        hasBlePermissions = uiState.hasBlePermissions,
        isBluetoothEnabled = uiState.isBluetoothEnabled,
        isDiscoveryScanning = uiState.discovery.isScanning,
        bleActivity = selectedBleActivity,
        stage = selectedStage,
        controlStatus = selectedControlStatus,
        isWarmConnected = isWarmConnected,
        isBgScanRegistered = uiState.isBgScanRegistered,
        isAdvLoggerRunning = uiState.advLogger.isRunning,
        hasPairedBottle = selectedBottle != null,
    )

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            CenterAlignedTopAppBar(
                navigationIcon = {
                    Text(
                        "Bottle",
                        modifier = Modifier.padding(start = 16.dp),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                title = {
                    TopBarBleStatusPill(
                        status = topBarBleStatus,
                        onClick = { showBleInspector = true },
                    )
                },
                actions = {
                    if (selectedBottle != null) {
                        IconButton(
                            onClick = { onSyncBottle(selectedBottle.bleName) },
                            enabled = !busy && canSyncBle,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ms_sync),
                                contentDescription = "Sync now",
                            )
                        }
                    }
                    IconButton(
                        onClick = {
                            showAddSheet = true
                            onStartDiscoveryScan()
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ms_add),
                            contentDescription = "Pair bottle",
                        )
                    }
                },
            )
        },
        bottomBar = {
            if (selectedBottle != null) {
                NavigationBar {
                    MainTab.entries.forEach { tab ->
                        val isSelected = activeTab == tab
                        NavigationBarItem(
                            selected = isSelected,
                            onClick = { activeTab = tab },
                            icon = {
                                Icon(
                                    painter = painterResource(if (isSelected) tab.selectedIconRes else tab.iconRes),
                                    contentDescription = tab.label,
                                )
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PermissionBanners(
                uiState = uiState,
                onRequestBlePermissions = onRequestBlePermissions,
                onRequestHealthPermissions = onRequestHealthPermissions,
            )

            if (selectedBottle == null) {
                EmptyPairingCard(
                    hasBlePermissions = uiState.hasBlePermissions,
                    isBluetoothEnabled = uiState.isBluetoothEnabled,
                    onScanClick = {
                        showAddSheet = true
                        onStartDiscoveryScan()
                    },
                    onCompanionPickerClick = onLaunchCompanionPicker,
                )
            } else {
                if (uiState.pairedBottles.size > 1) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(uiState.pairedBottles, key = { it.bleName }) { bottle ->
                            FilterChip(
                                selected = bottle.bleName == selectedBottle.bleName,
                                onClick = { onSelectBottle(bottle.bleName) },
                                label = { Text(bottle.displayName) },
                            )
                        }
                    }
                }

                when (activeTab) {
                    MainTab.HYDRATION -> HydrationTab(
                        bottle = selectedBottle,
                        stats = uiState.stats,
                        dailyGoalMl = uiState.preferences.dailyGoalMl,
                        stage = selectedStage,
                        controlStatus = selectedControlStatus,
                        capSettings = selectedCapSettings,
                        isConnected = isWarmConnected,
                        canSyncBle = canSyncBle,
                        onSyncNow = { onSyncBottle(selectedBottle.bleName) },
                        onDisconnect = { onDisconnectBottle(selectedBottle.bleName) },
                        onMeasureNow = { onMeasureWaterLevel(selectedBottle.bleName) },
                        onTriggerUv = { mode -> onTriggerUv(selectedBottle.bleName, mode) },
                        modifier = Modifier.weight(1f),
                    )

                    MainTab.CONTROLS -> ControlsTab(
                        bottle = selectedBottle,
                        capSettings = selectedCapSettings,
                        preferences = uiState.preferences,
                        isBgScanRegistered = uiState.isBgScanRegistered,
                        healthPermissions = uiState.healthPermissions,
                        canSyncBle = canSyncBle,
                        busy = busy,
                        onRefreshCapSettings = { onRefreshCapSettings(selectedBottle.bleName) },
                        onSetPowerSaving = { enabled -> onSetPowerSaving(selectedBottle.bleName, enabled) },
                        onSaveHydroReminder = { settings -> onSaveHydroReminder(selectedBottle.bleName, settings) },
                        onSaveDoNotDisturb = { settings -> onSaveDoNotDisturb(selectedBottle.bleName, settings) },
                        onSyncClock = { onSyncClock(selectedBottle.bleName) },
                        onSetDailyGoalMl = onSetDailyGoalMl,
                        onSetInstantBgScan = onSetInstantBgScan,
                        onSetBgSyncIntervalMinutes = onSetBgSyncIntervalMinutes,
                        onSetQuietHoursEnabled = onSetQuietHoursEnabled,
                        onRequestHealthPermissions = onRequestHealthPermissions,
                        onPushHealthConnect = { onSyncHealthConnectOnly(selectedBottle.bleName) },
                        onUnpair = { bottleToUnpair = selectedBottle.bleName },
                        modifier = Modifier.weight(1f),
                    )

                    MainTab.LOGS -> LogsTab(
                        bottleSizeMl = selectedBottle.bottleSizeMl,
                        totalTofCount = uiState.stats.totalLogCount,
                        totalDebugCount = uiState.stats.totalDebugLogCount,
                        selectedDebugCategory = uiState.selectedDebugCategory,
                        sensorSnapshot = selectedCapSensors,
                        advLogger = uiState.advLogger,
                        canSyncBle = canSyncBle,
                        busy = busy,
                        pagedLogs = pagedLogs,
                        pagedDebugLogs = pagedDebugLogs,
                        onSelectDebugCategory = onSelectDebugCategory,
                        onReadLiveSensors = { onReadLiveSensors(selectedBottle.bleName) },
                        onSetAdvLoggerEnabled = { enabled -> onSetAdvLoggerEnabled(selectedBottle.bleName, enabled) },
                        onSetAdvLoggerMode = { mode -> onSetAdvLoggerMode(selectedBottle.bleName, mode) },
                        onSetAdvLoggerScanType = { type -> onSetAdvLoggerScanType(selectedBottle.bleName, type) },
                        onClearAdvLog = onClearAdvLog,
                        onShareAdvLog = onShareAdvLog,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (showAddSheet) {
        ModalBottomSheet(
            onDismissRequest = {
                showAddSheet = false
                onStopDiscoveryScan()
            },
        ) {
            DiscoveryBottomSheetContent(
                discovery = uiState.discovery,
                pairedNames = uiState.pairedBottles.map { it.bleName }.toSet(),
                onRescan = onStartDiscoveryScan,
                onCompanionPicker = {
                    showAddSheet = false
                    onStopDiscoveryScan()
                    onLaunchCompanionPicker()
                },
                onPair = { scanned ->
                    showAddSheet = false
                    onPairScannedBottle(scanned)
                },
            )
        }
    }

    bottleToUnpair?.let { targetName ->
        AlertDialog(
            onDismissRequest = { bottleToUnpair = null },
            title = { Text("Unpair bottle?") },
            text = {
                Text("Remove $targetName and its locally cached logs from this app? Records already written to Health Connect are kept.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        bottleToUnpair = null
                        onUnpairBottle(targetName)
                    },
                ) {
                    Text("Unpair", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { bottleToUnpair = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showBleInspector) {
        AlertDialog(
            onDismissRequest = { showBleInspector = false },
            title = { Text("BLE Communication") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Status: ${topBarBleStatus.label}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    selectedBottle?.let { b ->
                        Text("Bottle: ${b.bleName}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        b.lastMacAddress?.let { mac ->
                            val rpa = if (LarqDeviceIdentity.isResolvablePrivateAddress(mac)) " (RPA)" else ""
                            Text("MAC: $mac$rpa", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Text(
                        "GATT Session: ${if (isWarmConnected) "Connected (warm keep-alive)" else "Disconnected"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    if (selectedMtu != null) {
                        Text("Negotiated MTU: $selectedMtu bytes", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                    val intervalMins = uiState.preferences.backgroundSyncIntervalMinutes
                    val intervalLabel = if (intervalMins >= 60) "${intervalMins / 60}h" else "${intervalMins}m"
                    val quietSuffix = if (uiState.preferences.quietHoursEnabled) ", quiet 23–07" else ""
                    Text(
                        "HW BG Scan: ${if (uiState.isBgScanRegistered) "Armed ($intervalLabel$quietSuffix)" else "Off"}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    uiState.preferences.lastBackgroundWakeEpochSec?.let { wakeSec ->
                        val statusSuffix = uiState.preferences.lastBackgroundWakeStatus?.let { " ($it)" } ?: ""
                        Text(
                            "Last BG Wake: ${formatFullTime(wakeSec)}$statusSuffix",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    if (uiState.advLogger.isRunning || uiState.advLogger.packetCount > 0) {
                        val adv = uiState.advLogger
                        Text(
                            "Ad Logger: ${if (adv.isRunning) "ON (${adv.scanMode.label}, ${adv.scanType.label})" else "OFF"} • ${adv.packetCount} pkts • ${adv.uniquePayloadCount} payloads",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            },
            confirmButton = {
                if (selectedBottle != null && canSyncBle && !busy) {
                    TextButton(
                        onClick = {
                            showBleInspector = false
                            onSyncBottle(selectedBottle.bleName)
                        },
                    ) {
                        Text("Sync Now")
                    }
                }
                TextButton(onClick = { showBleInspector = false }) {
                    Text("Close")
                }
            },
            dismissButton = {
                if (selectedBottle != null && isWarmConnected && !busy) {
                    TextButton(
                        onClick = {
                            showBleInspector = false
                            onDisconnectBottle(selectedBottle.bleName)
                        },
                    ) {
                        Text("Disconnect")
                    }
                }
            },
        )
    }
}

private enum class BlePillTone {
    ACTIVE,
    CONNECTED,
    IDLE,
    ERROR,
}

private data class TopBarBleStatus(
    val label: String,
    val tone: BlePillTone,
    val isInProgress: Boolean,
    val iconRes: Int,
)

private fun resolveTopBarBleStatus(
    hasBlePermissions: Boolean,
    isBluetoothEnabled: Boolean,
    isDiscoveryScanning: Boolean,
    bleActivity: String?,
    stage: BottleSyncStage,
    controlStatus: String?,
    isWarmConnected: Boolean,
    isBgScanRegistered: Boolean,
    isAdvLoggerRunning: Boolean,
    hasPairedBottle: Boolean,
): TopBarBleStatus = when {
    !hasBlePermissions -> TopBarBleStatus("No BLE Perm", BlePillTone.ERROR, false, R.drawable.ms_bluetooth_disabled)
    !isBluetoothEnabled -> TopBarBleStatus("BT Off", BlePillTone.ERROR, false, R.drawable.ms_bluetooth_disabled)
    isDiscoveryScanning -> TopBarBleStatus("Scanning…", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_searching)
    bleActivity != null -> TopBarBleStatus(bleActivity, BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_connected)
    controlStatus != null -> TopBarBleStatus(controlStatus.removeSuffix("…") + "…", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_connected)
    stage is BottleSyncStage.Scanning -> TopBarBleStatus("Scanning…", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_searching)
    stage is BottleSyncStage.Connecting -> TopBarBleStatus("Connecting…", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_searching)
    stage is BottleSyncStage.ReadingInfo -> TopBarBleStatus("Reading…", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_connected)
    stage is BottleSyncStage.DownloadingLogs -> TopBarBleStatus("ToF (${stage.fetchedCount})", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_connected)
    stage is BottleSyncStage.DownloadingDebugLogs -> TopBarBleStatus("Debug (${stage.fetchedCount})", BlePillTone.ACTIVE, true, R.drawable.ms_bluetooth_connected)
    stage is BottleSyncStage.SyncingHealthConnect -> TopBarBleStatus("Syncing HC…", BlePillTone.ACTIVE, true, R.drawable.ms_favorite)
    isWarmConnected -> TopBarBleStatus("Connected", BlePillTone.CONNECTED, false, R.drawable.ms_bluetooth_connected)
    stage is BottleSyncStage.Failed -> TopBarBleStatus("BLE Error", BlePillTone.ERROR, false, R.drawable.ms_warning)
    isAdvLoggerRunning -> TopBarBleStatus("Logging Ads", BlePillTone.ACTIVE, false, R.drawable.ms_bluetooth_searching)
    hasPairedBottle && isBgScanRegistered -> TopBarBleStatus("BG Armed", BlePillTone.IDLE, false, R.drawable.ms_bluetooth_searching)
    else -> TopBarBleStatus("Idle", BlePillTone.IDLE, false, R.drawable.ms_bluetooth)
}

@Composable
private fun TopBarBleStatusPill(
    status: TopBarBleStatus,
    onClick: () -> Unit,
) {
    val targetContainer = when (status.tone) {
        BlePillTone.ACTIVE -> MaterialTheme.colorScheme.primaryContainer
        BlePillTone.CONNECTED -> MaterialTheme.colorScheme.tertiaryContainer
        BlePillTone.IDLE -> MaterialTheme.colorScheme.surfaceContainerHigh
        BlePillTone.ERROR -> MaterialTheme.colorScheme.errorContainer
    }
    val targetContent = when (status.tone) {
        BlePillTone.ACTIVE -> MaterialTheme.colorScheme.onPrimaryContainer
        BlePillTone.CONNECTED -> MaterialTheme.colorScheme.onTertiaryContainer
        BlePillTone.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
        BlePillTone.ERROR -> MaterialTheme.colorScheme.onErrorContainer
    }
    val containerColor by animateColorAsState(targetValue = targetContainer, label = "blePillBg")
    val contentColor by animateColorAsState(targetValue = targetContent, label = "blePillFg")

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.widthIn(max = 176.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (status.isInProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.8.dp,
                    color = contentColor,
                )
            } else {
                Icon(
                    painter = painterResource(status.iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            }
            AnimatedContent(
                targetState = status.label,
                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                label = "blePillLabel",
            ) { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PermissionBanners(
    uiState: MainUiState,
    onRequestBlePermissions: () -> Unit,
    onRequestHealthPermissions: () -> Unit,
) {
    if (!uiState.hasBlePermissions) {
        BannerCard(
            title = "Bluetooth permissions needed",
            body = "Grant Nearby Devices access so Bottle can find and sync your LARQ cap.",
            actionLabel = "Grant",
            isError = true,
            onAction = onRequestBlePermissions,
        )
    } else if (!uiState.isBluetoothEnabled) {
        BannerCard(
            title = "Bluetooth is off",
            body = "Turn on Bluetooth to sync hydration logs from your bottle.",
            actionLabel = null,
            isError = true,
            onAction = {},
        )
    }

    val health = uiState.healthPermissions
    if (health.availability == HealthConnectAvailability.AVAILABLE && !health.hasCorePermissions) {
        BannerCard(
            title = "Connect Health Connect",
            body = "Grant Hydration permissions to automatically sync detected sips (including in the background).",
            actionLabel = "Allow",
            isError = false,
            onAction = onRequestHealthPermissions,
        )
    } else if (
        health.availability == HealthConnectAvailability.AVAILABLE &&
        health.hasCorePermissions &&
        (!health.hasBackgroundPermission || !health.hasHistoryPermission)
    ) {
        BannerCard(
            title = "Background / history Health Connect access",
            body = "Allow background and full history access so background sync can reconcile older sips automatically.",
            actionLabel = "Allow",
            isError = false,
            onAction = onRequestHealthPermissions,
        )
    }
}

@Composable
private fun BannerCard(
    title: String,
    body: String,
    actionLabel: String?,
    isError: Boolean,
    onAction: () -> Unit,
) {
    val colors = if (isError) {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    } else {
        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    }
    Card(colors = colors, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(body, style = MaterialTheme.typography.bodySmall)
            }
            if (actionLabel != null) {
                FilledTonalButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@Composable
private fun EmptyPairingCard(
    hasBlePermissions: Boolean,
    isBluetoothEnabled: Boolean,
    onScanClick: () -> Unit,
    onCompanionPickerClick: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Pair your LARQ bottle", style = MaterialTheme.typography.titleLarge)
            Text(
                "Bottle matches your cap by its unique LARQ serial name (survives BLE RPA MAC rotations), supports hardware-offloaded background sync, and writes sips to Health Connect.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onScanClick,
                    enabled = hasBlePermissions && isBluetoothEnabled,
                ) {
                    Text("Scan for Bottle")
                }
                OutlinedButton(
                    onClick = onCompanionPickerClick,
                    enabled = isBluetoothEnabled,
                ) {
                    Text("Companion Picker")
                }
            }
        }
    }
}

@Composable
private fun DiscoveryBottomSheetContent(
    discovery: DiscoveryUiState,
    pairedNames: Set<String>,
    onRescan: () -> Unit,
    onCompanionPicker: () -> Unit,
    onPair: (ScannedBottle) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Nearby LARQ Bottles", style = MaterialTheme.typography.titleLarge)
            if (discovery.isScanning) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = onRescan) { Text("Rescan") }
            }
        }

        discovery.errorMessage?.let { err ->
            Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        val bottles = discovery.foundBottles.values.sortedByDescending { it.rssi }
        if (bottles.isEmpty()) {
            Text(
                if (discovery.isScanning) "Listening for LARQ advertisements (keep cap nearby)…"
                else "No LARQ bottles found. Wake the cap by opening/tapping it and rescan.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            bottles.forEach { scanned ->
                val alreadyPaired = scanned.bleName in pairedNames
                val isRpa = LarqDeviceIdentity.isResolvablePrivateAddress(scanned.macAddress)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        PingDot(
                            seenAtEpochMs = scanned.seenAtEpochMs,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(scanned.bleName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(
                                buildString {
                                    scanned.serialHex?.let { append("SN $it • ") }
                                    append("${scanned.rssi} dBm")
                                    if (isRpa) append(" • RPA")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontFamily = FontFamily.Monospace,
                            )
                            Text(
                                scanned.macAddress,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        FilledTonalButton(onClick = { onPair(scanned) }) {
                            Text(if (alreadyPaired) "Sync" else "Pair")
                        }
                    }
                }
            }
        }

        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Or use Android Companion Device Picker",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onCompanionPicker) {
                Text("System Picker")
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PingDot(
    seenAtEpochMs: Long,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.tertiary,
) {
    val progress = remember { Animatable(1f) }
    LaunchedEffect(seenAtEpochMs) {
        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = tween(800, easing = LinearOutSlowInEasing))
    }

    Canvas(modifier) {
        val core = 4.dp.toPx()
        drawCircle(color = color, radius = core)
        val p = progress.value
        if (p < 1f) {
            val maxR = size.minDimension / 2f
            drawCircle(
                color = color.copy(alpha = 1f - p),
                radius = core + (maxR - core) * p,
                style = Stroke(width = ((1f - p) * 2.5f).dp.toPx()),
            )
        }
    }
}

internal fun BottleSyncStage.isActiveSync(): Boolean = when (this) {
    BottleSyncStage.Scanning,
    BottleSyncStage.Connecting,
    BottleSyncStage.ReadingInfo,
    is BottleSyncStage.DownloadingLogs,
    is BottleSyncStage.DownloadingDebugLogs,
    BottleSyncStage.SyncingHealthConnect,
    -> true

    BottleSyncStage.Idle,
    is BottleSyncStage.Done,
    is BottleSyncStage.Failed,
    -> false
}

internal fun formatFullTime(epochSec: Long): String =
    Instant.ofEpochSecond(epochSec)
        .atZone(ZoneId.systemDefault())
        .format(DATE_TIME_FORMATTER)

internal fun formatShortTime(epochSec: Long): String =
    Instant.ofEpochSecond(epochSec)
        .atZone(ZoneId.systemDefault())
        .format(TIME_ONLY_FORMATTER)
