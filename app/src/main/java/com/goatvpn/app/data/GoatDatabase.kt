package com.goatvpn.app.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ConfigEntity::class,
        ConfigTestHistoryEntity::class,
        TestTrafficStatsEntity::class,
        ActiveSpeedHistoryEntity::class,
        ConfigTestOutcomeEntity::class,
        BootstrapStateEntity::class,
        MaintenanceStateEntity::class,
        MaintenanceQueueEntity::class
    ],
    version = 17,
    exportSchema = false
)
abstract class GoatDatabase : RoomDatabase() {

    abstract fun configDao(): ConfigDao
    abstract fun testTrafficStatsDao(): TestTrafficStatsDao

    companion object {

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE configs ADD COLUMN lastGeneralTestAt INTEGER DEFAULT NULL"
                )

                db.execSQL(
                    "ALTER TABLE configs ADD COLUMN lastTestPassed INTEGER DEFAULT NULL"
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN consecutiveGeneralInconclusive INTEGER NOT NULL DEFAULT 0
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastGeneralTestStatus TEXT DEFAULT NULL
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastOverallTestStatus TEXT DEFAULT NULL
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastGeneralPingMs INTEGER DEFAULT NULL
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastGeneralDownloadSpeedKbps REAL DEFAULT NULL
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastGeneralTestDurationMs INTEGER DEFAULT NULL
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastGeneralValidAt INTEGER DEFAULT NULL
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastGeneralValidStatus TEXT DEFAULT NULL
                    """.trimIndent()
                )
            }
        }

        // ایجاد جدول تاریخچه سه تست معتبر Local
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS config_test_history (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        configId TEXT NOT NULL,
                        pingMs INTEGER,
                        downloadSpeedKbps REAL NOT NULL,
                        testedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS
                    index_config_test_history_configId_testedAt
                    ON config_test_history (configId, testedAt)
                    """.trimIndent()
                )
            }
        }

        // Deprecated legacy column retained for on-device schema migration compatibility.
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN isStandby INTEGER NOT NULL DEFAULT 0
                    """.trimIndent()
                )
            }
        }

        // ایجاد جدول دائمی آمار مصرف دانلود تست‌ها
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS test_traffic_stats (
                        id INTEGER NOT NULL PRIMARY KEY,
                        activeDirectBytes INTEGER NOT NULL DEFAULT 0,
                        activeProxyBytes INTEGER NOT NULL DEFAULT 0,
                        activeTestCount INTEGER NOT NULL DEFAULT 0,
                        activeRetryCount INTEGER NOT NULL DEFAULT 0,
                        standbyDirectBytes INTEGER NOT NULL DEFAULT 0,
                        standbyProxyBytes INTEGER NOT NULL DEFAULT 0,
                        standbyTestCount INTEGER NOT NULL DEFAULT 0,
                        standbyRetryCount INTEGER NOT NULL DEFAULT 0,
                        generalDirectBytes INTEGER NOT NULL DEFAULT 0,
                        generalProxyBytes INTEGER NOT NULL DEFAULT 0,
                        generalTestCount INTEGER NOT NULL DEFAULT 0,
                        generalRetryCount INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    INSERT OR IGNORE INTO test_traffic_stats (id)
                    VALUES (1)
                    """.trimIndent()
                )
            }
        }

        // ایجاد جدول مستقل تاریخچه سرعت Active
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS active_speed_history (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        configId TEXT NOT NULL,
                        downloadSpeedKbps REAL NOT NULL,
                        testedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS
                    index_active_speed_history_configId_testedAt
                    ON active_speed_history (configId, testedAt)
                    """.trimIndent()
                )
            }
        }

        // ایجاد جدول ثبت دو نتیجه آخر تست Local
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS config_test_outcomes (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        configId TEXT NOT NULL,
                        status TEXT NOT NULL,
                        testedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS
                    index_config_test_outcomes_configId_testedAt
                    ON config_test_outcomes (configId, testedAt)
                    """.trimIndent()
                )
            }
        }

        // اضافه شدن اطلاعات مستقل پشتیبانی IPv6 برای هر کانفیگ
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN backendRank INTEGER DEFAULT NULL
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS bootstrap_state (
                        id INTEGER NOT NULL PRIMARY KEY,
                        activeConfigId TEXT,
                        reserveConfigId TEXT,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    INSERT OR IGNORE INTO bootstrap_state
                    (id, activeConfigId, reserveConfigId, updatedAt)
                    VALUES (1, NULL, NULL, ${System.currentTimeMillis()})
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE configs ADD COLUMN backendTestStatus TEXT DEFAULT NULL"
                )
                db.execSQL(
                    "ALTER TABLE configs ADD COLUMN backendLastTestedAt INTEGER DEFAULT NULL"
                )
            }
        }

        // Separate the General failure streak from Local test outcomes.
        // Existing mixed counters cannot be reconstructed safely, so the new
        // General-only counter starts at zero without touching stored history.
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE configs ADD COLUMN consecutiveGeneralFailures INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        // Track consecutive SLOW results independently from General FAILs.
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE configs ADD COLUMN consecutiveGeneralSlow INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS maintenance_state (
                        id INTEGER NOT NULL PRIMARY KEY,
                        apiCursor TEXT,
                        lastApiSyncAt INTEGER,
                        lastGeneralScanAt INTEGER,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    INSERT OR IGNORE INTO maintenance_state
                    (id, apiCursor, lastApiSyncAt, lastGeneralScanAt, updatedAt)
                    VALUES (1, NULL, NULL, NULL, ${System.currentTimeMillis()})
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS maintenance_queue (
                        configId TEXT NOT NULL,
                        taskType TEXT NOT NULL,
                        enqueuedAt INTEGER NOT NULL,
                        attempts INTEGER NOT NULL,
                        lastAttemptAt INTEGER,
                        PRIMARY KEY(configId, taskType)
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE INDEX IF NOT EXISTS
                    index_maintenance_queue_taskType_enqueuedAt
                    ON maintenance_queue (taskType, enqueuedAt)
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN ipv6SupportStatus TEXT NOT NULL DEFAULT 'UNKNOWN'
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN ipv6ProbeLatencyMs INTEGER
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    ALTER TABLE configs
                    ADD COLUMN lastIpv6TestAt INTEGER
                    """.trimIndent()
                )
            }
        }
    }
}
