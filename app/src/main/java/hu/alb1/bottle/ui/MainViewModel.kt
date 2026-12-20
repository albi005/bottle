package hu.alb1.bottle.ui

import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import hu.alb1.bottle.AppContainer
import hu.alb1.bottle.ble.BleException
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScanProfile
import hu.alb1.bottle.ble.ScannedBottle
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.DebugLogEntry
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.domain.Sip
import hu.alb1.bottle.domain.TofAlgorithm
import hu.alb1.bottle.health.HealthConnectAvailability
import hu.alb1.bottle.health.HealthPermissionState
import hu.alb1.bottle.sync.BottleSyncStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

data class DiscoveryUiState(
    val isScanning: Boolean = false,
    val foundBottles: Map<String, ScannedBottle> = emptyMap(),
    val errorMessage: String? = null,
)

data class BottleDashboardStats(
    val todayTotalMl: Int = 0,
    val todaySipCount: Int = 0,
    val estimatedCurrentMl: Int? = null,
    val recentSips: List<Sip> = emptyList(),
    val totalLogCount: Int = 0,
    val totalDebugLogCount: Int = 0,
)

data class MainUiState(
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = true,
    val healthPermissions: HealthPermissionState = HealthPermissionState(
        availability = HealthConnectAvailability.AVAILABLE,
        hasCorePermissions = false,
        hasBackgroundPermission = false,
        hasHistoryPermission = false,
    ),
    val pairedBottles: List<BottleEntity> = emptyList(),
    val selectedBottleName: String? = null,
    val connectedBottles: Set<String> = emptySet(),
    val syncStages: Map<String, BottleSyncStage> = emptyMap(),
    val stats: BottleDashboardStats = BottleDashboardStats(),
    val selectedDebugCategory: DebugLogCategory? = null,
    val discovery: DiscoveryUiState = DiscoveryUiState(),
) {
    val selectedBottle: BottleEntity?
        get() = pairedBottles.firstOrNull { it.bleName == selectedBottleName }
            ?: pairedBottles.firstOrNull()
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(
    private val container: AppContainer,
) : ViewModel() {

    private val blePermissionState = MutableStateFlow(container.syncCoordinator.hasBlePermissions())
    private val bluetoothEnabledState = MutableStateFlow(container.bleScanner.isBluetoothEnabled())
    private val healthPermissionState = MutableStateFlow(
        HealthPermissionState(
            availability = container.healthConnectSyncer.getAvailability(),
            hasCorePermissions = false,
            hasBackgroundPermission = false,
            hasHistoryPermission = false,
        )
    )
    private val selectedBottleName = MutableStateFlow<String?>(null)
    private val selectedDebugCategory = MutableStateFlow<DebugLogCategory?>(null)
    private val discoveryState = MutableStateFlow(DiscoveryUiState())

    private var discoveryJob: Job? = null

    private val pairedBottlesFlow: StateFlow<List<BottleEntity>> =
        container.database.bottleDao().observeAll()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val activeBottleFlow: Flow<BottleEntity?> =
        combine(pairedBottlesFlow, selectedBottleName) { bottles, selected ->
            bottles.firstOrNull { it.bleName == selected } ?: bottles.firstOrNull()
        }

    private val dashboardStatsFlow: Flow<BottleDashboardStats> =
        activeBottleFlow.flatMapLatest { bottle ->
            if (bottle == null) {
                flowOf(BottleDashboardStats())
            } else {
                combine(
                    container.database.tofLogDao().observeAllForBottle(bottle.bleName),
                    container.database.debugLogDao().observeCountForBottle(bottle.bleName),
                ) { logs, debugCount ->
                    computeStats(bottle, logs, debugCount)
                }.flowOn(Dispatchers.Default)
            }
        }

    val pagedLogs: Flow<PagingData<TofLogEntry>> =
        activeBottleFlow
            .map { it?.bleName }
            .flatMapLatest { bleName ->
                if (bleName == null) {
                    flowOf(PagingData.empty())
                } else {
                    Pager(
                        config = PagingConfig(
                            pageSize = 50,
                            enablePlaceholders = false,
                        ),
                    ) {
                        container.database.tofLogDao().getPagedForBottle(bleName)
                    }.flow
                }
            }
            .cachedIn(viewModelScope)

    val pagedDebugLogs: Flow<PagingData<DebugLogEntry>> =
        combine(activeBottleFlow.map { it?.bleName }, selectedDebugCategory) { bleName, category ->
            bleName to category
        }.flatMapLatest { (bleName, category) ->
            if (bleName == null) {
                flowOf(PagingData.empty())
            } else {
                Pager(
                    config = PagingConfig(
                        pageSize = 50,
                        enablePlaceholders = false,
                    ),
                ) {
                    if (category == null) {
                        container.database.debugLogDao().getPagedAllForBottle(bleName)
                    } else {
                        container.database.debugLogDao().getPagedByCategory(bleName, category)
                    }
                }.flow
            }
        }.cachedIn(viewModelScope)

    private val permissionsSummaryFlow = combine(
        blePermissionState,
        bluetoothEnabledState,
        healthPermissionState,
    ) { blePerms, btEnabled, healthPerms ->
        Triple(blePerms, btEnabled, healthPerms)
    }

    private val bottleStateFlow = combine(
        pairedBottlesFlow,
        selectedBottleName,
        container.syncCoordinator.connectedBottles,
        container.syncCoordinator.syncStages,
        dashboardStatsFlow,
    ) { bottles, selected, connected, stages, stats ->
        BottleSlice(
            pairedBottles = bottles,
            selectedBottleName = selected ?: bottles.firstOrNull()?.bleName,
            connectedBottles = connected,
            syncStages = stages,
            stats = stats,
        )
    }

    val uiState: StateFlow<MainUiState> = combine(
        permissionsSummaryFlow,
        bottleStateFlow,
        selectedDebugCategory,
        discoveryState,
    ) { (blePerms, btEnabled, healthPerms), bottleSlice, debugCategory, discovery ->
        MainUiState(
            hasBlePermissions = blePerms,
            isBluetoothEnabled = btEnabled,
            healthPermissions = healthPerms,
            pairedBottles = bottleSlice.pairedBottles,
            selectedBottleName = bottleSlice.selectedBottleName,
            connectedBottles = bottleSlice.connectedBottles,
            syncStages = bottleSlice.syncStages,
            stats = bottleSlice.stats,
            selectedDebugCategory = debugCategory,
            discovery = discovery,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            hasBlePermissions = container.syncCoordinator.hasBlePermissions(),
            isBluetoothEnabled = container.bleScanner.isBluetoothEnabled(),
        ),
    )

    private data class BottleSlice(
        val pairedBottles: List<BottleEntity>,
        val selectedBottleName: String?,
        val connectedBottles: Set<String>,
        val syncStages: Map<String, BottleSyncStage>,
        val stats: BottleDashboardStats,
    )

    fun refreshSystemState() {
        blePermissionState.value = container.syncCoordinator.hasBlePermissions()
        bluetoothEnabledState.value = container.bleScanner.isBluetoothEnabled()
        viewModelScope.launch {
            healthPermissionState.value = container.healthConnectSyncer.getPermissionState()
        }
    }

    fun onForegroundStarted() {
        refreshSystemState()
        if (container.syncCoordinator.hasBlePermissions() && container.bleScanner.isBluetoothEnabled()) {
            viewModelScope.launch {
                val bottles = container.database.bottleDao().getAll()
                if (bottles.isNotEmpty()) {
                    container.syncCoordinator.syncAllPairedBottles(isBackground = false)
                }
            }
        }
    }

    fun onHealthPermissionsUpdated() {
        viewModelScope.launch {
            val state = container.healthConnectSyncer.getPermissionState()
            healthPermissionState.value = state
            if (state.hasCorePermissions) {
                val bottles = container.database.bottleDao().getAll()
                bottles.forEach { bottle ->
                    container.syncCoordinator.syncHealthConnectOnly(bottle.bleName, isBackground = false)
                }
            }
        }
    }

    fun selectBottle(bleName: String) {
        selectedBottleName.value = bleName
    }

    fun selectDebugCategory(category: DebugLogCategory?) {
        selectedDebugCategory.value = category
    }

    @SuppressLint("MissingPermission")
    fun startDiscoveryScan() {
        refreshSystemState()
        if (!container.syncCoordinator.hasBlePermissions()) {
            discoveryState.update { it.copy(errorMessage = "Bluetooth permissions required") }
            return
        }
        if (!container.bleScanner.isBluetoothEnabled()) {
            discoveryState.update { it.copy(errorMessage = "Turn on Bluetooth to scan") }
            return
        }

        discoveryJob?.cancel()
        discoveryState.value = DiscoveryUiState(isScanning = true)
        discoveryJob = viewModelScope.launch {
            try {
                withTimeoutOrNull(25.seconds) {
                    container.bleScanner.scanForBottles(profile = ScanProfile.LOW_LATENCY)
                        .catch { err ->
                            val msg = when (err) {
                                is BleException -> err.message
                                else -> err.message ?: err.javaClass.simpleName
                            }
                            Log.w(TAG, "Discovery scan error: $msg")
                            discoveryState.update { it.copy(isScanning = false, errorMessage = msg) }
                        }
                        .collect { scanned ->
                            discoveryState.update { current ->
                                current.copy(
                                    foundBottles = current.foundBottles + (scanned.bleName to scanned),
                                    errorMessage = null,
                                )
                            }
                        }
                }
            } finally {
                discoveryState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun stopDiscoveryScan() {
        discoveryJob?.cancel()
        discoveryJob = null
        discoveryState.update { it.copy(isScanning = false) }
    }

    fun pairScannedBottle(scanned: ScannedBottle) {
        stopDiscoveryScan()
        viewModelScope.launch {
            container.syncCoordinator.pairBottle(
                bleName = scanned.bleName,
                macAddress = scanned.macAddress,
            )
            selectedBottleName.value = scanned.bleName
            container.syncCoordinator.syncBottle(
                bleName = scanned.bleName,
                knownDevice = scanned.device,
                isBackground = false,
            )
        }
    }

    fun pairCompanionAssociation(association: AssociationInfo) {
        val rawName = association.displayName?.toString()?.trim()
        val mac = association.deviceMacAddress?.toString()
        if (!LarqDeviceIdentity.isLarqName(rawName)) {
            Log.w(TAG, "Associated companion device does not have a LARQ_* name: $rawName")
            return
        }
        val bleName = rawName!!
        stopDiscoveryScan()
        viewModelScope.launch {
            container.syncCoordinator.pairBottle(
                bleName = bleName,
                macAddress = mac,
                companionAssociationId = association.id,
            )
            selectedBottleName.value = bleName
            container.syncCoordinator.syncBottle(
                bleName = bleName,
                isBackground = false,
            )
        }
    }

    fun unpairBottle(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.unpairBottle(bleName)
            if (selectedBottleName.value == bleName) {
                selectedBottleName.value = null
            }
        }
    }

    fun disconnectBottle(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.disconnectBottle(bleName)
        }
    }

    fun syncBottle(bleName: String) {
        refreshSystemState()
        viewModelScope.launch {
            container.syncCoordinator.syncBottle(bleName = bleName, isBackground = false)
        }
    }

    fun syncHealthConnectOnly(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.syncHealthConnectOnly(bleName = bleName, isBackground = false)
        }
    }

    private fun computeStats(
        bottle: BottleEntity,
        logs: List<TofLogEntry>,
        debugCount: Int,
    ): BottleDashboardStats {
        val algo = TofAlgorithm.forBottleSize(bottle.bottleSizeMl)
        val sips = algo.processLogs(logs)

        val zone = ZoneId.systemDefault()
        val startOfTodaySec = LocalDate.now(zone).atStartOfDay(zone).toEpochSecond()

        val todaySips = sips.filter { it.timestamp >= startOfTodaySec }
        val todayTotalMl = todaySips.sumOf { it.volumeMl }.roundToInt()

        val latestDist = bottle.lastDistanceMm ?: logs.lastOrNull()?.distanceInMillimeter
        val estimatedCurrentMl = latestDist?.let { dist ->
            algo.distanceToVolume(dist).roundToInt()
        }

        return BottleDashboardStats(
            todayTotalMl = todayTotalMl,
            todaySipCount = todaySips.size,
            estimatedCurrentMl = estimatedCurrentMl,
            recentSips = sips.asReversed().take(50),
            totalLogCount = logs.size,
            totalDebugLogCount = debugCount,
        )
    }

    companion object {
        private const val TAG = "MainViewModel"

        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    MainViewModel(container) as T
            }
    }
}
