package com.goatvpn.app.data

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.goatvpn.app.ApiClient
import com.goatvpn.app.DiagnosticLogger
import com.gmvpn.engine.SubscriptionTextNormalizer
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
        private const val MINIMUM_ACTIVE_SPEED_KBPS = 40.0
        private const val MINIMUM_DIRECT_SPEED_FOR_FAILURE_KBPS = 300.0
        private const val MINIMUM_LOCAL_HISTORY_SPEED = 40.0
        private const val TAG = "GoatVPN"
    }

    fun getRecoverySubscriptionFeedGeneration(): String? =
        appContext.getSharedPreferences(
            "goatvpn_recovery_subscription_rotation",
            Context.MODE_PRIVATE
        ).getString("feed_fingerprint", null)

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
            val nearLowSpeedDeletion = configs.count {
                it.consecutiveGeneralSlow == 2
            }

            val threeFailures = configs.count {
                it.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES
            }
            val threeLowSpeedResults = configs.count {
                it.consecutiveGeneralSlow >= MAX_GENERAL_FAILURES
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
                2 LOW-SPEED RESULTS: $nearLowSpeedDeletion
                3+ GENERAL FAILURES: $threeFailures
                3+ LOW-SPEED RESULTS: $threeLowSpeedResults
                ==============================
                """.trimIndent()
            )
        }

    // --------------------------------------------------
    // بررسی پروتکل‌های پشتیبانی‌شده
    // --------------------------------------------------

    fun isSupportedConfig(config: String): Boolean =
        SubscriptionConfigClassifier.protocol(config) != null

    private data class SubscriptionEntry(
        val id: String,
        val config: String,
        val protocol: String,
        val rank: Int
    )

    private fun parseSubscriptionEntries(text: String): List<SubscriptionEntry> {
        val entries = mutableListOf<SubscriptionEntry>()
        val decodedText = SubscriptionTextNormalizer.decodePreservingContent(text)
        SubscriptionPayloadParser.split(decodedText).forEach { indexedConfig ->
            val config = indexedConfig.value
            if (config.isBlank()) return@forEach
            if (!isSupportedConfig(config)) {
                Log.w(TAG, "SUBSCRIPTION_CONFIG_SKIPPED_UNSUPPORTED line=${indexedConfig.index}")
                return@forEach
            }
            val id = MessageDigest.getInstance("SHA-256")
                .digest(config.toByteArray(Charsets.UTF_8))
                .joinToString("") { byte ->
                    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
                }
            entries += SubscriptionEntry(
                id = id,
                config = config,
                protocol = requireNotNull(SubscriptionConfigClassifier.protocol(config)),
                rank = indexedConfig.index
            )
        }
        return entries.distinctBy { it.id }
    }

    // --------------------------------------------------
    // پر کردن مخزن کانفیگ
    // --------------------------------------------------

    /**
     * Periodic subscription maintenance:
     * - Fill genuinely vacant slots in the 50-config pool.
     * - If the pool is full, retry replacement only for a General config
     *   that has already reached the deletion threshold.
     * Active and Reserve are always protected. A failed fetch or missing
     * replacement leaves the old config untouched.
     */
    suspend fun syncSubscriptionPoolIfNeeded(): Result<Int> {
        DiagnosticLogger.initialize(appContext)
        return withContext(Dispatchers.IO) {
            try {
                val configs = dao.getAllConfigs()
                val count = configs.size
                if (count < MAX_CONFIGS) {
                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "PERIODIC_POOL_VACANCY_DETECTED",
                        module = "ConfigRepository",
                        fields = mapOf(
                            "currentCount" to count,
                            "maxConfigs" to MAX_CONFIGS,
                            "vacantSlots" to (MAX_CONFIGS - count),
                            "reason" to "POOL_CAPACITY"
                        )
                    )
                    return@withContext fillConfigPool()
                }

                val roles = dao.getBootstrapState()
                val protectedIds = setOfNotNull(
                    roles?.activeConfigId,
                    roles?.reserveConfigId
                )
                val replacementCandidate = configs.firstOrNull { config ->
                    config.id !in protectedIds &&
                        (
                            config.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES ||
                                config.consecutiveGeneralSlow >= MAX_GENERAL_FAILURES
                        )
                }

                if (replacementCandidate == null) {
                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "PERIODIC_POOL_SYNC_SKIPPED_FULL_NO_DELETE_CANDIDATE",
                        module = "ConfigRepository",
                        fields = mapOf(
                            "currentCount" to count,
                            "maxConfigs" to MAX_CONFIGS,
                            "activeId" to roles?.activeConfigId,
                            "reserveId" to roles?.reserveConfigId
                        )
                    )
                    return@withContext Result.success(0)
                }

                DiagnosticLogger.record(
                    category = "SUBSCRIPTION",
                    event = "PERIODIC_REPLACEMENT_RETRY_STARTED",
                    module = "ConfigRepository",
                    fields = mapOf(
                        "configId" to replacementCandidate.id,
                        "failureStreak" to replacementCandidate.consecutiveGeneralFailures,
                        "lowSpeedStreak" to replacementCandidate.consecutiveGeneralSlow,
                        "poolCount" to count
                    )
                )

                // Reuses the same guarded, transactional replacement path used
                // immediately after a General test reaches its deletion threshold.
                deleteAfterLocalGeneralFailureStreak(
                    configId = replacementCandidate.id,
                    outcome = "PERIODIC_REPLACEMENT_RETRY"
                )

                val afterCount = dao.getConfigCount()
                val replaced = afterCount == count &&
                    dao.getConfigById(replacementCandidate.id) == null
                DiagnosticLogger.record(
                    category = "SUBSCRIPTION",
                    event = if (replaced) "PERIODIC_REPLACEMENT_SUCCEEDED"
                        else "PERIODIC_REPLACEMENT_NOT_COMPLETED",
                    level = if (replaced) "INFO" else "WARN",
                    module = "ConfigRepository",
                    fields = mapOf(
                        "oldConfigId" to replacementCandidate.id,
                        "poolCountBefore" to count,
                        "poolCountAfter" to afterCount,
                        "oldConfigPreserved" to !replaced,
                        "nextRetryWindowMinutes" to 15
                    )
                )
                Result.success(if (replaced) 1 else 0)
            } catch (error: Exception) {
                DiagnosticLogger.error(
                    category = "SUBSCRIPTION",
                    event = "PERIODIC_POOL_MAINTENANCE_FAILED",
                    module = "ConfigRepository",
                    error = error
                )
                Result.failure(error)
            }
        }
    }

    suspend fun fillConfigPool(): Result<Int> {
        DiagnosticLogger.initialize(appContext)
        val syncRequestedAt = System.currentTimeMillis()
        DiagnosticLogger.record(
            category = "SUBSCRIPTION",
            event = "CONFIG_POOL_SYNC_REQUESTED",
            module = "ConfigRepository"
        )

        return FILL_MUTEX.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val currentConfigs = dao.getAllConfigs()
                    val currentCount = currentConfigs.size
                    val requestedSlots = (MAX_CONFIGS - currentCount).coerceAtLeast(0)
                    if (requestedSlots == 0) {
                        Log.i(TAG, "SUBSCRIPTION_SYNC_SKIPPED_POOL_FULL count=$currentCount max=$MAX_CONFIGS")
                        DiagnosticLogger.record(
                            category = "SUBSCRIPTION",
                            event = "CONFIG_POOL_SYNC_SKIPPED_FULL",
                            module = "ConfigRepository",
                            fields = mapOf("currentCount" to currentCount, "maxConfigs" to MAX_CONFIGS)
                        )
                        return@withContext Result.success(0)
                    }

                    val existingIds = currentConfigs.map { it.id }.toSet()
                    val existingLinks = currentConfigs.map { it.config }.toSet()
                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "SUBSCRIPTION_FETCH_STARTED",
                        module = "ConfigRepository",
                        fields = mapOf("requestedSlots" to requestedSlots, "existingConfigCount" to currentCount)
                    )

                    when (val response = ApiClient.fetchSubscription(appContext)) {
                        is ApiClient.SubscriptionFetchResult.Success -> {
                            val entries = parseSubscriptionEntries(response.text)
                            val newConfigs = entries
                                .filterNot { it.id in existingIds || it.config in existingLinks }
                                .take(requestedSlots)
                                .map { entry ->
                                    ConfigEntity(
                                        id = entry.id,
                                        config = entry.config,
                                        protocol = entry.protocol,
                                        backendRank = entry.rank
                                    )
                                }

                            val availableSlots = (MAX_CONFIGS - dao.getConfigCount()).coerceAtLeast(0)
                            val configsToInsert = newConfigs.take(availableSlots)
                            if (configsToInsert.isNotEmpty()) dao.insertConfigs(configsToInsert)

                            val now = System.currentTimeMillis()
                            val maintenanceState = dao.getMaintenanceState() ?: MaintenanceStateEntity()
                            dao.saveMaintenanceState(
                                maintenanceState.copy(apiCursor = null, lastApiSyncAt = now, updatedAt = now)
                            )

                            val afterCount = dao.getConfigCount()
                            val inserted = (afterCount - currentCount).coerceAtLeast(0)
                            Log.i(
                                TAG,
                                "SUBSCRIPTION_SYNC_COMPLETED current=$currentCount feedEntries=${entries.size} " +
                                    "newAvailable=${newConfigs.size} inserted=$inserted after=$afterCount max=$MAX_CONFIGS"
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
                                message = response.message
                            )
                            Result.failure(Exception(response.message))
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
     * Active recovery can exhaust the local 50-config window while the feed
     * contains more entries. Rotate only after a full pass: retain managed roles,
     * replace the non-role window with unseen feed entries, and persist the
     * feed generation + visited IDs across process restarts.
     */
    suspend fun rotateRecoverySubscriptionPool(
        protectedRoleIds: Set<String> = emptySet()
    ): Result<Int> {
        DiagnosticLogger.initialize(appContext)
        return FILL_MUTEX.withLock {
            withContext(Dispatchers.IO) {
                try {
                    when (val response = ApiClient.fetchSubscription(appContext)) {
                        is ApiClient.SubscriptionFetchResult.Error -> {
                            DiagnosticLogger.record(
                                category = "SUBSCRIPTION",
                                event = "RECOVERY_SUBSCRIPTION_ROTATION_FETCH_FAILED",
                                level = "WARN",
                                module = "ConfigRepository",
                                message = response.message
                            )
                            Result.failure(Exception(response.message))
                        }
                        is ApiClient.SubscriptionFetchResult.Success -> {
                            val entries = parseSubscriptionEntries(response.text)
                            val feedFingerprint = MessageDigest.getInstance("SHA-256")
                                .digest(entries.joinToString("\\n") { it.id }.toByteArray(Charsets.UTF_8))
                                .joinToString("") { byte ->
                                    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
                                }
                            val prefs = appContext.getSharedPreferences(
                                "goatvpn_recovery_subscription_rotation",
                                Context.MODE_PRIVATE
                            )
                            val previousFingerprint = prefs.getString("feed_fingerprint", null)
                            val seenIds = if (previousFingerprint == feedFingerprint) {
                                prefs.getStringSet("seen_config_ids", emptySet())
                                    .orEmpty().toMutableSet()
                            } else {
                                mutableSetOf()
                            }
                            val currentBefore = dao.getAllConfigs()
                            // This method is called only after every current pool entry
                            // has been attempted, so mark the entire window as visited.
                            seenIds.addAll(currentBefore.map { it.id })

                            var selectedIds: Set<String> = emptySet()
                            database.withTransaction {
                                val latestRoles = dao.getBootstrapState()
                                val protected = protectedRoleIds + setOfNotNull(
                                    latestRoles?.activeConfigId,
                                    latestRoles?.reserveConfigId
                                )
                                val current = dao.getAllConfigs()
                                val capacity = (MAX_CONFIGS - protected.size).coerceAtLeast(0)
                                val nextEntries = entries
                                    .asSequence()
                                    .filter { it.id !in seenIds }
                                    .filter { it.id !in protected }
                                    .take(capacity)
                                    .toList()

                                if (nextEntries.isNotEmpty()) {
                                    current.filter { it.id !in protected }
                                        .forEach { dao.deleteConfig(it.id) }
                                    dao.insertConfigs(
                                        nextEntries.map { entry ->
                                            ConfigEntity(
                                                id = entry.id,
                                                config = entry.config,
                                                protocol = entry.protocol,
                                                backendRank = entry.rank
                                            )
                                        }
                                    )
                                    selectedIds = nextEntries.map { it.id }.toSet()
                                }
                            }

                            seenIds.addAll(selectedIds)
                            prefs.edit()
                                .putString("feed_fingerprint", feedFingerprint)
                                .putStringSet("seen_config_ids", seenIds)
                                .putLong("last_rotation_at_ms", System.currentTimeMillis())
                                .apply()

                            DiagnosticLogger.record(
                                category = "SUBSCRIPTION",
                                event = "RECOVERY_SUBSCRIPTION_POOL_ROTATED",
                                module = "ConfigRepository",
                                fields = mapOf(
                                    "feedEntryCount" to entries.size,
                                    "visitedEntryCount" to seenIds.size,
                                    "insertedEntryCount" to selectedIds.size,
                                    "poolCountAfter" to dao.getConfigCount(),
                                    "protectedRoleCount" to protectedRoleIds.size,
                                    "feedGenerationChanged" to (previousFingerprint != feedFingerprint),
                                    "nextAction" to if (selectedIds.isEmpty())
                                        "NO_UNSEEN_SUBSCRIPTION_CONFIGS" else "TEST_NEXT_BATCH"
                                )
                            )
                            Result.success(selectedIds.size)
                        }
                    }
                } catch (error: Exception) {
                    DiagnosticLogger.error(
                        category = "SUBSCRIPTION",
                        event = "RECOVERY_SUBSCRIPTION_POOL_ROTATION_FAILED",
                        module = "ConfigRepository",
                        error = error
                    )
                    Result.failure(error)
                }
            }
        }
    }

    /**
     * Refreshes subscription order only. Health metrics, local history and
     * Active/Reserve assignments are intentionally left untouched.
     */
    suspend fun refreshSubscriptionRankingMetadata(): Result<Int> =
        withContext(Dispatchers.IO) {
            try {
                val existing = dao.getAllConfigs()
                if (existing.isEmpty()) return@withContext Result.success(0)

                when (val response = ApiClient.fetchSubscription(appContext)) {
                    is ApiClient.SubscriptionFetchResult.Success -> {
                        val feedRanks = parseSubscriptionEntries(response.text)
                            .associate { it.config.trim() to it.rank }
                        dao.clearBackendRanks()
                        var updated = 0
                        for (config in existing) {
                            val rank = feedRanks[config.config.trim()] ?: continue
                            dao.updateSubscriptionRank(config.id, rank)
                            updated++
                        }
                        Log.i(
                            TAG,
                            "SUBSCRIPTION_RANKING_METADATA_REFRESHED updated=$updated " +
                                "existingPool=${existing.size} feedEntries=${feedRanks.size}"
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

    /**
     * Replaces a three-times-failed General config atomically.
     * The subscription candidate is fetched/selected before this transaction;
     * if the old config changed, became a protected role, or insertion fails,
     * Room rolls the entire replacement back and preserves the old config.
     */
    private suspend fun replaceConfigAndHistory(
        configId: String,
        replacement: ConfigEntity
    ): Boolean = database.withTransaction {
        val current = dao.getConfigById(configId) ?: return@withTransaction false
        if (
            current.consecutiveGeneralFailures < MAX_GENERAL_FAILURES &&
            current.consecutiveGeneralSlow < MAX_GENERAL_FAILURES
        ) {
            Log.i(
                TAG,
                "GENERAL_CONFIG_REPLACEMENT_ABORTED failureStreakChanged=true id=$configId " +
                    "failureStreak=${current.consecutiveGeneralFailures} " +
                    "lowSpeedStreak=${current.consecutiveGeneralSlow}"
            )
            return@withTransaction false
        }

        val roles = dao.getBootstrapState()
        if (configId == roles?.activeConfigId || configId == roles?.reserveConfigId) {
            Log.w(TAG, "CONFIG_REPLACEMENT_BLOCKED_PROTECTED_ROLE id=$configId")
            return@withTransaction false
        }

        val duplicate = dao.getAllConfigs().any {
            it.id == replacement.id || it.config.trim() == replacement.config.trim()
        }
        if (duplicate) {
            Log.w(
                TAG,
                "GENERAL_CONFIG_REPLACEMENT_ABORTED duplicateCandidate=true " +
                    "oldId=$configId replacementId=${replacement.id}"
            )
            return@withTransaction false
        }

        dao.clearLocalTestHistory(configId)
        dao.clearLocalTestOutcomes(configId)
        dao.clearActiveSpeedHistory(configId)
        dao.removeAllMaintenanceTasks(configId)
        dao.deleteConfig(id = configId)
        dao.insertConfig(replacement)

        check(dao.getConfigById(replacement.id) != null) {
            "Subscription replacement was not persisted: ${replacement.id}"
        }

        val now = System.currentTimeMillis()
        val maintenanceState = dao.getMaintenanceState() ?: MaintenanceStateEntity()
        dao.saveMaintenanceState(
            maintenanceState.copy(apiCursor = null, lastApiSyncAt = now, updatedAt = now)
        )
        true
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
                "lowSpeedStreak" to config.consecutiveGeneralSlow,
                "failureLimit" to MAX_GENERAL_FAILURES,
                "minimumSpeedKbps" to MINIMUM_ACTIVE_SPEED_KBPS,
                "downloadSpeedKbps" to config.lastGeneralDownloadSpeedKbps
            )
        )
        if (
            config.consecutiveGeneralFailures < MAX_GENERAL_FAILURES &&
            config.consecutiveGeneralSlow < MAX_GENERAL_FAILURES
        ) return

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

        // Always fetch the feed before deleting a failed config, even when the
        // pool is below capacity. A full pool is expected here: the selected
        // replacement takes the failed config's slot.
        val replacement = FILL_MUTEX.withLock {
            val currentConfigs = dao.getAllConfigs()
            if (currentConfigs.none { it.id == configId }) {
                Log.w(TAG, "GENERAL_CONFIG_REPLACEMENT_ABORTED oldConfigMissing id=$configId")
                return@withLock null
            }

            val existingIds = currentConfigs.map { it.id }.toSet()
            val existingLinks = currentConfigs.map { it.config.trim() }.toSet()
            DiagnosticLogger.record(
                category = "SUBSCRIPTION",
                event = "GENERAL_REPLACEMENT_FETCH_STARTED",
                module = "ConfigRepository",
                fields = mapOf(
                    "failedConfigId" to configId,
                    "poolCount" to currentConfigs.size,
                    "failureStreak" to config.consecutiveGeneralFailures,
                    "requestedReplacementCount" to 1
                )
            )

            when (val response = ApiClient.fetchSubscription(appContext)) {
                is ApiClient.SubscriptionFetchResult.Success -> {
                    val entries = parseSubscriptionEntries(response.text)
                    val selected = entries.firstOrNull {
                        it.id !in existingIds && it.config.trim() !in existingLinks
                    }
                    if (selected == null) {
                        Log.w(
                            TAG,
                            "GENERAL_REPLACEMENT_NOT_FOUND oldConfigPreserved=true " +
                                "poolCount=${currentConfigs.size} feedEntries=${entries.size}"
                        )
                        DiagnosticLogger.record(
                            category = "SUBSCRIPTION",
                            event = "GENERAL_REPLACEMENT_NOT_FOUND",
                            level = "WARN",
                            module = "ConfigRepository",
                            fields = mapOf(
                                "failedConfigId" to configId,
                                "poolCount" to currentConfigs.size,
                                "feedEntries" to entries.size,
                                "oldConfigPreserved" to true
                            )
                        )
                        null
                    } else {
                        val candidate = ConfigEntity(
                            id = selected.id,
                            config = selected.config,
                            protocol = selected.protocol,
                            backendRank = selected.rank
                        )
                        val replaced = replaceConfigAndHistory(configId, candidate)
                        if (replaced) {
                            Log.i(
                                TAG,
                                "GENERAL_CONFIG_REPLACED oldId=$configId newId=${candidate.id} " +
                                    "poolBefore=${currentConfigs.size} poolAfter=${dao.getConfigCount()}"
                            )
                            DiagnosticLogger.record(
                                category = "SUBSCRIPTION",
                                event = "GENERAL_CONFIG_REPLACED",
                                module = "ConfigRepository",
                                fields = mapOf(
                                    "failedConfigId" to configId,
                                    "replacementConfigId" to candidate.id,
                                    "replacementProtocol" to candidate.protocol,
                                    "poolCountBefore" to currentConfigs.size,
                                    "poolCountAfter" to dao.getConfigCount(),
                                    "oldConfigDeleted" to true,
                                    "replacementInserted" to true
                                )
                            )
                            candidate
                        } else {
                            Log.w(
                                TAG,
                                "GENERAL_CONFIG_REPLACEMENT_ABORTED oldConfigPreservedOrConcurrentChange=true " +
                                    "oldId=$configId newId=${candidate.id}"
                            )
                            null
                        }
                    }
                }
                is ApiClient.SubscriptionFetchResult.Error -> {
                    Log.e(
                        TAG,
                        "GENERAL_REPLACEMENT_FETCH_FAILED oldConfigPreserved=true id=$configId: ${response.message}"
                    )
                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "GENERAL_REPLACEMENT_FETCH_FAILED",
                        level = "ERROR",
                        module = "ConfigRepository",
                        message = response.message,
                        fields = mapOf(
                            "failedConfigId" to configId,
                            "oldConfigPreserved" to true
                        )
                    )
                    null
                }
            }
        }

        val replaced = replacement != null
        Log.w(
            TAG,
            "LOCAL_GENERAL_CONFIG_REPLACEMENT_RESULT id=$configId " +
                "outcome=$outcome streak=${config.consecutiveGeneralFailures} replaced=$replaced"
        )
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_CONFIG_DELETE_RESULT",
            level = if (replaced) "WARN" else "ERROR",
            module = "ConfigRepository",
            fields = mapOf(
                "configId" to configId,
                "outcome" to outcome,
                "failureStreak" to config.consecutiveGeneralFailures,
                "deleted" to replaced,
                "replacementConfigId" to replacement?.id,
                "oldConfigPreserved" to !replaced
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
        isGeneralTest: Boolean,
        protectManagedRole: Boolean = false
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

            val measuredProxySpeed = result.downloadSpeedKbps
            val measuredLowProxySpeed = measuredProxySpeed?.let {
                it.isFinite() && it < MINIMUM_ACTIVE_SPEED_KBPS
            } == true

            // ------------------------------------------
            // INCONCLUSIVE
            // ------------------------------------------

            val completedNonConclusiveOutcome =
                result.isInconclusive ||
                    (!result.isPassed && !result.isSlow && !result.isFailed && !result.isCancelled)

            if (completedNonConclusiveOutcome) {
                val engineTestUnavailable =
                    result.reason?.startsWith("SING_BOX_TEST_ENGINE_REQUIRED") == true

                Log.d(
                    TAG,
                    "TEST_INCONCLUSIVE id=$configId " +
                        "general=$isGeneralTest " +
                        "reason=${result.reason}"
                )

                if (isGeneralTest) {
                    // Every completed non-cancelled General attempt is persisted,
                    // including network-INCONCLUSIVE and unknown/unsupported outcomes.
                    // This advances lastGeneralTestAt and prevents worker starvation.
                    dao.updateGeneralTestStatus(
                        id = configId,
                        status = "INCONCLUSIVE"
                    )
                    dao.updateGeneralTestResult(
                        id = configId,
                        testedAt = testedAt,
                        passed = false,
                        inconclusive = true,
                        slowSpeed = measuredLowProxySpeed,
                        countFailure = result.directHealthy == true
                    )
                    // With confirmed direct internet, INCONCLUSIVE is a failed
                    // config test for the failure streak. Offline attempts are
                    // invalidated by BootstrapManager before reaching this method.
                    if (result.directHealthy == true && !protectManagedRole) {
                        deleteAfterLocalGeneralFailureStreak(
                            configId = configId,
                            outcome = "INCONCLUSIVE"
                        )
                    }
                    Log.d(
                        TAG,
                        "GENERAL_INCONCLUSIVE_ATTEMPT_PERSISTED id=$configId " +
                            "directHealthy=${result.directHealthy} " +
                            "attemptTimestampAdvanced=true configFailureCounted=${result.directHealthy == true}"
                    )

                } else {
                    if (result.directHealthy == true || engineTestUnavailable) {
                        // A proxy inconclusive result with working direct
                        // internet, or a result that requires the not-yet-wired
                        // sing-box test engine, belongs below SLOW in ranking.
                        saveLocalTestOutcome(
                            configId = configId,
                            status = "INCONCLUSIVE",
                            testedAt = testedAt
                        )
                        Log.d(
                            TAG,
                            "LOCAL_INCONCLUSIVE_CONFIG_SUSPECT id=$configId " +
                                "validStatusPreserved=true engineTestUnavailable=$engineTestUnavailable"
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
                        "failureCounterChanged" to isGeneralTest,
                        "inconclusiveCounterChanged" to isGeneralTest,
                        "outcomeStored" to true,
                        "engineTestUnavailable" to engineTestUnavailable
                    )
                )
                if (isGeneralTest) {
                    logGeneralTestStatistics()
                }

                // General INCONCLUSIVE is a persisted attempt, not a PASS.
                // Return true here means persistence succeeded; callers must
                // use the stored status to decide health separately.
                return@withContext isGeneralTest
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
                    inconclusive = false,
                    slowSpeed = measuredLowProxySpeed,
                    countFailure = status == "FAIL"
                )

                if (!protectManagedRole) {
                    deleteAfterLocalGeneralFailureStreak(
                        configId = configId,
                        outcome = status
                    )
                }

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
