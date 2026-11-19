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

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertConfigs(configs: List<ConfigEntity>)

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
    // مدیریت دائمی اعضای Standby
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE isStandby = 1
        ORDER BY addedAt ASC
    """)
    suspend fun getStandbyConfigs(): List<ConfigEntity>

    @Query("""
        UPDATE configs
        SET isStandby = :isStandby
        WHERE id = :configId
    """)
    suspend fun setStandbyStatus(
        configId: String,
        isStandby: Boolean
    )

    @Query("""
        UPDATE configs
        SET isStandby = 0
        WHERE id = :configId
    """)
    suspend fun removeFromStandby(
        configId: String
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
            lastOverallTestStatus = :status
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
        SET lastGeneralPingMs = :ping,
            lastGeneralDownloadSpeedKbps = :downloadSpeed,
            lastGeneralTestDurationMs = :duration,
            lastGeneralValidAt = :testedAt,
            lastGeneralValidStatus = :status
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

            consecutiveFailures = CASE
                WHEN :passed = 1 THEN 0
                WHEN :inconclusive = 1 THEN consecutiveFailures
                ELSE consecutiveFailures + 1
            END,

            consecutiveGeneralInconclusive = CASE
                WHEN :inconclusive = 1
                    THEN consecutiveGeneralInconclusive
                ELSE 0
            END

        WHERE id = :id
    """)
    suspend fun updateGeneralTestResult(
        id: String,
        testedAt: Long,
        passed: Boolean,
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
    // کاندیدهای عمومی Standby
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE isStandby = 0
          AND id != :activeId
          AND (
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
          AND (
              lastOverallTestStatus IS NULL
              OR lastOverallTestStatus != 'FAIL'
          )
        ORDER BY addedAt ASC
    """)
    suspend fun getStandbyCandidates(
        activeId: String
    ): List<ConfigEntity>

    // --------------------------------------------------
    // کاندیدهای Local برای پر کردن جای خالی Standby
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE isStandby = 0
          AND id != :activeId
          AND lastTestPassed = 1
          AND lastTestedAt IS NOT NULL
          AND (
              SELECT COUNT(*)
              FROM config_test_history
              WHERE configId = configs.id
          ) >= 1
          AND lastTestedAt = (
              SELECT testedAt
              FROM config_test_history
              WHERE configId = configs.id
              ORDER BY testedAt DESC, id DESC
              LIMIT 1
          )
          AND (
              SELECT downloadSpeedKbps
              FROM config_test_history
              WHERE configId = configs.id
              ORDER BY testedAt DESC, id DESC
              LIMIT 1
          ) >= 40
        ORDER BY
            (
                SELECT downloadSpeedKbps
                FROM config_test_history
                WHERE configId = configs.id
                ORDER BY testedAt DESC, id DESC
                LIMIT 1
            ) DESC,
            addedAt ASC
    """)
    suspend fun getStandbyVacancyLocalCandidates(
        activeId: String
    ): List<ConfigEntity>

    // --------------------------------------------------
    // اعضای Standby واجد شرایط مقایسه میانگین سه تست Local
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE isStandby = 1
          AND (
              SELECT COUNT(*)
              FROM config_test_history
              WHERE configId = configs.id
          ) >= 3
        ORDER BY addedAt ASC
    """)
    suspend fun getStandbyLocalAverageMembers(): List<ConfigEntity>

    // --------------------------------------------------
    // کاندیدهای Local خارج از Standby برای مقایسه میانگین
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE isStandby = 0
          AND id != :activeId
          AND (
              SELECT COUNT(*)
              FROM config_test_history
              WHERE configId = configs.id
          ) >= 3
        ORDER BY addedAt ASC
    """)
    suspend fun getStandbyLocalAverageCandidates(
        activeId: String
    ): List<ConfigEntity>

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
    // کاندیدهای General برای ورود به Standby
    // --------------------------------------------------

    @Query("""
        SELECT * FROM configs
        WHERE isStandby = 0
          AND lastGeneralValidStatus IN ('PASS', 'SLOW')
          AND lastGeneralDownloadSpeedKbps IS NOT NULL
          AND lastGeneralDownloadSpeedKbps >= 40
          AND (
              lastOverallTestStatus IS NULL
              OR lastOverallTestStatus != 'FAIL'
          )
          AND id NOT IN (:excludedIds)
        ORDER BY addedAt ASC
        LIMIT :limit
    """)
    suspend fun getBestGeneralCandidates(
        excludedIds: List<String>,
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
    // آمار Local و Standby
    // --------------------------------------------------

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastOverallTestStatus IN ('PASS', 'SLOW')
    """)
    suspend fun getStandbyPassedCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastOverallTestStatus IN ('PASS', 'SLOW')
          AND probeLatencyMs IS NOT NULL
          AND probeLatencyMs >= 0
    """)
    suspend fun getStandbyWithPingCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastOverallTestStatus IN ('PASS', 'SLOW')
          AND downloadSpeedKbps IS NOT NULL
    """)
    suspend fun getStandbyWithDownloadCount(): Int

    @Query("""
        SELECT COUNT(*) FROM configs
        WHERE lastOverallTestStatus IN ('PASS', 'SLOW')
          AND downloadSpeedKbps IS NOT NULL
          AND downloadSpeedKbps >= 40
    """)
    suspend fun getStandbyEligibleCount(): Int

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
