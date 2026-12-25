package hu.alb1.bottle.ui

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import hu.alb1.bottle.R
import hu.alb1.bottle.ble.AdvLogPacket
import hu.alb1.bottle.ble.AdvLogScanMode
import hu.alb1.bottle.ble.AdvLogScanType
import hu.alb1.bottle.ble.AdvLoggerState
import hu.alb1.bottle.ble.CapSensorSnapshot
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.DebugLogEntry
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.domain.TofAlgorithm
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val MILLIS_TIME_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

private enum class LogSubTab(val label: String) {
    TOF("ToF"),
    DEBUG("Debug"),
    ADS("Ads"),
}

@Composable
fun LogsTab(
    bottleSizeMl: Int,
    totalTofCount: Int,
    totalDebugCount: Int,
    selectedDebugCategory: DebugLogCategory?,
    sensorSnapshot: CapSensorSnapshot?,
    advLogger: AdvLoggerState,
    canSyncBle: Boolean,
    busy: Boolean,
    pagedLogs: LazyPagingItems<TofLogEntry>,
    pagedDebugLogs: LazyPagingItems<DebugLogEntry>,
    onSelectDebugCategory: (DebugLogCategory?) -> Unit,
    onReadLiveSensors: () -> Unit,
    onSetAdvLoggerEnabled: (Boolean) -> Unit,
    onSetAdvLoggerMode: (AdvLogScanMode) -> Unit,
    onSetAdvLoggerScanType: (AdvLogScanType) -> Unit,
    onClearAdvLog: () -> Unit,
    onShareAdvLog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var subTab by rememberSaveable { mutableStateOf(LogSubTab.TOF) }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (subTab != LogSubTab.ADS) {
            LiveSensorsCard(
                snapshot = sensorSnapshot,
                enabled = canSyncBle && !busy,
                onReadSensors = onReadLiveSensors,
            )
        }

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            LogSubTab.entries.forEachIndexed { index, tab ->
                SegmentedButton(
                    selected = subTab == tab,
                    onClick = { subTab = tab },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = LogSubTab.entries.size,
                    ),
                    label = {
                        val count = when (tab) {
                            LogSubTab.TOF -> totalTofCount.toLong()
                            LogSubTab.DEBUG -> totalDebugCount.toLong()
                            LogSubTab.ADS -> advLogger.packetCount
                        }
                        Text("${tab.label} ($count)", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                )
            }
        }

        when (subTab) {
            LogSubTab.TOF -> TofLogPagedList(
                bottleSizeMl = bottleSizeMl,
                lazyPagingItems = pagedLogs,
                modifier = Modifier.weight(1f),
            )

            LogSubTab.DEBUG -> DebugLogPagedList(
                selectedCategory = selectedDebugCategory,
                onSelectCategory = onSelectDebugCategory,
                lazyPagingItems = pagedDebugLogs,
                modifier = Modifier.weight(1f),
            )

            LogSubTab.ADS -> BleAdvLoggerPane(
                state = advLogger,
                canScanBle = canSyncBle,
                onToggleEnabled = onSetAdvLoggerEnabled,
                onSelectMode = onSetAdvLoggerMode,
                onSelectScanType = onSetAdvLoggerScanType,
                onClear = onClearAdvLog,
                onShare = onShareAdvLog,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun LiveSensorsCard(
    snapshot: CapSensorSnapshot?,
    enabled: Boolean,
    onReadSensors: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ms_sensors),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text("Live Cap Sensors", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                FilledTonalButton(
                    onClick = onReadSensors,
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("Read Now", style = MaterialTheme.typography.labelMedium)
                }
            }
            if (snapshot == null) {
                Text(
                    "Tap Read Now to query Hall, Bottle, Sip, Ambient Light, and Accelerometer live.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val line1 = buildList {
                    snapshot.hall?.let { add("Hall=${if (it.value_) "1" else "0"}") }
                    snapshot.bottleSensor?.let { add("Bottle=${if (it.state) "1" else "0"}(${it.value_})") }
                    snapshot.sipSensor?.let { add("Sip=${if (it.state) "1" else "0"}(${it.value_})") }
                }.joinToString("  ")
                val line2 = buildList {
                    snapshot.ambientLight?.let { add(String.format(Locale.US, "ALS=%.1flux", it.value_)) }
                    snapshot.accelerometer?.let {
                        add(String.format(Locale.US, "Acc=(%.2f, %.2f, %.2f)", it.x, it.y, it.z))
                    }
                    snapshot.tofState?.let { add("ToF=${it.distanceInMillimeter}mm/${it.kcps}kcps") }
                }.joinToString("  ")
                if (line1.isNotEmpty()) {
                    Text(line1, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                }
                if (line2.isNotEmpty()) {
                    Text(line2, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                }
            }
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
                Icon(
                    painter = painterResource(R.drawable.ms_keyboard_arrow_up),
                    contentDescription = "Scroll to top",
                )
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
private fun BleAdvLoggerPane(
    state: AdvLoggerState,
    canScanBle: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectMode: (AdvLogScanMode) -> Unit,
    onSelectScanType: (AdvLogScanType) -> Unit,
    onClear: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ms_bluetooth_searching),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                "BLE Ad Logger",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Text(
                            "Logs every advertisement to ble_adv_log.csv (runs with screen off).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.isRunning,
                        onCheckedChange = onToggleEnabled,
                        enabled = canScanBle || state.isRunning,
                    )
                }

                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(AdvLogScanMode.entries) { mode ->
                        FilterChip(
                            selected = state.scanMode == mode,
                            onClick = { onSelectMode(mode) },
                            label = { Text(mode.label) },
                        )
                    }
                    items(AdvLogScanType.entries) { type ->
                        FilterChip(
                            selected = state.scanType == type,
                            onClick = { onSelectScanType(type) },
                            label = { Text(type.label) },
                        )
                    }
                }

                val sizeKb = state.fileSizeBytes / 1024.0
                val deltaStr = state.lastDeltaMs?.let { "${it}ms" } ?: "—"
                val rssiStr = state.lastRssi?.let { "${it}dBm" } ?: "—"
                Text(
                    String.format(
                        Locale.US,
                        "Pkts: %d • Payloads: %d • MACs: %d • Δt: %s • RSSI: %s • %.1f KB",
                        state.packetCount,
                        state.uniquePayloadCount,
                        state.uniqueMacCount,
                        deltaStr,
                        rssiStr,
                        sizeKb,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                state.lastError?.let { err ->
                    Text(
                        err,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onShare,
                        enabled = state.fileSizeBytes > 0L,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text("Share CSV", style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(
                        onClick = onClear,
                        enabled = state.packetCount > 0L || state.fileSizeBytes > 0L,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ms_delete),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Clear", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        if (state.recentPackets.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (state.isRunning) {
                        "Listening for advertisements…"
                    } else if (state.packetCount > 0L) {
                        "${state.packetCount} packet(s) saved in ble_adv_log.csv. Toggle on to capture live."
                    } else {
                        "Toggle on before taking a few sips, then pull ble_adv_log.csv + bottle.db."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(
                    items = state.recentPackets,
                    key = { it.seq },
                ) { pkt ->
                    AdvPacketRow(pkt)
                }
            }
        }
    }
}

@Composable
private fun AdvPacketRow(pkt: AdvLogPacket) {
    val timeStr = remember(pkt.epochMs) {
        Instant.ofEpochMilli(pkt.epochMs).atZone(ZoneId.systemDefault()).format(MILLIS_TIME_FORMATTER)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "$timeStr  ${pkt.deltaMs?.let { "+${it}ms" } ?: "start"}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "${pkt.rssi} dBm • ${pkt.macAddress.takeLast(8)}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (pkt.differsFromBaseline) "CHANGED" else "${pkt.rawHex.length / 2}B",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (pkt.differsFromBaseline) FontWeight.Bold else FontWeight.Normal,
                color = if (pkt.differsFromBaseline) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        }
        if (pkt.differsFromBaseline) {
            Text(
                pkt.rawHex,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
    }
}
