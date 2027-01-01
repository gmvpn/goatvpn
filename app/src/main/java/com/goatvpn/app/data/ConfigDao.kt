package com.goatvpn.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface ConfigDao {

    // --------------------------------------------------
    // Durable background maintenance state and queue
    // --------------------------------------------------

    @Query("SELECT * FROM maintenance_state WHERE id = 1 LIMIT 1")
    suspend fun getMaintenanceState(): MaintenanceStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveMaintenanceState(state: MaintenanceStateEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueueMaintenanceTask(task: MaintenanceQueueEntity)

    @Query("""
        SELECT * FROM maintenance_queue
        WHERE taskType = :taskType
        ORDER BY enqueuedAt ASC
        LIMIT :limit
    """)
    suspend fun getMaintenanceTasks(
        taskType: String,
        limit: Int
    ): List<MaintenanceQueueEntity>

    @Query("""
        UPDATE maintenance_queue
        SET attempts = attempts + 1,
            lastAttemptAt = :attemptedAt
        WHERE configId = :configId AND taskType = :taskType
    """)
    suspend fun markMaintenanceAttempt(
        configId: String,
        taskType: String,
        attemptedAt: Long
    )

    @Query("""
        DELETE FROM maintenance_queue
        WHERE configId = :configId AND taskType = :taskType
    """)
    suspend fun removeMaintenanceTask(
        configId: String,
        taskType: String
    )

    @Query("DELETE FROM maintenance_queue WHERE taskType = :taskType")
    suspend fun clearMaintenanceTasks(taskType: String)

    @Query("DELETE FROM maintenance_queue WHERE configId = :configId")
    suspend fun removeAllMaintenanceTasks(configId: String)

    // --------------------------------------------------
    // وضعیت پایدار Bootstrap: Active و Reserve
    // --------------------------------------------------

    @Query("SELECT * FROM bootstrap_state WHERE id = 1 LIMIT 1")
    suspend fun getBootstrapState(): BootstrapStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveBootstrapState(state: BootstrapStateEntity)

    @Query("""
        UPDATE bootstrap_state
        SET activeConfigId = :activeId,
            reserveConfigId = :reserveId,
            updatedAt = :updatedAt
        WHERE id = 1
    """)
    suspend fun updateBootstrapRoles(
        activeId: String?,
        reserveId: String?,
        updatedAt: Long
    )

    @Query("""
        UPDATE bootstrap_state
        SET activeConfigId = :activeId,
            reserveConfigId = :reserveId,
            updatedAt = :updatedAt
        WHERE id = 1
          AND activeConfigId IS :expectedActiveId
          AND reserveConfigId IS :expectedReserveId
          AND updatedAt = :expectedUpdatedAt
    """)
    suspend fun compareAndSetBootstrapRoles(
        expectedActiveId: String?,
        expectedReserveId: String?,
        expectedUpdatedAt: Long,
        activeId: String?,
        reserveId: String?,
        updatedAt: Long
    ): Int


    // --------------------------------------------------
    // کاندیدهای اولیه Active
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE
            (
                (
                    SELECT COUNT(*)
                    FROM config_test_history
                    WHERE configId = configs.id
                ) >= 3
                OR
                (
                    lastGeneralValidStatus IN ('PASS', 'SLOW')
                    AND lastGeneralDownloadSpeedKbps IS NOT NULL
                    AND lastGeneralDownloadSpeedKbps >= 40
                )
            )
            AND consecutiveGeneralFailures < 3
            AND consecutiveGeneralSlow < 3
            AND (
                lastOverallTestStatus IS NULL
                OR lastOverallTestStatus != 'FAIL'
            )
        ORDER BY addedAt ASC
    """)
    suspend fun getInitialActiveCandidates(): List<ConfigEntity>

    @Query("SELECT * FROM configs ORDER BY addedAt ASC")
    suspend fun getAllConfigs(): List<ConfigEntity>

    @Query("SELECT * FROM configs WHERE id = :id LIMIT 1")
    suspend fun getConfigById(id: String): ConfigEntity?

    @Query("SELECT COUNT(*) FROM configs")
    suspend fun getConfigCount(): Int

    @Query("""
        UPDATE configs
        SET backendRank = :backendRank,
            backendTestStatus = :backendStatus,
            backendLastTestedAt = :backendTestedAt,
            probeLatencyMs = CASE WHEN lastTestedAt IS NULL THEN :probeLatencyMs ELSE probeLatencyMs END,
            downloadSpeedKbps = CASE WHEN lastTestedAt IS NULL THEN :downloadSpeedKbps ELSE downloadSpeedKbps END,
            testDurationMs = CASE WHEN lastTestedAt IS NULL THEN :testDurationMs ELSE testDurationMs END
        WHERE id = :id
    """)
    suspend fun updateBackendRankingMetadata(
        id: String,
        backendRank: Int,
        backendStatus: String?,
        backendTestedAt: Long?,
        probeLatencyMs: Long?,
        downloadSpeedKbps: Double?,
        testDurationMs: Long?
    )

    @Query("UPDATE configs SET backendRank = NULL")
    suspend fun clearBackendRanks()

    @Query("UPDATE configs SET backendRank = :rank WHERE id = :id")
    suspend fun updateSubscriptionRank(id: String, rank: Int)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertConfigs(configs: List<ConfigEntity>)

    // Atomic single-config insertion used by the General failure replacement flow.
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertConfig(config: ConfigEntity): Long

    @Query("DELETE FROM configs WHERE id = :id")
    suspend fun deleteConfig(id: String)

    @Query("DELETE FROM configs")
    suspend fun deleteAllConfigs()

    // --------------------------------------------------
    // ثبت نتیجه مستقل تست IPv6
    // --------------------------------------------------

    // مقادیر مجاز status:
    // UNKNOWN / SUPPORTED / UNSUPPORTED / INCONCLUSIVE
    //
    // این نتیجه مستقل از سلامت عمومی کانفیگ است.
    // بنابراین هیچ‌کدام از شمارنده‌ها یا وضعیت تست‌های
    // General و Local را تغییر نمی‌دهد.
    //
    // ipv6ProbeLatencyMs فقط با دریافت یک نتیجه موفق
    // و مقدار latency معتبر به‌روزرسانی می‌شود.
    // در نتایج UNSUPPORTED و INCONCLUSIVE، آخرین
    // تأخیر موفق قبلی حفظ خواهد شد.
    //
    // lastIpv6TestAt زمان آخرین تلاش برای تست IPv6 است،
    // حتی اگر نتیجه آن INCONCLUSIVE باشد.

    @Query("""
        UPDATE configs
        SET ipv6SupportStatus = :status,
            ipv6ProbeLatencyMs = CASE
                WHEN :status = 'SUPPORTED'
                     AND :latencyMs IS NOT NULL
                    THEN :latencyMs
                ELSE ipv6ProbeLatencyMs
            END,
            lastIpv6TestAt = :testedAt
        WHERE id = :id
    """)
    suspend fun updateIpv6TestResult(
        id: String,
        status: String,
        latencyMs: Long?,
        testedAt: Long
    )

    // --------------------------------------------------
    // تست General
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE lastGeneralTestAt IS NULL
           OR lastGeneralTestAt <= :cutoff
        ORDER BY
            CASE WHEN lastGeneralTestAt IS NULL THEN 0 ELSE 1 END,
            lastGeneralTestAt ASC,
            addedAt ASC
    """)
    suspend fun getGeneralTestCandidates(
        cutoff: Long
    ): List<ConfigEntity>

    // --------------------------------------------------
    // ثبت نتایج Local
    // --------------------------------------------------

    @Query("""
        UPDATE configs
        SET probeLatencyMs = :ping,
            downloadSpeedKbps = :downloadSpeed,
            testDurationMs = :duration,
            lastTestedAt = :testedAt,
            lastTestPassed = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN 1
                WHEN :status = 'FAIL' THEN 0
                ELSE lastTestPassed
            END,
            lastOverallTestStatus = :status,
            consecutiveFailures = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN 0
                ELSE consecutiveFailures + 1
            END
        WHERE id = :id
    """)
    suspend fun updateTestResult(
        id: String,
        ping: Long?,
        downloadSpeed: Double?,
        duration: Long?,
        testedAt: Long,
        status: String
    )

    // --------------------------------------------------
    // ثبت آخرین نتیجه معتبر General
    // --------------------------------------------------

    @Query("""
        UPDATE configs
        SET lastGeneralPingMs = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN :ping
                ELSE lastGeneralPingMs
            END,
            lastGeneralDownloadSpeedKbps = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN :downloadSpeed
                ELSE lastGeneralDownloadSpeedKbps
            END,
            lastGeneralTestDurationMs = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN :duration
                ELSE lastGeneralTestDurationMs
            END,
            lastGeneralValidAt = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN :testedAt
                ELSE lastGeneralValidAt
            END,
            lastGeneralValidStatus = CASE
                WHEN :status IN ('PASS', 'SLOW') THEN :status
                ELSE lastGeneralValidStatus
            END
        WHERE id = :id
    """)
    suspend fun updateGeneralPerformanceResult(
        id: String,
        ping: Long?,
        downloadSpeed: Double?,
        duration: Long?,
        testedAt: Long,
        status: String
    )

    // --------------------------------------------------
    // ثبت زمان و شمارنده‌های General
    // --------------------------------------------------

    @Query("""
        UPDATE configs
        SET lastGeneralTestAt = :testedAt,

            consecutiveGeneralFailures = CASE
                WHEN :passed = 1 THEN 0
                WHEN :countFailure = 1 THEN consecutiveGeneralFailures + 1
                ELSE consecutiveGeneralFailures
            END,

            consecutiveGeneralSlow = CASE
                WHEN :slowSpeed = 1 THEN consecutiveGeneralSlow + 1
                ELSE 0
            END,

            consecutiveGeneralInconclusive = CASE
                WHEN :inconclusive = 1
                    THEN consecutiveGeneralInconclusive + 1
                ELSE 0
            END

        WHERE id = :id
    """)
    suspend fun updateGeneralTestResult(
        id: String,
        testedAt: Long,
        passed: Boolean,
        inconclusive: Boolean,
        slowSpeed: Boolean,
        countFailure: Boolean
    )

    // Bootstrap probes update timing but never affect Local-General deletion streak.
    @Query("""
        UPDATE configs
        SET lastGeneralTestAt = :testedAt,
            consecutiveGeneralInconclusive = CASE
                WHEN :inconclusive = 1
                    THEN consecutiveGeneralInconclusive + 1
                ELSE 0
            END
        WHERE id = :id
    """)
    suspend fun updateBootstrapGeneralTestResult(
        id: String,
        testedAt: Long,
        inconclusive: Boolean
    )

    // --------------------------------------------------
    // کاندیدهای Local
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE (
            SELECT COUNT(*)
            FROM config_test_history
            WHERE configId = configs.id
        ) >= 3
        AND (
            lastOverallTestStatus IS NULL
            OR lastOverallTestStatus != 'FAIL'
        )
        ORDER BY addedAt ASC
    """)
    suspend fun getValidLocalTestCandidates(): List<ConfigEntity>

    // --------------------------------------------------
    // تست مستقل
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        ORDER BY addedAt DESC
        LIMIT :limit
    """)
    suspend fun getNewestConfigs(
        limit: Int
    ): List<ConfigEntity>

    // --------------------------------------------------
    // ثبت وضعیت تست‌ها
    // --------------------------------------------------

    @Query("""
        UPDATE configs
        SET lastGeneralTestStatus = :status
        WHERE id = :id
    """)
    suspend fun updateGeneralTestStatus(
        id: String,
        status: String
    )

    @Query("""
        UPDATE configs
        SET lastOverallTestStatus = :status
        WHERE id = :id
    """)
    suspend fun updateOverallTestStatus(
        id: String,
        status: String
    )

    // --------------------------------------------------
    // تاریخچه سه تست معتبر Local
    // این جدول فقط نتایج دارای سرعت معتبر را نگه می‌دارد.
    // --------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocalTestHistory(
        history: ConfigTestHistoryEntity
    )

    @Query("""
        SELECT * FROM config_test_history
        WHERE configId = :configId
        ORDER BY testedAt DESC, id DESC
        LIMIT 3
    """)
    suspend fun getLastThreeLocalTests(
        configId: String
    ): List<ConfigTestHistoryEntity>

    @Query("""
        DELETE FROM config_test_history
        WHERE configId = :configId
          AND id NOT IN (
              SELECT id
              FROM config_test_history
              WHERE configId = :configId
              ORDER BY testedAt DESC, id DESC
              LIMIT 3
          )
    """)
    suspend fun pruneLocalTestHistory(
        configId: String
    )

    @Query("""
        SELECT COUNT(*) FROM config_test_history
        WHERE configId = :configId
    """)
    suspend fun getLocalHistoryCount(
        configId: String
    ): Int

    @Query("""
        DELETE FROM config_test_history
        WHERE configId = :configId
    """)
    suspend fun clearLocalTestHistory(
        configId: String
    )

    // --------------------------------------------------
    // تاریخچه تمام نتایج Local
    // شامل PASS، SLOW، FAIL و INCONCLUSIVE
    // --------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLocalTestOutcome(
        outcome: ConfigTestOutcomeEntity
    )

    @Query("""
        SELECT * FROM config_test_outcomes
        WHERE configId = :configId
        ORDER BY testedAt DESC, id DESC
        LIMIT 2
    """)
    suspend fun getLastTwoLocalTestOutcomes(
        configId: String
    ): List<ConfigTestOutcomeEntity>

    @Query("""
        DELETE FROM config_test_outcomes
        WHERE configId = :configId
          AND id NOT IN (
              SELECT id
              FROM config_test_outcomes
              WHERE configId = :configId
              ORDER BY testedAt DESC, id DESC
              LIMIT 2
          )
    """)
    suspend fun pruneLocalTestOutcomes(
        configId: String
    )

    @Query("""
        SELECT COUNT(*) FROM config_test_outcomes
        WHERE configId = :configId
    """)
    suspend fun getLocalTestOutcomeCount(
        configId: String
    ): Int

    @Query("""
        DELETE FROM config_test_outcomes
        WHERE configId = :configId
    """)
    suspend fun clearLocalTestOutcomes(
        configId: String
    )

    @Query("DELETE FROM config_test_outcomes")
    suspend fun clearAllLocalTestOutcomes()

    // --------------------------------------------------
    // بازنشانی عملکرد Local
    // --------------------------------------------------

    @Query("""
        UPDATE configs
        SET probeLatencyMs = NULL,
            downloadSpeedKbps = NULL,
            testDurationMs = NULL,
            lastTestedAt = NULL,
            lastTestPassed = NULL,
            lastOverallTestStatus = NULL
        WHERE id = :configId
    """)
    suspend fun resetLocalPerformance(
        configId: String
    )

    // --------------------------------------------------
    // تاریخچه سه تست معتبر Active Speed
    // --------------------------------------------------

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertActiveSpeedHistory(
        history: ActiveSpeedHistoryEntity
    )

    @Query("""
        SELECT * FROM active_speed_history
        WHERE configId = :configId
        ORDER BY testedAt DESC, id DESC
        LIMIT 3
    """)
    suspend fun getLastThreeActiveSpeedTests(
        configId: String
    ): List<ActiveSpeedHistoryEntity>

    @Query("""
        DELETE FROM active_speed_history
        WHERE configId = :configId
          AND id NOT IN (
              SELECT id
              FROM active_speed_history
              WHERE configId = :configId
              ORDER BY testedAt DESC, id DESC
              LIMIT 3
          )
    """)
    suspend fun pruneActiveSpeedHistory(
        configId: String
    )

    @Query("""
        SELECT COUNT(*) FROM active_speed_history
        WHERE configId = :configId
    """)
    suspend fun getActiveSpeedHistoryCount(
        configId: String
    ): Int

    @Query("""
        DELETE FROM active_speed_history
        WHERE configId = :configId
    """)
    suspend fun clearActiveSpeedHistory(
        configId: String
    )

    // --------------------------------------------------
    // آمار General
    // --------------------------------------------------

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastGeneralTestStatus = 'PASS'
    """)
    suspend fun getGeneralPassCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastGeneralTestStatus = 'SLOW'
    """)
    suspend fun getGeneralSlowCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastGeneralTestStatus = 'FAIL'
    """)
    suspend fun getGeneralFailCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastGeneralTestStatus = 'INCONCLUSIVE'
    """)
    suspend fun getGeneralInconclusiveCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastGeneralTestStatus IS NULL
    """)
    suspend fun getGeneralNotTestedCount(): Int
}
