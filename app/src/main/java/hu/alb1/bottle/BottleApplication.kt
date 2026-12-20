package hu.alb1.bottle

import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.core.content.getSystemService
import androidx.room.Room
import hu.alb1.bottle.ble.BleScanner
import hu.alb1.bottle.data.AppDatabase
import hu.alb1.bottle.health.HealthConnectSyncer
import hu.alb1.bottle.sync.BottleSyncCoordinator
import hu.alb1.bottle.sync.SyncWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AppContainer(application: Application) {
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val database: AppDatabase = Room.databaseBuilder(
        application.applicationContext,
        AppDatabase::class.java,
        "bottle.db",
    )
        .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3)
        .build()

    val bleScanner: BleScanner = BleScanner(
        bluetoothManager = application.getSystemService<BluetoothManager>(),
    )

    val healthConnectSyncer: HealthConnectSyncer = HealthConnectSyncer(application.applicationContext)

    val syncCoordinator: BottleSyncCoordinator = BottleSyncCoordinator(
        appContext = application.applicationContext,
        appScope = appScope,
        bleScanner = bleScanner,
        bottleDao = database.bottleDao(),
        tofLogDao = database.tofLogDao(),
        debugLogDao = database.debugLogDao(),
        healthConnectSyncer = healthConnectSyncer,
    )
}

class BottleApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        SyncWorker.schedulePeriodic(this)
    }
}
