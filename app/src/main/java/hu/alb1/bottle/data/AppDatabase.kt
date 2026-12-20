package hu.alb1.bottle.data

import androidx.paging.PagingSource
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import hu.alb1.bottle.proto.CapEnumTofTriggerType
import kotlinx.coroutines.flow.Flow

@Database(
    entities = [BottleEntity::class, TofLogEntry::class, DebugLogEntry::class],
    version = 3,
    exportSchema = false,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun bottleDao(): BottleDao
    abstract fun tofLogDao(): TofLogDao
    abstract fun debugLogDao(): DebugLogDao

    companion object {
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `debug_log` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `bottle_name` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `summary` TEXT NOT NULL,
                        `details` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_debug_log_bottle_name_category_timestamp` ON `debug_log` (`bottle_name`, `category`, `timestamp`)"
                )
            }
        }
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS User")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `bottles` (
                        `ble_name` TEXT NOT NULL,
                        `serial_hex` TEXT,
                        `display_name` TEXT NOT NULL,
                        `last_mac_address` TEXT,
                        `companion_association_id` INTEGER,
                        `bottle_size_ml` INTEGER NOT NULL DEFAULT 1000,
                        `battery_percent` INTEGER,
                        `firmware_revision` TEXT,
                        `last_distance_mm` INTEGER,
                        `last_seen_epoch_sec` INTEGER,
                        `last_synced_epoch_sec` INTEGER,
                        PRIMARY KEY(`ble_name`)
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `tof_log_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `bottle_name` TEXT NOT NULL DEFAULT '',
                        `timestamp` INTEGER NOT NULL,
                        `trigger_type` INTEGER NOT NULL,
                        `distance_mm` INTEGER NOT NULL,
                        `kcps` INTEGER NOT NULL,
                        `uv_led_temp_ohm` REAL NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `tof_log_new` (`id`, `bottle_name`, `timestamp`, `trigger_type`, `distance_mm`, `kcps`, `uv_led_temp_ohm`)
                    SELECT `id`, '', `timestamp`, `trigger_type`, `distance_mm`, `kcps`, `uv_led_temp_ohm` FROM `tof_log`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `tof_log`")
                db.execSQL("ALTER TABLE `tof_log_new` RENAME TO `tof_log`")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_tof_log_bottle_name_timestamp` ON `tof_log` (`bottle_name`, `timestamp`)"
                )
            }
        }
    }
}

class Converters {
    @TypeConverter
    fun fromTriggerType(value: CapEnumTofTriggerType): Int = value.value

    @TypeConverter
    fun toTriggerType(value: Int): CapEnumTofTriggerType =
        CapEnumTofTriggerType.fromValue(value) ?: CapEnumTofTriggerType.TYPE_REQUEST

    @TypeConverter
    fun fromDebugCategory(value: DebugLogCategory): String = value.name

    @TypeConverter
    fun toDebugCategory(value: String): DebugLogCategory =
        runCatching { DebugLogCategory.valueOf(value) }.getOrDefault(DebugLogCategory.STATE)
}

enum class DebugLogCategory(val label: String) {
    STATE("State"),
    ACTIVATION("UV"),
    FAULT("Fault"),
    ADC_ACTIVATION("ADC UV"),
    ADC_CHARGING("ADC Chg"),
}

@Entity(tableName = "bottles")
data class BottleEntity(
    @PrimaryKey
    @ColumnInfo(name = "ble_name")
    val bleName: String,
    @ColumnInfo(name = "serial_hex")
    val serialHex: String? = null,
    @ColumnInfo(name = "display_name")
    val displayName: String = bleName,
    @ColumnInfo(name = "last_mac_address")
    val lastMacAddress: String? = null,
    @ColumnInfo(name = "companion_association_id")
    val companionAssociationId: Int? = null,
    @ColumnInfo(name = "bottle_size_ml", defaultValue = "1000")
    val bottleSizeMl: Int = 1000,
    @ColumnInfo(name = "battery_percent")
    val batteryPercent: Int? = null,
    @ColumnInfo(name = "firmware_revision")
    val firmwareRevision: String? = null,
    @ColumnInfo(name = "last_distance_mm")
    val lastDistanceMm: Int? = null,
    @ColumnInfo(name = "last_seen_epoch_sec")
    val lastSeenEpochSec: Long? = null,
    @ColumnInfo(name = "last_synced_epoch_sec")
    val lastSyncedEpochSec: Long? = null,
)

@Dao
interface BottleDao {
    @Query("SELECT * FROM bottles ORDER BY display_name ASC")
    fun observeAll(): Flow<List<BottleEntity>>

    @Query("SELECT * FROM bottles ORDER BY display_name ASC")
    suspend fun getAll(): List<BottleEntity>

    @Query("SELECT * FROM bottles WHERE ble_name = :bleName LIMIT 1")
    suspend fun getByName(bleName: String): BottleEntity?

    @Query("SELECT * FROM bottles WHERE companion_association_id = :associationId LIMIT 1")
    suspend fun getByAssociationId(associationId: Int): BottleEntity?

    @Upsert
    suspend fun upsert(bottle: BottleEntity)

    @Query("DELETE FROM bottles WHERE ble_name = :bleName")
    suspend fun deleteByName(bleName: String)
}

@Entity(
    tableName = "tof_log",
    indices = [
        Index(value = ["bottle_name", "timestamp"], unique = true),
    ],
)
data class TofLogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "bottle_name", defaultValue = "") val bottleName: String = "",
    @ColumnInfo(name = "timestamp") val timestamp: Long,
    @ColumnInfo(name = "trigger_type") val triggerType: CapEnumTofTriggerType,
    @ColumnInfo(name = "distance_mm") val distanceInMillimeter: Int,
    @ColumnInfo(name = "kcps") val kcps: Int,
    @ColumnInfo(name = "uv_led_temp_ohm") val uvLedTempInOhm: Float,
)

@Dao
interface TofLogDao {
    @Query("SELECT * FROM tof_log WHERE bottle_name = :bottleName ORDER BY timestamp ASC, id ASC")
    fun observeAllForBottle(bottleName: String): Flow<List<TofLogEntry>>

    @Query("SELECT * FROM tof_log WHERE bottle_name = :bottleName ORDER BY timestamp ASC, id ASC")
    suspend fun getAllForBottle(bottleName: String): List<TofLogEntry>

    @Query("SELECT MAX(timestamp) FROM tof_log WHERE bottle_name = :bottleName")
    suspend fun getLatestTimestamp(bottleName: String): Long?

    @Query("SELECT COUNT(*) FROM tof_log WHERE bottle_name = :bottleName")
    fun observeCountForBottle(bottleName: String): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(entries: List<TofLogEntry>)

    @Query("SELECT * FROM tof_log WHERE bottle_name = :bottleName ORDER BY timestamp DESC, id DESC")
    fun getPagedForBottle(bottleName: String): PagingSource<Int, TofLogEntry>

    @Query("UPDATE OR IGNORE tof_log SET bottle_name = :bottleName WHERE bottle_name = ''")
    suspend fun claimUnassignedLogs(bottleName: String)

    @Query("DELETE FROM tof_log WHERE bottle_name = :bottleName")
    suspend fun deleteForBottle(bottleName: String)
}

@Entity(
    tableName = "debug_log",
    indices = [
        Index(value = ["bottle_name", "category", "timestamp"], unique = true),
    ],
)
data class DebugLogEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "bottle_name") val bottleName: String,
    @ColumnInfo(name = "category") val category: DebugLogCategory,
    @ColumnInfo(name = "timestamp") val timestamp: Long,
    @ColumnInfo(name = "summary") val summary: String,
    @ColumnInfo(name = "details") val details: String = "",
)

@Dao
interface DebugLogDao {
    @Query("SELECT MAX(timestamp) FROM debug_log WHERE bottle_name = :bottleName AND category = :category")
    suspend fun getLatestTimestamp(bottleName: String, category: DebugLogCategory): Long?

    @Query("SELECT COUNT(*) FROM debug_log WHERE bottle_name = :bottleName")
    fun observeCountForBottle(bottleName: String): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(entries: List<DebugLogEntry>)

    @Query("SELECT * FROM debug_log WHERE bottle_name = :bottleName ORDER BY timestamp DESC, id DESC")
    fun getPagedAllForBottle(bottleName: String): PagingSource<Int, DebugLogEntry>

    @Query("SELECT * FROM debug_log WHERE bottle_name = :bottleName AND category = :category ORDER BY timestamp DESC, id DESC")
    fun getPagedByCategory(bottleName: String, category: DebugLogCategory): PagingSource<Int, DebugLogEntry>

    @Query("DELETE FROM debug_log WHERE bottle_name = :bottleName")
    suspend fun deleteForBottle(bottleName: String)
}
