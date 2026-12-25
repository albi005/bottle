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
import hu.alb1.bottle.ble.AdvLogScanMode
import hu.alb1.bottle.ble.AdvLogScanType
import hu.alb1.bottle.ble.AdvLoggerState
import hu.alb1.bottle.ble.BleException
import hu.alb1.bottle.ble.CapSensorSnapshot
import hu.alb1.bottle.ble.CapSettingsSnapshot
import hu.alb1.bottle.ble.LarqDeviceIdentity
import hu.alb1.bottle.ble.ScanProfile
import hu.alb1.bottle.ble.ScannedBottle
import hu.alb1.bottle.data.BottleEntity
import hu.alb1.bottle.data.DebugLogCategory
import hu.alb1.bottle.data.DebugLogEntry
import hu.alb1.bottle.data.TofLogEntry
import hu.alb1.bottle.data.UserPreferences
import hu.alb1.bottle.domain.Sip
import hu.alb1.bottle.domain.TofAlgorithm
import hu.alb1.bottle.health.HealthConnectAvailability
import hu.alb1.bottle.health.HealthPermissionState
import hu.alb1.bottle.proto.CapDoNotDisturbSettings
import hu.alb1.bottle.proto.CapEnumUvActivationMode
import hu.alb1.bottle.proto.CapHydroReminderSettings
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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

data class DiscoveryUiState(
    val isScanning: Boolean = false,
    val foundBottles: Map<String, ScannedBottle> = emptyMap(),
    val errorMessage: String? = null,
)

data class DailyHydrationBar(
    val date: LocalDate,
    val shortLabel: String,
    val totalMl: Int,
    val sipCount: Int,
    val isToday: Boolean,
)

data class BottleDashboardStats(
    val todayTotalMl: Int = 0,
    val todaySipCount: Int = 0,
    val estimatedCurrentMl: Int? = null,
    val last7Days: List<DailyHydrationBar> = emptyList(),
    val recentSips: List<Sip> = emptyList(),
    val totalLogCount: Int = 0,
    val totalDebugLogCount: Int = 0,
)

data class MainUiState(
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = true,
    val isBgScanRegistered: Boolean = false,
    val healthPermissions: HealthPermissionState = HealthPermissionState(
        availability = HealthConnectAvailability.AVAILABLE,
        hasCorePermissions = false,
        hasBackgroundPermission = false,
        hasHistoryPermission = false,
    ),
    val preferences: UserPreferences = UserPreferences(),
    val pairedBottles: List<BottleEntity> = emptyList(),
    val selectedBottleName: String? = null,
    val connectedBottles: Set<String> = emptySet(),
    val syncStages: Map<String, BottleSyncStage> = emptyMap(),
    val capSettings: Map<String, CapSettingsSnapshot> = emptyMap(),
    val capSensors: Map<String, CapSensorSnapshot> = emptyMap(),
    val controlStatus: Map<String, String> = emptyMap(),
    val bleActivity: Map<String, String> = emptyMap(),
    val negotiatedMtus: Map<String, Int> = emptyMap(),
    val advLogger: AdvLoggerState = AdvLoggerState(),
    val stats: BottleDashboardStats = BottleDashboardStats(),
    val selectedDebugCategory: DebugLogCategory? = null,
    val discovery: DiscoveryUiState = DiscoveryUiState(),
    val transientBanner: String? = null,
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
    private val transientBanner = MutableStateFlow<String?>(null)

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

    private val systemSliceFlow = combine(
        blePermissionState,
        bluetoothEnabledState,
        container.backgroundBleScanManager.isRegistered,
        healthPermissionState,
        container.appPreferences.state,
    ) { blePerms, btEnabled, bgRegistered, healthPerms, prefs ->
        SystemSlice(blePerms, btEnabled, bgRegistered, healthPerms, prefs)
    }

    private val bottleSliceFlow = combine(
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

    private val controlSliceFlow = combine(
        container.syncCoordinator.capSettings,
        container.syncCoordinator.capSensors,
        container.syncCoordinator.controlActionStatus,
        selectedDebugCategory,
        transientBanner,
    ) { settings, sensors, status, debugCat, banner ->
        ControlSlice(settings, sensors, status, debugCat, banner)
    }

    private val bleLiveSliceFlow = combine(
        container.syncCoordinator.bleActivity,
        container.syncCoordinator.negotiatedMtus,
        container.bleAdvLogger.state,
    ) { activity, mtus, advLogger ->
        BleLiveSlice(activity, mtus, advLogger)
    }

    val uiState: StateFlow<MainUiState> = combine(
        systemSliceFlow,
        bottleSliceFlow,
        controlSliceFlow,
        bleLiveSliceFlow,
        discoveryState,
    ) { sys, bottle, ctrl, bleLive, discovery ->
        MainUiState(
            hasBlePermissions = sys.blePerms,
            isBluetoothEnabled = sys.btEnabled,
            isBgScanRegistered = sys.bgRegistered,
            healthPermissions = sys.healthPerms,
            preferences = sys.prefs,
            pairedBottles = bottle.pairedBottles,
            selectedBottleName = bottle.selectedBottleName,
            connectedBottles = bottle.connectedBottles,
            syncStages = bottle.syncStages,
            capSettings = ctrl.capSettings,
            capSensors = ctrl.capSensors,
            controlStatus = ctrl.controlStatus,
            bleActivity = bleLive.activity,
            negotiatedMtus = bleLive.mtus,
            advLogger = bleLive.advLogger,
            stats = bottle.stats,
            selectedDebugCategory = ctrl.debugCat,
            discovery = discovery,
            transientBanner = ctrl.banner,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            hasBlePermissions = container.syncCoordinator.hasBlePermissions(),
            isBluetoothEnabled = container.bleScanner.isBluetoothEnabled(),
            preferences = container.appPreferences.state.value,
            advLogger = container.bleAdvLogger.state.value,
        ),
    )

    private data class BleLiveSlice(
        val activity: Map<String, String>,
        val mtus: Map<String, Int>,
        val advLogger: AdvLoggerState,
    )

    private data class SystemSlice(
        val blePerms: Boolean,
        val btEnabled: Boolean,
        val bgRegistered: Boolean,
        val healthPerms: HealthPermissionState,
        val prefs: UserPreferences,
    )

    private data class BottleSlice(
        val pairedBottles: List<BottleEntity>,
        val selectedBottleName: String?,
        val connectedBottles: Set<String>,
        val syncStages: Map<String, BottleSyncStage>,
        val stats: BottleDashboardStats,
    )

    private data class ControlSlice(
        val capSettings: Map<String, CapSettingsSnapshot>,
        val capSensors: Map<String, CapSensorSnapshot>,
        val controlStatus: Map<String, String>,
        val debugCat: DebugLogCategory?,
        val banner: String?,
    )

    fun clearBanner() {
        transientBanner.value = null
    }

    fun refreshSystemState() {
        blePermissionState.value = container.syncCoordinator.hasBlePermissions()
        bluetoothEnabledState.value = container.bleScanner.isBluetoothEnabled()
        viewModelScope.launch {
            healthPermissionState.value = container.healthConnectSyncer.getPermissionState()
            container.backgroundBleScanManager.syncRegistration()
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

    fun setAdvLoggerMode(mode: AdvLogScanMode) {
        container.bleAdvLogger.setScanMode(mode)
    }

    fun setAdvLoggerScanType(scanType: AdvLogScanType) {
        container.bleAdvLogger.setScanType(scanType)
    }

    fun clearAdvLog() {
        viewModelScope.launch {
            container.bleAdvLogger.clearLog()
            transientBanner.value = "BLE advertisement log cleared"
        }
    }

    fun setDailyGoalMl(goalMl: Int) {
        container.appPreferences.setDailyGoalMl(goalMl)
    }

    fun setInstantBackgroundScanEnabled(enabled: Boolean) {
        container.appPreferences.setInstantBackgroundScanEnabled(enabled)
        viewModelScope.launch {
            container.backgroundBleScanManager.syncRegistration()
        }
    }

    fun setBackgroundSyncIntervalMinutes(minutes: Int) {
        container.appPreferences.setBackgroundSyncIntervalMinutes(minutes)
        viewModelScope.launch {
            container.backgroundBleScanManager.syncRegistration()
        }
    }

    fun setQuietHoursEnabled(enabled: Boolean) {
        container.appPreferences.setQuietHoursEnabled(enabled)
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

    fun triggerUv(bleName: String, mode: CapEnumUvActivationMode) {
        viewModelScope.launch {
            container.syncCoordinator.triggerUv(bleName, mode)
                .onSuccess {
                    val label = when (mode) {
                        CapEnumUvActivationMode.UV_ACTIVATION_STANDARD -> "UV Standard started"
                        CapEnumUvActivationMode.UV_ACTIVATION_ADVENTURE -> "UV Adventure started"
                        CapEnumUvActivationMode.UV_ACTIVATION_STOP -> "UV stopped"
                        CapEnumUvActivationMode.UV_ACTIVATION_MAINTENANCE -> "UV Maintenance started"
                    }
                    transientBanner.value = label
                }
                .onFailure { transientBanner.value = "UV command failed: ${it.message}" }
        }
    }

    fun setPowerSavingMode(bleName: String, enabled: Boolean) {
        viewModelScope.launch {
            container.syncCoordinator.setPowerSavingMode(bleName, enabled)
                .onSuccess {
                    transientBanner.value = if (enabled) "Power saving enabled" else "Power saving disabled"
                }
                .onFailure { transientBanner.value = "Failed: ${it.message}" }
        }
    }

    fun syncCapClock(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.syncCapClock(bleName)
                .onSuccess { transientBanner.value = "Cap clock synced to phone" }
                .onFailure { transientBanner.value = "Clock sync failed: ${it.message}" }
        }
    }

    fun updateHydroReminder(bleName: String, settings: CapHydroReminderSettings) {
        viewModelScope.launch {
            container.syncCoordinator.updateHydroReminder(bleName, settings)
                .onSuccess { transientBanner.value = "Hydration reminder saved" }
                .onFailure { transientBanner.value = "Reminder save failed: ${it.message}" }
        }
    }

    fun updateDoNotDisturb(bleName: String, settings: CapDoNotDisturbSettings) {
        viewModelScope.launch {
            container.syncCoordinator.updateDoNotDisturb(bleName, settings)
                .onSuccess { transientBanner.value = "Do Not Disturb saved" }
                .onFailure { transientBanner.value = "DND save failed: ${it.message}" }
        }
    }

    fun measureWaterLevelNow(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.measureWaterLevelNow(bleName)
                .onSuccess { tof ->
                    transientBanner.value = if (tof != null) {
                        "Measured ${tof.distanceInMillimeter} mm (${tof.kcps} kcps)"
                    } else {
                        "No ToF reading returned"
                    }
                }
                .onFailure { transientBanner.value = "Measurement failed: ${it.message}" }
        }
    }

    fun readLiveSensors(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.readLiveSensors(bleName)
                .onFailure { transientBanner.value = "Sensor read failed: ${it.message}" }
        }
    }

    fun refreshCapSettings(bleName: String) {
        viewModelScope.launch {
            container.syncCoordinator.refreshCapSettings(bleName)
                .onFailure { transientBanner.value = "Settings read failed: ${it.message}" }
        }
    }

    companion object {
        private const val TAG = "MainViewModel"

        internal fun computeStats(
            bottle: BottleEntity,
            logs: List<TofLogEntry>,
            debugCount: Int,
            zone: ZoneId = ZoneId.systemDefault(),
            today: LocalDate = LocalDate.now(zone),
        ): BottleDashboardStats {
            val algo = TofAlgorithm.forBottleSize(bottle.bottleSizeMl)
            val sips = algo.processLogs(logs)

            val sipsByDate = sips.groupBy { sip ->
                Instant.ofEpochSecond(sip.timestamp).atZone(zone).toLocalDate()
            }

            val last7Days = (6 downTo 0).map { offset ->
                val day = today.minusDays(offset.toLong())
                val daySips = sipsByDate[day].orEmpty()
                DailyHydrationBar(
                    date = day,
                    shortLabel = day.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()),
                    totalMl = daySips.sumOf { it.volumeMl }.roundToInt(),
                    sipCount = daySips.size,
                    isToday = offset == 0,
                )
            }

            val todayBar = last7Days.last()
            val latestDist = bottle.lastDistanceMm ?: logs.lastOrNull()?.distanceInMillimeter
            val estimatedCurrentMl = latestDist?.let { dist ->
                algo.distanceToVolume(dist).roundToInt()
            }

            return BottleDashboardStats(
                todayTotalMl = todayBar.totalMl,
                todaySipCount = todayBar.sipCount,
                estimatedCurrentMl = estimatedCurrentMl,
                last7Days = last7Days,
                recentSips = sips.asReversed().take(100),
                totalLogCount = logs.size,
                totalDebugLogCount = debugCount,
            )
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    MainViewModel(container) as T
            }
    }
}
