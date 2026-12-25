package hu.alb1.bottle

import android.Manifest
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.getSystemService
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import hu.alb1.bottle.ble.AdvLogScanMode
import hu.alb1.bottle.ble.AdvLogScanType
import hu.alb1.bottle.ble.BleAdvLoggerService
import hu.alb1.bottle.ble.BleScanner
import hu.alb1.bottle.health.HealthConnectSyncer
import hu.alb1.bottle.ui.BottleScreen
import hu.alb1.bottle.ui.MainViewModel
import hu.alb1.bottle.ui.theme.BottleTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels {
        MainViewModel.factory((application as BottleApplication).container)
    }

    private val blePermissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            viewModel.refreshSystemState()
            if (viewModel.uiState.value.hasBlePermissions) {
                viewModel.onForegroundStarted()
            }
        }

    private var pendingAdvLoggerStart: Triple<String?, AdvLogScanMode, AdvLogScanType>? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val pending = pendingAdvLoggerStart
            pendingAdvLoggerStart = null
            if (pending != null) {
                BleAdvLoggerService.start(this, pending.first, pending.second, pending.third)
            }
        }

    private val healthPermissionsLauncher =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
            viewModel.onHealthPermissionsUpdated()
        }

    private val companionAssociationLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                val assoc = result.data?.getParcelableExtra(
                    CompanionDeviceManager.EXTRA_ASSOCIATION,
                    AssociationInfo::class.java,
                )
                if (assoc != null) {
                    viewModel.pairCompanionAssociation(assoc)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val pagedLogs = viewModel.pagedLogs.collectAsLazyPagingItems()
            val pagedDebugLogs = viewModel.pagedDebugLogs.collectAsLazyPagingItems()

            LifecycleStartEffect(Unit) {
                viewModel.onForegroundStarted()
                onStopOrDispose {
                    viewModel.stopDiscoveryScan()
                }
            }

            BottleTheme {
                BottleScreen(
                    uiState = uiState,
                    pagedLogs = pagedLogs,
                    pagedDebugLogs = pagedDebugLogs,
                    onClearBanner = viewModel::clearBanner,
                    onRequestBlePermissions = ::requestBlePermissions,
                    onRequestHealthPermissions = ::requestHealthPermissions,
                    onLaunchCompanionPicker = ::launchCompanionAssociation,
                    onStartDiscoveryScan = viewModel::startDiscoveryScan,
                    onStopDiscoveryScan = viewModel::stopDiscoveryScan,
                    onPairScannedBottle = viewModel::pairScannedBottle,
                    onSelectBottle = viewModel::selectBottle,
                    onSelectDebugCategory = viewModel::selectDebugCategory,
                    onSyncBottle = viewModel::syncBottle,
                    onDisconnectBottle = viewModel::disconnectBottle,
                    onSyncHealthConnectOnly = viewModel::syncHealthConnectOnly,
                    onUnpairBottle = viewModel::unpairBottle,
                    onMeasureWaterLevel = viewModel::measureWaterLevelNow,
                    onTriggerUv = viewModel::triggerUv,
                    onSetPowerSaving = viewModel::setPowerSavingMode,
                    onSyncClock = viewModel::syncCapClock,
                    onSaveHydroReminder = viewModel::updateHydroReminder,
                    onSaveDoNotDisturb = viewModel::updateDoNotDisturb,
                    onReadLiveSensors = viewModel::readLiveSensors,
                    onRefreshCapSettings = viewModel::refreshCapSettings,
                    onSetDailyGoalMl = viewModel::setDailyGoalMl,
                    onSetInstantBgScan = viewModel::setInstantBackgroundScanEnabled,
                    onSetBgSyncIntervalMinutes = viewModel::setBackgroundSyncIntervalMinutes,
                    onSetQuietHoursEnabled = viewModel::setQuietHoursEnabled,
                    onSetAdvLoggerEnabled = ::setAdvLoggerEnabled,
                    onSetAdvLoggerMode = ::setAdvLoggerMode,
                    onSetAdvLoggerScanType = ::setAdvLoggerScanType,
                    onClearAdvLog = viewModel::clearAdvLog,
                    onShareAdvLog = ::shareAdvLogCsv,
                )
            }
        }

        if (!(application as BottleApplication).container.syncCoordinator.hasBlePermissions()) {
            requestBlePermissions()
        }
    }

    private fun requestBlePermissions() {
        blePermissionsLauncher.launch(
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        )
    }

    private fun requestHealthPermissions() {
        runCatching {
            healthPermissionsLauncher.launch(HealthConnectSyncer.ALL_PERMISSIONS)
        }.onFailure { err ->
            Log.w(TAG, "Failed to launch Health Connect permission dialog: ${err.message}")
        }
    }

    private fun setAdvLoggerEnabled(bottleName: String?, enabled: Boolean) {
        if (!enabled) {
            BleAdvLoggerService.stop(this)
            return
        }
        val state = viewModel.uiState.value.advLogger
        val hasNotifPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasNotifPerm) {
            BleAdvLoggerService.start(this, bottleName, state.scanMode, state.scanType)
        } else {
            pendingAdvLoggerStart = Triple(bottleName, state.scanMode, state.scanType)
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun setAdvLoggerMode(bottleName: String?, mode: AdvLogScanMode) {
        viewModel.setAdvLoggerMode(mode)
        val state = viewModel.uiState.value.advLogger
        if (state.isRunning) {
            BleAdvLoggerService.start(this, bottleName, mode, state.scanType)
        }
    }

    private fun setAdvLoggerScanType(bottleName: String?, scanType: AdvLogScanType) {
        viewModel.setAdvLoggerScanType(scanType)
        val state = viewModel.uiState.value.advLogger
        if (state.isRunning) {
            BleAdvLoggerService.start(this, bottleName, state.scanMode, scanType)
        }
    }

    private fun shareAdvLogCsv() {
        val file = (application as BottleApplication).container.bleAdvLogger.logFile
        if (!file.exists() || file.length() == 0L) return
        runCatching {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "LARQ BLE Advertisement Log")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(sendIntent, "Export BLE Ad Log CSV"))
        }.onFailure { err ->
            Log.w(TAG, "Failed to share BLE ad log CSV: ${err.message}")
        }
    }

    private fun launchCompanionAssociation() {
        val cdm = getSystemService<CompanionDeviceManager>() ?: return
        val request = BleScanner.buildCompanionAssociationRequest()
        cdm.associate(
            request,
            mainExecutor,
            object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) {
                    companionAssociationLauncher.launch(
                        IntentSenderRequest.Builder(intentSender).build()
                    )
                }

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    viewModel.pairCompanionAssociation(associationInfo)
                }

                override fun onFailure(error: CharSequence?) {
                    Log.w(TAG, "Companion association failed: $error")
                }
            },
        )
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
