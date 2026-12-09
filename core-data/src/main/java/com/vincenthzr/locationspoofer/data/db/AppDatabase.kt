package com.vincenthzr.locationspoofer.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        LocationRecord::class,
        LocationConnectedWifi::class,
        WifiDevice::class, LocationWifi::class,
        BluetoothDevice::class, LocationBluetooth::class,
        CellDevice::class, LocationCell::class,
        SavedRouteEntity::class, CollectionRouteRecord::class
    ],
    version = 12,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun environmentDao(): EnvironmentDao
    abstract fun savedRouteDao(): SavedRouteDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE location_records ADD COLUMN placeName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE location_records ADD COLUMN remark TEXT NOT NULL DEFAULT ''")
            }
        }

        private val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE location_records ADD COLUMN selectedWifiBssid TEXT")
                db.execSQL("ALTER TABLE location_records ADD COLUMN selectedBluetoothAddress TEXT")
                db.execSQL("ALTER TABLE location_records ADD COLUMN selectedCellKey TEXT")
            }
        }

        private val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS index_location_records_lat_lng ON location_records(lat, lng)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_location_records_timestamp ON location_records(timestamp)")
            }
        }

        private val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS collection_routes (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, name TEXT NOT NULL, remark TEXT NOT NULL, pointsJson TEXT NOT NULL, halfWidthM REAL NOT NULL, timestamp INTEGER NOT NULL)")
                db.execSQL("ALTER TABLE location_records ADD COLUMN collectionRouteId INTEGER REFERENCES collection_routes(id) ON DELETE CASCADE")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_location_records_collectionRouteId ON location_records(collectionRouteId)")
            }
        }

        /** 判断表里是否已有某列，用于把迁移写成幂等，避免个别机器上重复执行时报 duplicate column。 */
        private fun hasColumn(
            db: androidx.sqlite.db.SupportSQLiteDatabase,
            table: String,
            column: String
        ): Boolean = db.query("PRAGMA table_info($table)").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIndex >= 0 && cursor.getString(nameIndex) == column) return@use true
            }
            false
        }

        /** 3.0.20 移植：saved_routes 增加"真实 GPS 录制"标记与草稿 UUID（幂等） */
        private val MIGRATION_9_10 = object : androidx.room.migration.Migration(9, 10) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                if (!hasColumn(db, "saved_routes", "syncId")) {
                    try {
                        db.execSQL("ALTER TABLE saved_routes ADD COLUMN syncId TEXT")
                    } catch (e: Exception) {
                        // 并发/重复迁移兜底：只有列确实不存在时才重新抛
                        if (!hasColumn(db, "saved_routes", "syncId")) throw e
                    }
                }
                if (!hasColumn(db, "saved_routes", "recorded")) {
                    try {
                        db.execSQL("ALTER TABLE saved_routes ADD COLUMN recorded INTEGER NOT NULL DEFAULT 0")
                    } catch (e: Exception) {
                        if (!hasColumn(db, "saved_routes", "recorded")) throw e
                    }
                }
            }
        }

        /**
         * 10 → 11 只为“刷新 Room 身份哈希”：
         * v10 的 saved_routes.syncId/recorded 在早期构建里没有写 @ColumnInfo 默认值，
         * 同一 version=10 下 Room 算出的 identity hash 与现在不同，老数据升级会抛
         * "Room cannot verify the data integrity" 直接闪退。提升版本号 + 空迁移即可让 Room 重写哈希，
         * 不丢数据。
         */
        private val MIGRATION_10_11 = object : androidx.room.migration.Migration(10, 11) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                // 表结构已在 9→10 建好，这里只需要让 Room 更新 identity hash
            }
        }

        /** 读取某张表的列名集合；表不存在时返回空集。 */
        private fun columnNames(
            db: androidx.sqlite.db.SupportSQLiteDatabase,
            table: String
        ): Set<String> {
            val names = mutableSetOf<String>()
            db.query("PRAGMA table_info($table)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                while (cursor.moveToNext()) {
                    if (nameIndex >= 0) names.add(cursor.getString(nameIndex))
                }
            }
            return names
        }

        /**
         * 11 → 12：让 saved_routes 的表结构精确对齐当前实体。
         *
         * 历史构建里 `recorded` 列有两种形态：早期构建通过迁移 DDL 建出的是 `DEFAULT 0`，
         * 但更早的一次全新安装建库时实体没有声明默认值，列上没有 DEFAULT。Room 在迁移后会
         * 逐列比对 defaultValue，两者不一致就抛
         * "Migration didn't properly handle: saved_routes"（OnePlus 反馈的第二次闪退）。
         * 这里直接重建该表并拷贝数据，保证结构与实体完全一致；旧库没有的列用默认值补。
         */
        private val MIGRATION_11_12 = object : androidx.room.migration.Migration(11, 12) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                val columns = columnNames(db, "saved_routes")
                if (columns.isEmpty()) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS saved_routes (" +
                            "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                            "name TEXT NOT NULL, " +
                            "pointsJson TEXT NOT NULL, " +
                            "timestamp INTEGER NOT NULL, " +
                            "syncId TEXT, " +
                            "recorded INTEGER NOT NULL DEFAULT 0)"
                    )
                    return
                }
                db.execSQL("DROP TABLE IF EXISTS saved_routes_new")
                db.execSQL(
                    "CREATE TABLE saved_routes_new (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "name TEXT NOT NULL, " +
                        "pointsJson TEXT NOT NULL, " +
                        "timestamp INTEGER NOT NULL, " +
                        "syncId TEXT, " +
                        "recorded INTEGER NOT NULL DEFAULT 0)"
                )
                val syncExpr = if (columns.contains("syncId")) "syncId" else "NULL"
                val recordedExpr = if (columns.contains("recorded")) "COALESCE(recorded, 0)" else "0"
                db.execSQL(
                    "INSERT INTO saved_routes_new (id, name, pointsJson, timestamp, syncId, recorded) " +
                        "SELECT id, name, pointsJson, timestamp, $syncExpr, $recordedExpr FROM saved_routes"
                )
                db.execSQL("DROP TABLE saved_routes")
                db.execSQL("ALTER TABLE saved_routes_new RENAME TO saved_routes")
            }
        }

        private fun buildDatabase(context: Context): AppDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                AppDatabase::class.java,
                "environment_database"
            )
                .addMigrations(
                    MIGRATION_3_4, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                    MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12
                )
                .fallbackToDestructiveMigration()
                .build()

        fun getDatabase(context: Context): AppDatabase {
            INSTANCE?.let { return it }
            synchronized(this) {
                INSTANCE?.let { return it }
                var instance = buildDatabase(context)
                try {
                    // 提前触发 open + identity 校验，避免在业务协程里异步抛异常导致闪退
                    instance.openHelper.writableDatabase
                } catch (t: Throwable) {
                    val message = t.message.orEmpty()
                    val identityMismatch = t is IllegalStateException && (
                        message.contains("Room cannot verify the data integrity") ||
                            message.contains("Migration didn't properly handle")
                        )
                    runCatching { instance.close() }
                    if (identityMismatch) {
                        // 兜底：重建空库，宁可丢历史数据也不让用户陷入闪退循环（正常情况下上面的迁移已能避免）
                        android.util.Log.e(
                            "LocationSpoofer",
                            "Room identity mismatch, rebuilding database",
                            t
                        )
                        runCatching { context.deleteDatabase("environment_database") }
                        instance = buildDatabase(context)
                        runCatching { instance.openHelper.writableDatabase }
                    } else {
                        throw t
                    }
                }
                INSTANCE = instance
                return instance
            }
        }
    }
}
