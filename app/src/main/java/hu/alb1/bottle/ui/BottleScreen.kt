package hu.alb1.bottle.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScannedBottle
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.DebugLogEntry
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.domain.Sip
import hu.alb1.bottle.domain.TofAlgorithm
import hu.alb1.bottle.health.HealthConnectAvailability
import hu.alb1.bottle.health.HealthSyncResult
import hu.alb1.bottle.sync.BottleSyncStage
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private enum class DetailTab(val label: String) {
    SIPS("Sips"),
    TOF_LOGS("ToF"),
    DEBUG_LOGS("Debug"),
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
) {
    var showAddSheet by rememberSaveable { mutableStateOf(false) }
    var bottleToUnpair by rememberSaveable { mutableStateOf<String?>(null) }
    var activeTab by rememberSaveable { mutableStateOf(DetailTab.SIPS) }

    val selectedBottle = uiState.selectedBottle
    val selectedStage = selectedBottle?.let { uiState.syncStages[it.bleName] } ?: BottleSyncStage.Idle
    val isWarmConnected = selectedBottle != null && selectedBottle.bleName in uiState.connectedBottles

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Bottle") },
                actions = {
                    if (selectedBottle != null) {
                        val busy = selectedStage.isActiveSync()
                        TextButton(
                            onClick = { onSyncBottle(selectedBottle.bleName) },
                            enabled = !busy && uiState.hasBlePermissions && uiState.isBluetoothEnabled,
                        ) {
                            Text(if (busy) "Syncing…" else "Sync")
                        }
                    }
                    TextButton(
                        onClick = {
                            showAddSheet = true
                            onStartDiscoveryScan()
                        },
                    ) {
                        Text("+ Pair")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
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

                BottleDashboardCard(
                    bottle = selectedBottle,
                    stats = uiState.stats,
                    stage = selectedStage,
                    isConnected = isWarmConnected,
                    canSyncBle = uiState.hasBlePermissions && uiState.isBluetoothEnabled,
                    hasHealthPerms = uiState.healthPermissions.hasCorePermissions,
                    onSyncNow = { onSyncBottle(selectedBottle.bleName) },
                    onDisconnect = { onDisconnectBottle(selectedBottle.bleName) },
                    onPushHealth = { onSyncHealthConnectOnly(selectedBottle.bleName) },
                    onUnpair = { bottleToUnpair = selectedBottle.bleName },
                )

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    DetailTab.entries.forEachIndexed { index, tab ->
                        SegmentedButton(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = DetailTab.entries.size,
                            ),
                            label = {
                                val count = when (tab) {
                                    DetailTab.SIPS -> uiState.stats.recentSips.size
                                    DetailTab.TOF_LOGS -> uiState.stats.totalLogCount
                                    DetailTab.DEBUG_LOGS -> uiState.stats.totalDebugLogCount
                                }
                                Text("${tab.label} ($count)")
                            },
                        )
                    }
                }

                when (activeTab) {
                    DetailTab.SIPS -> SipList(
                        sips = uiState.stats.recentSips,
                        modifier = Modifier.weight(1f),
                    )

                    DetailTab.TOF_LOGS -> TofLogPagedList(
                        bottleSizeMl = selectedBottle.bottleSizeMl,
                        lazyPagingItems = pagedLogs,
                        modifier = Modifier.weight(1f),
                    )

                    DetailTab.DEBUG_LOGS -> DebugLogPagedList(
                        selectedCategory = uiState.selectedDebugCategory,
                        onSelectCategory = onSelectDebugCategory,
                        lazyPagingItems = pagedDebugLogs,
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
                Text("Remove $targetName and its locally cached ToF logs from this app? Records already written to Health Connect are kept.")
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
            body = "Allow background and full history access so periodic sync can reconcile older sips automatically.",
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
                "Bottle matches your cap by its unique LARQ serial name (survives BLE RPA MAC rotations) and syncs sips to Health Connect.",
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
private fun BottleDashboardCard(
    bottle: BottleEntity,
    stats: BottleDashboardStats,
    stage: BottleSyncStage,
    isConnected: Boolean,
    canSyncBle: Boolean,
    hasHealthPerms: Boolean,
    onSyncNow: () -> Unit,
    onDisconnect: () -> Unit,
    onPushHealth: () -> Unit,
    onUnpair: () -> Unit,
) {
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
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(bottle.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        if (isConnected) {
                            Text(
                                "● Live",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    val subtitle = buildList {
                        bottle.serialHex?.let { add("SN $it") }
                        add("${bottle.bottleSizeMl} ml")
                        bottle.firmwareRevision?.let { add("FW $it") }
                    }.joinToString(" • ")
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                bottle.batteryPercent?.let { pct ->
                    AssistChip(onClick = {}, label = { Text("$pct%") })
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Today", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        "${stats.todayTotalMl} ml",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        "${stats.todaySipCount} sips",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text("Bottle level", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        stats.estimatedCurrentMl?.let { "~$it ml" } ?: "—",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val syncedText = bottle.lastSyncedEpochSec?.let {
                        "Synced ${formatShortTime(it)}"
                    } ?: "Not synced yet"
                    Text(
                        syncedText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SyncStageStatusRow(stage)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = onSyncNow,
                    enabled = canSyncBle && !stage.isActiveSync(),
                ) {
                    Text(if (stage.isActiveSync()) "Syncing…" else "Sync Now")
                }
                if (hasHealthPerms && stats.totalLogCount > 0) {
                    OutlinedButton(
                        onClick = onPushHealth,
                        enabled = !stage.isActiveSync(),
                    ) {
                        Text("Push HC")
                    }
                }
                if (isConnected && !stage.isActiveSync()) {
                    TextButton(onClick = onDisconnect) {
                        Text("Disconnect")
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onUnpair) {
                    Text("Unpair", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
private fun SyncStageStatusRow(stage: BottleSyncStage) {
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

@Composable
private fun SipList(
    sips: List<Sip>,
    modifier: Modifier = Modifier,
) {
    if (sips.isEmpty()) {
        Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                "No sips detected yet. Sync your bottle after taking a drink.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(sips, key = { it.timestamp }) { sip ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp, horizontal = 4.dp),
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
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
    }
}

@Composable
private fun TofLogPagedList(
    bottleSizeMl: Int,
    lazyPagingItems: LazyPagingItems<TofLogEntry>,
    modifier: Modifier = Modifier,
) {
    val algo = remember(bottleSizeMl) { TofAlgorithm.forBottleSize(bottleSizeMl) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var stickyAutoScroll by rememberSaveable { mutableStateOf(true) }

    val atTop by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }
    val newestId by remember {
        derivedStateOf { lazyPagingItems.itemSnapshotList.items.firstOrNull()?.id }
    }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.lastScrolledForward && stickyAutoScroll) {
            stickyAutoScroll = false
        }
        if (!listState.isScrollInProgress && atTop && !stickyAutoScroll) {
            stickyAutoScroll = true
        }
    }

    LaunchedEffect(stickyAutoScroll, newestId) {
        if (stickyAutoScroll && newestId != null) {
            listState.scrollToItem(0)
        }
    }

    Box(modifier = modifier.fillMaxWidth()) {
        if (lazyPagingItems.itemCount == 0 && lazyPagingItems.loadState.refresh !is LoadState.Loading) {
            Text(
                "No ToF logs stored yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(
                    count = lazyPagingItems.itemCount,
                    key = lazyPagingItems.itemKey { it.id },
                ) { index ->
                    val entry = lazyPagingItems[index] ?: return@items
                    val estMl = algo.distanceToVolume(entry.distanceInMillimeter).roundToInt()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            formatFullTime(entry.timestamp),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            "$estMl ml",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            "${entry.distanceInMillimeter}mm",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "${entry.kcps}kcps",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (lazyPagingItems.loadState.append is LoadState.Loading) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }

        if (!atTop) {
            SmallFloatingActionButton(
                onClick = {
                    scope.launch {
                        stickyAutoScroll = true
                        listState.animateScrollToItem(0)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp),
            ) {
                Text("▲")
            }
        }
    }
}

@Composable
private fun DebugLogPagedList(
    selectedCategory: DebugLogCategory?,
    onSelectCategory: (DebugLogCategory?) -> Unit,
    lazyPagingItems: LazyPagingItems<DebugLogEntry>,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            item {
                FilterChip(
                    selected = selectedCategory == null,
                    onClick = { onSelectCategory(null) },
                    label = { Text("All") },
                )
            }
            items(DebugLogCategory.entries) { category ->
                FilterChip(
                    selected = selectedCategory == category,
                    onClick = { onSelectCategory(category) },
                    label = { Text(category.label) },
                )
            }
        }

        if (lazyPagingItems.itemCount == 0 && lazyPagingItems.loadState.refresh !is LoadState.Loading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "No debug logs stored for this filter.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(
                    count = lazyPagingItems.itemCount,
                    key = lazyPagingItems.itemKey { it.id },
                ) { index ->
                    val entry = lazyPagingItems[index] ?: return@items
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                formatFullTime(entry.timestamp),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                            )
                            Text(
                                entry.category.label,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (entry.category == DebugLogCategory.FAULT) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                        Text(
                            entry.summary,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        if (entry.details.isNotEmpty()) {
                            Text(
                                entry.details,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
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

private fun BottleSyncStage.isActiveSync(): Boolean = when (this) {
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

private fun formatFullTime(epochSec: Long): String =
    Instant.ofEpochSecond(epochSec)
        .atZone(ZoneId.systemDefault())
        .format(DATE_TIME_FORMATTER)

private fun formatShortTime(epochSec: Long): String =
    Instant.ofEpochSecond(epochSec)
        .atZone(ZoneId.systemDefault())
        .format(TIME_ONLY_FORMATTER)
