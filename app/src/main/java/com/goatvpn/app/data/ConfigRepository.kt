package com.goatvpn.app.data

import android.content.Context
import android.util.Log
import com.goatvpn.app.ApiClient
import com.goatvpn.app.XrayTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class ConfigRankedCandidate(
    val config: ConfigEntity,
    val speedKbps: Double,
    val source: String,
    val localSampleCount: Int
)

class ConfigRepository(context: Context) {

    private val appContext = context.applicationContext

    private val database = DatabaseProvider.getDatabase(appContext)
    private val dao = database.configDao()

    private val fillMutex = Mutex()

    companion object {
        private const val MAX_CONFIGS = 50
        private const val MAX_GENERAL_FAILURES = 3
        private const val MAX_STANDBY = 5

        private const val MINIMUM_LOCAL_HISTORY_SPEED = 40.0
        private const val MINIMUM_GENERAL_SPEED = 40.0
        private const val REQUIRED_LOCAL_SAMPLES = 3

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

    suspend fun logStandbyEligibilityStatistics() =
        withContext(Dispatchers.IO) {

            val passed = dao.getStandbyPassedCount()
            val withPing = dao.getStandbyWithPingCount()
            val withDownload = dao.getStandbyWithDownloadCount()
            val eligible = dao.getStandbyEligibleCount()

            Log.i(
                "STANDBY_ELIGIBILITY",
                """
                ==============================
                STANDBY ELIGIBILITY
                ==============================
                PASSED             : $passed
                WITH_PING          : $withPing
                WITH_DOWNLOAD      : $withDownload
                ELIGIBLE           : $eligible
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
                it.consecutiveFailures == 2
            }

            val threeFailures = configs.count {
                it.consecutiveFailures >= MAX_GENERAL_FAILURES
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
                2 FAILURES         : $nearDeletion
                3+ FAILURES        : $threeFailures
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
    // اعتبارسنجی وضعیت کلی کانفیگ
    // --------------------------------------------------

    private fun isOverallStatusEligible(
        config: ConfigEntity
    ): Boolean {

        return config.lastOverallTestStatus != "FAIL"
    }

    // --------------------------------------------------
    // بررسی تطابق آخرین نتیجه Local با تاریخچه
    // مستقل از نتیجه General
    // --------------------------------------------------

    private fun isLatestLocalHistoryCurrent(
        config: ConfigEntity,
        latestHistory: ConfigTestHistoryEntity
    ): Boolean {

        return config.lastTestPassed == true &&
            config.lastTestedAt != null &&
            config.lastTestedAt == latestHistory.testedAt
    }

    // --------------------------------------------------
    // رتبه‌بندی عمومی پویا
    // --------------------------------------------------

    suspend fun getConfigRanking(
        config: ConfigEntity
    ): ConfigRankedCandidate? =
        withContext(Dispatchers.IO) {

            if (!isSupportedConfig(config.config)) {
                return@withContext null
            }

            if (!isOverallStatusEligible(config)) {
                return@withContext null
            }

            val localHistory = dao.getLastThreeLocalTests(config.id)

            if (localHistory.size >= REQUIRED_LOCAL_SAMPLES) {

                val lastThree = localHistory.take(REQUIRED_LOCAL_SAMPLES)

                val speeds = lastThree.map {
                    it.downloadSpeedKbps
                }

                if (
                    speeds.any {
                        !it.isFinite() ||
                            it < MINIMUM_LOCAL_HISTORY_SPEED
                    }
                ) {
                    return@withContext null
                }

                val averageSpeed = speeds.average()

                if (
                    !averageSpeed.isFinite() ||
                    averageSpeed < MINIMUM_LOCAL_HISTORY_SPEED
                ) {
                    return@withContext null
                }

                return@withContext ConfigRankedCandidate(
                    config = config,
                    speedKbps = averageSpeed,
                    source = "LOCAL_AVERAGE",
                    localSampleCount = lastThree.size
                )
            }

            val generalSpeed = config.lastGeneralDownloadSpeedKbps

            if (
                config.lastGeneralValidStatus in setOf("PASS", "SLOW") &&
                generalSpeed != null &&
                generalSpeed.isFinite() &&
                generalSpeed >= MINIMUM_GENERAL_SPEED
            ) {

                return@withContext ConfigRankedCandidate(
                    config = config,
                    speedKbps = generalSpeed,
                    source = "GENERAL",
                    localSampleCount = localHistory.size
                )
            }

            null
        }

    suspend fun getRankedCandidates(
        excludedIds: Set<String> = emptySet(),
        limit: Int = Int.MAX_VALUE
    ): List<ConfigRankedCandidate> =
        withContext(Dispatchers.IO) {

            val configs = dao.getAllConfigs()

            val ranked = mutableListOf<ConfigRankedCandidate>()

            for (config in configs) {

                if (config.id in excludedIds) {
                    continue
                }

                val candidate = getConfigRanking(config)

                if (candidate != null) {
                    ranked.add(candidate)
                }
            }

            val result = ranked
                .sortedByDescending { it.speedKbps }
                .take(limit.coerceAtLeast(0))

            Log.d(
                TAG,
                "RANKED_CANDIDATES=${result.size} " +
                    result.joinToString {
                        "${it.config.id}:${it.speedKbps}KB/s:${it.source}"
                    }
            )

            result
        }

    suspend fun getConfigRankingScore(
        configId: String
    ): Double? =
        withContext(Dispatchers.IO) {

            val config = dao.getConfigById(configId)
                ?: return@withContext null

            getConfigRanking(config)?.speedKbps
        }

    suspend fun getValidLocalTestCandidates(): List<ConfigEntity> =
        withContext(Dispatchers.IO) {

            getRankedCandidates()
                .map { it.config }
                .also { candidates ->

                    Log.i(
                        TAG,
                        "VALID_RANKED_CANDIDATES=${candidates.size}"
                    )
                }
        }

    suspend fun getStandbyCandidates(
        activeId: String
    ): List<ConfigRankedCandidate> =
        withContext(Dispatchers.IO) {

            getRankedCandidates(
                excludedIds = setOf(activeId)
            )
                .filter {
                    !it.config.isStandby
                }
        }

    suspend fun getBestGeneralCandidates(
        excludedIds: List<String>,
        limit: Int
    ): List<ConfigEntity> =
        withContext(Dispatchers.IO) {

            val excluded = excludedIds.toSet()

            val configs = dao.getBestGeneralCandidates(
                excludedIds = excludedIds.ifEmpty {
                    listOf("")
                },
                limit = Int.MAX_VALUE
            )

            val ranked = mutableListOf<ConfigRankedCandidate>()

            for (config in configs) {

                if (config.id in excluded) {
                    continue
                }

                val ranking = getConfigRanking(config)

                if (
                    ranking != null &&
                    ranking.source == "GENERAL"
                ) {
                    ranked.add(ranking)
                }
            }

            ranked
                .sortedByDescending { it.speedKbps }
                .take(limit.coerceAtLeast(0))
                .map { it.config }
        }

    // --------------------------------------------------
    // Standby: پر کردن جای خالی
    // --------------------------------------------------

    suspend fun getStandbyVacancyCandidates(
        activeId: String
    ): List<ConfigRankedCandidate> =
        withContext(Dispatchers.IO) {

            val configs = dao.getStandbyVacancyLocalCandidates(
                activeId = activeId
            )

            val ranked = mutableListOf<ConfigRankedCandidate>()

            for (config in configs) {

                if (!isSupportedConfig(config.config)) {
                    continue
                }

                val latestLocalTest = dao
                    .getLastThreeLocalTests(config.id)
                    .firstOrNull()
                    ?: continue

                if (
                    !isLatestLocalHistoryCurrent(
                        config = config,
                        latestHistory = latestLocalTest
                    )
                ) {
                    Log.d(
                        TAG,
                        "STANDBY_VACANCY_REJECTED_STALE_LOCAL " +
                            "id=${config.id} " +
                            "lastTestPassed=${config.lastTestPassed} " +
                            "lastTestedAt=${config.lastTestedAt} " +
                            "historyTestedAt=${latestLocalTest.testedAt}"
                    )

                    continue
                }

                val speed = latestLocalTest.downloadSpeedKbps

                if (
                    !speed.isFinite() ||
                    speed < MINIMUM_LOCAL_HISTORY_SPEED
                ) {
                    continue
                }

                ranked.add(
                    ConfigRankedCandidate(
                        config = config,
                        speedKbps = speed,
                        source = "LATEST_LOCAL",
                        localSampleCount = 1
                    )
                )
            }

            val result = ranked.sortedByDescending {
                it.speedKbps
            }

            Log.d(
                TAG,
                "STANDBY_VACANCY_CANDIDATES=${result.size} " +
                    result.joinToString {
                        "${it.config.id}:${it.speedKbps}KB/s"
                    }
            )

            result
        }

    // --------------------------------------------------
    // محاسبه میانگین سه تست معتبر Local
    // --------------------------------------------------

    private suspend fun getStandbyLocalAverageRanking(
        config: ConfigEntity
    ): ConfigRankedCandidate? {

        if (!isSupportedConfig(config.config)) {
            return null
        }

        val lastThree = dao.getLastThreeLocalTests(config.id)

        if (lastThree.size < REQUIRED_LOCAL_SAMPLES) {
            return null
        }

        val latestLocalTest = lastThree.first()

        if (
            !isLatestLocalHistoryCurrent(
                config = config,
                latestHistory = latestLocalTest
            )
        ) {
            Log.d(
                TAG,
                "STANDBY_AVERAGE_REJECTED_STALE_LOCAL " +
                    "id=${config.id} " +
                    "lastTestPassed=${config.lastTestPassed} " +
                    "lastTestedAt=${config.lastTestedAt} " +
                    "historyTestedAt=${latestLocalTest.testedAt}"
            )

            return null
        }

        val speeds = lastThree
            .take(REQUIRED_LOCAL_SAMPLES)
            .map {
                it.downloadSpeedKbps
            }

        if (
            speeds.any {
                !it.isFinite() ||
                    it < MINIMUM_LOCAL_HISTORY_SPEED
            }
        ) {
            return null
        }

        val averageSpeed = speeds.average()

        if (
            !averageSpeed.isFinite() ||
            averageSpeed < MINIMUM_LOCAL_HISTORY_SPEED
        ) {
            return null
        }

        return ConfigRankedCandidate(
            config = config,
            speedKbps = averageSpeed,
            source = "LOCAL_AVERAGE",
            localSampleCount = REQUIRED_LOCAL_SAMPLES
        )
    }

    // --------------------------------------------------
    // Standby: کاندیدهای خارج از صف با میانگین سه تست
    // --------------------------------------------------

    suspend fun getStandbyLocalAverageCandidates(
        activeId: String
    ): List<ConfigRankedCandidate> =
        withContext(Dispatchers.IO) {

            val configs = dao.getStandbyLocalAverageCandidates(
                activeId = activeId
            )

            val ranked = mutableListOf<ConfigRankedCandidate>()

            for (config in configs) {

                val candidate = getStandbyLocalAverageRanking(config)
                    ?: continue

                ranked.add(candidate)
            }

            val result = ranked.sortedByDescending {
                it.speedKbps
            }

            Log.d(
                TAG,
                "STANDBY_LOCAL_AVERAGE_CANDIDATES=${result.size} " +
                    result.joinToString {
                        "${it.config.id}:${it.speedKbps}KB/s"
                    }
            )

            result
        }

    // --------------------------------------------------
    // Standby: رتبه‌بندی پنج عضو فعلی صف
    // --------------------------------------------------

    suspend fun getStandbyLocalAverageRanking(
        configs: List<ConfigEntity>
    ): List<ConfigRankedCandidate> =
        withContext(Dispatchers.IO) {

            if (configs.size != MAX_STANDBY) {

                Log.d(
                    TAG,
                    "STANDBY_AVERAGE_COMPARISON_SKIPPED " +
                        "reason=STANDBY_COUNT_NOT_FIVE " +
                        "count=${configs.size}"
                )

                return@withContext emptyList()
            }

            if (configs.any { !it.isStandby }) {

                Log.w(
                    TAG,
                    "STANDBY_AVERAGE_COMPARISON_SKIPPED " +
                        "reason=NON_STANDBY_MEMBER"
                )

                return@withContext emptyList()
            }

            val ranked = mutableListOf<ConfigRankedCandidate>()

            for (config in configs) {

                val candidate = getStandbyLocalAverageRanking(config)
                    ?: continue

                ranked.add(candidate)
            }

            if (ranked.size != MAX_STANDBY) {

                Log.d(
                    TAG,
                    "STANDBY_AVERAGE_COMPARISON_SKIPPED " +
                        "reason=INCOMPLETE_LOCAL_HISTORY " +
                        "standbyCount=${configs.size} " +
                        "validCount=${ranked.size} " +
                        "required=$MAX_STANDBY"
                )

                return@withContext emptyList()
            }

            val result = ranked.sortedByDescending {
                it.speedKbps
            }

            Log.d(
                TAG,
                "STANDBY_MEMBERS_LOCAL_AVERAGE=${result.size} " +
                    result.joinToString {
                        "${it.config.id}:${it.speedKbps}KB/s"
                    }
            )

            result
        }

    // --------------------------------------------------
    // دریافت پنج عضو واقعی Standby از دیتابیس
    // --------------------------------------------------

    suspend fun getStandbyLocalAverageMembers():
        List<ConfigRankedCandidate> =
        withContext(Dispatchers.IO) {

            val allStandby = dao.getStandbyConfigs()

            if (allStandby.size != MAX_STANDBY) {

                Log.d(
                    TAG,
                    "STANDBY_MEMBER_RANKING_SKIPPED " +
                        "reason=STANDBY_COUNT_NOT_FIVE " +
                        "count=${allStandby.size}"
                )

                return@withContext emptyList()
            }

            val eligibleMembers = dao.getStandbyLocalAverageMembers()

            if (eligibleMembers.size != MAX_STANDBY) {

                Log.d(
                    TAG,
                    "STANDBY_MEMBER_RANKING_SKIPPED " +
                        "reason=INCOMPLETE_LOCAL_SAMPLE_COUNT " +
                        "eligible=${eligibleMembers.size} " +
                        "required=$MAX_STANDBY"
                )

                return@withContext emptyList()
            }

            getStandbyLocalAverageRanking(eligibleMembers)
        }

    // --------------------------------------------------
    // پر کردن مخزن کانفیگ
    // --------------------------------------------------

    suspend fun fillConfigPool(): Result<Int> =
        fillMutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val currentConfigs = dao.getAllConfigs()
                    val currentCount = currentConfigs.size
                    val existingIds = currentConfigs.map { it.id }.toSet()
                    val roles = getBootstrapState()
                    val maintenanceState = dao.getMaintenanceState()
                        ?: MaintenanceStateEntity()

                    // Always ask the backend, including when the local pool is full.
                    // exclude_ids/cursor are forward-compatible API parameters; the
                    // backend must implement them to guarantee discovery beyond its top page.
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

                                parsed.add(
                                    ConfigEntity(
                                        id = id,
                                        config = shareLink,
                                        protocol = item.optString("protocol"),
                                        backendRank = item.optInt("rank", i),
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
                                val evictionCandidates = currentConfigs
                                    .filter { it.id !in protectedIds }
                                    .filter { config ->
                                        config.lastOverallTestStatus == "FAIL" ||
                                            (
                                                config.lastGeneralTestStatus == "FAIL" &&
                                                    config.consecutiveFailures >= 2 &&
                                                    config.lastOverallTestStatus !in setOf("PASS", "SLOW")
                                            )
                                    }
                                    .sortedWith(
                                        compareByDescending<ConfigEntity> { it.consecutiveFailures }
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

                            val nextCursor = when {
                                response.has("next_cursor") && !response.isNull("next_cursor") ->
                                    response.optString("next_cursor").takeIf { it.isNotBlank() }
                                response.has("nextCursor") && !response.isNull("nextCursor") ->
                                    response.optString("nextCursor").takeIf { it.isNotBlank() }
                                else -> maintenanceState.apiCursor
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

    // --------------------------------------------------
    // ذخیره تاریخچه سرعت Local
    // فقط PASS و SLOW با سرعت حداقل 40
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
        dao.deleteConfig(id = configId)
        return true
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

            dao.updateGeneralTestStatus(
                id = configId,
                status = status
            )

            if (result.isInconclusive) {

                dao.updateGeneralTestResult(
                    id = configId,
                    testedAt = testedAt,
                    passed = false,
                    inconclusive = true
                )

                Log.d(
                    TAG,
                    "INITIAL_TEST_INCONCLUSIVE " +
                        "id=$configId reason=${result.reason}"
                )

                logGeneralTestStatistics()

                return@withContext false
            }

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

            if (
                status == "FAIL" &&
                updatedConfig != null &&
                updatedConfig.consecutiveFailures >= MAX_GENERAL_FAILURES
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

                    dao.updateGeneralTestStatus(
                        id = configId,
                        status = "INCONCLUSIVE"
                    )

                    dao.updateGeneralTestResult(
                        id = configId,
                        testedAt = testedAt,
                        passed = false,
                        inconclusive = true
                    )

                    Log.d(
                        TAG,
                        "GENERAL_INCONCLUSIVE_RECORDED id=$configId " +
                            "failureCountUnchanged=true"
                    )

                } else {

                    // ثبت INCONCLUSIVE در Outcome
                    // بدون تغییر آخرین نتیجه معتبر Local
                    saveLocalTestOutcome(
                        configId = configId,
                        status = "INCONCLUSIVE",
                        testedAt = testedAt
                    )

                    Log.d(
                        TAG,
                        "LOCAL_INCONCLUSIVE_RECORDED " +
                            "id=$configId " +
                            "previousValidStatusPreserved=true"
                    )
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

                if (
                    status == "FAIL" &&
                    updatedConfig != null &&
                    updatedConfig.consecutiveFailures >=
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
