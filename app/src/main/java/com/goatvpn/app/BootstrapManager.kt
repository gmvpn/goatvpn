package com.goatvpn.app

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.goatvpn.app.data.ConfigDao
import com.goatvpn.app.data.ConfigEntity
import com.goatvpn.app.data.ConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Owns Bootstrap's two persistent roles.
 *
 * All public operations are called through TestCoordinator. This class never
 * starts a second testing loop or maintains a Standby list.
 */
class BootstrapManager(
    private val service: GoatVpnService,
    private val dao: ConfigDao,
    private val repository: ConfigRepository,
    private val testClient: XrayTestClient
) {
    data class GeneralScanResult(
        val configId: String? = null,
        val healthyCandidate: Boolean = false,
        val networkUnavailable: Boolean = false
    )

    private enum class SwitchOutcome { FAILED, VERIFIED, UNVERIFIED }

    private data class CandidateResult(
        val config: ConfigEntity,
        val result: XrayTestResult
    )

    private data class RankedMeasurement(
        val config: ConfigEntity,
        val result: XrayTestResult
    ) {
        val healthy: Boolean
            get() = (result.isPassed || result.isSlow) &&
                result.downloadSpeedKbps?.let {
                    it.isFinite() && it >= MINIMUM_SPEED_KBPS
                } == true

        val speed: Double
            get() = result.downloadSpeedKbps ?: 0.0

        val statusRank: Int
            get() = when {
                result.isPassed -> 0
                result.isSlow -> 1
                else -> 2
            }
    }

    /**
     * Removes dangling/duplicate role references but never deletes test history.
     * The persisted Active is only a candidate until the first Health check.
     */
    suspend fun initializeRoles() {
        val state = repository.getBootstrapState()
        val activeExists = state.activeConfigId?.let {
            dao.getConfigById(it) != null
        } ?: true
        val reserveExists = state.reserveConfigId?.let {
            dao.getConfigById(it) != null
        } ?: true

        val activeId = state.activeConfigId.takeIf { activeExists }
            ?.takeIf { it == service.activeConfigId || service.activeConfigId == null }
        val reserveId = state.reserveConfigId
            .takeIf { reserveExists }
            ?.takeUnless { it == activeId || it == service.activeConfigId }

        if (
            activeId != state.activeConfigId ||
            reserveId != state.reserveConfigId
        ) {
            repository.setBootstrapRoles(
                activeConfigId = activeId,
                reserveConfigId = reserveId
            )
            Log.w(
                TAG,
                "BOOTSTRAP_ROLES_SANITIZED active=$activeId reserve=$reserveId"
            )
        }

        // If the saved Active could not be started, keep a valid Reserve for recovery.
        if (service.activeConfigId == null && state.activeConfigId != null) {
            repository.setBootstrapRoles(
                activeConfigId = null,
                reserveConfigId = reserveId
            )
        }
    }

    /**
     * Initial connection: the first healthy candidate becomes Active immediately.
     * Reserve discovery is a separate lower-priority operation after this returns.
     */
    suspend fun bootstrapInitialConnection(): Boolean {
        if (!service.activeConfigId.isNullOrBlank()) return true

        DiagnosticLogger.record(
            category = "BOOTSTRAP", event = "INITIAL_BOOTSTRAP_STARTED",
            module = "BootstrapManager", fields = mapOf(
                "poolCount" to dao.getConfigCount(),
                "savedActiveId" to repository.getBootstrapState().activeConfigId,
                "savedReserveId" to repository.getBootstrapState().reserveConfigId
            )
        )
        Log.i(TAG, "INITIAL_BOOTSTRAP_STARTED")

        // A persisted Reserve is the first recovery candidate when no Active
        // could be restored. An inconclusive direct path must not discard it.
        val excludedIds = mutableSetOf<String>()
        val savedReserveId = repository.getBootstrapState().reserveConfigId
        var preservedReserve: ConfigEntity? = null
        var consecutiveNetworkUnknownCandidates = 0

        if (!savedReserveId.isNullOrBlank()) {
            val savedReserve = dao.getConfigById(savedReserveId)

            if (savedReserve == null) {
                repository.setBootstrapRoles(
                    activeConfigId = null,
                    reserveConfigId = null
                )
                excludedIds.add(savedReserveId)
                Log.w(TAG, "INITIAL_RESERVE_MISSING id=${savedReserveId}; roleCleared=true")
            } else {
                Log.i(TAG, "INITIAL_RESERVE_RECOVERY_START id=${savedReserveId}")

                val reserveResult = testConfigWithBoundedRetry(
                    savedReserve,
                    testType = TEST_TYPE_RESERVE_RECOVERY,
                    fixedThreshold = null
                )

                if (reserveResult.isCancelled) {
                    throw CancellationException(reserveResult.reason)
                }

                if (isNetworkUnavailable(reserveResult)) {
                    // Preserve the previously validated Reserve and give a
                    // different General candidate a chance to pass via VPN.
                    preservedReserve = savedReserve
                    excludedIds.add(savedReserveId)
                    consecutiveNetworkUnknownCandidates++
                    Log.w(
                        TAG,
                        "INITIAL_RESERVE_NETWORK_UNKNOWN_CONTINUE " +
                            "id=${savedReserveId} attempts=$consecutiveNetworkUnknownCandidates " +
                            "limit=$MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS " +
                            "reservePreserved=true reason=${reserveResult.reason}"
                    )
                } else {
                    persistLocalOutcome(savedReserveId, reserveResult)

                    if (isHealthy(reserveResult)) {
                        val promoted = switchAndVerify(
                            candidate = dao.getConfigById(savedReserveId) ?: savedReserve,
                            reserveAfterSwitch = null,
                            fallbackActive = null
                        )

                        if (promoted != SwitchOutcome.FAILED) {
                            repository.setBootstrapRoles(
                                activeConfigId = savedReserveId,
                                reserveConfigId = null
                            )
                            Log.i(TAG, "INITIAL_SAVED_RESERVE_PROMOTED active=${savedReserveId}")
                            return true
                        }

                        // The Reserve failed core startup or post-switch verification.
                        // Do not select it again in the General fallback pass.
                        excludedIds.add(savedReserveId)
                        if (repository.getBootstrapState().reserveConfigId == savedReserveId) {
                            repository.setBootstrapRoles(
                                activeConfigId = null,
                                reserveConfigId = null
                            )
                        }
                        Log.w(TAG, "INITIAL_RESERVE_REJECTED id=${savedReserveId}; tryingGeneralPool=true")
                    } else {
                        repository.setBootstrapRoles(
                            activeConfigId = null,
                            reserveConfigId = null
                        )
                        excludedIds.add(savedReserveId)
                        Log.w(
                            TAG,
                            "INITIAL_RESERVE_UNHEALTHY id=${savedReserveId} " +
                                "status=${reserveResult.status}; tryingGeneralPool=true"
                        )
                    }
                }
            }
        }

        val poolSnapshot = dao.getAllConfigs()
        val hasLocalOutcomeHistory = poolSnapshot.any { config ->
            dao.getLastTwoLocalTestOutcomes(config.id).isNotEmpty()
        }
        val hasPriorLocalTesting = hasLocalOutcomeHistory || poolSnapshot.any {
            it.lastTestedAt != null ||
                it.lastGeneralTestAt != null ||
                it.lastGeneralValidAt != null
        }
        if (
            !hasPriorLocalTesting &&
            poolSnapshot.any { it.backendTestStatus.isNullOrBlank() }
        ) {
            repository.refreshBackendRankingMetadata()
        }
        val candidates = if (hasPriorLocalTesting) {
            rankedCandidates(excludedIds = excludedIds, includeFailed = true)
        } else {
            rankedInitialBackendCandidates(excludedIds)
        }
        Log.i(
            TAG,
            "INITIAL_CANDIDATE_RANKING_SOURCE source=${if (hasPriorLocalTesting) "LOCAL" else "BACKEND"} " +
                "count=${candidates.size}"
        )

        for ((index, candidate) in candidates.withIndex()) {
            if (service.activeConfigId == candidate.id) {
                Log.w(TAG, "INITIAL_BOOTSTRAP_SKIP_ALREADY_ACTIVE id=${candidate.id}")
                continue
            }

            Log.i(
                TAG,
                "INITIAL_BOOTSTRAP_CANDIDATE_START " +
                    "position=${index + 1} id=${candidate.id} " +
                    "networkUnknownAttempts=$consecutiveNetworkUnknownCandidates"
            )

            val test = testConfigWithBoundedRetry(
                candidate,
                testType = TEST_TYPE_BOOTSTRAP,
                fixedThreshold = null
            )
            DiagnosticLogger.record(
                category = "BOOTSTRAP", event = "BOOTSTRAP_CANDIDATE_RESULT",
                level = if (test.isFailed || test.isInconclusive) "WARN" else "INFO",
                module = "BootstrapManager", message = test.reason.orEmpty(),
                fields = mapOf(
                    "candidateId" to candidate.id,
                    "position" to index + 1,
                    "status" to test.status,
                    "speedKbps" to test.downloadSpeedKbps,
                    "directHealthy" to test.directHealthy,
                    "healthy" to isHealthy(test),
                    "cancelled" to test.isCancelled
                )
            )

            if (test.isCancelled) throw CancellationException(test.reason)
            if (isNetworkUnavailable(test)) {
                consecutiveNetworkUnknownCandidates++
                Log.w(
                    TAG,
                    "INITIAL_BOOTSTRAP_CANDIDATE_NETWORK_UNKNOWN " +
                        "id=${candidate.id} attempts=$consecutiveNetworkUnknownCandidates " +
                        "limit=$MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS " +
                        "configFailureCountUnchanged=true reason=${test.reason}"
                )
                if (
                    consecutiveNetworkUnknownCandidates >=
                    MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS
                ) {
                    Log.w(TAG, "INITIAL_BOOTSTRAP_PAUSED networkUnknownLimitReached=true")
                    return false
                }
                continue
            }

            // A conclusive candidate result resets the consecutive uncertainty
            // streak; INCONCLUSIVE network outcomes are never persisted as FAIL.
            consecutiveNetworkUnknownCandidates = 0
            persistLocalOutcome(candidate.id, test)
            if (!isHealthy(test)) {
                Log.w(
                    TAG,
                    "INITIAL_BOOTSTRAP_CANDIDATE_REJECTED " +
                        "id=${candidate.id} status=${test.status}"
                )
                continue
            }

            val switched = switchAndVerify(
                candidate = dao.getConfigById(candidate.id) ?: candidate,
                reserveAfterSwitch = preservedReserve,
                fallbackActive = null
            )

            if (switched != SwitchOutcome.FAILED) {
                Log.i(TAG, "INITIAL_ACTIVE_SELECTED id=${candidate.id}")
                DiagnosticLogger.record(
                    category = "BOOTSTRAP", event = "INITIAL_ACTIVE_SELECTED",
                    module = "BootstrapManager",
                    fields = mapOf("activeId" to candidate.id, "reserveId" to preservedReserve?.id)
                )
                repository.setBootstrapRoles(candidate.id, preservedReserve?.id)
                return true
            }
        }

        Log.e(
            TAG,
            "INITIAL_BOOTSTRAP_EXHAUSTED noHealthyCandidate=true " +
                "networkUnknownAttempts=$consecutiveNetworkUnknownCandidates"
        )
        return false
    }

    suspend fun checkActiveHealth(reason: String): XrayTestResult? {
        val activeId = service.activeConfigId
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_HEALTH_STARTED",
            module = "BootstrapManager",
            fields = mapOf("activeId" to activeId, "reason" to reason)
        )
        if (activeId.isNullOrBlank()) {
            bootstrapInitialConnection()
            return null
        }

        val active = dao.getConfigById(activeId)
        if (active == null) {
            repository.setBootstrapRoles(null, repository.getBootstrapState().reserveConfigId)
            recoverActive(activeId, "ACTIVE_CONFIG_MISSING")
            return null
        }

        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            Log.w(TAG, "ACTIVE_HEALTH_INCONCLUSIVE serviceNotReady=true")
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Test service is not ready"
            )
        }

        val activeComparisonThreshold = slowThreshold(active)
        val result = testClient.testActiveHealthDetailedAwait(
            timeoutMs = ACTIVE_HEALTH_TIMEOUT_MS,
            slowThresholdKbps = activeComparisonThreshold
        )

        if (service.activeConfigId != activeId) {
            Log.w(TAG, "ACTIVE_HEALTH_RESULT_IGNORED activeChanged=true tested=$activeId current=${service.activeConfigId}")
            return result
        }

        Log.i(
            TAG,
            "ACTIVE_HEALTH_RESULT id=$activeId reason=$reason status=${result.status} directHealthy=${result.directHealthy} vpnSpeed=${result.downloadSpeedKbps}"
        )
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_HEALTH_RESULT",
            level = if (result.isFailed) "ERROR" else if (result.isInconclusive || result.isSlow) "WARN" else "INFO",
            module = "BootstrapManager", message = result.reason.orEmpty(),
            fields = mapOf(
                "activeId" to activeId,
                "trigger" to reason,
                "status" to result.status,
                "directHealthy" to result.directHealthy,
                "directSpeedKbps" to result.directSpeedKbps,
                "proxySpeedKbps" to result.downloadSpeedKbps,
                "thresholdKbps" to result.slowThresholdKbps
            )
        )

        when {
            isHealthy(result) -> {
                persistLocalOutcome(activeId, result)

                // The test service validates the share link independently of
                // the main VPN Core. A passing probe alone does not prove that
                // the user's TUN/Core is still running.
                if (service.isMainCoreRunning() == false) {
                    val latestActive = dao.getConfigById(activeId) ?: active
                    val restarted = service.switchActiveConfig(
                        newConfig = latestActive,
                        allowBootstrapSwitch = true
                    )
                    if (!restarted) {
                        Log.e(TAG, "ACTIVE_CORE_RESTART_FAILED id=$activeId; startingRecovery=true")
                        recoverActive(activeId, "ACTIVE_CORE_STOPPED_RESTART_FAILED")
                        return result
                    }
                    Log.i(TAG, "ACTIVE_CORE_RESTARTED_AFTER_HEALTH_PROBE id=$activeId")
                }

                if (result.isSlow) {
                    Log.w(TAG, "ACTIVE_HEALTH_SLOW comparingReserveImmediately=true id=$activeId speed=${result.downloadSpeedKbps}")
                }
                // Reuse this Active sample in Reserve comparison to avoid a duplicate test.
                validateReserve(
                    activeHealthResult = result,
                    comparisonThresholdKbps = activeComparisonThreshold
                )
            }

            (result.isPassed || result.isSlow) && !isHealthy(result) -> {
                persistLocalOutcome(activeId, result)
                Log.e(
                    TAG,
                    "ACTIVE_HEALTH_BELOW_MINIMUM_SPEED id=$activeId speed=${result.downloadSpeedKbps} minimum=$MINIMUM_SPEED_KBPS"
                )
                recoverActive(activeId, "ACTIVE_HEALTH_BELOW_MINIMUM_SPEED")
            }

            (result.isFailed || result.isInconclusive) &&
                result.directHealthy == true -> {
                persistLocalOutcome(activeId, result)
                recoverActive(activeId, "ACTIVE_HEALTH_${result.status}")
            }

            result.isInconclusive -> {
                Log.w(
                    TAG,
                    "ACTIVE_HEALTH_NETWORK_UNKNOWN keepActive=true id=$activeId"
                )
            }
        }

        return result
    }

    /**
     * Emergency path: validate Reserve first, then search the General Pool.
     * A failed previous Active is never promoted to Reserve.
     */
    suspend fun recoverActive(
        failedActiveId: String?,
        reason: String
    ): Boolean {
        Log.e(
            TAG,
            "ACTIVE_RECOVERY_STARTED failedActive=$failedActiveId reason=$reason"
        )
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_RECOVERY_STARTED",
            level = "WARN", module = "BootstrapManager",
            fields = mapOf("failedActiveId" to failedActiveId, "reason" to reason)
        )

        val currentState = repository.getBootstrapState()
        val fallbackActive = (failedActiveId ?: service.activeConfigId)
            ?.let { dao.getConfigById(it) }
        val reserve = currentState.reserveConfigId?.let { dao.getConfigById(it) }
        val excludedReserveIds = mutableSetOf<String>()
        var preservedReserve: ConfigEntity? = null

        if (reserve != null) {
            val reserveResult = testConfigWithBoundedRetry(
                reserve,
                testType = TEST_TYPE_RESERVE_RECOVERY,
                fixedThreshold = null
            )

            if (reserveResult.isCancelled) throw CancellationException(reserveResult.reason)

            if (isNetworkUnavailable(reserveResult)) {
                // Keep the existing Reserve role and test different General
                // candidates; a direct-path uncertainty is not a Reserve failure.
                preservedReserve = reserve
                excludedReserveIds.add(reserve.id)
                Log.w(
                    TAG,
                    "ACTIVE_RECOVERY_RESERVE_NETWORK_UNKNOWN_CONTINUE " +
                        "reserve=${reserve.id} reservePreserved=true reason=${reserveResult.reason}"
                )
            } else {
                persistLocalOutcome(reserve.id, reserveResult)

                if (isHealthy(reserveResult)) {
                    val switched = switchAndVerify(
                        candidate = dao.getConfigById(reserve.id) ?: reserve,
                        reserveAfterSwitch = fallbackActive,
                        fallbackActive = fallbackActive
                    )
                    if (switched != SwitchOutcome.FAILED) {
                        val retainedReserveId = if (switched == SwitchOutcome.UNVERIFIED) {
                            fallbackActive?.id
                        } else {
                            null
                        }
                        repository.setBootstrapRoles(reserve.id, retainedReserveId)
                        Log.i(
                            TAG,
                            "RESERVE_PROMOTED_TO_ACTIVE id=${reserve.id} " +
                                "verification=$switched reserve=$retainedReserveId"
                        )
                        if (switched == SwitchOutcome.VERIFIED) {
                            discoverReserve(excludedIds = setOfNotNull(failedActiveId))
                        }
                        return true
                    }

                    excludedReserveIds.add(reserve.id)
                } else {
                    repository.setBootstrapRoles(
                        activeConfigId = service.activeConfigId,
                        reserveConfigId = null
                    )
                    excludedReserveIds.add(reserve.id)
                    Log.w(TAG, "RESERVE_REJECTED id=${reserve.id} status=${reserveResult.status}")
                }
            }
        } else if (currentState.reserveConfigId != null) {
            repository.setBootstrapRoles(
                activeConfigId = service.activeConfigId,
                reserveConfigId = null
            )
        }

        // Keep the previous Active/Core serving traffic while searching. A failed
        // health probe is not permission to clear the user's current tunnel.
        if (!service.activeConfigId.isNullOrBlank()) {
            repository.setBootstrapRoles(
                activeConfigId = service.activeConfigId,
                reserveConfigId = preservedReserve?.id
            )
        }

        val exclusions = buildSet {
            if (!failedActiveId.isNullOrBlank()) add(failedActiveId)
            addAll(excludedReserveIds)
        }
        var consecutiveNetworkUnknownCandidates =
            if (preservedReserve != null) 1 else 0

        for ((index, candidate) in rankedCandidates(exclusions, includeFailed = true).withIndex()) {
            val result = testConfigWithBoundedRetry(
                candidate,
                testType = TEST_TYPE_BOOTSTRAP,
                fixedThreshold = null
            )

            if (result.isCancelled) throw CancellationException(result.reason)
            if (isNetworkUnavailable(result)) {
                consecutiveNetworkUnknownCandidates++
                Log.w(
                    TAG,
                    "ACTIVE_RECOVERY_CANDIDATE_NETWORK_UNKNOWN " +
                        "position=${index + 1} id=${candidate.id} " +
                        "attempts=$consecutiveNetworkUnknownCandidates " +
                        "limit=$MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS " +
                        "configFailureCountUnchanged=true reason=${result.reason}"
                )
                if (
                    consecutiveNetworkUnknownCandidates >=
                    MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS
                ) {
                    Log.w(TAG, "ACTIVE_RECOVERY_PAUSED networkUnknownLimitReached=true")
                    return false
                }
                continue
            }

            consecutiveNetworkUnknownCandidates = 0
            persistLocalOutcome(candidate.id, result)
            if (!isHealthy(result)) continue

            val switched = switchAndVerify(
                candidate = dao.getConfigById(candidate.id) ?: candidate,
                reserveAfterSwitch = preservedReserve,
                fallbackActive = fallbackActive
            )

            if (switched != SwitchOutcome.FAILED) {
                repository.setBootstrapRoles(candidate.id, preservedReserve?.id)
                Log.i(TAG, "ACTIVE_RECOVERY_SUCCESS active=${candidate.id}")
                discoverReserve(excludedIds = exclusions + candidate.id)
                return true
            }
        }

        Log.e(
            TAG,
            "ACTIVE_RECOVERY_EXHAUSTED failedActive=$failedActiveId " +
                "networkUnknownAttempts=$consecutiveNetworkUnknownCandidates"
        )
        return false
    }

    suspend fun discoverReserve(
        excludedIds: Set<String> = emptySet()
    ): Boolean {
        val activeId = service.activeConfigId
        DiagnosticLogger.record(
            category = "RESERVE", event = "RESERVE_DISCOVERY_STARTED",
            module = "BootstrapManager",
            fields = mapOf("activeId" to activeId, "excludedCount" to excludedIds.size)
        )
        if (activeId.isNullOrBlank()) return false

        val state = repository.getBootstrapState()
        val existingReserve = state.reserveConfigId
        val exclusions = buildSet {
            add(activeId)
            if (!existingReserve.isNullOrBlank()) add(existingReserve)
            addAll(excludedIds)
        }

        for (candidate in rankedCandidates(exclusions, includeFailed = true)) {
            val comparisonNetworkBefore = directNetworkFingerprint()
            val candidateResult = testConfigWithBoundedRetry(
                candidate,
                testType = TEST_TYPE_RESERVE_DISCOVERY,
                fixedThreshold = COMPARISON_THRESHOLD_KBPS
            )

            if (candidateResult.isCancelled) throw CancellationException(candidateResult.reason)
            if (isNetworkUnavailable(candidateResult)) {
                Log.w(TAG, "RESERVE_DISCOVERY_PAUSED networkUnavailable=true candidate=${candidate.id}")
                return false
            }

            persistLocalOutcome(candidate.id, candidateResult)
            DiagnosticLogger.record(
                category = "RESERVE", event = "RESERVE_CANDIDATE_RESULT",
                level = if (isHealthy(candidateResult)) "INFO" else "WARN",
                module = "BootstrapManager", message = candidateResult.reason.orEmpty(),
                fields = mapOf(
                    "candidateId" to candidate.id,
                    "status" to candidateResult.status,
                    "speedKbps" to candidateResult.downloadSpeedKbps,
                    "healthy" to isHealthy(candidateResult),
                    "directHealthy" to candidateResult.directHealthy
                )
            )
            if (!isHealthy(candidateResult)) continue

            val networkAfterCandidate = directNetworkFingerprint()
            if (
                comparisonNetworkBefore == null ||
                networkAfterCandidate == null ||
                comparisonNetworkBefore != networkAfterCandidate
            ) {
                repository.setBootstrapRoles(activeId, candidate.id)
                Log.w(
                    TAG,
                    "RESERVE_COMPARISON_INVALID afterCandidateNetworkChangedOrUnknown=true " +
                        "before=$comparisonNetworkBefore after=$networkAfterCandidate; reserveOnly=true"
                )
                return true
            }

            val currentActive = dao.getConfigById(activeId) ?: return false
            val activeResult = testConfigWithBoundedRetry(
                currentActive,
                testType = TEST_TYPE_ACTIVE_COMPARISON,
                fixedThreshold = COMPARISON_THRESHOLD_KBPS
            )

            if (activeResult.isCancelled) throw CancellationException(activeResult.reason)
            if (isNetworkUnavailable(activeResult)) {
                // The candidate is valid, but the comparison cannot be trusted.
                repository.setBootstrapRoles(activeId, candidate.id)
                Log.w(TAG, "RESERVE_ASSIGNED_WITHOUT_PROMOTION comparisonNetworkUnknown=true id=${candidate.id}")
                return true
            }

            persistLocalOutcome(activeId, activeResult)
            if (!isHealthy(activeResult)) {
                recoverActive(activeId, "ACTIVE_FAILED_DURING_RESERVE_DISCOVERY")
                return false
            }

            val comparisonNetworkAfter = directNetworkFingerprint()
            if (
                comparisonNetworkBefore == null ||
                comparisonNetworkAfter == null ||
                comparisonNetworkBefore != comparisonNetworkAfter
            ) {
                repository.setBootstrapRoles(activeId, candidate.id)
                Log.w(
                    TAG,
                    "RESERVE_COMPARISON_INVALID networkChangedOrUnknown=true " +
                        "before=$comparisonNetworkBefore after=$comparisonNetworkAfter; reserveOnly=true"
                )
                return true
            }

            if (isMeaningfullyFaster(candidateResult, activeResult)) {
                val switched = switchAndVerify(
                    candidate = dao.getConfigById(candidate.id) ?: candidate,
                    reserveAfterSwitch = currentActive,
                    fallbackActive = currentActive
                )

                if (switched != SwitchOutcome.FAILED) {
                    repository.setBootstrapRoles(candidate.id, currentActive.id)
                    Log.i(TAG, "BETTER_CANDIDATE_PROMOTED active=${candidate.id} reserve=${currentActive.id}")
                    return true
                }
            }

            repository.setBootstrapRoles(activeId, candidate.id)
            Log.i(TAG, "RESERVE_DISCOVERED active=$activeId reserve=${candidate.id}")
            return true
        }

        Log.w(TAG, "RESERVE_DISCOVERY_EXHAUSTED active=$activeId")
        return false
    }

    /**
     * Periodically retests Reserve. A confirmed Reserve failure clears that
     * role and immediately starts discovery; network uncertainty preserves it.
     */
    suspend fun validateReserve(
        activeHealthResult: XrayTestResult? = null,
        comparisonThresholdKbps: Double = COMPARISON_THRESHOLD_KBPS
    ): Boolean {
        val state = repository.getBootstrapState()
        DiagnosticLogger.record(
            category = "RESERVE", event = "RESERVE_VALIDATION_STARTED",
            module = "BootstrapManager",
            fields = mapOf(
                "activeId" to service.activeConfigId,
                "reserveId" to state.reserveConfigId,
                "activeHealthReused" to (activeHealthResult != null),
                "comparisonThresholdKbps" to comparisonThresholdKbps
            )
        )
        val activeIdAtStart = service.activeConfigId ?: return false
        var activeId = activeIdAtStart
        var reserveId = state.reserveConfigId
        if (reserveId.isNullOrBlank()) {
            val discovered = discoverReserve()
            activeId = service.activeConfigId ?: return discovered
            reserveId = repository.getBootstrapState().reserveConfigId
            if (reserveId.isNullOrBlank()) {
                compareBestGeneralAgainstActive(
                    activeId = activeId,
                    activeHealthResult = activeHealthResult.takeIf { activeIdAtStart == activeId },
                    reason = "NO_RESERVE_AVAILABLE"
                )
                return discovered
            }
        }

        var reserve = dao.getConfigById(reserveId)
        if (reserve == null) {
            repository.setBootstrapRoles(activeId, null)
            val discovered = discoverReserve(excludedIds = setOf(reserveId))
            activeId = service.activeConfigId ?: return discovered
            val refreshedReserveId = repository.getBootstrapState().reserveConfigId
            reserve = refreshedReserveId?.let { dao.getConfigById(it) }
            if (reserve == null) {
                compareBestGeneralAgainstActive(
                    activeId = activeId,
                    activeHealthResult = activeHealthResult.takeIf { activeIdAtStart == activeId },
                    reason = "RESERVE_RECORD_MISSING"
                )
                return discovered
            }
        }

        // A discovery pass may have promoted the former Reserve to Active.
        // Never reuse the pre-discovery Active Health sample for a different ID.
        val reusableActiveHealthResult = activeHealthResult.takeIf { activeId == activeIdAtStart }

        // One equal-profile Reserve test is sufficient for both health and ranking.
        // The former adaptive health test followed by another comparison test
        // duplicated the same Reserve traffic in one maintenance cycle.
        val comparisonNetworkBefore = directNetworkFingerprint()
        if (comparisonNetworkBefore == null) {
            Log.w(TAG, "RESERVE_VALIDATION_DEFERRED directNetworkUnknown=true id=$reserveId")
            return false
        }

        val reserveResult = testConfigWithBoundedRetry(
            reserve,
            testType = TEST_TYPE_RESERVE_COMPARISON,
            fixedThreshold = comparisonThresholdKbps
        )

        if (reserveResult.isCancelled) throw CancellationException(reserveResult.reason)
        DiagnosticLogger.record(
            category = "RESERVE", event = "RESERVE_HEALTH_RESULT",
            level = if (isHealthy(reserveResult)) "INFO" else "WARN",
            module = "BootstrapManager", message = reserveResult.reason.orEmpty(),
            fields = mapOf(
                "reserveId" to reserveId,
                "status" to reserveResult.status,
                "speedKbps" to reserveResult.downloadSpeedKbps,
                "directHealthy" to reserveResult.directHealthy,
                "healthy" to isHealthy(reserveResult),
                "thresholdKbps" to comparisonThresholdKbps
            )
        )
        if (isNetworkUnavailable(reserveResult)) {
            Log.w(TAG, "RESERVE_HEALTH_NETWORK_UNKNOWN keepReserve=true id=$reserveId")
            return false
        }

        persistLocalOutcome(reserveId, reserveResult)
        if (!isHealthy(reserveResult)) {
            repository.setBootstrapRoles(activeId, null)
            Log.w(TAG, "RESERVE_CONFIRMED_UNHEALTHY id=$reserveId status=${reserveResult.status}")
            val discovered = discoverReserve(excludedIds = setOf(reserveId))
            if (!service.activeConfigId.isNullOrBlank()) {
                optimizeBestGeneralCandidate()
            }
            return discovered
        }

        val networkAfterReserve = directNetworkFingerprint()
        if (networkAfterReserve == null || networkAfterReserve != comparisonNetworkBefore) {
            Log.w(TAG, "RESERVE_COMPARISON_INVALID networkChangedOrUnknown=true id=$reserveId")
            return true
        }

        val currentActive = dao.getConfigById(activeId) ?: return false
        val activeResult = reusableActiveHealthResult ?: testConfigWithBoundedRetry(
            currentActive,
            testType = TEST_TYPE_ACTIVE_COMPARISON,
            fixedThreshold = COMPARISON_THRESHOLD_KBPS
        )

        if (activeResult.isCancelled) throw CancellationException(activeResult.reason)
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_COMPARISON_RESULT",
            level = if (isHealthy(activeResult)) "INFO" else "WARN",
            module = "BootstrapManager", message = activeResult.reason.orEmpty(),
            fields = mapOf(
                "activeId" to activeId,
                "status" to activeResult.status,
                "speedKbps" to activeResult.downloadSpeedKbps,
                "directHealthy" to activeResult.directHealthy,
                "healthReused" to (reusableActiveHealthResult != null)
            )
        )
        if (isNetworkUnavailable(activeResult)) return true

        if (reusableActiveHealthResult == null) {
            persistLocalOutcome(activeId, activeResult)
        }
        if (!isHealthy(activeResult)) {
            recoverActive(activeId, "ACTIVE_FAILED_DURING_RESERVE_CHECK")
            return false
        }

        val comparisonNetworkAfter = directNetworkFingerprint()
        if (comparisonNetworkAfter == null || comparisonNetworkAfter != comparisonNetworkBefore) {
            Log.w(TAG, "RESERVE_COMPARISON_INVALID networkChangedOrUnknown=true afterActive=true")
            return true
        }

        if (isMeaningfullyFaster(reserveResult, activeResult)) {
            val outcome = switchAndVerify(
                candidate = dao.getConfigById(reserveId) ?: reserve,
                reserveAfterSwitch = currentActive,
                fallbackActive = currentActive
            )
            if (outcome != SwitchOutcome.FAILED) {
                repository.setBootstrapRoles(reserveId, activeId)
                Log.i(TAG, "RESERVE_PROMOTED_FOR_PERFORMANCE active=$reserveId reserve=$activeId verification=$outcome")
                DiagnosticLogger.record(
                    category = "RESERVE", event = "RESERVE_PROMOTED_FOR_PERFORMANCE",
                    module = "BootstrapManager",
                    fields = mapOf(
                        "newActiveId" to reserveId,
                        "newReserveId" to activeId,
                        "verification" to outcome.name
                    )
                )
            }
        }

        // Compare both measured roles with the strongest recent General result.
        // A promising General candidate is re-tested in one indivisible 3-way cycle.
        val currentRoles = repository.getBootstrapState()
        val bestGeneral = findBestRecentlyTestedGeneral(
            excludedIds = setOfNotNull(currentRoles.activeConfigId, currentRoles.reserveConfigId)
        )
        if (
            bestGeneral != null &&
            (isGeneralBetterThanResult(bestGeneral, activeResult) ||
                isGeneralBetterThanResult(bestGeneral, reserveResult))
        ) {
            Log.i(
                TAG,
                "GENERAL_OUTRANKS_BOOTSTRAP_ROLE candidate=${bestGeneral.id} " +
                    "speed=${bestGeneral.lastGeneralDownloadSpeedKbps} " +
                    "testedAt=${bestGeneral.lastGeneralValidAt}; startingThreeWayComparison=true"
            )
            optimizeThreeWay(bestGeneral.id)
        }

        return true
    }

    private suspend fun compareBestGeneralAgainstActive(
        activeId: String,
        activeHealthResult: XrayTestResult?,
        reason: String
    ): Boolean {
        val activeConfig = dao.getConfigById(activeId) ?: return false
        val activeResult = activeHealthResult ?: testConfigWithBoundedRetry(
            activeConfig,
            testType = TEST_TYPE_ACTIVE_COMPARISON,
            fixedThreshold = COMPARISON_THRESHOLD_KBPS
        )
        if (activeResult.isCancelled) throw CancellationException(activeResult.reason)
        if (isNetworkUnavailable(activeResult)) {
            Log.w(TAG, "GENERAL_TWO_WAY_COMPARISON_DEFERRED networkUnavailable=true reason=$reason")
            return false
        }
        if (activeHealthResult == null) persistLocalOutcome(activeId, activeResult)
        if (!isHealthy(activeResult)) {
            recoverActive(activeId, "ACTIVE_FAILED_DURING_GENERAL_TWO_WAY_COMPARISON")
            return false
        }

        val state = repository.getBootstrapState()
        val bestGeneral = findBestRecentlyTestedGeneral(
            excludedIds = setOfNotNull(service.activeConfigId, state.reserveConfigId)
        ) ?: return false
        if (!isGeneralBetterThanResult(bestGeneral, activeResult)) {
            Log.d(TAG, "GENERAL_TWO_WAY_COMPARISON_NOT_NEEDED candidate=${bestGeneral.id} " +
                "generalSpeed=${bestGeneral.lastGeneralDownloadSpeedKbps} activeSpeed=${activeResult.downloadSpeedKbps} margin=10%")
            return false
        }
        Log.i(TAG, "GENERAL_TWO_WAY_COMPARISON_ELIGIBLE candidate=${bestGeneral.id} active=$activeId " +
            "generalSpeed=${bestGeneral.lastGeneralDownloadSpeedKbps} activeSpeed=${activeResult.downloadSpeedKbps}")
        return optimizeThreeWay(bestGeneral.id)
    }

    /**
     * Tests one due General config. The caller can enqueue a three-way comparison
     * as a separate, higher-priority operation when a healthy candidate is found.
     */
    suspend fun testNextGeneralCandidate(): GeneralScanResult {
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_CANDIDATE_SCAN_STARTED",
            module = "BootstrapManager",
            fields = mapOf("retestIntervalMs" to GENERAL_RETEST_INTERVAL_MS)
        )
        val cutoff = System.currentTimeMillis() - GENERAL_RETEST_INTERVAL_MS

        // General is the complete config inventory, including the current
        // Active and Reserve roles. Their dedicated three-minute checks remain
        // separate; this hourly scan must not exclude either role.
        val candidate = dao.getGeneralTestCandidates(cutoff)
            .firstOrNull {
                repository.isSupportedConfig(it.config)
            }

        if (candidate == null) {
            return GeneralScanResult()
        }

        val result = testConfigWithBoundedRetry(
            candidate,
            testType = TEST_TYPE_GENERAL,
            fixedThreshold = null
        )

        if (result.isCancelled) throw CancellationException(result.reason)

        if (isNetworkUnavailable(result)) {
            Log.w(TAG, "GENERAL_SCAN_PAUSED networkUnavailable=true id=${candidate.id}")
            return GeneralScanResult(
                configId = candidate.id,
                networkUnavailable = true
            )
        }

        repository.recordTestResult(
            configId = candidate.id,
            result = result,
            isGeneralTest = true
        )

        val healthy = isHealthy(result)
        Log.i(TAG, "GENERAL_SCAN_RESULT id=${candidate.id} status=${result.status} healthy=$healthy")
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_SCAN_RESULT",
            level = if (healthy) "INFO" else "WARN",
            module = "BootstrapManager", message = result.reason.orEmpty(),
            fields = mapOf(
                "configId" to candidate.id,
                "status" to result.status,
                "speedKbps" to result.downloadSpeedKbps,
                "directHealthy" to result.directHealthy,
                "healthy" to healthy
            )
        )
        return GeneralScanResult(candidate.id, healthy)
    }

    /**
     * One indivisible comparison task: Active, Reserve, General candidate.
     * All use the same threshold and the same test path. A network change
     * invalidates the entire comparison and leaves roles untouched.
     */
    suspend fun optimizeThreeWay(generalCandidateId: String): Boolean {
        val activeId = service.activeConfigId ?: return false
        val activeConfig = dao.getConfigById(activeId) ?: return false
        val state = repository.getBootstrapState()
        val reserveConfig = state.reserveConfigId
            ?.takeIf { it != activeId && it != generalCandidateId }
            ?.let { dao.getConfigById(it) }
        val generalConfig = dao.getConfigById(generalCandidateId) ?: return false
        if (
            generalConfig.id == activeId ||
            !repository.isSupportedConfig(generalConfig.config)
        ) return false

        val configs = buildList {
            add("ACTIVE" to activeConfig)
            reserveConfig?.let { add("RESERVE" to it) }
            add("GENERAL" to generalConfig)
        }
        DiagnosticLogger.record(
            category = "OPTIMIZATION", event = "GENERAL_COMPARISON_STARTED",
            module = "BootstrapManager",
            fields = mapOf(
                "activeId" to activeId, "reserveId" to reserveConfig?.id,
                "generalCandidateId" to generalConfig.id, "candidateCount" to configs.size,
                "minimumImprovementPercent" to 10
            )
        )

        val networkBefore = directNetworkFingerprint()
        if (networkBefore == null) {
            Log.w(TAG, "GENERAL_COMPARISON_SKIPPED directNetworkUnknown=true")
            return false
        }

        val measured = mutableListOf<RankedMeasurement>()
        for ((index, roleAndConfig) in configs.withIndex()) {
            val (role, config) = roleAndConfig
            val testType = when (role) {
                "ACTIVE" -> TEST_TYPE_ACTIVE_COMPARISON
                "RESERVE" -> TEST_TYPE_RESERVE_COMPARISON
                else -> TEST_TYPE_OPTIMIZATION
            }
            val result = testConfigWithBoundedRetry(
                config, testType = testType, fixedThreshold = COMPARISON_THRESHOLD_KBPS
            )
            if (result.isCancelled) throw CancellationException(result.reason)
            if (isNetworkUnavailable(result)) {
                Log.w(TAG, "GENERAL_COMPARISON_INVALID networkUnavailable=true role=$role id=${config.id}")
                return false
            }

            persistLocalOutcome(config.id, result)
            val networkAfterTest = directNetworkFingerprint()
            if (networkAfterTest == null || networkAfterTest != networkBefore) {
                Log.w(TAG, "GENERAL_COMPARISON_INVALID networkChanged=true role=$role before=$networkBefore after=$networkAfterTest")
                return false
            }

            DiagnosticLogger.record(
                category = "OPTIMIZATION", event = "GENERAL_COMPARISON_MEASUREMENT",
                level = if (isHealthy(result)) "INFO" else "WARN",
                module = "BootstrapManager", message = result.reason.orEmpty(),
                fields = mapOf(
                    "configId" to config.id, "role" to role, "position" to index + 1,
                    "status" to result.status, "speedKbps" to result.downloadSpeedKbps,
                    "healthy" to isHealthy(result), "directHealthy" to result.directHealthy
                )
            )
            measured.add(RankedMeasurement(config, result))

            if (role == "ACTIVE" && !isHealthy(result)) {
                recoverActive(activeId, "ACTIVE_FAILED_DURING_GENERAL_COMPARISON")
                return false
            }
            if (role == "RESERVE" && !isHealthy(result)) {
                repository.setBootstrapRoles(activeId, null)
                Log.w(TAG, "GENERAL_COMPARISON_RESERVE_REJECTED id=${config.id} status=${result.status}")
            }
        }

        val networkAfter = directNetworkFingerprint()
        if (networkAfter == null || networkAfter != networkBefore) {
            Log.w(TAG, "GENERAL_COMPARISON_INVALID finalNetworkChanged=true")
            return false
        }

        val activeMeasurement = measured.firstOrNull { it.config.id == activeId } ?: return false
        if (!activeMeasurement.healthy) return false
        val ranked = measured.filter { it.healthy }.sortedByDescending { it.speed }
        val bestAlternative = ranked.firstOrNull { it.config.id != activeId }
        val promoteWinner = bestAlternative != null &&
            isMeaningfullyFaster(bestAlternative.result, activeMeasurement.result)

        DiagnosticLogger.record(
            category = "OPTIMIZATION", event = "GENERAL_COMPARISON_RANKING_COMPLETED",
            module = "BootstrapManager",
            fields = mapOf(
                "activeId" to activeId, "activeSpeedKbps" to activeMeasurement.speed,
                "winnerId" to (bestAlternative?.config?.id ?: activeId),
                "winnerSpeedKbps" to (bestAlternative?.speed ?: activeMeasurement.speed),
                "promotionEligible" to promoteWinner, "minimumImprovementPercent" to 10,
                "rankedCandidates" to ranked.map {
                    mapOf("configId" to it.config.id, "status" to it.result.status, "speedKbps" to it.speed)
                }
            )
        )

        if (!promoteWinner || bestAlternative == null) {
            val bestReserve = ranked.firstOrNull { it.config.id != activeId }?.config
            repository.setBootstrapRoles(activeId, bestReserve?.id)
            Log.i(TAG, "ACTIVE_RETAINED_10_PERCENT_RULE active=$activeId activeSpeed=${activeMeasurement.speed} " +
                "bestAlternative=${bestAlternative?.config?.id} alternativeSpeed=${bestAlternative?.speed} reserve=${bestReserve?.id}")
            return true
        }

        val secondBest = ranked.firstOrNull { it.config.id != bestAlternative.config.id }?.config
        val switched = switchAndVerify(
            candidate = bestAlternative.config, reserveAfterSwitch = secondBest, fallbackActive = activeConfig
        )
        if (switched != SwitchOutcome.FAILED) {
            repository.setBootstrapRoles(bestAlternative.config.id, secondBest?.id)
            Log.i(TAG, "GENERAL_COMPARISON_PROMOTION_SUCCESS active=${bestAlternative.config.id} reserve=${secondBest?.id} formerActive=$activeId verification=$switched")
        }
        return switched != SwitchOutcome.FAILED
    }

    private suspend fun switchAndVerify(
        candidate: ConfigEntity,
        reserveAfterSwitch: ConfigEntity?,
        fallbackActive: ConfigEntity?
    ): SwitchOutcome {
        val oldActiveId = service.activeConfigId
        DiagnosticLogger.record(
            category = "SWITCH", event = "ACTIVE_SWITCH_VERIFICATION_STARTED",
            module = "BootstrapManager",
            fields = mapOf(
                "oldActiveId" to oldActiveId,
                "candidateId" to candidate.id,
                "reserveAfterSwitchId" to reserveAfterSwitch?.id,
                "fallbackActiveId" to fallbackActive?.id
            )
        )
        if (oldActiveId == candidate.id) return SwitchOutcome.VERIFIED

        val switched = service.switchActiveConfig(
            newConfig = candidate,
            allowBootstrapSwitch = true
        )

        if (!switched) {
            Log.e(TAG, "ACTIVE_SWITCH_FAILED candidate=${candidate.id}")
            return SwitchOutcome.FAILED
        }

        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            Log.w(TAG, "POST_SWITCH_VERIFY_INCONCLUSIVE serviceNotReady=true active=${candidate.id}")
            if (fallbackActive != null && fallbackActive.id != candidate.id) {
                val rolledBack = service.switchActiveConfig(
                    newConfig = fallbackActive,
                    allowBootstrapSwitch = true,
                    allowRollbackSwitch = true
                )
                if (rolledBack) {
                    val rollbackReserveId = reserveAfterSwitch?.id
                        ?.takeUnless { it == fallbackActive.id }
                    repository.setBootstrapRoles(fallbackActive.id, rollbackReserveId)
                    Log.w(
                        TAG,
                        "POST_SWITCH_READINESS_ROLLBACK_SUCCESS active=${fallbackActive.id} " +
                            "reserve=$rollbackReserveId"
                    )
                    return SwitchOutcome.FAILED
                }
            }
            repository.setBootstrapRoles(candidate.id, reserveAfterSwitch?.id)
            return SwitchOutcome.UNVERIFIED
        }

        val verification = testClient.testActiveHealthDetailedAwait(
            timeoutMs = ACTIVE_HEALTH_TIMEOUT_MS,
            slowThresholdKbps = slowThreshold(candidate)
        )

        if (service.activeConfigId != candidate.id) return SwitchOutcome.FAILED

        when {
            isHealthy(verification) -> {
                persistLocalOutcome(candidate.id, verification)
                repository.setBootstrapRoles(
                    candidate.id,
                    reserveAfterSwitch?.id
                )
                Log.i(TAG, "POST_SWITCH_VERIFIED active=${candidate.id} status=${verification.status}")
                DiagnosticLogger.record(
                    category = "SWITCH", event = "ACTIVE_SWITCH_POST_VERIFY_PASSED",
                    module = "BootstrapManager",
                    fields = mapOf("activeId" to candidate.id, "status" to verification.status, "speedKbps" to verification.downloadSpeedKbps)
                )
                return SwitchOutcome.VERIFIED
            }

            verification.isInconclusive && verification.directHealthy != true -> {
                // Do not punish a candidate when the direct network is unknown.
                repository.setBootstrapRoles(
                    candidate.id,
                    reserveAfterSwitch?.id
                )
                Log.w(TAG, "POST_SWITCH_VERIFY_NETWORK_UNKNOWN active=${candidate.id}; keeping current core; verificationPending=true")
                return SwitchOutcome.UNVERIFIED
            }

            else -> {
                persistLocalOutcome(candidate.id, verification)
                Log.e(TAG, "POST_SWITCH_VERIFY_FAILED active=${candidate.id} status=${verification.status}")

                var rollbackSucceeded = false
                if (fallbackActive != null && fallbackActive.id != candidate.id) {
                    rollbackSucceeded = service.switchActiveConfig(
                        newConfig = fallbackActive,
                        allowBootstrapSwitch = true,
                        allowRollbackSwitch = true
                    )
                    if (rollbackSucceeded) {
                        // switchActiveConfig restores the previous role snapshot.
                        // Keep its Reserve unless that Reserve is the candidate
                        // whose post-switch verification just failed.
                        val restoredRoles = repository.getBootstrapState()
                        val survivingReserveId = restoredRoles.reserveConfigId
                            ?.takeUnless { it == candidate.id }

                        repository.setBootstrapRoles(
                            activeConfigId = fallbackActive.id,
                            reserveConfigId = survivingReserveId
                        )
                        Log.w(
                            TAG,
                            "POST_SWITCH_ROLLBACK_SUCCESS active=${fallbackActive.id} " +
                                "reserve=$survivingReserveId"
                        )
                    }
                }

                if (!rollbackSucceeded && service.activeConfigId == candidate.id) {
                    if (fallbackActive == null) {
                        // Initial bootstrap has no previous Active to preserve.
                        service.clearActiveForRecovery(
                            reason = "INITIAL_CANDIDATE_POST_SWITCH_VERIFICATION_FAILED_${verification.status}"
                        )
                        repository.setBootstrapRoles(
                            activeConfigId = null,
                            reserveConfigId = reserveAfterSwitch?.id
                        )
                    } else {
                        // A previous Active exists. If its rollback failed, do not
                        // deliberately tear down the currently running Core.
                        repository.setBootstrapRoles(
                            activeConfigId = candidate.id,
                            reserveConfigId = reserveAfterSwitch?.id
                        )
                        Log.e(TAG, "POST_SWITCH_ROLLBACK_UNAVAILABLE keepingCurrentCore=true active=${candidate.id}")
                    }
                }
                return SwitchOutcome.FAILED
            }
        }
    }

    /**
     * First-ever connection ranking: Backend's latest PASS measurement.
     * Speed contributes 60 points and recency contributes 40 points (24h half-life).
     */
    private suspend fun rankedInitialBackendCandidates(
        excludedIds: Set<String>
    ): List<ConfigEntity> {
        data class BackendScore(
            val config: ConfigEntity,
            val statusRank: Int,
            val speed: Double,
            val testedAt: Long?,
            val freshness: Double,
            val speedPoints: Double,
            val total: Double
        )

        val candidates = dao.getAllConfigs().filter {
            it.id !in excludedIds && repository.isSupportedConfig(it.config)
        }
        val now = System.currentTimeMillis()
        val newestTestAt = candidates.mapNotNull { it.backendLastTestedAt }
            .filter { it <= now }
            .maxOrNull()
        val fastestSpeed = candidates.mapNotNull { config ->
            config.downloadSpeedKbps?.takeIf { it.isFinite() && it > 0.0 }
        }.maxOrNull() ?: 0.0

        val ranked = candidates.map { config ->
            val status = config.backendTestStatus?.uppercase()
            val speed = config.downloadSpeedKbps
                ?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            val testedAt = config.backendLastTestedAt?.takeIf { it <= now }
            val freshness = if (testedAt != null && newestTestAt != null) {
                val ageBehindNewest = (newestTestAt - testedAt).coerceAtLeast(0L)
                40.0 * Math.pow(
                    0.5,
                    ageBehindNewest.toDouble() / RECENCY_HALF_LIFE_MS.toDouble()
                )
            } else {
                0.0
            }
            val speedPoints = if (fastestSpeed > 0.0) {
                60.0 * (speed / fastestSpeed).coerceIn(0.0, 1.0)
            } else {
                0.0
            }
            BackendScore(
                config = config,
                statusRank = if (status == "PASS") 0 else 1,
                speed = speed,
                testedAt = testedAt,
                freshness = freshness,
                speedPoints = speedPoints,
                total = freshness + speedPoints
            )
        }.sortedWith(
            compareBy<BackendScore> { it.statusRank }
                .thenByDescending { it.total }
                .thenByDescending { it.speed }
                .thenByDescending { it.testedAt ?: Long.MIN_VALUE }
                .thenBy { it.config.backendRank ?: Int.MAX_VALUE }
                .thenBy { it.config.id }
        )

        ranked.take(10).forEachIndexed { index, score ->
            Log.i(
                TAG,
                "INITIAL_BACKEND_CANDIDATE_SCORE rank=${index + 1} " +
                    "id=${score.config.id} status=${score.config.backendTestStatus} " +
                    "speed=${score.speed} testedAt=${score.testedAt} " +
                    "speedPoints=${score.speedPoints} freshnessPoints=${score.freshness} " +
                    "total=${score.total}"
            )
        }
        return ranked.map { it.config }
    }

    suspend fun optimizeBestGeneralCandidate(): Boolean {
        val attemptedCandidates = mutableSetOf<String>()
        var lastComparisonResult = false

        repeat(MAX_GENERAL_COMPARISON_CANDIDATES_PER_CYCLE) {
            val activeId = service.activeConfigId ?: return lastComparisonResult
            val state = repository.getBootstrapState()
            val bestGeneral = findBestRecentlyTestedGeneral(
                excludedIds = setOfNotNull(activeId, state.reserveConfigId) + attemptedCandidates
            ) ?: return lastComparisonResult

            DiagnosticLogger.record(
                category = "OPTIMIZATION", event = "BEST_GENERAL_COMPARISON_QUEUED",
                module = "BootstrapManager",
                fields = mapOf(
                    "activeId" to activeId,
                    "reserveId" to state.reserveConfigId,
                    "generalCandidateId" to bestGeneral.id,
                    "generalSpeedKbps" to latestGeneralCandidateSpeed(bestGeneral),
                    "generalTestedAt" to bestGeneral.lastGeneralValidAt,
                    "attempt" to (attemptedCandidates.size + 1)
                )
            )

            lastComparisonResult = optimizeThreeWay(bestGeneral.id)

            // If the live comparison produced a newer local FAIL/INCONCLUSIVE
            // or sub-threshold result, skip this stale General sample and try
            // the next-best valid General candidate in the same priority task.
            if (latestGeneralCandidateSpeed(bestGeneral) == null) {
                attemptedCandidates.add(bestGeneral.id)
                DiagnosticLogger.record(
                    category = "OPTIMIZATION", event = "GENERAL_CANDIDATE_INVALIDATED_BY_LOCAL_TEST",
                    level = "WARN",
                    module = "BootstrapManager",
                    fields = mapOf("configId" to bestGeneral.id, "nextCandidateAttempt" to true)
                )
                return@repeat
            }

            return lastComparisonResult
        }
        return lastComparisonResult
    }

    private suspend fun findBestRecentlyTestedGeneral(
        excludedIds: Set<String>
    ): ConfigEntity? {
        val configs = dao.getAllConfigs()
        var bestConfig: ConfigEntity? = null
        var bestSpeed = Double.NEGATIVE_INFINITY
        var bestTestedAt = Long.MIN_VALUE

        for (config in configs) {
            if (config.id in excludedIds || !repository.isSupportedConfig(config.config)) continue
            val validAt = config.lastGeneralValidAt ?: continue
            if (config.lastGeneralValidStatus !in setOf("PASS", "SLOW")) continue

            // A later General FAIL/INCONCLUSIVE invalidates the previous valid
            // General sample. Network-level inconclusive outcomes are not stored.
            if (
                config.lastGeneralTestStatus !in setOf("PASS", "SLOW") ||
                config.lastGeneralTestAt == null ||
                config.lastGeneralTestAt != validAt
            ) continue

            val speed = latestGeneralCandidateSpeed(config) ?: continue
            if (
                speed > bestSpeed ||
                (speed == bestSpeed && validAt > bestTestedAt)
            ) {
                bestConfig = config
                bestSpeed = speed
                bestTestedAt = validAt
            }
        }
        return bestConfig
    }

    private suspend fun latestGeneralCandidateSpeed(config: ConfigEntity): Double? {
        val generalAt = config.lastGeneralValidAt ?: return null
        val latestLocalOutcome = dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()

        val useLocalOutcome = latestLocalOutcome != null &&
            latestLocalOutcome.testedAt > generalAt

        val speed = if (useLocalOutcome) {
            // Local INCONCLUSIVE/FAIL is newer evidence and must invalidate the
            // older General PASS/SLOW. A newer healthy Local result supersedes it.
            if (latestLocalOutcome!!.status !in setOf("PASS", "SLOW")) return null
            if (
                config.lastTestedAt != latestLocalOutcome.testedAt ||
                config.lastOverallTestStatus !in setOf("PASS", "SLOW")
            ) return null
            config.downloadSpeedKbps
        } else {
            config.lastGeneralDownloadSpeedKbps
        } ?: return null

        return speed.takeIf {
            it.isFinite() && it >= MINIMUM_SPEED_KBPS
        }
    }

    private suspend fun isGeneralBetterThanResult(
        general: ConfigEntity,
        measured: XrayTestResult
    ): Boolean {
        val generalSpeed = latestGeneralCandidateSpeed(general) ?: return false
        val measuredSpeed = measured.downloadSpeedKbps ?: return false
        return generalSpeed.isFinite() && measuredSpeed.isFinite() &&
            measuredSpeed > 0.0 &&
            generalSpeed >= measuredSpeed * MINIMUM_PROMOTION_FACTOR
    }

    private suspend fun rankedCandidates(
        excludedIds: Set<String>,
        includeFailed: Boolean
    ): List<ConfigEntity> {
        data class CandidateScore(
            val config: ConfigEntity,
            val status: String?,
            val testedAt: Long?,
            val statusRank: Int,
            val freshnessScore: Double,
            val speedScore: Double,
            val weightedScore: Double
        )

        val now = System.currentTimeMillis()
        val all = dao.getAllConfigs().filter {
            it.id !in excludedIds && repository.isSupportedConfig(it.config)
        }

        // Results never expire from ranking after one hour. Their freshness
        // score is relative to the newest observation in this candidate pool.
        val observations = all.map { config ->
            val latestLocalOutcome =
                dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()

            val localStatus = latestLocalOutcome?.status?.uppercase()
                ?: config.lastOverallTestStatus?.uppercase()
            val localTestedAt = latestLocalOutcome?.testedAt ?: config.lastTestedAt

            val hasGeneralAttemptStatus = !config.lastGeneralTestStatus.isNullOrBlank()
            val generalStatus = config.lastGeneralTestStatus?.uppercase()
                ?: config.lastGeneralValidStatus?.uppercase()
            val generalTestedAt = if (hasGeneralAttemptStatus) {
                config.lastGeneralTestAt
            } else {
                config.lastGeneralValidAt
            }

            val localIsLatest = localTestedAt != null &&
                localStatus != null &&
                (generalTestedAt == null || localTestedAt >= generalTestedAt)

            val status = if (localIsLatest) localStatus else generalStatus
            val testedAt = if (localIsLatest) localTestedAt else generalTestedAt

            val measuredSpeed = when {
                status != "PASS" && status != "SLOW" -> null

                localIsLatest &&
                    config.lastTestedAt == testedAt &&
                    config.lastOverallTestStatus?.uppercase() == status ->
                    config.downloadSpeedKbps

                !localIsLatest &&
                    config.lastGeneralValidAt == testedAt &&
                    config.lastGeneralValidStatus?.uppercase() == status ->
                    config.lastGeneralDownloadSpeedKbps

                else -> null
            }?.takeIf {
                testedAt != null &&
                    testedAt <= now &&
                    it.isFinite() &&
                    it >= MINIMUM_SPEED_KBPS
            }

            Triple(config, status, testedAt) to measuredSpeed
        }

        val newestTestedAt = observations.mapNotNull { it.first.third }.maxOrNull()
        val fastestSpeed = observations.mapNotNull { it.second }.maxOrNull() ?: 0.0

        val scored = observations.map { (observation, speed) ->
            val (config, status, testedAt) = observation

            val freshnessScore = if (testedAt != null && newestTestedAt != null) {
                val ageBehindNewest = (newestTestedAt - testedAt)
                    .coerceAtLeast(0L)
                    .toDouble()
                // 24-hour half-life: latest gets 40 points. Older observations
                // lose freshness gradually, but remain eligible indefinitely.
                40.0 * Math.pow(
                    0.5,
                    ageBehindNewest / RECENCY_HALF_LIFE_MS.toDouble()
                )
            } else {
                0.0
            }

            val speedScore = if (
                speed != null &&
                fastestSpeed.isFinite() &&
                fastestSpeed > 0.0
            ) {
                60.0 * (speed / fastestSpeed).coerceIn(0.0, 1.0)
            } else {
                0.0
            }

            val statusRank = when (status) {
                "PASS", "SLOW" -> 0
                null -> 1
                "INCONCLUSIVE", "FAIL" -> 2
                else -> 2
            }

            CandidateScore(
                config = config,
                status = status,
                testedAt = testedAt,
                statusRank = statusRank,
                freshnessScore = freshnessScore,
                speedScore = speedScore,
                weightedScore = freshnessScore + speedScore
            )
        }

        val ordered = scored
            .filter {
                includeFailed ||
                    (it.status != "FAIL" && it.status != "INCONCLUSIVE")
            }
            .sortedWith(
                compareBy<CandidateScore> { it.statusRank }
                    // Among known healthy candidates, measured throughput is
                    // the primary selector. Freshness breaks ties, not speed.
                    .thenByDescending {
                        if (it.statusRank == 0) it.speedScore else Double.NEGATIVE_INFINITY
                    }
                    .thenByDescending { it.freshnessScore }
                    // Rotate FAIL/INCONCLUSIVE candidates oldest-first so the
                    // same recently-failed config is not retried repeatedly.
                    .thenBy {
                        if (it.statusRank == 2) it.testedAt ?: Long.MIN_VALUE else 0L
                    }
                    .thenBy { it.config.backendRank ?: Int.MAX_VALUE }
                    .thenBy { it.config.addedAt }
                    .thenBy { it.config.id }
            )
            

        ordered.take(10).forEachIndexed { index, candidate ->
            Log.d(
                TAG,
                "BOOTSTRAP_CANDIDATE_SCORE " +
                    "rank=${index + 1} id=${candidate.config.id} " +
                    "status=${candidate.status} " +
                    "freshnessPoints=${candidate.freshnessScore} " +
                    "speedPoints=${candidate.speedScore} " +
                    "total=${candidate.weightedScore} " +
                    "testedAt=${candidate.testedAt} " +
                    "backendRank=${candidate.config.backendRank}"
            )
        }

        return ordered.map { it.config }
    }

    private suspend fun testConfigWithBoundedRetry(
        config: ConfigEntity,
        testType: String,
        fixedThreshold: Double?
    ): XrayTestResult {
        val threshold = fixedThreshold ?: slowThreshold(config)
        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Test service is not ready"
            )
        }

        val first = testClient.testConfigDetailedAwait(
            shareLink = config.config,
            testType = testType,
            isRetry = false,
            slowThresholdKbps = threshold
        )

        if (
            first.isPassed ||
            first.isSlow ||
            first.isCancelled ||
            isNetworkUnavailable(first) ||
            !isRetryableTransportFailure(first)
        ) {
            return first
        }

        Log.w(
            TAG,
            "CONFIG_TEST_RETRY id=${config.id} type=$testType " +
                "first=${first.status} reason=${first.reason}"
        )
        delay(RETRY_DELAY_MS)

        return testClient.testConfigDetailedAwait(
            shareLink = config.config,
            testType = testType,
            isRetry = true,
            slowThresholdKbps = threshold
        )
    }

    /**
     * Retry only transport failures that can plausibly be transient.
     * Config conversion and HTTP policy errors are not needlessly repeated.
     */
    private fun isRetryableTransportFailure(result: XrayTestResult): Boolean {
        if (
            (!result.isFailed && !result.isInconclusive) ||
            result.directHealthy != true
        ) return false

        val reason = result.reason?.lowercase() ?: return false
        val transientMarkers = listOf(
            "sockettimeoutexception",
            "sslhandshakeexception",
            "sslexception",
            "unexpected end of stream",
            "connection reset",
            "connectexception",
            "eofexception",
            "broken pipe",
            "proxy response timeout",
            "read timed out",
            "download ended before receiving",
            "unknownhostexception",
            "no route to host"
        )
        return transientMarkers.any(reason::contains)
    }

    private suspend fun persistLocalOutcome(
        configId: String,
        result: XrayTestResult
    ) {
        if (result.isInconclusive && result.directHealthy != true) {
            Log.d(TAG, "NETWORK_INCONCLUSIVE_NOT_PERSISTED id=$configId")
            return
        }
        repository.recordTestResult(
            configId = configId,
            result = result,
            isGeneralTest = false
        )
    }

    private fun isHealthy(result: XrayTestResult): Boolean =
        (result.isPassed || result.isSlow) &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_SPEED_KBPS
            } == true

    private fun isNetworkUnavailable(result: XrayTestResult): Boolean =
        result.isInconclusive && result.directHealthy != true

    private fun isMeaningfullyFaster(
        candidate: XrayTestResult,
        active: XrayTestResult
    ): Boolean {
        if (!isHealthy(candidate) || !isHealthy(active)) return false

        val candidateSpeed = candidate.downloadSpeedKbps ?: return false
        val activeSpeed = active.downloadSpeedKbps ?: return false
        return candidateSpeed.isFinite() && activeSpeed.isFinite() &&
            activeSpeed > 0.0 &&
            candidateSpeed >= activeSpeed * MINIMUM_PROMOTION_FACTOR
    }

    private suspend fun slowThreshold(config: ConfigEntity): Double {
        // Health classification uses the fixed acceptance floor. Historical
        // speed affects candidate ranking only, never the PASS/SLOW boundary.
        Log.d(
            TAG,
            "FIXED_SLOW_THRESHOLD id=${config.id} threshold=$BASE_SLOW_THRESHOLD_KBPS"
        )
        return BASE_SLOW_THRESHOLD_KBPS
    }

    private fun directNetworkFingerprint(): String? {
        return try {
            val manager = service.getSystemService(ConnectivityManager::class.java)
                ?: return null
            manager.allNetworks
                .mapNotNull { network ->
                    val capabilities = manager.getNetworkCapabilities(network)
                        ?: return@mapNotNull null
                    if (
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                        !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    ) return@mapNotNull null

                    val transports = buildList {
                        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("WIFI")
                        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("CELLULAR")
                        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ETHERNET")
                    }.sorted().joinToString(",")

                    "${network}:$transports"
                }
                .sorted()
                .joinToString("|")
        } catch (error: Exception) {
            Log.w(TAG, "NETWORK_FINGERPRINT_FAILED", error)
            null
        }
    }

    private fun ensureRunningWithoutActive() {
        if (!service.activeConfigId.isNullOrBlank()) {
            throw CancellationException("Active config was assigned during initial Bootstrap")
        }
    }

    companion object {
        private const val TAG = "BootstrapManager"
        private const val TEST_TYPE_BOOTSTRAP = "BOOTSTRAP"
        private const val TEST_TYPE_RESERVE = "RESERVE"
        private const val TEST_TYPE_RESERVE_RECOVERY = "RESERVE_RECOVERY"
        private const val TEST_TYPE_RESERVE_DISCOVERY = "RESERVE_DISCOVERY"
        private const val TEST_TYPE_ACTIVE_COMPARISON = "ACTIVE_COMPARISON"
        private const val TEST_TYPE_RESERVE_COMPARISON = "RESERVE_COMPARISON"
        private const val TEST_TYPE_OPTIMIZATION = "OPTIMIZATION"
        private const val TEST_TYPE_GENERAL = "GENERAL"

        private const val MINIMUM_SPEED_KBPS = 125.0
        private const val MINIMUM_PROMOTION_FACTOR = 1.10
        private const val MAX_GENERAL_COMPARISON_CANDIDATES_PER_CYCLE = 5
        private const val REQUIRED_COMPARISON_SAMPLES = 3
        private const val SLOW_THRESHOLD_FACTOR = 0.5
        private const val BASE_SLOW_THRESHOLD_KBPS = 125.0
        private const val COMPARISON_THRESHOLD_KBPS = 125.0
        private const val ACTIVE_HEALTH_TIMEOUT_MS = 120_000L
        private const val GENERAL_RETEST_INTERVAL_MS = 3_600_000L
        private const val SPEED_SAMPLE_MAX_AGE_MS = 3_600_000L
        private const val RECENCY_HALF_LIFE_MS = 24L * 60L * 60L * 1_000L
        private const val RETRY_DELAY_MS = 1_000L
        private const val MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS = 2
    }
}
