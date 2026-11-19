package com.goatvpn.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

@Dao
interface TestTrafficStatsDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun ensureRow(stats: TestTrafficStatsEntity = TestTrafficStatsEntity())

    @Query("SELECT * FROM test_traffic_stats WHERE id = 1")
    suspend fun getStats(): TestTrafficStatsEntity?

    @Query(
        """
        UPDATE test_traffic_stats
        SET
            activeDirectBytes = activeDirectBytes +
                CASE WHEN :testType IN ('ACTIVE', 'ACTIVE_SPEED', 'ACTIVE_COMPARISON', 'ACTIVE_COMPARISON_OFFLINE', 'ACTIVE_OFFLINE', 'ACTIVE_RESERVE_COMPARISON_OFFLINE') THEN :directBytes ELSE 0 END,

            activeProxyBytes = activeProxyBytes +
                CASE WHEN :testType IN ('ACTIVE', 'ACTIVE_SPEED', 'ACTIVE_COMPARISON', 'ACTIVE_COMPARISON_OFFLINE', 'ACTIVE_OFFLINE', 'ACTIVE_RESERVE_COMPARISON_OFFLINE') THEN :proxyBytes ELSE 0 END,

            activeTestCount = activeTestCount +
                CASE WHEN :testType IN ('ACTIVE', 'ACTIVE_SPEED', 'ACTIVE_COMPARISON', 'ACTIVE_COMPARISON_OFFLINE', 'ACTIVE_OFFLINE', 'ACTIVE_RESERVE_COMPARISON_OFFLINE') AND :isRetry = 0 THEN 1 ELSE 0 END,

            activeRetryCount = activeRetryCount +
                CASE WHEN :testType IN ('ACTIVE', 'ACTIVE_SPEED', 'ACTIVE_COMPARISON', 'ACTIVE_COMPARISON_OFFLINE', 'ACTIVE_OFFLINE', 'ACTIVE_RESERVE_COMPARISON_OFFLINE') AND :isRetry = 1 THEN 1 ELSE 0 END,

            standbyDirectBytes = standbyDirectBytes +
                CASE WHEN :testType IN ('STANDBY', 'RESERVE', 'RESERVE_RECOVERY', 'RESERVE_DISCOVERY', 'RESERVE_OFFLINE', 'RESERVE_DISCOVERY_OFFLINE', 'RESERVE_COMPARISON', 'RESERVE_COMPARISON_OFFLINE') THEN :directBytes ELSE 0 END,

            standbyProxyBytes = standbyProxyBytes +
                CASE WHEN :testType IN ('STANDBY', 'RESERVE', 'RESERVE_RECOVERY', 'RESERVE_DISCOVERY', 'RESERVE_OFFLINE', 'RESERVE_DISCOVERY_OFFLINE', 'RESERVE_COMPARISON', 'RESERVE_COMPARISON_OFFLINE') THEN :proxyBytes ELSE 0 END,

            standbyTestCount = standbyTestCount +
                CASE WHEN :testType IN ('STANDBY', 'RESERVE', 'RESERVE_RECOVERY', 'RESERVE_DISCOVERY', 'RESERVE_OFFLINE', 'RESERVE_DISCOVERY_OFFLINE', 'RESERVE_COMPARISON', 'RESERVE_COMPARISON_OFFLINE') AND :isRetry = 0 THEN 1 ELSE 0 END,

            standbyRetryCount = standbyRetryCount +
                CASE WHEN :testType IN ('STANDBY', 'RESERVE', 'RESERVE_RECOVERY', 'RESERVE_DISCOVERY', 'RESERVE_OFFLINE', 'RESERVE_DISCOVERY_OFFLINE', 'RESERVE_COMPARISON', 'RESERVE_COMPARISON_OFFLINE') AND :isRetry = 1 THEN 1 ELSE 0 END,

            generalDirectBytes = generalDirectBytes +
                CASE WHEN :testType IN ('GENERAL', 'BOOTSTRAP', 'BOOTSTRAP_OFFLINE', 'OPTIMIZATION', 'OPTIMIZATION_OFFLINE') THEN :directBytes ELSE 0 END,

            generalProxyBytes = generalProxyBytes +
                CASE WHEN :testType IN ('GENERAL', 'BOOTSTRAP', 'BOOTSTRAP_OFFLINE', 'OPTIMIZATION', 'OPTIMIZATION_OFFLINE') THEN :proxyBytes ELSE 0 END,

            generalTestCount = generalTestCount +
                CASE WHEN :testType IN ('GENERAL', 'BOOTSTRAP', 'BOOTSTRAP_OFFLINE', 'OPTIMIZATION', 'OPTIMIZATION_OFFLINE') AND :isRetry = 0 THEN 1 ELSE 0 END,

            generalRetryCount = generalRetryCount +
                CASE WHEN :testType IN ('GENERAL', 'BOOTSTRAP', 'BOOTSTRAP_OFFLINE', 'OPTIMIZATION', 'OPTIMIZATION_OFFLINE') AND :isRetry = 1 THEN 1 ELSE 0 END

        WHERE id = 1
        """
    )
    suspend fun addTraffic(
        testType: String,
        isRetry: Boolean,
        directBytes: Long,
        proxyBytes: Long
    )
}