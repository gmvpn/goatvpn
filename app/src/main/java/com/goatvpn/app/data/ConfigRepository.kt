package com.goatvpn.app.data

import android.content.Context
import android.util.Log
import com.goatvpn.app.ApiClient
import com.goatvpn.app.DeviceManager
import com.goatvpn.app.XrayTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

class ConfigRepository(context: Context) {

    private val appContext = context.applicationContext

    private val database = DatabaseProvider.getDatabase(appContext)
    private val dao = database.configDao()

    companion object {
        private val FILL_MUTEX = Mutex()
        private const val MAX_CONFIGS = 50
        private const val MAX_GENERAL_FAILURES = 3
        private const val MINIMUM_LOCAL_HISTORY_SPEED = 0.0
        private const val CONFIG_EVICTION_SPEED_KBPS = 125.0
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

        purgeLowSpeedUnassignedConfigs()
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
            normalized.startsWith("ss://")
    }

    // --------------------------------------------------
    // پر کردن مخزن کانفیگ
    // --------------------------------------------------

    suspend fun fillConfigPool(): Result<Int> =
        FILL_MUTEX.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val currentConfigs = dao.getAllConfigs()
                    val currentCount = currentConfigs.size
                    val existingIds = currentConfigs.map { it.id }.toSet()
                    val roles = getBootstrapState()
                    val maintenanceState = dao.getMaintenanceState()
                        ?: MaintenanceStateEntity()

                    // Register a fresh installation before the first authenticated
                    // config request. The token is stored encrypted by DeviceManager.
                    if (DeviceManager.getToken(appContext).isNullOrBlank()) {
                        when (val registration = ApiClient.registerDevice(appContext)) {
                            ApiClient.RegistrationResult.Success -> {
                                Log.i(TAG, "API_DEVICE_REGISTRATION_READY")
                            }

                            ApiClient.RegistrationResult.AlreadyRegistered -> {
                                return@withContext Result.failure(
                                    IllegalStateException(
                                        "Backend reports this device is already registered, " +
                                            "but no local access token is available"
                                    )
                                )
                            }

                            is ApiClient.RegistrationResult.Error -> {
                                return@withContext Result.failure(
                                    IllegalStateException(
                                        "Device registration failed: ${registration.message}"
                                    )
                                )
                            }
                        }
                    }

                    val protectedRoleIds = setOfNotNull(
                        roles.activeConfigId,
                        roles.reserveConfigId
                    )
                    var hasEligibleEviction = false
                    for (config in currentConfigs) {
                        if (config.id in protectedRoleIds) continue
                        if (
                            config.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES ||
                            isLatestValidMeasurementBelowMinimum(config)
                        ) {
                            hasEligibleEviction = true
                            break
                        }
                    }

                    if (currentCount >= MAX_CONFIGS && !hasEligibleEviction) {
                        Log.i(
                            TAG,
                            "API_SYNC_SKIPPED_POOL_FULL count=$currentCount max=$MAX_CONFIGS " +
                                "reason=noEligibleEviction; cursorPreserved=true"
                        )
                        return@withContext Result.success(0)
                    }


                    // Request the next page only when the local pool has room or
                    // contains a config eligible for replacement.
                    when (
                        val result = ApiClient.fetchBestConfigs(
                            context = appContext,
                            limit = MAX_CONFIGS,
                            excludeIds = existingIds.toList(),
                            cursor = maintenanceState.apiCursor
                        )
                    ) {
                        is ApiClient.ConfigFetchResult.Success -> {
                            val response = JSONObject(result.json)
                            val items = response.optJSONArray("items")
                                ?: throw IllegalStateException("Backend response has no items array")

                            val parsed = mutableListOf<ConfigEntity>()
                            for (i in 0 until items.length()) {
                                val item = items.optJSONObject(i) ?: continue
                                val id = item.optString("id")
                                val shareLink = item.optString("config")
                                if (id.isBlank() || shareLink.isBlank() || id in existingIds) continue

                                if (!isSupportedConfig(shareLink)) {
                                    Log.w(
                                        TAG,
                                        "API_CONFIG_SKIPPED_UNSUPPORTED_PROTOCOL id=$id protocol=${item.optString("protocol")}"
                                    )
                                    continue
                                }

                                parsed.add(
                                    ConfigEntity(
                                        id = id,
                                        config = shareLink,
                                        protocol = item.optString("protocol"),
                                        backendRank = item.optInt("rank", i),
                                        backendTestStatus = item.optString("last_test_status")
                                            .takeIf { it.isNotBlank() && it != "null" }
                                            ?.uppercase(),
                                        backendLastTestedAt = parseBackendTimestamp(
                                            item.optString("last_tested_at")
                                        ),
                                        probeLatencyMs = if (item.isNull("probe_latency_ms")) null else item.optLong("probe_latency_ms"),
                                        downloadSpeedKbps = if (item.isNull("download_speed_kbps")) null else item.optDouble("download_speed_kbps"),
                                        testDurationMs = if (item.isNull("test_duration_ms")) null else item.optLong("test_duration_ms")
                                    )
                                )
                            }

                            val newConfigs = parsed.distinctBy { it.id }
                            var availableSlots = (MAX_CONFIGS - dao.getConfigCount()).coerceAtLeast(0)
                            var evicted = 0

                            if (availableSlots < newConfigs.size) {
                                val protectedIds = setOfNotNull(
                                    roles.activeConfigId,
                                    roles.reserveConfigId
                                )
                                val evictionCandidates = mutableListOf<ConfigEntity>()
                                for (config in currentConfigs) {
                                    if (config.id in protectedIds) continue

                                    val reachedFailureLimit =
                                        config.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES
                                    val belowCurrentSpeedFloor =
                                        isLatestValidMeasurementBelowMinimum(config)

                                    if (reachedFailureLimit || belowCurrentSpeedFloor) {
                                        evictionCandidates.add(config)
                                    }
                                }

                                evictionCandidates.sortWith(
                                    compareByDescending<ConfigEntity> { it.consecutiveGeneralFailures }
                                        .thenBy { it.lastGeneralTestAt ?: 0L }
                                        .thenBy { it.lastTestedAt ?: 0L }
                                        .thenBy { it.addedAt }
                                )

                                for (candidate in evictionCandidates) {
                                    if (availableSlots >= newConfigs.size) break
                                    val removed = deleteConfigAndHistory(candidate.id)
                                    if (removed) {
                                        evicted++
                                        availableSlots++
                                        Log.w(
                                            TAG,
                                            "POOL_CONFIG_EVICTED id=${candidate.id} reason=LOW_QUALITY_REPLACEMENT"
                                        )
                                    }
                                }
                            }

                            val configsToInsert = newConfigs.take(availableSlots)
                            if (configsToInsert.isNotEmpty()) {
                                dao.insertConfigs(configsToInsert)
                            }

                            val backendCursor = when {
                                response.has("next_cursor") ->
                                    response.optString("next_cursor")
                                        .takeIf { it.isNotBlank() && it != "null" }
                                response.has("nextCursor") ->
                                    response.optString("nextCursor")
                                        .takeIf { it.isNotBlank() && it != "null" }
                                else -> maintenanceState.apiCursor
                            }

                            // Do not move past an API page if some of its new
                            // configs could not be inserted because the protected
                            // pool had no evictable capacity. With exclude_ids,
                            // the next sync can request the uninserted remainder.
                            val pageFullyAccepted =
                                configsToInsert.size == newConfigs.size
                            val nextCursor = if (pageFullyAccepted) {
                                backendCursor
                            } else {
                                maintenanceState.apiCursor
                            }

                            val now = System.currentTimeMillis()
                            dao.saveMaintenanceState(
                                maintenanceState.copy(
                                    apiCursor = nextCursor,
                                    lastApiSyncAt = now,
                                    updatedAt = now
                                )
                            )

                            val afterCount = dao.getConfigCount()
                            val inserted = (afterCount - (currentCount - evicted)).coerceAtLeast(0)

                            Log.i(
                                TAG,
                                "API_SYNC_COMPLETED current=$currentCount returned=${items.length()} " +
                                    "uniqueNew=${newConfigs.size} inserted=$inserted evicted=$evicted " +
                                    "after=$afterCount cursorPresent=${!nextCursor.isNullOrBlank()}"
                            )

                            logConfigPoolStatus()
                            Result.success(inserted)
                        }

                        is ApiClient.ConfigFetchResult.MissingToken ->
                            Result.failure(Exception("Device token is missing"))

                        is ApiClient.ConfigFetchResult.Error ->
                            Result.failure(Exception(result.message))
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Config API synchronization failed", error)
                    Result.failure(error)
                }
            }
        }

    /**
     * Refresh Backend ranking metadata for an existing first-install pool.
     * Local measurements are never overwritten by this metadata-only sync.
     */
    suspend fun refreshBackendRankingMetadata(): Result<Int> =
        withContext(Dispatchers.IO) {
            try {
                val existing = dao.getAllConfigs().associateBy { it.id }
                if (existing.isEmpty()) return@withContext Result.success(0)

                when (
                    val response = ApiClient.fetchBestConfigs(
                        context = appContext,
                        limit = MAX_CONFIGS,
                        excludeIds = emptyList(),
                        cursor = null
                    )
                ) {
                    is ApiClient.ConfigFetchResult.Success -> {
                        val items = JSONObject(response.json).optJSONArray("items")
                            ?: throw IllegalStateException("Backend response has no items array")
                        var updated = 0
                        for (index in 0 until items.length()) {
                            val item = items.optJSONObject(index) ?: continue
                            val id = item.optString("id")
                            if (id !in existing) continue
                            val status = item.optString("last_test_status")
                                .takeIf { it.isNotBlank() && it != "null" }
                                ?.uppercase()
                            val testedAt = parseBackendTimestamp(item.optString("last_tested_at"))
                            dao.updateBackendRankingMetadata(
                                id = id,
                                backendRank = index,
                                backendStatus = status,
                                backendTestedAt = testedAt,
                                probeLatencyMs = if (item.isNull("probe_latency_ms")) null else item.optLong("probe_latency_ms"),
                                downloadSpeedKbps = if (item.isNull("download_speed_kbps")) null else item.optDouble("download_speed_kbps"),
                                testDurationMs = if (item.isNull("test_duration_ms")) null else item.optLong("test_duration_ms")
                            )
                            updated++
                        }
                        Log.i(TAG, "BACKEND_RANKING_METADATA_REFRESHED updated=$updated existingPool=${existing.size}")
                        Result.success(updated)
                    }

                    is ApiClient.ConfigFetchResult.MissingToken ->
                        Result.failure(Exception("Device token is missing"))

                    is ApiClient.ConfigFetchResult.Error ->
                        Result.failure(Exception(response.message))
                }
            } catch (error: Exception) {
                Log.w(TAG, "BACKEND_RANKING_METADATA_REFRESH_FAILED", error)
                Result.failure(error)
            }
        }

    private fun parseBackendTimestamp(value: String): Long? {
        if (value.isBlank() || value == "null") return null
        // PostgreSQL ISO timestamps may carry six fractional digits; Android's
        // SimpleDateFormat millisecond parser expects at most three.
        val normalized = value.replace(
            Regex("""(\.\d{3})\d+(?=([+-]\d{2}:\d{2}|Z)$)"""),
            "$1"
        )
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                }.parse(normalized)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        Log.w(TAG, "BACKEND_TEST_TIMESTAMP_PARSE_FAILED value=$value")
        return null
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
     * Enforces the pool quality floor without ever deleting the two managed
     * roles. Local speed is considered only when its history timestamp still
     * matches the latest Local result; General speed comes from the latest
     * valid General measurement.
     */
    /**
     * Returns the newest valid performance measurement across Local and
     * General. A stale, older low result must never override a newer fast one.
     */
    private suspend fun isLatestValidMeasurementBelowMinimum(
        config: ConfigEntity
    ): Boolean {
        var latestAt: Long? = null
        var latestSpeed: Double? = null
        val now = System.currentTimeMillis()

        // Use the newest retained successful Local measurement rather than
        // only configs.downloadSpeedKbps. A later FAIL overwrites that column
        // but must not erase the last valid PASS/SLOW measurement.
        val localHistory = dao.getLastThreeLocalTests(config.id)
            .firstOrNull {
                it.testedAt <= now &&
                    it.downloadSpeedKbps.isFinite() &&
                    it.downloadSpeedKbps >= 0.0
            }

        if (localHistory != null) {
            latestAt = localHistory.testedAt
            latestSpeed = localHistory.downloadSpeedKbps
        }

        // Backward-compatible fallback for older rows that do not yet have
        // a history entry (or for a current valid result newer than the row).
        val currentLocalSpeed = config.downloadSpeedKbps
        val currentLocalIsValid =
            config.lastOverallTestStatus in setOf("PASS", "SLOW") &&
                currentLocalSpeed != null &&
                currentLocalSpeed.isFinite() &&
                currentLocalSpeed >= 0.0 &&
                config.lastTestedAt != null &&
                config.lastTestedAt <= now

        if (
            currentLocalIsValid &&
            (latestAt == null || config.lastTestedAt!! > latestAt!!)
        ) {
            latestAt = config.lastTestedAt
            latestSpeed = currentLocalSpeed
        }

        val generalSpeed = config.lastGeneralDownloadSpeedKbps
        val generalIsValid =
            config.lastGeneralValidStatus in setOf("PASS", "SLOW") &&
                generalSpeed != null &&
                generalSpeed.isFinite() &&
                generalSpeed >= 0.0 &&
                config.lastGeneralValidAt != null &&
                config.lastGeneralValidAt <= now

        if (
            generalIsValid &&
            (latestAt == null || config.lastGeneralValidAt!! > latestAt!!)
        ) {
            latestAt = config.lastGeneralValidAt
            latestSpeed = generalSpeed
        }

        if (latestAt == null || latestSpeed == null) {
            return false
        }

        return latestSpeed < CONFIG_EVICTION_SPEED_KBPS
    }

    private suspend fun purgeLowSpeedUnassignedConfigs(): Int {
        val roles = getBootstrapState()
        val protectedIds = setOfNotNull(
            roles.activeConfigId,
            roles.reserveConfigId
        )

        val candidates = mutableListOf<Pair<ConfigEntity, String>>()
        for (config in dao.getAllConfigs()) {
            if (config.id in protectedIds) continue

            val failureLimitReached =
                config.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES
            val belowMinimumSpeed =
                isLatestValidMeasurementBelowMinimum(config)

            when {
                failureLimitReached ->
                    candidates.add(config to "THREE_CONSECUTIVE_FAILURES")
                belowMinimumSpeed ->
                    candidates.add(config to "LATEST_VALID_MEASUREMENT_BELOW_MINIMUM")
            }
        }

        var deleted = 0
        for ((config, reason) in candidates) {
            if (deleteConfigAndHistory(config.id)) {
                deleted++
                Log.w(
                    TAG,
                    "CONFIG_DELETED_FROM_POOL id=${config.id} " +
                        "consecutiveGeneralFailures=${config.consecutiveGeneralFailures} " +
                        "localSpeed=${config.downloadSpeedKbps} " +
                        "generalSpeed=${config.lastGeneralDownloadSpeedKbps} " +
                        "threshold=$CONFIG_EVICTION_SPEED_KBPS reason=$reason"
                )
            }
        }

        return deleted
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
                    dao.updateGeneralTestResult(
                        id = configId,
                        testedAt = testedAt,
                        passed = false,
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

            val successful = status == "PASS" || status == "SLOW"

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

            val updatedConfig = dao.getConfigById(configId)

            val lowSpeed = result.downloadSpeedKbps?.let {
                it.isFinite() && it < CONFIG_EVICTION_SPEED_KBPS
            } == true && successful

            if (lowSpeed) {
                val deleted = deleteConfigAndHistory(configId)
                Log.w(
                    TAG,
                    if (deleted) {
                        "INITIAL_CONFIG_DELETED_BELOW_MINIMUM_SPEED id=$configId"
                    } else {
                        "INITIAL_CONFIG_LOW_SPEED_ROLE_PROTECTED id=$configId"
                    }
                )
            } else if (
                status == "FAIL" &&
                updatedConfig != null &&
                updatedConfig.consecutiveGeneralFailures >= MAX_GENERAL_FAILURES
            ) {

                val deleted = deleteConfigAndHistory(configId)

                Log.w(
                    TAG,
                    if (deleted) {
                        "INITIAL_CONFIG_DELETED_AFTER_GENERAL_FAILURES id=$configId"
                    } else {
                        "INITIAL_CONFIG_DELETE_PROTECTED_ROLE id=$configId"
                    }
                )
            }

            purgeLowSpeedUnassignedConfigs()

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
                    }

                    Log.d(
                        TAG,
                        if (result.directHealthy == true) {
                            "GENERAL_INCONCLUSIVE_CONFIG_SUSPECT id=$configId " +
                                "failureCountUnchanged=true"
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

                val updatedConfig = dao.getConfigById(configId)

                val lowSpeed = result.downloadSpeedKbps?.let {
                    it.isFinite() && it < CONFIG_EVICTION_SPEED_KBPS
                } == true && successful

                if (lowSpeed) {
                    val deleted = deleteConfigAndHistory(configId)
                    Log.w(
                        TAG,
                        if (deleted) {
                            "CONFIG_DELETED_BELOW_MINIMUM_SPEED id=$configId"
                        } else {
                            "CONFIG_LOW_SPEED_ROLE_PROTECTED id=$configId"
                        }
                    )
                } else if (
                    status == "FAIL" &&
                    updatedConfig != null &&
                    updatedConfig.consecutiveGeneralFailures >=
                    MAX_GENERAL_FAILURES
                ) {

                    val deleted = deleteConfigAndHistory(configId)

                    Log.w(
                        TAG,
                        if (deleted) {
                            "CONFIG_DELETED_AFTER_GENERAL_FAILURES id=$configId"
                        } else {
                            "CONFIG_DELETE_PROTECTED_ROLE id=$configId"
                        }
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

            purgeLowSpeedUnassignedConfigs()

            Log.d(
                TAG,
                "TEST_RESULT_SAVED id=$configId " +
                    "status=$status " +
                    "general=$isGeneralTest " +
                    "ping=${result.pingMs} " +
                    "download=${result.downloadSpeedKbps}"
            )

            if (isGeneralTest) {
                logGeneralTestStatistics()
            }

            true
        }
}
