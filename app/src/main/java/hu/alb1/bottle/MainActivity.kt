package hu.alb1.bottle

import android.Manifest
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.IntentSender
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.core.content.getSystemService
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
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
