package com.goatvpn.app.data

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

object DatabaseProvider {

    @Volatile
    private var INSTANCE: GoatDatabase? = null

    fun getDatabase(context: Context): GoatDatabase {
        return INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(
                context.applicationContext,
                GoatDatabase::class.java,
                "goatvpn_database"
            )
                .addMigrations(
                    GoatDatabase.MIGRATION_1_2,
                    GoatDatabase.MIGRATION_2_3,
                    GoatDatabase.MIGRATION_3_4,
                    GoatDatabase.MIGRATION_4_5,
                    GoatDatabase.MIGRATION_5_6,
                    GoatDatabase.MIGRATION_6_7,
                    GoatDatabase.MIGRATION_7_8,
                    GoatDatabase.MIGRATION_8_9,
                    GoatDatabase.MIGRATION_9_10,
                    GoatDatabase.MIGRATION_10_11,
                    GoatDatabase.MIGRATION_11_12,
                    GoatDatabase.MIGRATION_12_13,
                    GoatDatabase.MIGRATION_13_14,
                    GoatDatabase.MIGRATION_14_15,
                    GoatDatabase.MIGRATION_15_16,
                    GoatDatabase.MIGRATION_16_17
                )
                .addCallback(
                    object : RoomDatabase.Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            super.onCreate(db)
                            Log.i("GoatVPN_DB", "DATABASE_CREATED name=goatvpn_database")

                            db.execSQL(
                                """
                                INSERT OR IGNORE INTO test_traffic_stats (id)
                                VALUES (1)
                                """.trimIndent()
                            )

                            db.execSQL(
                                """
                                INSERT OR IGNORE INTO bootstrap_state
                                (id, activeConfigId, reserveConfigId, updatedAt)
                                VALUES (1, NULL, NULL, ${System.currentTimeMillis()})
                                """.trimIndent()
                            )

                            db.execSQL(
                                """
                                INSERT OR IGNORE INTO maintenance_state
                                (id, apiCursor, lastApiSyncAt, lastGeneralScanAt, updatedAt)
                                VALUES (1, NULL, NULL, NULL, ${System.currentTimeMillis()})
                                """.trimIndent()
                            )
                        }

                        override fun onOpen(db: SupportSQLiteDatabase) {
                            super.onOpen(db)
                            val count = db.query("SELECT COUNT(*) FROM configs").use { cursor ->
                                if (cursor.moveToFirst()) cursor.getInt(0) else -1
                            }
                            Log.i(
                                "GoatVPN_DB",
                                "DATABASE_OPENED name=goatvpn_database configCount=$count"
                            )
                        }
                    }
                )
                .build()
                .also {
                    INSTANCE = it
                }
        }
    }
}
