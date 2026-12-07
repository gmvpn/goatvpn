package com.goatvpn.app.data

import android.content.Context
import android.util.Log
import com.goatvpn.app.ApiClient
import com.goatvpn.app.DiagnosticLogger
import com.goatvpn.app.XrayTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest

class ConfigRepository(context: Context) {

    private val appContext = context.applicationContext

    private val database = DatabaseProvider.getDatabase(appContext)
    private val dao = database.configDao()

    companion object {
        private val FILL_MUTEX = Mutex()
        private const val MAX_CONFIGS = 50
        private const val MAX_GENERAL_FAILURES = 3
        private const val MINIMUM_LOCAL_HISTORY_SPEED = 40.0
        private const val TAG = "GoatVPN"
    }

    suspend fun getConfigCount(): Int =
        withContext(Dispatchers.IO) {
            dao.getConfigCount()
        }


    // --------------------------------------------------
    // Bootstrap persistent role management
    // --------------------------------------------------

    suspend fun getBootstrapState(): BootstrapStateEntity =
        withContext(Dispatchers.IO) {
            dao.getBootstrapState() ?: BootstrapStateEntity().also {
                dao.saveBootstrapState(it)
            }
        }

    suspend fun setBootstrapRoles(
        activeConfigId: String?,
        reserveConfigId: String?
    ) = withContext(Dispatchers.IO) {
        val previousRoles = dao.getBootstrapState()
        DiagnosticLogger.record(
            category = "BOOTSTRAP", event = "BOOTSTRAP_ROLE_UPDATE_REQUESTED",
            module = "ConfigRepository",
            fields = mapOf(
                "previousActiveId" to previousRoles?.activeConfigId,
                "previousReserveId" to previousRoles?.reserveConfigId,
                "requestedActiveId" to activeConfigId,
                "requestedReserveId" to reserveConfigId
            )
        )
        require(activeConfigId == null || activeConfigId != reserveConfigId) {
            "Active and Reserve must refer to different configs"
        }

        val activeExists = activeConfigId?.let {
            dao.getConfigById(it) != null
        } ?: true
        val reserveExists = reserveConfigId?.let {
            dao.getConfigById(it) != null
        } ?: true

        require(activeExists) { "Active config does not exist: $activeConfigId" }
        require(reserveExists) { "Reserve config does not exist: $reserveConfigId" }

        dao.updateBootstrapRoles(
            activeId = activeConfigId,
            reserveId = reserveConfigId,
            updatedAt = System.currentTimeMillis()
        )

        Log.i(
            TAG,
            "BOOTSTRAP_ROLES_UPDATED active=$activeConfigId reserve=$reserveConfigId"
        )
        DiagnosticLogger.record(
            category = "BOOTSTRAP", event = "BOOTSTRAP_ROLES_UPDATED",
            module = "ConfigRepository",
            fields = mapOf("activeId" to activeConfigId, "reserveId" to reserveConfigId)
        )
    }

    /**
     * Changes both roles only if the role snapshot used by the comparison
     * is still current. This prevents stale results from overwriting a
     * newer Bootstrap or Health decision.
     */
    suspend fun compareAndSetBootstrapRoles(
        expectedActiveConfigId: String?,
        expectedReserveConfigId: String?,
        expectedUpdatedAt: Long,
        activeConfigId: String?,
        reserveConfigId: String?
    ): Boolean = withContext(Dispatchers.IO) {
        require(activeConfigId == null || activeConfigId != reserveConfigId) {
            "Active and Reserve must refer to different configs"
        }
        val activeExists = activeConfigId?.let { dao.getConfigById(it) != null } ?: true
        val reserveExists = reserveConfigId?.let { dao.getConfigById(it) != null } ?: true
        require(activeExists) { "Active config does not exist: $activeConfigId" }
        require(reserveExists) { "Reserve config does not exist: $reserveConfigId" }

        val changed = dao.compareAndSetBootstrapRoles(
            expectedActiveId = expectedActiveConfigId,
            expectedReserveId = expectedReserveConfigId,
            expectedUpdatedAt = expectedUpdatedAt,
            activeId = activeConfigId,
            reserveId = reserveConfigId,
            updatedAt = System.currentTimeMillis()
        ) == 1

        DiagnosticLogger.record(
            category = "BOOTSTRAP",
            event = if (changed) "BOOTSTRAP_ROLE_COMPARE_AND_SET_SUCCEEDED"
                else "BOOTSTRAP_ROLE_COMPARE_AND_SET_REJECTED",
            module = "ConfigRepository",
            fields = mapOf(
                "expectedActiveId" to expectedActiveConfigId,
                "expectedReserveId" to expectedReserveConfigId,
                "newActiveId" to activeConfigId,
                "newReserveId" to reserveConfigId,
                "expectedUpdatedAt" to expectedUpdatedAt,
                "changed" to changed
            )
        )
        changed
    }

    suspend fun clearBootstrapRole(configId: String) =
        withContext(Dispatchers.IO) {
            val state = getBootstrapState()
            val active = state.activeConfigId.takeUnless { it == configId }
            val reserve = state.reserveConfigId.takeUnless { it == configId }

            dao.updateBootstrapRoles(
                activeId = active,
                reserveId = reserve,
                updatedAt = System.currentTimeMillis()
            )
        }

    suspend fun getActiveConfig(): ConfigEntity? =
        withContext(Dispatchers.IO) {
            val id = getBootstrapState().activeConfigId
                ?: return@withContext null
            dao.getConfigById(id)
        }

    suspend fun getReserveConfig(): ConfigEntity? =
        withContext(Dispatchers.IO) {
            val id = getBootstrapState().reserveConfigId
                ?: return@withContext null
            dao.getConfigById(id)
        }

    suspend fun logGeneralTestStatistics() =
        withContext(Dispatchers.IO) {

            val pass = dao.getGeneralPassCount()
            val fail = dao.getGeneralFailCount()
            val inconclusive = dao.getGeneralInconclusiveCount()
            val notTested = dao.getGeneralNotTestedCount()

            val total = dao.getConfigCount()

            Log.i(
                "GENERAL_STATS",
                """
                ==============================
                GENERAL TEST STATISTICS
                ==============================
                TOTAL               : $total
                GENERAL_PASS        : $pass
                GENERAL_FAIL        : $fail
                GENERAL_INCONCLUSIVE: $inconclusive
                GENERAL_NOT_TESTED  : $notTested
                ==============================
                """.trimIndent()
            )
        }

    suspend fun logConfigPoolStatus() =
        withContext(Dispatchers.IO) {

            val configs = dao.getAllConfigs()

            val total = configs.size

            val passed = configs.count {
                it.lastTestedAt != null &&
                    it.lastOverallTestStatus == "PASS"
            }

            val slow = configs.count {
                it.lastTestedAt != null &&
                    it.lastOverallTestStatus == "SLOW"
            }

            val failed = configs.count {
                it.lastTestedAt != null &&
                    it.lastOverallTestStatus == "FAIL"
            }

            val untested = configs.count {
                it.lastTestedAt == null ||
                    it.lastOverallTestStatus == null
            }

            val nearDeletion = configs.count {
                it.consecutiveGeneralFailures == 2
            }

            val threeFailures = configs.count {
                it.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES
            }

            Log.i(
                TAG,
                """
                ==============================
                CONFIG POOL STATUS
                ==============================
                TOTAL              : $total / $MAX_CONFIGS
                AVAILABLE          : ${MAX_CONFIGS - total}
                PASSED             : $passed
                SLOW               : $slow
                FAILED             : $failed
                UNTESTED           : $untested
                2 GENERAL FAILURES : $nearDeletion
                3+ GENERAL FAILURES: $threeFailures
                ==============================
                """.trimIndent()
            )
        }

    // --------------------------------------------------
    // بررسی پروتکل‌های پشتیبانی‌شده
    // --------------------------------------------------

    fun isSupportedConfig(config: String): Boolean {

        val normalized = config.trim().lowercase()

        return normalized.startsWith("vless://") ||
            normalized.startsWith("vmess://") ||
            normalized.startsWith("trojan://") ||
            normalized.startsWith("ss://") ||
            normalized.startsWith("hysteria2://") ||
            normalized.startsWith("hy2://")
    }

    private data class SubscriptionEntry(
        val id: String,
        val config: String,
        val protocol: String,
        val rank: Int
    )

    private fun parseSubscriptionEntries(text: String): List<SubscriptionEntry> {
        val entries = mutableListOf<SubscriptionEntry>()
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, rawLine ->
            val config = rawLine.trim()
            if (config.isBlank()) return@forEachIndexed

            if (!isSupportedConfig(config)) {
                Log.w(
                    TAG,
                    "SUBSCRIPTION_CONFIG_SKIPPED_UNSUPPORTED line=" + (index + 1)
                )
                return@forEachIndexed
            }

            val protocol = config.substringBefore("://").lowercase()
            val id = MessageDigest.getInstance("SHA-256")
                .digest(config.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

            entries += SubscriptionEntry(
                id = id,
                config = config,
                protocol = protocol,
                rank = index
            )
        }
        return entries.distinctBy { it.id }
    }

    // --------------------------------------------------
    // پر کردن مخزن کانفیگ
    // --------------------------------------------------

    suspend fun fillConfigPool(): Result<Int> {
        DiagnosticLogger.initialize(appContext)
        val syncRequestedAt = System.currentTimeMillis()
        DiagnosticLogger.record(
            category = "SUBSCRIPTION",
            event = "CONFIG_POOL_SYNC_REQUESTED",
            module = "ConfigRepository"
        )

        return FILL_MUTEX.withLock {
            DiagnosticLogger.record(
                category = "SUBSCRIPTION",
                event = "CONFIG_POOL_SYNC_LOCK_ACQUIRED",
                module = "ConfigRepository",
                fields = mapOf("mutexWaitMs" to (System.currentTimeMillis() - syncRequestedAt))
            )

            withContext(Dispatchers.IO) {
                try {
                    val currentConfigs = dao.getAllConfigs()
                    val currentCount = currentConfigs.size
                    val requestedSlots = (MAX_CONFIGS - currentCount).coerceAtLeast(0)
                    val existingIds = currentConfigs.map { it.id }.toSet()
                    val existingLinks = currentConfigs.map { it.config.trim() }.toSet()

                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "SUBSCRIPTION_POOL_CAPACITY_CHECK",
                        module = "ConfigRepository",
                        fields = mapOf(
                            "currentCount" to currentCount,
                            "maxConfigs" to MAX_CONFIGS,
                            "requestedSlots" to requestedSlots
                        )
                    )

                    if (requestedSlots == 0) {
                        Log.i(
                            TAG,
                            "SUBSCRIPTION_SYNC_SKIPPED_POOL_FULL count=" + currentCount +
                                " max=" + MAX_CONFIGS
                        )
                        return@withContext Result.success(0)
                    }

                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "SUBSCRIPTION_FETCH_STARTED",
                        module = "ConfigRepository",
                        fields = mapOf(
                            "requestedSlots" to requestedSlots,
                            "existingConfigCount" to currentCount
                        )
                    )

                    when (val result = ApiClient.fetchSubscription()) {
                        is ApiClient.SubscriptionFetchResult.Success -> {
                            val entries = parseSubscriptionEntries(result.text)
                            val newConfigs = entries
                                .filterNot { it.id in existingIds || it.config in existingLinks }
                                .take(requestedSlots)
                                .map { entry ->
                                    ConfigEntity(
                                        id = entry.id,
                                        config = entry.config,
                                        protocol = entry.protocol,
                                        backendRank = entry.rank,
                                        backendTestStatus = "PASS"
                                    )
                                }

                            val availableSlots = (MAX_CONFIGS - dao.getConfigCount())
                                .coerceAtLeast(0)
                            val configsToInsert = newConfigs.take(availableSlots)
                            if (configsToInsert.isNotEmpty()) {
                                dao.insertConfigs(configsToInsert)
                            }

                            val now = System.currentTimeMillis()
                            val maintenanceState = dao.getMaintenanceState()
                                ?: MaintenanceStateEntity()
                            dao.saveMaintenanceState(
                                maintenanceState.copy(
                                    apiCursor = null,
                                    lastApiSyncAt = now,
                                    updatedAt = now
                                )
                            )

                            val afterCount = dao.getConfigCount()
                            val inserted = (afterCount - currentCount).coerceAtLeast(0)

                            Log.i(
                                TAG,
                                "SUBSCRIPTION_SYNC_COMPLETED current=" + currentCount +
                                    " feedEntries=" + entries.size +
                                    " newAvailable=" + newConfigs.size +
                                    " inserted=" + inserted +
                                    " after=" + afterCount +
                                    " max=" + MAX_CONFIGS
                            )
                            DiagnosticLogger.record(
                                category = "SUBSCRIPTION",
                                event = "SUBSCRIPTION_POOL_SYNC_COMPLETED",
                                module = "ConfigRepository",
                                fields = mapOf(
                                    "currentCount" to currentCount,
                                    "feedEntries" to entries.size,
                                    "newAvailable" to newConfigs.size,
                                    "inserted" to inserted,
                                    "afterCount" to afterCount,
                                    "maxConfigs" to MAX_CONFIGS,
                                    "durationMs" to (System.currentTimeMillis() - syncRequestedAt)
                                )
                            )

                            logConfigPoolStatus()
                            Result.success(inserted)
                        }

                        is ApiClient.SubscriptionFetchResult.Error -> {
                            DiagnosticLogger.record(
                                category = "SUBSCRIPTION",
                                event = "SUBSCRIPTION_FETCH_FAILED",
                                level = "ERROR",
                                module = "ConfigRepository",
                                message = result.message
                            )
                            Result.failure(Exception(result.message))
                        }
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Subscription pool synchronization failed", error)
                    DiagnosticLogger.error(
                        category = "SUBSCRIPTION",
                        event = "SUBSCRIPTION_POOL_SYNC_EXCEPTION",
                        module = "ConfigRepository",
                        error = error
                    )
                    Result.failure(error)
                }
            }
        }
    }

    /**
     * Refresh Backend ranking metadata for an existing first-install pool.
     * Local measurements are never overwritten by this metadata-only sync.
     */
    suspend fun refreshSubscriptionRankingMetadata(): Result<Int> =
        withContext(Dispatchers.IO) {
            try {
                val existing = dao.getAllConfigs()
                if (existing.isEmpty()) return@withContext Result.success(0)

                when (val response = ApiClient.fetchSubscription()) {
                    is ApiClient.SubscriptionFetchResult.Success -> {
                        val feedEntries = parseSubscriptionEntries(response.text)
                            .associateBy { it.config }
                        var updated = 0

                        for (config in existing) {
                            val entry = feedEntries[config.config.trim()] ?: continue
                            dao.updateBackendRankingMetadata(
                                id = config.id,
                                backendRank = entry.rank,
                                backendStatus = "PASS",
                                backendTestedAt = null,
                                probeLatencyMs = config.probeLatencyMs,
                                downloadSpeedKbps = config.downloadSpeedKbps,
                                testDurationMs = config.testDurationMs
                            )
                            updated++
                        }

                        Log.i(
                            TAG,
                            "SUBSCRIPTION_RANKING_METADATA_REFRESHED updated=" + updated +
                                " existingPool=" + existing.size +
                                " feedEntries=" + feedEntries.size
                        )
                        Result.success(updated)
                    }

                    is ApiClient.SubscriptionFetchResult.Error ->
                        Result.failure(Exception(response.message))
                }
            } catch (error: Exception) {
                Log.w(TAG, "SUBSCRIPTION_RANKING_METADATA_REFRESH_FAILED", error)
                Result.failure(error)
            }
        }

    // --------------------------------------------------
    // ذخیره هر سرعت معتبر Local از PASS/SLOW؛ حتی کمتر از حد پذیرش.
    // این تاریخچه لازم است تا یک تست FAIL بعدی اندازه‌گیری پایین قبلی را پنهان نکند.
    // --------------------------------------------------

    private suspend fun saveLocalTestHistory(
        configId: String,
        result: XrayTestResult,
        testedAt: Long
    ) {

        val downloadSpeed = result.downloadSpeedKbps

        if (
            (!result.isPassed && !result.isSlow) ||
            downloadSpeed == null ||
            !downloadSpeed.isFinite() ||
            downloadSpeed < MINIMUM_LOCAL_HISTORY_SPEED
        ) {
            return
        }

        dao.insertLocalTestHistory(
            ConfigTestHistoryEntity(
                configId = configId,
                pingMs = result.pingMs,
                downloadSpeedKbps = downloadSpeed,
                testedAt = testedAt
            )
        )

        dao.pruneLocalTestHistory(configId)

        val historyCount = dao.getLocalHistoryCount(configId)

        Log.d(
            TAG,
            "LOCAL_HISTORY_SAVED id=$configId " +
                "status=${result.status} " +
                "download=$downloadSpeed " +
                "ping=${result.pingMs} " +
                "historyCount=$historyCount"
        )
    }

    // --------------------------------------------------
    // ذخیره نتیجه تست Local در جدول Outcome
    // تمام وضعیت‌ها، مستقل از معتبر بودن سرعت
    // --------------------------------------------------

    private suspend fun saveLocalTestOutcome(
        configId: String,
        status: String,
        testedAt: Long
    ) {

        dao.insertLocalTestOutcome(
            ConfigTestOutcomeEntity(
                configId = configId,
                status = status,
                testedAt = testedAt
            )
        )

        dao.pruneLocalTestOutcomes(configId)

        val outcomeCount = dao.getLocalTestOutcomeCount(configId)

        Log.d(
            TAG,
            "LOCAL_OUTCOME_SAVED id=$configId " +
                "status=$status " +
                "outcomeCount=$outcomeCount"
        )
    }

    // --------------------------------------------------
    // حذف کانفیگ و تمام تاریخچه‌های Local آن
    // --------------------------------------------------

    private suspend fun deleteConfigAndHistory(
        configId: String
    ): Boolean {
        val roles = getBootstrapState()
        if (configId == roles.activeConfigId || configId == roles.reserveConfigId) {
            Log.w(TAG, "CONFIG_DELETE_BLOCKED_PROTECTED_ROLE id=$configId")
            return false
        }

        dao.clearLocalTestHistory(configId)
        dao.clearLocalTestOutcomes(configId)
        dao.clearActiveSpeedHistory(configId)
        dao.removeAllMaintenanceTasks(configId)
        dao.deleteConfig(id = configId)
        return true
    }

    /**
     * Delete only after three consecutive config-specific FAIL/INCONCLUSIVE
     * outcomes from the hourly General scan. Active and Reserve are members
     * of General too, but must never be deleted while holding either role.
     * Bootstrap and Local quick tests never delete.
     */
    private suspend fun deleteAfterLocalGeneralFailureStreak(
        configId: String,
        outcome: String
    ) {
        val config = dao.getConfigById(configId) ?: return
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_DELETE_POLICY_EVALUATED",
            module = "ConfigRepository",
            fields = mapOf(
                "configId" to configId,
                "outcome" to outcome,
                "failureStreak" to config.consecutiveGeneralFailures,
                "failureLimit" to MAX_GENERAL_FAILURES,
                "downloadSpeedKbps" to config.lastGeneralDownloadSpeedKbps
            )
        )
        if (config.consecutiveGeneralFailures < MAX_GENERAL_FAILURES) return

        val roles = dao.getBootstrapState()
        if (roles?.activeConfigId == configId || roles?.reserveConfigId == configId) {
            Log.w(
                TAG,
                "GENERAL_CONFIG_DELETE_DEFERRED_BOOTSTRAP_ROLE id=$configId " +
                    "outcome=$outcome streak=${config.consecutiveGeneralFailures} " +
                    "active=${roles.activeConfigId == configId} reserve=${roles.reserveConfigId == configId}"
            )
            return
        }

        val deleted = deleteConfigAndHistory(configId)
        Log.w(
            TAG,
            "LOCAL_GENERAL_CONFIG_DELETE id=$configId " +
                "outcome=$outcome streak=${config.consecutiveGeneralFailures} deleted=$deleted"
        )
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_CONFIG_DELETE_RESULT",
            level = "WARN", module = "ConfigRepository",
            fields = mapOf(
                "configId" to configId, "outcome" to outcome,
                "failureStreak" to config.consecutiveGeneralFailures, "deleted" to deleted
            )
        )
    }

    // --------------------------------------------------
    // ثبت نتیجه تست اولیه General
    // --------------------------------------------------

    suspend fun recordInitialGeneralTestResult(
        configId: String,
        result: XrayTestResult
    ): Boolean =
        withContext(Dispatchers.IO) {

            val status = when {

                result.isPassed -> "PASS"
                result.isSlow -> "SLOW"
                result.isFailed -> "FAIL"
                result.isInconclusive -> "INCONCLUSIVE"

                else -> {

                    Log.w(
                        TAG,
                        "INITIAL_TEST_UNKNOWN_STATUS " +
                            "id=$configId status=${result.status}"
                    )

                    return@withContext false
                }
            }

            val testedAt = System.currentTimeMillis()

            if (result.isInconclusive) {
                if (result.directHealthy == true) {
                    dao.updateGeneralTestStatus(
                        id = configId,
                        status = "INCONCLUSIVE"
                    )
                } else {
                    Log.d(
                        TAG,
                        "INITIAL_TEST_NETWORK_UNKNOWN_RANKING_PRESERVED " +
                            "id=$configId directHealthy=${result.directHealthy}"
                    )
                }

                if (result.directHealthy == true) {
                    dao.updateBootstrapGeneralTestResult(
                        id = configId,
                        testedAt = testedAt,
                        inconclusive = true
                    )
                } else {
                    Log.d(
                        TAG,
                        "INITIAL_TEST_NETWORK_UNKNOWN_RETRY_ELIGIBLE id=$configId " +
                            "lastGeneralTestAtPreserved=true"
                    )
                }

                Log.d(
                    TAG,
                    "INITIAL_TEST_INCONCLUSIVE " +
                        "id=$configId reason=${result.reason} " +
                        "directHealthy=${result.directHealthy}"
                )

                logGeneralTestStatistics()

                return@withContext false
            }

            dao.updateGeneralTestStatus(
                id = configId,
                status = status
            )

            dao.updateGeneralPerformanceResult(
                id = configId,
                ping = result.pingMs,
                downloadSpeed = result.downloadSpeedKbps,
                duration = null,
                testedAt = testedAt,
                status = status
            )

            dao.updateBootstrapGeneralTestResult(
                id = configId,
                testedAt = testedAt,
                inconclusive = false
            )

            Log.i(
                TAG,
                "INITIAL_TEST_RESULT_SAVED " +
                    "id=$configId status=$status " +
                    "ping=${result.pingMs} " +
                    "download=${result.downloadSpeedKbps}"
            )

            logGeneralTestStatistics()

            true
        }

    // --------------------------------------------------
    // ثبت نتیجه تست Local و General
    // --------------------------------------------------

    suspend fun recordTestResult(
        configId: String,
        result: XrayTestResult,
        isGeneralTest: Boolean
    ): Boolean =
        withContext(Dispatchers.IO) {

            val testedAt = System.currentTimeMillis()
            DiagnosticLogger.record(
                category = if (isGeneralTest) "GENERAL" else "TEST",
                event = "TEST_OUTCOME_PERSISTENCE_REQUESTED",
                module = "ConfigRepository",
                fields = mapOf(
                    "configId" to configId,
                    "status" to result.status,
                    "general" to isGeneralTest,
                    "speedKbps" to result.downloadSpeedKbps,
                    "directHealthy" to result.directHealthy
                )
            )

            // ------------------------------------------
            // INCONCLUSIVE
            // ------------------------------------------

            if (result.isInconclusive) {

                Log.d(
                    TAG,
                    "TEST_INCONCLUSIVE id=$configId " +
                        "general=$isGeneralTest " +
                        "reason=${result.reason}"
                )

                if (isGeneralTest) {
                    // INCONCLUSIVE is evidence against the config only when
                    // the direct path was independently confirmed healthy.
                    if (result.directHealthy == true) {
                        dao.updateGeneralTestStatus(
                            id = configId,
                            status = "INCONCLUSIVE"
                        )
                    }

                    // A config-specific inconclusive result is recorded only when
                    // direct internet is independently healthy. A network-level
                    // inconclusive must remain immediately eligible for retry.
                    if (result.directHealthy == true) {
                        dao.updateGeneralTestResult(
                            id = configId,
                            testedAt = testedAt,
                            passed = false,
                            inconclusive = true
                        )
                        deleteAfterLocalGeneralFailureStreak(
                            configId = configId,
                            outcome = "INCONCLUSIVE"
                        )
                    }

                    Log.d(
                        TAG,
                        if (result.directHealthy == true) {
                            "GENERAL_INCONCLUSIVE_CONFIG_SUSPECT id=$configId " +
                                "generalFailureStreakUpdated=true"
                        } else {
                            "GENERAL_NETWORK_UNKNOWN_RANKING_PRESERVED id=$configId " +
                                "directHealthy=${result.directHealthy} failureCountUnchanged=true"
                        }
                    )

                } else {
                    if (result.directHealthy == true) {
                        // A proxy inconclusive result with working direct
                        // internet belongs below SLOW in candidate ranking.
                        saveLocalTestOutcome(
                            configId = configId,
                            status = "INCONCLUSIVE",
                            testedAt = testedAt
                        )
                        Log.d(
                            TAG,
                            "LOCAL_INCONCLUSIVE_CONFIG_SUSPECT id=$configId " +
                                "validStatusPreserved=true"
                        )
                    } else {
                        // Direct connectivity is not established. Do not add an
                        // outcome that would demote this config during ranking.
                        Log.d(
                            TAG,
                            "LOCAL_NETWORK_UNKNOWN_RANKING_PRESERVED id=$configId " +
                                "directHealthy=${result.directHealthy}"
                        )
                    }
                }

                DiagnosticLogger.record(
                    category = if (isGeneralTest) "GENERAL" else "TEST",
                    event = "TEST_OUTCOME_INCONCLUSIVE_HANDLED",
                    level = if (result.directHealthy == true) "WARN" else "INFO",
                    module = "ConfigRepository", message = result.reason.orEmpty(),
                    fields = mapOf(
                        "configId" to configId,
                        "general" to isGeneralTest,
                        "directHealthy" to result.directHealthy,
                        "failureCounterChanged" to (isGeneralTest && result.directHealthy == true),
                        "outcomeStored" to (!isGeneralTest && result.directHealthy == true)
                    )
                )
                if (isGeneralTest) {
                    logGeneralTestStatistics()
                }

                return@withContext false
            }

            // ------------------------------------------
            // تعیین وضعیت نتیجه
            // ------------------------------------------

            val status = when {

                result.isPassed -> "PASS"
                result.isSlow -> "SLOW"
                result.isFailed -> "FAIL"

                else -> {

                    Log.w(
                        TAG,
                        "UNKNOWN_TEST_STATUS id=$configId " +
                            "status=${result.status}"
                    )

                    return@withContext false
                }
            }

            val successful = status == "PASS" || status == "SLOW"

            // ------------------------------------------
            // GENERAL
            // ------------------------------------------

            if (isGeneralTest) {

                dao.updateGeneralTestStatus(
                    id = configId,
                    status = status
                )

                dao.updateGeneralPerformanceResult(
                    id = configId,
                    ping = result.pingMs,
                    downloadSpeed = result.downloadSpeedKbps,
                    duration = null,
                    testedAt = testedAt,
                    status = status
                )

                dao.updateGeneralTestResult(
                    id = configId,
                    testedAt = testedAt,
                    passed = successful,
                    inconclusive = false
                )

                deleteAfterLocalGeneralFailureStreak(
                    configId = configId,
                    outcome = status
                )

            } else {

                // --------------------------------------
                // LOCAL
                // --------------------------------------

                // ثبت تمام وضعیت‌های شناخته‌شده Local
                saveLocalTestOutcome(
                    configId = configId,
                    status = status,
                    testedAt = testedAt
                )

                // ثبت نتیجه معتبر در جدول اصلی کانفیگ
                dao.updateTestResult(
                    id = configId,
                    ping = result.pingMs,
                    downloadSpeed = result.downloadSpeedKbps,
                    duration = null,
                    testedAt = testedAt,
                    status = status
                )

                // تاریخچه سرعت فقط برای PASS/SLOW معتبر
                if (successful) {

                    saveLocalTestHistory(
                        configId = configId,
                        result = result,
                        testedAt = testedAt
                    )
                }
            }

            Log.d(
                TAG,
                "TEST_RESULT_SAVED id=$configId " +
                    "status=$status " +
                    "general=$isGeneralTest " +
                    "ping=${result.pingMs} " +
                    "download=${result.downloadSpeedKbps}"
            )
            DiagnosticLogger.record(
                category = if (isGeneralTest) "GENERAL" else "TEST",
                event = "TEST_OUTCOME_PERSISTED",
                module = "ConfigRepository",
                fields = mapOf(
                    "configId" to configId,
                    "status" to status,
                    "general" to isGeneralTest,
                    "speedKbps" to result.downloadSpeedKbps,
                    "historyEligible" to successful,
                    "directHealthy" to result.directHealthy
                )
            )

            if (isGeneralTest) {
                logGeneralTestStatistics()
            }

            true
        }
}
