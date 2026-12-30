package com.goatvpn.app

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.goatvpn.app.data.ConfigDao
import com.goatvpn.app.data.ConfigEntity
import com.goatvpn.app.data.ConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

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
    private val testClient: XrayTestClient,
    private val testTopology: IndependentTestTopology? = null
) {
    data class GeneralScanResult(
        val configId: String? = null,
        val healthyCandidate: Boolean = false,
        val networkUnavailable: Boolean = false,
        val deferred: Boolean = false
    )

    private enum class SwitchOutcome { FAILED, VERIFIED, UNVERIFIED }

    private data class CandidateResult(
        val config: ConfigEntity,
        val result: XrayTestResult
    )

    // Reserve candidate IDs before dispatch so concurrent General batches cannot
    // accidentally send the same config to two worker processes.
    private val generalCandidateReservations = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val reserveDiscoveryInProgress = java.util.concurrent.atomic.AtomicBoolean(false)

    private data class RankedMeasurement(
        val config: ConfigEntity,
        val result: XrayTestResult
    ) {
        // Match BootstrapManager.isHealthy(): a role candidate must have
        // a conclusive measurement at or above the shared 40 KB/s floor.
        val healthy: Boolean
            get() = result.status.equals("PASS", ignoreCase = true) &&
                !result.isFailed &&
                !result.isInconclusive &&
                !result.isCancelled &&
                result.downloadSpeedKbps?.let {
                    it.isFinite() && it >= TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
                } == true

        val speed: Double
            get() = result.downloadSpeedKbps ?: 0.0

        val statusRank: Int
            get() = if (healthy) 0 else 1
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

                    if (isFullRolePass(reserveResult)) {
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
        if (!hasPriorLocalTesting) {
            val refresh = repository.refreshSubscriptionRankingMetadata()
            if (refresh.isFailure) {
                Log.w(TAG, "INITIAL_SUBSCRIPTION_RANK_REFRESH_FAILED", refresh.exceptionOrNull())
            }
        }
        val candidates = if (hasPriorLocalTesting) {
            rankedCandidates(excludedIds = excludedIds, includeFailed = true)
        } else {
            rankedInitialSubscriptionCandidates(excludedIds)
        }
        Log.i(
            TAG,
            "INITIAL_CANDIDATE_RANKING_SOURCE source=${if (hasPriorLocalTesting) "LOCAL" else "SUBSCRIPTION"} " +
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
                    "healthy" to isFullRolePass(test),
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
            if (!isFullRolePass(test)) {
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

    suspend fun checkActiveHealth(
        reason: String,
        validateReserveAfterHealthy: Boolean = true
    ): XrayTestResult? {
        val activeId = service.activeConfigId
        return if (activeId.isNullOrBlank()) {
            checkActiveHealthGuarded(reason, validateReserveAfterHealthy)
        } else {
            ConfigFullTestRegistry.withGuard(activeId, "ACTIVE_HEALTH:$reason") {
                checkActiveHealthGuarded(reason, validateReserveAfterHealthy)
            }
        }
    }

    private suspend fun checkActiveHealthGuarded(
        reason: String,
        validateReserveAfterHealthy: Boolean
    ): XrayTestResult? {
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

        val ready = service.isHiddifyEngineActive() || testClient.connectAndAwaitReady()
        if (!ready) {
            Log.w(TAG, "ACTIVE_HEALTH_INCONCLUSIVE serviceNotReady=true")
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Test service is not ready"
            )
        }

        val activeComparisonThreshold = slowThreshold(active)
        val result = testActiveHealthWithTunnelVerification(
            activeId = activeId,
            slowThresholdKbps = activeComparisonThreshold,
            trigger = reason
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
            result.isInconclusive &&
                result.reason?.contains("VPN_DNS_ONLY_FAILURE") == true -> {
                Log.w(
                    TAG,
                    "ACTIVE_HEALTH_DNS_ONLY_FAILURE keepActive=true recoverActive=false id=$activeId"
                )
                DiagnosticLogger.record(
                    category = "ACTIVE",
                    event = "ACTIVE_HEALTH_DNS_ONLY_FAILURE",
                    level = "WARN",
                    module = "BootstrapManager",
                    message = result.reason.orEmpty(),
                    fields = mapOf(
                        "activeId" to activeId,
                        "directHealthy" to result.directHealthy,
                        "vpnSpeedKbps" to result.downloadSpeedKbps
                    )
                )
            }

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
                if (validateReserveAfterHealthy) {
                    // Legacy callers may still request the combined Reserve validation path.
                    // The five-second monitor deliberately keeps Reserve health independent.
                    validateReserve(
                        activeHealthResult = result,
                        comparisonThresholdKbps = activeComparisonThreshold
                    )
                } else {
                    Log.i(
                        TAG,
                        "ACTIVE_FULL_TEST_PASSED reserveFullTestSkipped=true reserveHasIndependentHealthProbe=true"
                    )
                }
            }

            result.isInconclusive -> {
                // Environmental uncertainty (including socket permission/bind
                // errors) is never evidence that the selected proxy is dead.
                // Preserve both the Active role and the live TUN; do not promote
                // Reserve or enter recovery on an INCONCLUSIVE result.
                Log.w(
                    TAG,
                    "ACTIVE_HEALTH_NETWORK_UNKNOWN keepActive=true recoverActive=false id=$activeId reason=${result.reason}"
                )
            }

            !isHealthy(result) &&
                result.directHealthy == true -> {
                persistLocalOutcome(activeId, result)
                recoverActive(activeId, "ACTIVE_HEALTH_${result.status}")
            }
        }

        return result
    }

    /**
     * Active Health is meaningful only when the app's live TUN data plane
     * is ready and the measured download is reflected by both the TUN inbound
     * and Xray outbound counters. If that cannot be demonstrated, classify
     * the test as environmental INCONCLUSIVE and never punish the config.
     */
    private suspend fun testActiveHealthWithTunnelVerification(
        activeId: String,
        slowThresholdKbps: Double,
        trigger: String
    ): XrayTestResult {
        if (service.activeConfigId != activeId) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Active changed before tunnel verification: expected=$activeId current=${service.activeConfigId}"
            )
        }

        if (!service.awaitActiveTunnelReady()) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Live TUN/Core data plane was not ready before Active Health; config was not judged"
            )
        }

        // Hiddify MODE_OLD does not expose the legacy libXray TUN counters.
        // For Hiddify, bracket the independent Active Health request with
        // Android VPN-Network HTTPS checks instead of fabricating counters or
        // treating missing Xray metrics as a configuration failure.
        if (service.isHiddifyEngineActive()) {
            val topology = testTopology ?: return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Independent Active VPN-path topology is unavailable"
            )
            val epoch = topology.currentNetworkEpoch()
            val measured = topology.runActive(
                IndependentTestTopology.TestRequest(
                    configId = activeId,
                    config = dao.getConfigById(activeId)?.config.orEmpty(),
                    kind = "ACTIVE_HEALTH_FULL",
                    networkEpoch = epoch
                )
            )
            val vpnRouteUnconfirmed = measured.status == "INCONCLUSIVE" &&
                (measured.reason?.startsWith("VPN_NETWORK_") == true ||
                    measured.reason == "VPN_TRANSPORT_NOT_ACTIVE" ||
                    measured.reason == "ACTIVE_CONFIG_CHANGED")
            val result = XrayTestResult(
                status = measured.status,
                downloadSpeedKbps = measured.downloadKbps,
                reason = measured.reason,
                // A healthy physical path is not evidence that the tested config
                // failed when Android could not bind the request to the VPN.
                directHealthy = directNetworkFingerprint() != null && !vpnRouteUnconfirmed,
                slowThresholdKbps = slowThresholdKbps,
                engine = "HIDDIFY"
            )
            if (result.isCancelled || service.activeConfigId != activeId) return result
            if (!service.verifyHiddifyActiveDataPlane()) {
                return result.copy(
                    status = "INCONCLUSIVE",
                    directHealthy = false,
                    reason = "Hiddify VPN HTTPS verification failed after Active Health; config was not judged"
                )
            }
            DiagnosticLogger.record(
                category = "ACTIVE",
                event = "HIDDIFY_ACTIVE_HEALTH_VPN_PATH_VERIFIED",
                module = "BootstrapManager",
                fields = mapOf(
                    "activeId" to activeId,
                    "status" to result.status,
                    "directHealthy" to result.directHealthy,
                    "vpnPathVerifiedBeforeAndAfter" to true
                )
            )
            return result
        }

        val before = service.captureActiveTunnelTrafficSnapshot()
        if (
            before == null ||
            !before.tunDownloadCounterAvailable ||
            !before.tunUploadCounterAvailable
        ) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Active TUN traffic counters are unavailable before the test; config was not judged"
            )
        }

        val result = testClient.testActiveHealthDetailedAwait(
            timeoutMs = ACTIVE_HEALTH_TIMEOUT_MS,
            slowThresholdKbps = slowThresholdKbps,
            configId = activeId
        )

        if (
            result.isCancelled ||
            service.activeConfigId != activeId
        ) {
            return result
        }

        val after = service.captureActiveTunnelTrafficSnapshot()
        if (
            after == null ||
            !after.tunDownloadCounterAvailable ||
            !after.tunUploadCounterAvailable
        ) {
            val vpnBoundOutcome =
                result.isPassed ||
                    result.isSlow ||
                    (result.isFailed && result.directHealthy == true)
            val reason = "Active TUN counters became unavailable during verification; " +
                "originalStatus=${result.status}; vpnBoundOutcome=$vpnBoundOutcome"
            Log.w(TAG, "ACTIVE_TUNNEL_EVIDENCE_UNAVAILABLE id=$activeId trigger=$trigger")
            DiagnosticLogger.record(
                category = "ACTIVE",
                event = "ACTIVE_TUNNEL_METRICS_UNAVAILABLE",
                level = "WARN",
                module = "BootstrapManager",
                message = reason,
                fields = mapOf(
                    "activeId" to activeId,
                    "trigger" to trigger,
                    "originalStatus" to result.status,
                    "directHealthy" to result.directHealthy,
                    "vpnBoundOutcome" to vpnBoundOutcome
                )
            )
            return if (vpnBoundOutcome) {
                result
            } else {
                result.copy(
                    status = "INCONCLUSIVE",
                    directHealthy = result.directHealthy,
                    reason = reason
                )
            }
        }

        val tunDownloadDelta =
            (after.tunDownloadBytes - before.tunDownloadBytes).coerceAtLeast(0L)
        val tunUploadDelta =
            (after.tunUploadBytes - before.tunUploadBytes).coerceAtLeast(0L)
        val outboundDownloadDelta =
            (after.outboundDownloadBytes - before.outboundDownloadBytes).coerceAtLeast(0L)
        val outboundUploadDelta =
            (after.outboundUploadBytes - before.outboundUploadBytes).coerceAtLeast(0L)
        val measuredProxyBytes = result.proxyBytesRead
        val requiredDownloadEvidenceBytes = if (measuredProxyBytes > 0L) {
            minOf(
                maxOf(measuredProxyBytes / 4L, 1L),
                ACTIVE_TUN_EVIDENCE_MAX_BYTES
            )
        } else {
            0L
        }

        // A response proves the downlink path; when no response bytes arrive,
        // paired upload counters can still prove that the test request crossed
        // both the TUN and Xray outbound boundaries before the remote failure.
        val downloadPathConfirmed =
            measuredProxyBytes > 0L &&
                tunDownloadDelta >= requiredDownloadEvidenceBytes &&
                outboundDownloadDelta >= requiredDownloadEvidenceBytes
        val uploadPathConfirmed =
            tunUploadDelta >= ACTIVE_TUN_UPLOAD_EVIDENCE_MIN_BYTES &&
                outboundUploadDelta >= ACTIVE_TUN_UPLOAD_EVIDENCE_MIN_BYTES
        // Active Health now opens its HTTP connections on the Android
        // TRANSPORT_VPN Network explicitly. A completed/slow measurement, or
        // a VPN failure with a healthy physical-network control, therefore
        // has an explicit route selection even when Xray's counters lag.
        val vpnBoundOutcome =
            result.isPassed ||
                result.isSlow ||
                (result.isFailed && result.directHealthy == true)
        val tunnelTrafficConfirmed = vpnBoundOutcome || if (measuredProxyBytes > 0L) {
            downloadPathConfirmed
        } else {
            uploadPathConfirmed
        }

        DiagnosticLogger.record(
            category = "ACTIVE",
            event = "ACTIVE_TUNNEL_TRAFFIC_EVIDENCE",
            level = if (tunnelTrafficConfirmed) "INFO" else "WARN",
            module = "BootstrapManager",
            message = when {
                vpnBoundOutcome && (downloadPathConfirmed || uploadPathConfirmed) ->
                    "VPN-bound Active Health result is corroborated by TUN/Xray counter deltas"
                vpnBoundOutcome ->
                    "Active Health request was explicitly VPN-bound; counter deltas are diagnostic only"
                tunnelTrafficConfirmed ->
                    "Active Health traffic was observed at both TUN and Xray outbound boundaries"
                else ->
                    "Active Health traffic could not be confirmed through the live TUN"
            },
            fields = mapOf(
                "activeId" to activeId,
                "trigger" to trigger,
                "testStatus" to result.status,
                "proxyBytesRead" to measuredProxyBytes,
                "tunDownloadDelta" to tunDownloadDelta,
                "tunUploadDelta" to tunUploadDelta,
                "outboundDownloadDelta" to outboundDownloadDelta,
                "outboundUploadDelta" to outboundUploadDelta,
                "requiredDownloadEvidenceBytes" to requiredDownloadEvidenceBytes,
                "downloadPathConfirmed" to downloadPathConfirmed,
                "uploadPathConfirmed" to uploadPathConfirmed,
                "vpnBoundOutcome" to vpnBoundOutcome,
                "confirmed" to tunnelTrafficConfirmed,
                "beforeSampleElapsedMs" to before.capturedAtElapsedMs,
                "afterSampleElapsedMs" to after.capturedAtElapsedMs
            )
        )

        if (tunnelTrafficConfirmed) {
            Log.i(
                TAG,
                "ACTIVE_TUNNEL_TRAFFIC_CONFIRMED id=$activeId trigger=$trigger " +
                    "proxyBytes=$measuredProxyBytes tunDownload=$tunDownloadDelta " +
                    "tunUpload=$tunUploadDelta outboundDownload=$outboundDownloadDelta " +
                    "outboundUpload=$outboundUploadDelta"
            )
            return result
        }

        val reason = "Neither explicit VPN Network binding nor TUN counter evidence verified this Active Health run; " +
            "originalStatus=${result.status}; proxyBytes=$measuredProxyBytes; " +
            "tunDownloadDelta=$tunDownloadDelta; tunUploadDelta=$tunUploadDelta; " +
            "outboundDownloadDelta=$outboundDownloadDelta; " +
            "outboundUploadDelta=$outboundUploadDelta; " +
            "requiredDownloadEvidence=$requiredDownloadEvidenceBytes; " +
            "requiredUploadEvidence=$ACTIVE_TUN_UPLOAD_EVIDENCE_MIN_BYTES. Config was not judged."
        Log.w(TAG, "ACTIVE_TUNNEL_TRAFFIC_NOT_CONFIRMED id=$activeId trigger=$trigger $reason")

        return result.copy(
            status = "INCONCLUSIVE",
            directHealthy = result.directHealthy,
            reason = reason
        )
    }

    /**
     * Promote the currently assigned, previously validated Reserve without
     * another network probe when Active Health is INCONCLUSIVE but direct
     * connectivity is healthy. The failed Active must not become Reserve.
     */
    private suspend fun promoteValidatedReserveWithoutRetest(
        failedActiveId: String,
        reason: String
    ): Boolean {
        val state = repository.getBootstrapState()
        val reserveId = state.reserveConfigId
            ?.takeUnless { it == failedActiveId }
            ?: return false
        val reserve = dao.getConfigById(reserveId) ?: return false

        val statusIsEligible =
            reserve.lastOverallTestStatus == "PASS" ||
                reserve.lastOverallTestStatus == "SLOW"
        if (!statusIsEligible) {
            Log.w(
                TAG,
                "ACTIVE_HEALTH_RESERVE_NOT_ELIGIBLE_FOR_DIRECT_PROMOTION " +
                    "reserve=$reserveId status=\${reserve.lastOverallTestStatus} " +
                    "speed=\${reserve.downloadSpeedKbps}"
            )
            return false
        }

        if (service.activeConfigId != failedActiveId) {
            Log.w(
                TAG,
                "ACTIVE_HEALTH_RESERVE_PROMOTION_ABORTED activeChanged=true " +
                    "expected=$failedActiveId current=\${service.activeConfigId}"
            )
            return false
        }

        val switched = service.switchActiveConfig(
            newConfig = reserve,
            allowBootstrapSwitch = false,
            allowFormerActiveAsReserve = false
        )
        if (!switched) {
            Log.e(
                TAG,
                "ACTIVE_HEALTH_RESERVE_DIRECT_PROMOTION_FAILED " +
                    "reserve=$reserveId failedActive=$failedActiveId"
            )
            return false
        }

        // Do not retain the inconclusive former Active as Reserve.
        repository.setBootstrapRoles(
            activeConfigId = reserveId,
            reserveConfigId = null
        )

        Log.w(
            TAG,
            "ACTIVE_HEALTH_INCONCLUSIVE_RESERVE_PROMOTED_WITHOUT_RETEST " +
                "active=$reserveId formerActive=$failedActiveId reason=$reason"
        )
        DiagnosticLogger.record(
            category = "ACTIVE",
            event = "ACTIVE_HEALTH_INCONCLUSIVE_RESERVE_PROMOTED_WITHOUT_RETEST",
            level = "WARN",
            module = "BootstrapManager",
            fields = mapOf(
                "activeId" to reserveId,
                "formerActiveId" to failedActiveId,
                "reason" to reason,
                "reserveStatus" to reserve.lastOverallTestStatus,
                "reserveSpeedKbps" to reserve.downloadSpeedKbps,
                "probeRepeated" to false,
                "formerActiveRetainedAsReserve" to false
            )
        )
        return true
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

                if (isFullRolePass(reserveResult)) {
                    val switched = switchAndVerify(
                        candidate = dao.getConfigById(reserve.id) ?: reserve,
                        reserveAfterSwitch = null,
                        fallbackActive = null
                    )
                    if (switched != SwitchOutcome.FAILED) {
                        repository.setBootstrapRoles(reserve.id, null)
                        Log.i(TAG, "RESERVE_PROMOTED_TO_ACTIVE id=${reserve.id}")
                        discoverReserve(excludedIds = setOfNotNull(failedActiveId))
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

        // The previous Active is confirmed unusable. Keep the TUN, but retain
        // a previously valid Reserve if its latest check was network-unknown.
        if (
            !failedActiveId.isNullOrBlank() &&
            service.activeConfigId == failedActiveId
        ) {
            val cleared = service.clearActiveForRecovery(
                reason = "ACTIVE_AND_RESERVE_UNAVAILABLE_$reason"
            )
            if (!cleared) {
                Log.e(TAG, "ACTIVE_RECOVERY_ABORTED runtimeClearOrPersistenceFailed=true active=$failedActiveId")
                return false
            }
            repository.setBootstrapRoles(
                activeConfigId = null,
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
                fallbackActive = null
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
        if (!reserveDiscoveryInProgress.compareAndSet(false, true)) {
            DiagnosticLogger.record(
                category = "RESERVE", event = "RESERVE_DISCOVERY_SKIPPED",
                level = "WARN", module = "BootstrapManager",
                fields = mapOf("reason" to "ALREADY_IN_PROGRESS")
            )
            return false
        }
        return try {
            discoverReserveInternal(excludedIds)
        } finally {
            reserveDiscoveryInProgress.set(false)
        }
    }

    private suspend fun discoverReserveInternal(
        excludedIds: Set<String>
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
        val candidates = rankedCandidates(exclusions, includeFailed = true)
        var attemptedCandidates = 0
        var healthyCandidates = 0
        var failedCandidates = 0
        var inconclusiveCandidates = 0
        DiagnosticLogger.record(
            category = "RESERVE",
            event = "RESERVE_DISCOVERY_SNAPSHOT",
            module = "BootstrapManager",
            fields = mapOf(
                "activeId" to activeId,
                "existingReserveId" to existingReserve,
                "candidateCount" to candidates.size,
                "excludedCount" to exclusions.size,
                "directNetworkFingerprint" to directNetworkFingerprint()
            )
        )

        for ((candidateIndex, candidate) in candidates.withIndex()) {
            attemptedCandidates++
            val comparisonNetworkBefore = directNetworkFingerprint()
            DiagnosticLogger.record(
                category = "RESERVE",
                event = "RESERVE_CANDIDATE_TEST_STARTED",
                module = "BootstrapManager",
                fields = mapOf(
                    "candidateId" to candidate.id,
                    "candidatePosition" to candidateIndex + 1,
                    "candidateCount" to candidates.size,
                    "activeId" to activeId,
                    "comparisonNetworkFingerprint" to comparisonNetworkBefore,
                    "previousOverallStatus" to candidate.lastOverallTestStatus,
                    "previousTestedAt" to candidate.lastTestedAt,
                    "previousSpeedKbps" to candidate.downloadSpeedKbps
                )
            )
            val candidateResult = testConfigWithBoundedRetry(
                candidate,
                testType = TEST_TYPE_RESERVE_DISCOVERY,
                fixedThreshold = COMPARISON_THRESHOLD_KBPS
            )

            if (candidateResult.isCancelled) throw CancellationException(candidateResult.reason)
            if (isNetworkUnavailable(candidateResult)) {
                Log.w(TAG, "RESERVE_DISCOVERY_PAUSED networkUnavailable=true candidate=${candidate.id}")
                DiagnosticLogger.record(
                    category = "RESERVE",
                    event = "RESERVE_DISCOVERY_PAUSED",
                    level = "WARN",
                    module = "BootstrapManager",
                    message = candidateResult.reason.orEmpty(),
                    fields = mapOf(
                        "candidateId" to candidate.id,
                        "status" to candidateResult.status,
                        "directHealthy" to candidateResult.directHealthy,
                        "attemptedCandidates" to attemptedCandidates,
                        "candidateCount" to candidates.size
                    )
                )
                return false
            }

            persistLocalOutcome(candidate.id, candidateResult)
            val candidateHealthy = isFullRolePass(candidateResult)
            if (candidateHealthy) healthyCandidates++ else if (candidateResult.isFailed) failedCandidates++ else inconclusiveCandidates++
            DiagnosticLogger.record(
                category = "RESERVE", event = "RESERVE_CANDIDATE_RESULT",
                level = if (candidateHealthy) "INFO" else "WARN",
                module = "BootstrapManager", message = candidateResult.reason.orEmpty(),
                fields = mapOf(
                    "candidateId" to candidate.id,
                    "candidatePosition" to candidateIndex + 1,
                    "status" to candidateResult.status,
                    "speedKbps" to candidateResult.downloadSpeedKbps,
                    "healthy" to candidateHealthy,
                    "directHealthy" to candidateResult.directHealthy,
                    "directSpeedKbps" to candidateResult.directSpeedKbps,
                    "proxyBytesRead" to candidateResult.proxyBytesRead,
                    "target1SpeedKbps" to candidateResult.target1SpeedKbps,
                    "target2SpeedKbps" to candidateResult.target2SpeedKbps,
                    "target1TtfbMs" to candidateResult.target1TtfbMs,
                    "target2TtfbMs" to candidateResult.target2TtfbMs,
                    "engine" to candidateResult.engine,
                    "reason" to candidateResult.reason
                )
            )
            if (!candidateHealthy) continue

            val networkAfterCandidate = directNetworkFingerprint()
            if (
                comparisonNetworkBefore == null ||
                networkAfterCandidate == null ||
                comparisonNetworkBefore != networkAfterCandidate
            ) {
                repository.setBootstrapRoles(activeId, candidate.id)
                DiagnosticLogger.record(
                    category = "RESERVE",
                    event = "RESERVE_ROLE_ASSIGNED",
                    module = "BootstrapManager",
                    fields = mapOf(
                        "activeId" to activeId,
                        "reserveId" to candidate.id,
                        "candidateSpeedKbps" to candidateResult.downloadSpeedKbps,
                        "assignmentReason" to "CANDIDATE_HEALTHY_NETWORK_CHANGED_OR_UNKNOWN",
                        "networkBefore" to comparisonNetworkBefore,
                        "networkAfter" to networkAfterCandidate
                    )
                )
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
                DiagnosticLogger.record(
                    category = "RESERVE",
                    event = "RESERVE_ROLE_ASSIGNED",
                    module = "BootstrapManager",
                    fields = mapOf(
                        "activeId" to activeId,
                        "reserveId" to candidate.id,
                        "candidateSpeedKbps" to candidateResult.downloadSpeedKbps,
                        "assignmentReason" to "ACTIVE_COMPARISON_NETWORK_UNAVAILABLE"
                    )
                )
                Log.w(TAG, "RESERVE_ASSIGNED_WITHOUT_PROMOTION comparisonNetworkUnknown=true id=${candidate.id}")
                return true
            }

            persistLocalOutcome(activeId, activeResult)
            if (!isFullRolePass(activeResult)) {
                // The candidate already passed its independent proxy test.
                // Store it before attempting Active recovery so recovery can
                // use it and Three-Way scheduling is not permanently starved.
                if (service.activeConfigId == activeId) {
                    repository.setBootstrapRoles(activeId, candidate.id)
                    DiagnosticLogger.record(
                        category = "RESERVE",
                        event = "RESERVE_ROLE_ASSIGNED",
                        level = "WARN",
                        module = "BootstrapManager",
                        message = activeResult.reason.orEmpty(),
                        fields = mapOf(
                            "activeId" to activeId,
                            "reserveId" to candidate.id,
                            "candidateSpeedKbps" to candidateResult.downloadSpeedKbps,
                            "activeComparisonStatus" to activeResult.status,
                            "assignmentReason" to "HEALTHY_CANDIDATE_PRESERVED_BEFORE_ACTIVE_RECOVERY"
                        )
                    )
                }
                recoverActive(activeId, "ACTIVE_FAILED_DURING_RESERVE_DISCOVERY")
                return repository.getBootstrapState().reserveConfigId == candidate.id
            }

            val comparisonNetworkAfter = directNetworkFingerprint()
            if (
                comparisonNetworkBefore == null ||
                comparisonNetworkAfter == null ||
                comparisonNetworkBefore != comparisonNetworkAfter
            ) {
                repository.setBootstrapRoles(activeId, candidate.id)
                DiagnosticLogger.record(
                    category = "RESERVE",
                    event = "RESERVE_ROLE_ASSIGNED",
                    module = "BootstrapManager",
                    fields = mapOf(
                        "activeId" to activeId,
                        "reserveId" to candidate.id,
                        "candidateSpeedKbps" to candidateResult.downloadSpeedKbps,
                        "assignmentReason" to "NETWORK_CHANGED_DURING_ACTIVE_COMPARISON",
                        "networkBefore" to comparisonNetworkBefore,
                        "networkAfter" to comparisonNetworkAfter
                    )
                )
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
                    DiagnosticLogger.record(
                        category = "RESERVE",
                        event = "RESERVE_ROLES_UPDATED",
                        module = "BootstrapManager",
                        fields = mapOf(
                            "activeId" to candidate.id,
                            "reserveId" to currentActive.id,
                            "promoted" to true,
                            "candidateSpeedKbps" to candidateResult.downloadSpeedKbps,
                            "previousActiveSpeedKbps" to activeResult.downloadSpeedKbps,
                            "promotionMarginPercent" to 10.0,
                            "assignmentReason" to "CANDIDATE_MORE_THAN_TEN_PERCENT_FASTER"
                        )
                    )
                    Log.i(TAG, "BETTER_CANDIDATE_PROMOTED active=${candidate.id} reserve=${currentActive.id}")
                    return true
                }
            }

            repository.setBootstrapRoles(activeId, candidate.id)
            DiagnosticLogger.record(
                category = "RESERVE",
                event = "RESERVE_ROLES_UPDATED",
                module = "BootstrapManager",
                fields = mapOf(
                    "activeId" to activeId,
                    "reserveId" to candidate.id,
                    "promoted" to false,
                    "candidateSpeedKbps" to candidateResult.downloadSpeedKbps,
                    "activeComparisonSpeedKbps" to activeResult.downloadSpeedKbps,
                    "assignmentReason" to "HEALTHY_CANDIDATE_ASSIGNED_AS_RESERVE"
                )
            )
            Log.i(TAG, "RESERVE_DISCOVERED active=$activeId reserve=${candidate.id}")
            return true
        }

        DiagnosticLogger.record(
            category = "RESERVE",
            event = "RESERVE_DISCOVERY_EXHAUSTED",
            level = "WARN",
            module = "BootstrapManager",
            fields = mapOf(
                "activeId" to activeId,
                "candidateCount" to candidates.size,
                "attemptedCandidates" to attemptedCandidates,
                "healthyCandidates" to healthyCandidates,
                "failedCandidates" to failedCandidates,
                "inconclusiveCandidates" to inconclusiveCandidates,
                "reserveAssigned" to false
            )
        )
        Log.w(TAG, "RESERVE_DISCOVERY_EXHAUSTED active=$activeId")
        return false
    }

    /**
     * Full Active health decision. Lightweight probes never call recovery or
     * mutate roles; only this isolated full-speed test may retain or recover Active.
     */
    suspend fun checkActiveHealthFullTest(
        expectedActiveId: String
    ): XrayTestResult? {
        if (service.activeConfigId != expectedActiveId) {
            DiagnosticLogger.record(
                category = "ACTIVE", event = "ACTIVE_FULL_TEST_SKIPPED_STALE",
                module = "BootstrapManager",
                fields = mapOf("expectedActiveId" to expectedActiveId, "currentActiveId" to service.activeConfigId)
            )
            return null
        }
        val active = dao.getConfigById(expectedActiveId)
        if (active == null) {
            recoverActive(expectedActiveId, "ACTIVE_CONFIG_MISSING_DURING_FULL_TEST")
            return null
        }

        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_LIGHTWEIGHT_ESCALATED_TO_FULL_TEST",
            module = "BootstrapManager",
            fields = mapOf("activeId" to expectedActiveId, "testType" to TEST_TYPE_ACTIVE_COMPARISON)
        )
        val result = testConfigWithBoundedRetry(
            active,
            testType = TEST_TYPE_ACTIVE_COMPARISON,
            fixedThreshold = COMPARISON_THRESHOLD_KBPS
        )
        if (result.isCancelled) throw CancellationException(result.reason)
        if (service.activeConfigId != expectedActiveId) {
            DiagnosticLogger.record(
                category = "ACTIVE", event = "ACTIVE_FULL_TEST_RESULT_IGNORED_STALE",
                module = "BootstrapManager",
                fields = mapOf("testedActiveId" to expectedActiveId, "currentActiveId" to service.activeConfigId,
                    "status" to result.status)
            )
            return result
        }

        persistLocalOutcome(expectedActiveId, result)
        if (isFullRolePass(result)) {
            DiagnosticLogger.record(
                category = "ACTIVE", event = "ACTIVE_FULL_TEST_PASSED_ROLE_PRESERVED",
                module = "BootstrapManager",
                fields = mapOf("activeId" to expectedActiveId, "status" to result.status,
                    "speedKbps" to result.downloadSpeedKbps, "minimumKbps" to MINIMUM_ACTIVE_SPEED_KBPS)
            )
            return result
        }

        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_FULL_TEST_NOT_PASS_RECOVERY_STARTED",
            level = "WARN", module = "BootstrapManager",
            fields = mapOf("activeId" to expectedActiveId, "status" to result.status,
                "speedKbps" to result.downloadSpeedKbps, "directHealthy" to result.directHealthy,
                "reason" to result.reason)
        )
        recoverActive(expectedActiveId, "ACTIVE_FULL_TEST_${result.status}")
        return result
    }
    /**
     * Full-test fallback for a Reserve that failed its lightweight probe while
     * the direct path was healthy. This intentionally does not run an Active
     * comparison when the Reserve Full Test passes: the role remains unchanged.
     *
     * Any non-PASS Full Test starts Reverse recovery; cancellation/stale results do not.
     */
    suspend fun checkReserveHealthFullTest(
        expectedReserveId: String
    ): XrayTestResult? {
        val stateBefore = repository.getBootstrapState()
        if (stateBefore.reserveConfigId != expectedReserveId) {
            Log.i(
                TAG,
                "RESERVE_FULL_TEST_SKIPPED staleRequest=true expected=$expectedReserveId current=${stateBefore.reserveConfigId}"
            )
            return null
        }

        val reserve = dao.getConfigById(expectedReserveId)
        if (reserve == null) {
            repository.setBootstrapRoles(service.activeConfigId, null)
            Log.w(TAG, "RESERVE_FULL_TEST_CONFIG_MISSING id=$expectedReserveId")
            discoverReserve(excludedIds = setOf(expectedReserveId))
            return null
        }

        DiagnosticLogger.record(
            category = "RESERVE",
            event = "RESERVE_LIGHTWEIGHT_FAILURE_FULL_TEST_STARTED",
            module = "BootstrapManager",
            fields = mapOf("reserveId" to expectedReserveId)
        )

        val result = testConfigWithBoundedRetry(
            reserve,
            testType = TEST_TYPE_RESERVE_COMPARISON,
            fixedThreshold = COMPARISON_THRESHOLD_KBPS
        )
        if (result.isCancelled) throw CancellationException(result.reason)

        val stateAfter = repository.getBootstrapState()
        if (stateAfter.reserveConfigId != expectedReserveId) {
            Log.w(
                TAG,
                "RESERVE_FULL_TEST_RESULT_IGNORED roleChanged=true tested=$expectedReserveId current=${stateAfter.reserveConfigId}"
            )
            return result
        }

        persistLocalOutcome(expectedReserveId, result)
        if (isFullRolePass(result)) {
            Log.i(
                TAG,
                "RESERVE_FULL_TEST_PASSED keepReserve=true id=$expectedReserveId status=${result.status} speed=${result.downloadSpeedKbps}"
            )
            DiagnosticLogger.record(
                category = "RESERVE",
                event = "RESERVE_FULL_TEST_PASSED",
                module = "BootstrapManager",
                fields = mapOf(
                    "reserveId" to expectedReserveId,
                    "status" to result.status,
                    "speedKbps" to result.downloadSpeedKbps,
                    "rolePreserved" to true
                )
            )
            return result
        }

        Log.w(
            TAG,
            "RESERVE_FULL_TEST_NOT_PASS_RECOVERY_STARTED id=$expectedReserveId status=${result.status} " +
                "directHealthy=${result.directHealthy}; replacingReserve=true"
        )
        DiagnosticLogger.record(
            category = "RESERVE", event = "REVERSE_FULL_TEST_NOT_PASS_RECOVERY_STARTED",
            level = "WARN", module = "BootstrapManager",
            fields = mapOf("reserveId" to expectedReserveId, "status" to result.status,
                "speedKbps" to result.downloadSpeedKbps, "directHealthy" to result.directHealthy,
                "reason" to result.reason)
        )
        repository.setBootstrapRoles(
            activeConfigId = service.activeConfigId,
            reserveConfigId = null
        )
        discoverReserve(excludedIds = setOf(expectedReserveId))
        return result
    }

    /**
     * Legacy combined Reserve validation path. The five-second monitor uses
     * checkReserveHealthFullTest() only after a failed lightweight Reserve probe.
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
        val activeId = service.activeConfigId ?: return false
        val reserveId = state.reserveConfigId ?: return discoverReserve()
        val reserve = dao.getConfigById(reserveId)

        if (reserve == null) {
            repository.setBootstrapRoles(activeId, null)
            return discoverReserve()
        }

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
            level = if (isFullRolePass(reserveResult)) "INFO" else "WARN",
            module = "BootstrapManager", message = reserveResult.reason.orEmpty(),
            fields = mapOf(
                "reserveId" to reserveId,
                "status" to reserveResult.status,
                "speedKbps" to reserveResult.downloadSpeedKbps,
                "directHealthy" to reserveResult.directHealthy,
                "healthy" to isFullRolePass(reserveResult),
                "thresholdKbps" to comparisonThresholdKbps
            )
        )
        if (isNetworkUnavailable(reserveResult)) {
            Log.w(TAG, "RESERVE_HEALTH_NETWORK_UNKNOWN keepReserve=true id=$reserveId")
            return false
        }

        persistLocalOutcome(reserveId, reserveResult)
        if (!isFullRolePass(reserveResult)) {
            repository.setBootstrapRoles(activeId, null)
            Log.w(TAG, "RESERVE_CONFIRMED_UNHEALTHY id=$reserveId status=${reserveResult.status}")
            return discoverReserve(excludedIds = setOf(reserveId))
        }

        val networkAfterReserve = directNetworkFingerprint()
        if (networkAfterReserve == null || networkAfterReserve != comparisonNetworkBefore) {
            Log.w(TAG, "RESERVE_COMPARISON_INVALID networkChangedOrUnknown=true id=$reserveId")
            return true
        }

        val currentActive = dao.getConfigById(activeId) ?: return false
        val activeResult = activeHealthResult ?: testConfigWithBoundedRetry(
            currentActive,
            testType = TEST_TYPE_ACTIVE_COMPARISON,
            fixedThreshold = COMPARISON_THRESHOLD_KBPS
        )

        if (activeResult.isCancelled) throw CancellationException(activeResult.reason)
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_COMPARISON_RESULT",
            level = if (isFullRolePass(activeResult)) "INFO" else "WARN",
            module = "BootstrapManager", message = activeResult.reason.orEmpty(),
            fields = mapOf(
                "activeId" to activeId,
                "status" to activeResult.status,
                "speedKbps" to activeResult.downloadSpeedKbps,
                "directHealthy" to activeResult.directHealthy,
                "healthReused" to (activeHealthResult != null)
            )
        )
        if (isNetworkUnavailable(activeResult)) return true

        if (activeHealthResult == null) {
            persistLocalOutcome(activeId, activeResult)
        }
        if (!isFullRolePass(activeResult)) {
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
                    "testedAt=${bestGeneral.lastGeneralValidAt}; " +
                    "threeWayComparisonMustBeScheduledAtOptimizationPriority=true"
            )
        }

        return true
    }

    /**
     * Tests one due General config. The caller can enqueue a three-way comparison
     * as a separate, higher-priority operation when a healthy candidate is found.
     */
    suspend fun testNextGeneralCandidate(): GeneralScanResult =
        testNextGeneralCandidates(maxCandidates = 1).firstOrNull() ?: GeneralScanResult()

    /** Select two distinct due configs first, then run them concurrently on A/B. */
    suspend fun testNextGeneralCandidates(maxCandidates: Int = 2): List<GeneralScanResult> {
        require(maxCandidates in 1..2) { "General batch size must be 1 or 2" }
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_CANDIDATE_BATCH_STARTED",
            module = "BootstrapManager",
            fields = mapOf("maxCandidates" to maxCandidates,
                "workerPoolCapacity" to 2, "selectionMode" to "RESERVE_BEFORE_DISPATCH")
        )
        if (reserveDiscoveryInProgress.get()) {
            DiagnosticLogger.record(
                category = "GENERAL", event = "GENERAL_BATCH_DEFERRED",
                level = "INFO", module = "BootstrapManager",
                fields = mapOf("reason" to "RESERVE_DISCOVERY_IN_PROGRESS")
            )
            return listOf(GeneralScanResult(networkUnavailable = true))
        }
        // Managed Active/Reserve configs are intentionally eligible for
        // General measurements too. Lightweight health uses separate lanes and
        // must not make a role config invisible to the General inventory.
        val cutoff = System.currentTimeMillis() - GENERAL_RETEST_INTERVAL_MS
        val candidates = dao.getGeneralTestCandidates(cutoff)
            .asSequence()
            .filter { repository.isSupportedConfig(it.config) }
            .filter { !ConfigFullTestRegistry.isInFlight(it.id) }
            .filter { generalCandidateReservations.add(it.id) }
            .take(maxCandidates)
            .toList()

        if (candidates.isEmpty()) {
            val dueCandidates = dao.getGeneralTestCandidates(cutoff)
                .count { repository.isSupportedConfig(it.config) }
            val deferred = dueCandidates > 0
            DiagnosticLogger.record(
                category = "GENERAL",
                event = if (deferred) "GENERAL_CANDIDATE_BATCH_DEFERRED_IN_FLIGHT"
                    else "GENERAL_CANDIDATE_BATCH_EMPTY",
                module = "BootstrapManager",
                fields = mapOf("maxCandidates" to maxCandidates,
                    "dueCandidateCount" to dueCandidates,
                    "reason" to if (deferred) "ALL_DUE_CANDIDATES_ALREADY_IN_FLIGHT_OR_RESERVED"
                        else "NO_DUE_CANDIDATE")
            )
            return if (deferred) listOf(GeneralScanResult(deferred = true)) else emptyList()
        }

        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_CANDIDATE_BATCH_RESERVED",
            module = "BootstrapManager",
            fields = mapOf("candidateIds" to candidates.map { it.id },
                "candidateCount" to candidates.size,
                "parallelDispatch" to (candidates.size > 1))
        )
        return try {
            coroutineScope {
                candidates.map { candidate ->
                    async {
                        try {
                            testGeneralCandidate(candidate)
                        } finally {
                            generalCandidateReservations.remove(candidate.id)
                        }
                    }
                }.awaitAll()
            }
        } finally {
            candidates.forEach { generalCandidateReservations.remove(it.id) }
            DiagnosticLogger.record(
                category = "GENERAL", event = "GENERAL_CANDIDATE_BATCH_FINISHED",
                module = "BootstrapManager",
                fields = mapOf("candidateIds" to candidates.map { it.id },
                    "candidateCount" to candidates.size)
            )
        }
    }

    private suspend fun testGeneralCandidate(candidate: ConfigEntity): GeneralScanResult {
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_CANDIDATE_TEST_STARTED",
            module = "BootstrapManager",
            fields = mapOf("configId" to candidate.id)
        )
        val result = testConfigWithBoundedRetry(
            candidate,
            testType = TEST_TYPE_GENERAL,
            fixedThreshold = null
        )

        if (result.isCancelled) throw CancellationException(result.reason)
        if (isNetworkUnavailable(result)) {
            Log.w(TAG, "GENERAL_SCAN_PAUSED networkUnavailable=true id=${candidate.id}")
            return GeneralScanResult(configId = candidate.id, networkUnavailable = true)
        }

        val roleState = repository.getBootstrapState()
        val isManagedRole = candidate.id in setOfNotNull(
            service.activeConfigId,
            roleState.activeConfigId,
            roleState.reserveConfigId
        )
        repository.recordTestResult(
            configId = candidate.id,
            result = result,
            isGeneralTest = true,
            protectManagedRole = isManagedRole
        )
        val healthy = isHealthy(result)
        Log.i(TAG, "GENERAL_SCAN_RESULT id=${candidate.id} status=${result.status} healthy=$healthy")
        DiagnosticLogger.record(
            category = "GENERAL", event = "GENERAL_SCAN_RESULT",
            level = if (healthy) "INFO" else "WARN",
            module = "BootstrapManager", message = result.reason.orEmpty(),
            fields = mapOf(
                "configId" to candidate.id, "status" to result.status,
                "speedKbps" to result.downloadSpeedKbps,
                "directHealthy" to result.directHealthy, "healthy" to healthy,
                "managedRoleCandidate" to isManagedRole,
                "roleDeletionProtected" to isManagedRole
            )
        )
        return GeneralScanResult(candidate.id, healthy)
    }

    suspend fun findBestGeneralCandidateForPeriodicComparison(): String? {
        val state = repository.getBootstrapState()
        val activeId = service.activeConfigId ?: return null
        val reserveId = state.reserveConfigId ?: return null
        if (state.activeConfigId != activeId) return null
        return findBestRecentlyTestedGeneral(setOf(activeId, reserveId))?.id
    }

    suspend fun findCompetitiveGeneralCandidateForOptimization(): String? {
        val activeId = service.activeConfigId ?: return null
        val reserveId = repository.getBootstrapState().reserveConfigId ?: return null
        val candidate = findBestRecentlyTestedGeneral(
            excludedIds = setOf(activeId, reserveId)
        ) ?: return null
        return candidate.id.takeIf { shouldOptimizeThreeWay(it) }
    }

    /**
     * Avoid expensive three-way retests unless the latest Full Test snapshots
     * for both managed roles are recent and the General result outranks at
     * least one of them. optimizeThreeWay() then re-measures all three atomically.
     */
    suspend fun shouldOptimizeThreeWay(generalCandidateId: String): Boolean {
        fun reject(reason: String, fields: Map<String, Any?> = emptyMap()): Boolean {
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_CANDIDATE_REJECTED",
                level = "DEBUG",
                module = "BootstrapManager",
                fields = mapOf("candidateId" to generalCandidateId, "reason" to reason) + fields
            )
            return false
        }

        val state = repository.getBootstrapState()
        val activeId = service.activeConfigId ?: state.activeConfigId
            ?: return reject("ACTIVE_ROLE_MISSING")
        val reserveId = state.reserveConfigId ?: return reject("RESERVE_ROLE_MISSING",
            mapOf("activeId" to activeId))
        if (generalCandidateId == activeId || generalCandidateId == reserveId) {
            return reject("CANDIDATE_IS_MANAGED_ROLE",
                mapOf("activeId" to activeId, "reserveId" to reserveId))
        }

        val active = dao.getConfigById(activeId)
            ?: return reject("ACTIVE_CONFIG_NOT_FOUND", mapOf("activeId" to activeId))
        val reserve = dao.getConfigById(reserveId)
            ?: return reject("RESERVE_CONFIG_NOT_FOUND", mapOf("reserveId" to reserveId))
        val general = dao.getConfigById(generalCandidateId)
            ?: return reject("GENERAL_CONFIG_NOT_FOUND")

        val now = System.currentTimeMillis()
        fun hasFreshFullTest(config: ConfigEntity): Boolean {
            val testedAt = config.lastTestedAt ?: return false
            val status = config.lastOverallTestStatus?.uppercase()
            val speed = config.downloadSpeedKbps
            return now - testedAt in 0..GENERAL_RETEST_INTERVAL_MS &&
                (status == "PASS" || status == "SLOW") &&
                speed != null && speed.isFinite() && speed >= MINIMUM_ACTIVE_SPEED_KBPS
        }
        val activeFresh = hasFreshFullTest(active)
        val reserveFresh = hasFreshFullTest(reserve)
        if (!activeFresh || !reserveFresh) {
            return reject(
                "MANAGED_ROLE_FULL_TEST_NOT_FRESH_OR_HEALTHY",
                mapOf("activeId" to activeId, "activeFresh" to activeFresh,
                    "activeStatus" to active.lastOverallTestStatus,
                    "activeSpeedKbps" to active.downloadSpeedKbps,
                    "activeTestedAt" to active.lastTestedAt,
                    "reserveId" to reserveId, "reserveFresh" to reserveFresh,
                    "reserveStatus" to reserve.lastOverallTestStatus,
                    "reserveSpeedKbps" to reserve.downloadSpeedKbps,
                    "reserveTestedAt" to reserve.lastTestedAt)
            )
        }

        val activeSnapshot = XrayTestResult(
            status = active.lastOverallTestStatus ?: "INCONCLUSIVE",
            downloadSpeedKbps = active.downloadSpeedKbps
        )
        val reserveSnapshot = XrayTestResult(
            status = reserve.lastOverallTestStatus ?: "INCONCLUSIVE",
            downloadSpeedKbps = reserve.downloadSpeedKbps
        )
        val generalHealthy = general.lastGeneralValidStatus in setOf("PASS", "SLOW") &&
            general.lastGeneralTestStatus in setOf("PASS", "SLOW") &&
            general.lastGeneralTestAt != null &&
            general.lastGeneralTestAt == general.lastGeneralValidAt
        val generalSpeed = general.lastGeneralDownloadSpeedKbps
        val beatsActive = isGeneralBetterThanResult(general, activeSnapshot)
        val beatsReserve = isGeneralBetterThanResult(general, reserveSnapshot)
        val competitive = beatsActive || beatsReserve

        DiagnosticLogger.record(
            category = "OPTIMIZATION",
            event = "THREE_WAY_CANDIDATE_EVALUATED",
            level = if (competitive) "INFO" else "DEBUG",
            module = "BootstrapManager",
            fields = mapOf(
                "candidateId" to generalCandidateId,
                "generalHealthyAndFresh" to generalHealthy,
                "generalStatus" to general.lastGeneralValidStatus,
                "generalAttemptStatus" to general.lastGeneralTestStatus,
                "generalSpeedKbps" to generalSpeed,
                "generalTestedAt" to general.lastGeneralTestAt,
                "generalValidAt" to general.lastGeneralValidAt,
                "activeId" to activeId,
                "activeStatus" to active.lastOverallTestStatus,
                "activeSpeedKbps" to active.downloadSpeedKbps,
                "activeTestedAt" to active.lastTestedAt,
                "beatsActive" to beatsActive,
                "reserveId" to reserveId,
                "reserveStatus" to reserve.lastOverallTestStatus,
                "reserveSpeedKbps" to reserve.downloadSpeedKbps,
                "reserveTestedAt" to reserve.lastTestedAt,
                "beatsReserve" to beatsReserve,
                "competitive" to competitive
            )
        )
        return competitive
    }

    /**
     * One indivisible comparison task: Active, Reserve, General candidate.
     * All use the same threshold and the same test path. A network change
     * invalidates the entire comparison and leaves roles untouched.
     */
    suspend fun optimizeThreeWay(generalCandidateId: String): Boolean {
        fun abort(reason: String, fields: Map<String, Any?> = emptyMap()): Boolean {
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_ABORTED",
                level = "WARN",
                module = "BootstrapManager",
                fields = mapOf("reason" to reason, "generalCandidateId" to generalCandidateId) + fields
            )
            return false
        }

        DiagnosticLogger.record(
            category = "OPTIMIZATION",
            event = "THREE_WAY_EXECUTION_ENTERED",
            module = "BootstrapManager",
            fields = mapOf("generalCandidateId" to generalCandidateId)
        )
        val roleSnapshot = repository.getBootstrapState()
        val activeId = service.activeConfigId ?: return abort("ACTIVE_MISSING")
        val reserveId = roleSnapshot.reserveConfigId ?: return abort("RESERVE_MISSING", mapOf("activeId" to activeId))
        if (roleSnapshot.activeConfigId != activeId) return abort("ACTIVE_ROLE_SNAPSHOT_MISMATCH", mapOf("activeId" to activeId, "storedActiveId" to roleSnapshot.activeConfigId))
        if (generalCandidateId == activeId || generalCandidateId == reserveId) return abort("GENERAL_CANDIDATE_EQUALS_MANAGED_ROLE", mapOf("activeId" to activeId, "reserveId" to reserveId))

        val configs = mutableListOf<ConfigEntity>()
        for (id in listOf(activeId, reserveId, generalCandidateId)) {
            configs.add(dao.getConfigById(id) ?: return abort("CONFIG_NOT_FOUND", mapOf("missingConfigId" to id)) )
        }
        if (configs.size != 3) return abort("THREE_CONFIG_SNAPSHOT_INCOMPLETE", mapOf("loadedCount" to configs.size))

        val networkBefore = directNetworkFingerprint()
        if (networkBefore == null) {
            Log.w(TAG, "OPTIMIZATION_SKIPPED directNetworkUnknown=true")
            return abort("DIRECT_NETWORK_UNKNOWN")
        }

        val topology = testTopology ?: return abort("THREE_WAY_TOPOLOGY_NOT_CONFIGURED")
        val epoch = topology.currentNetworkEpoch()
        val comparison = try {
            topology.runThreeWay(
                activeRequest = IndependentTestTopology.TestRequest(
                    configId = configs[0].id, config = configs[0].config,
                    kind = "THREE_WAY_ACTIVE", networkEpoch = epoch
                ),
                reverseRequest = IndependentTestTopology.TestRequest(
                    configId = configs[1].id, config = configs[1].config,
                    kind = "THREE_WAY_REVERSE", networkEpoch = epoch
                ),
                generalRequest = IndependentTestTopology.TestRequest(
                    configId = configs[2].id, config = configs[2].config,
                    kind = "THREE_WAY_GENERAL", networkEpoch = epoch
                )
            )
        } catch (error: Exception) {
            return abort("THREE_WAY_EXECUTION_FAILED", mapOf("error" to (error.message ?: error.javaClass.simpleName)))
        }
        if (!comparison.valid) {
            return abort(
                "THREE_WAY_RESULT_INVALID",
                mapOf(
                    "networkEpoch" to comparison.networkEpoch,
                    "activeStatus" to comparison.active.status,
                    "reverseStatus" to comparison.reverse.status,
                    "generalStatus" to comparison.general.status,
                    "activeWorker" to comparison.active.workerId,
                    "reverseWorker" to comparison.reverse.workerId,
                    "generalWorker" to comparison.general.workerId
                )
            )
        }

        val measured = mutableListOf<RankedMeasurement>()
        val outcomes = listOf(comparison.active, comparison.reverse, comparison.general)
        for ((index, outcome) in outcomes.withIndex()) {
            val config = configs[index]
            val result = XrayTestResult(
                status = outcome.status,
                downloadSpeedKbps = outcome.downloadKbps,
                reason = outcome.reason,
                directHealthy = true,
                slowThresholdKbps = COMPARISON_THRESHOLD_KBPS,
                engine = "HIDDIFY"
            )
            DiagnosticLogger.record(
                category = "OPTIMIZATION", event = "THREE_WAY_MEASUREMENT",
                level = "INFO", module = "BootstrapManager", message = result.reason.orEmpty(),
                fields = mapOf(
                    "configId" to config.id, "position" to index + 1,
                    "role" to listOf("ACTIVE", "REVERSE", "GENERAL")[index],
                    "workerId" to outcome.workerId,
                    "networkEpoch" to outcome.networkEpoch,
                    "status" to result.status, "speedKbps" to result.downloadSpeedKbps,
                    "directHealthy" to true, "healthy" to isHealthy(result)
                )
            )
            measured.add(RankedMeasurement(config, result))
        }

        val networkAfter = directNetworkFingerprint()
        if (networkAfter == null || networkAfter != networkBefore) {
            topology.onNetworkChanged()
            Log.w(TAG, "OPTIMIZATION_INVALID directNetworkChangedOrUnknown=true before=$networkBefore after=$networkAfter")
            return abort("FINAL_DIRECT_NETWORK_CHANGED_OR_UNKNOWN", mapOf("networkBefore" to networkBefore, "networkAfter" to networkAfter))
        }

        // Persist only after every measurement and the final network identity
        // have been validated. A partial comparison must not contaminate history.
        for (measurement in measured) {
            persistLocalOutcome(measurement.config.id, measurement.result)
        }

        // Healthy PASS/SLOW measurements rank first; failed/inconclusive and
        // below-minimum measurements stay at the end in their original order.
        val ranked = measured.sortedWith(Comparator { left, right ->
            when {
                left.healthy && !right.healthy -> -1
                !left.healthy && right.healthy -> 1
                !left.healthy && !right.healthy -> 0
                left.statusRank != right.statusRank -> left.statusRank.compareTo(right.statusRank)
                else -> right.speed.compareTo(left.speed)
            }
        })
        if (ranked.size != 3) return abort("RANKED_MEASUREMENT_COUNT_INVALID", mapOf("rankedCount" to ranked.size))
        val activeMeasurement = measured.firstOrNull { it.config.id == activeId } ?: return abort("ACTIVE_MEASUREMENT_MISSING", mapOf("activeId" to activeId))
        // A failed/inconclusive measurement must never be assigned to either
        // managed role. If no candidate passed the status gate, leave roles
        // untouched so the existing recovery path can handle the outage.
        val winner = ranked.firstOrNull { it.healthy } ?: run {
            Log.w(TAG, "OPTIMIZATION_NO_ROLE_ELIGIBLE_CANDIDATE allThreeFailedOrInconclusive=true")
            return abort("NO_HEALTHY_CANDIDATE", mapOf("measuredCount" to measured.size))
        }
        val promoteWinner = winner.config.id != activeId &&
            (!activeMeasurement.healthy || winner.speed > activeMeasurement.speed * 1.10)
        val finalActive = if (promoteWinner) winner.config else activeMeasurement.config
        val finalReserve = ranked.firstOrNull {
            it.config.id != finalActive.id && it.healthy
        }?.config
        val finalGeneral = ranked.firstOrNull {
            it.config.id != finalActive.id && it.config.id != finalReserve?.id
        }?.config

        DiagnosticLogger.record(
            category = "OPTIMIZATION", event = "THREE_WAY_RANKING_COMPLETED",
            module = "BootstrapManager",
            fields = mapOf(
                "originalActiveId" to activeId, "rankedWinnerId" to winner.config.id,
                "activePromoted" to promoteWinner, "activeImprovementThresholdPercent" to 10,
                "activeSpeedKbps" to activeMeasurement.speed, "winnerSpeedKbps" to winner.speed,
                "newActiveId" to finalActive.id, "newReserveId" to finalReserve?.id,
                "generalId" to finalGeneral?.id,
                "rankedCandidates" to ranked.map {
                    mapOf("configId" to it.config.id, "status" to it.result.status,
                        "speedKbps" to it.result.downloadSpeedKbps, "healthy" to it.healthy)
                }
            )
        )

        return withContext(NonCancellable) {
            val latestState = repository.getBootstrapState()
            if (latestState.activeConfigId != roleSnapshot.activeConfigId ||
                latestState.reserveConfigId != roleSnapshot.reserveConfigId ||
                latestState.updatedAt != roleSnapshot.updatedAt ||
                service.activeConfigId != activeId) {
                Log.w(TAG, "OPTIMIZATION_ROLE_COMMIT_REJECTED staleRoleSnapshot=true")
                return@withContext abort("ROLE_SNAPSHOT_CHANGED_BEFORE_COMMIT", mapOf("activeId" to activeId, "reserveId" to reserveId))
            }
            if (promoteWinner) {
                val switched = service.switchActiveConfig(
                    newConfig = winner.config, allowBootstrapSwitch = true,
                    allowFormerActiveAsReserve = false, persistBootstrapRoles = false
                )
                if (!switched) {
                    Log.e(TAG, "OPTIMIZATION_ACTIVE_CORE_SWITCH_FAILED candidate=${winner.config.id}")
                    return@withContext abort("ACTIVE_CORE_SWITCH_FAILED", mapOf("candidateId" to winner.config.id))
                }
            }
            val committed = repository.compareAndSetBootstrapRoles(
                expectedActiveConfigId = roleSnapshot.activeConfigId,
                expectedReserveConfigId = roleSnapshot.reserveConfigId,
                expectedUpdatedAt = roleSnapshot.updatedAt,
                activeConfigId = finalActive.id, reserveConfigId = finalReserve?.id
            )
            if (!committed) {
                DiagnosticLogger.record(
                    category = "OPTIMIZATION",
                    event = "THREE_WAY_ABORTED",
                    level = "WARN",
                    module = "BootstrapManager",
                    fields = mapOf(
                        "reason" to "ROLE_COMPARE_AND_SET_FAILED",
                        "generalCandidateId" to generalCandidateId,
                        "activeId" to activeId,
                        "reserveId" to reserveId
                    )
                )
                // Another Health/Recovery/Bootstrap writer changed the role
                // snapshot after our measurement. The Core switch may already
                // have happened, so reconcile runtime to the latest persisted
                // Active instead of leaving DB and Core on different configs.
                val currentState = repository.getBootstrapState()
                val persistedActiveId = currentState.activeConfigId
                var runtimeReconciled = persistedActiveId == service.activeConfigId

                if (!runtimeReconciled) {
                    runtimeReconciled = if (persistedActiveId.isNullOrBlank()) {
                        service.clearActiveForRecovery(
                            reason = "OPTIMIZATION_ROLE_CAS_REJECTED_PERSISTED_ACTIVE_NULL"
                        )
                    } else {
                        val persistedActive = dao.getConfigById(persistedActiveId)
                        if (persistedActive == null) {
                            service.clearActiveForRecovery(
                                reason = "OPTIMIZATION_ROLE_CAS_REJECTED_PERSISTED_ACTIVE_MISSING"
                            )
                        } else {
                            service.switchActiveConfig(
                                newConfig = persistedActive,
                                allowPersistedCandidate = true,
                                allowFormerActiveAsReserve = false
                            )
                        }
                    }
                }

                val stateAfterReconcile = repository.getBootstrapState()
                val aligned = runtimeReconciled &&
                    service.activeConfigId == stateAfterReconcile.activeConfigId
                Log.w(
                    TAG,
                    "OPTIMIZATION_ROLE_COMMIT_REJECTED compareAndSet=false " +
                        "persistedActive=$persistedActiveId runtimeActive=${service.activeConfigId} " +
                        "runtimeReconciled=$runtimeReconciled aligned=$aligned"
                )
                return@withContext false
            }
            Log.i(TAG, "OPTIMIZATION_ROLES_COMMITTED active=${finalActive.id} reserve=${finalReserve?.id} general=${finalGeneral?.id} rankedWinner=${winner.config.id} promoted=$promoteWinner")
            true
        }
    }
    private suspend fun switchAndVerify(
        candidate: ConfigEntity,
        reserveAfterSwitch: ConfigEntity?,
        fallbackActive: ConfigEntity?
    ): SwitchOutcome {
        val previousActiveId = service.activeConfigId
        val switchAndVerifyCandidate: suspend () -> SwitchOutcome = {
            ConfigFullTestRegistry.withGuard(
                candidate.id,
                "POST_SWITCH_VERIFY"
            ) {
                switchAndVerifyGuarded(candidate, reserveAfterSwitch, fallbackActive)
            }
        }
        return if (previousActiveId.isNullOrBlank() || previousActiveId == candidate.id) {
            switchAndVerifyCandidate()
        } else {
            ConfigFullTestRegistry.withGuard(previousActiveId, "ACTIVE_SWITCH_OLD_ROLE") {
                switchAndVerifyCandidate()
            }
        }
    }

    private suspend fun switchAndVerifyGuarded(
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
            repository.setBootstrapRoles(candidate.id, reserveAfterSwitch?.id)
            return SwitchOutcome.UNVERIFIED
        }

        // The candidate has already passed its full isolated test before
        // this switch. Post-switch validation is infrastructure/data-plane
        // readiness only; a lightweight route probe must never decide roles.
        val routeVerified = service.awaitActiveTunnelReady() &&
            (!service.isHiddifyEngineActive() || service.verifyHiddifyActiveDataPlane())

        if (service.activeConfigId != candidate.id) return SwitchOutcome.FAILED

        if (routeVerified) {
            repository.setBootstrapRoles(candidate.id, reserveAfterSwitch?.id)
            Log.i(TAG, "POST_SWITCH_DATA_PLANE_VERIFIED active=${candidate.id}; roleDecisionFromFullTest=true")
            DiagnosticLogger.record(
                category = "SWITCH", event = "ACTIVE_SWITCH_POST_DATA_PLANE_VERIFIED",
                module = "BootstrapManager",
                fields = mapOf(
                    "activeId" to candidate.id,
                    "fullCandidateTestPassedBeforeSwitch" to true,
                    "lightweightProbeCanChangeRole" to false,
                    "routeVerified" to true
                )
            )
            return SwitchOutcome.VERIFIED
        }

        // Do not let a post-switch lightweight/data-plane check replace the
        // full-test decision. Keep the candidate and let its full health lane
        // make the next config decision.
        repository.setBootstrapRoles(candidate.id, reserveAfterSwitch?.id)
        Log.w(TAG, "POST_SWITCH_DATA_PLANE_UNCONFIRMED active=${candidate.id}; keepingRole=true fullTestOwnsRecovery=true")
        DiagnosticLogger.record(
            category = "SWITCH", event = "ACTIVE_SWITCH_POST_DATA_PLANE_UNCONFIRMED",
            level = "WARN", module = "BootstrapManager",
            fields = mapOf(
                "activeId" to candidate.id,
                "fullCandidateTestPassedBeforeSwitch" to true,
                "routeVerified" to false,
                "rolePreserved" to true
            )
        )
        return SwitchOutcome.UNVERIFIED
    }

    /**
     * First-ever connection ranking: Backend's latest PASS measurement.
     * Speed contributes 60 points and recency contributes 40 points (24h half-life).
     */
    private suspend fun rankedInitialSubscriptionCandidates(
        excludedIds: Set<String>
    ): List<ConfigEntity> {
        val ranked = dao.getAllConfigs()
            .filter { it.id !in excludedIds && repository.isSupportedConfig(it.config) }
            .sortedWith(
                compareBy<ConfigEntity> { it.backendRank ?: Int.MAX_VALUE }
                    .thenBy { it.addedAt }
                    .thenBy { it.id }
            )

        ranked.take(10).forEachIndexed { index, config ->
            Log.i(
                TAG,
                "INITIAL_SUBSCRIPTION_CANDIDATE_SCORE rank=${index + 1} " +
                    "id=${config.id} feedRank=${config.backendRank}"
            )
        }
        return ranked
    }

    private suspend fun findBestRecentlyTestedGeneral(
        excludedIds: Set<String>
    ): ConfigEntity? {
        val cutoff = System.currentTimeMillis() - GENERAL_RETEST_INTERVAL_MS
        return dao.getAllConfigs()
            .asSequence()
            .filter { it.id !in excludedIds }
            .filter { it.lastGeneralValidAt != null && it.lastGeneralValidAt >= cutoff }
            .filter { it.lastGeneralValidStatus in setOf("PASS", "SLOW") }
            // A retained previous PASS/SLOW sample is not a healthy General
            // candidate after a more recent config-specific FAIL/INCONCLUSIVE.
            .filter {
                it.lastGeneralTestStatus in setOf("PASS", "SLOW") &&
                    it.lastGeneralTestAt != null &&
                    it.lastGeneralTestAt == it.lastGeneralValidAt
            }
            .filter {
                it.lastGeneralDownloadSpeedKbps?.let { speed ->
                    speed.isFinite() && speed >= MINIMUM_ACTIVE_SPEED_KBPS
                } == true
            }
            .sortedWith(
                compareBy<ConfigEntity> {
                    if (it.lastGeneralValidStatus in setOf("PASS", "SLOW")) 0 else 2
                }.thenByDescending { it.lastGeneralDownloadSpeedKbps ?: 0.0 }
                    .thenByDescending { it.lastGeneralValidAt ?: 0L }
            )
            .firstOrNull()
    }

    private fun isGeneralBetterThanResult(
        general: ConfigEntity,
        measured: XrayTestResult
    ): Boolean {
        val generalHealthy = general.lastGeneralValidStatus in setOf("PASS", "SLOW")
        val measuredHealthy = !measured.isFailed && !measured.isInconclusive &&
            !measured.isCancelled &&
            measured.downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_ACTIVE_SPEED_KBPS
            } == true
        if (!generalHealthy || !measuredHealthy) return false
        val generalSpeed = general.lastGeneralDownloadSpeedKbps
            ?.takeIf { it.isFinite() && it >= MINIMUM_ACTIVE_SPEED_KBPS } ?: return false
        val measuredSpeed = measured.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it >= MINIMUM_ACTIVE_SPEED_KBPS } ?: return false
        // Trigger a full three-way recheck on any strict improvement.
        // Active promotion itself retains its separate 10% anti-flapping margin.
        return generalSpeed > measuredSpeed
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
                    it >= MINIMUM_ACTIVE_SPEED_KBPS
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

            val statusRank = when {
                (status == "PASS" || status == "SLOW") && speed != null -> 0
                status == null -> 1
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
                    .thenByDescending {
                        if (it.statusRank <= 1) {
                            it.weightedScore
                        } else {
                            Double.NEGATIVE_INFINITY
                        }
                    }
                    // Rotate failures oldest-first; do not repeatedly retry
                    // one just-failed config ahead of untouched candidates.
                    .thenBy {
                        if (it.statusRank == 2) {
                            it.testedAt ?: Long.MIN_VALUE
                        } else {
                            0L
                        }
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
    ): XrayTestResult = ConfigFullTestRegistry.withGuard(
        config.id,
        "FULL_CONFIG:$testType"
    ) {
        testConfigWithBoundedRetryGuarded(config, testType, fixedThreshold)
    }

    private suspend fun testViaIndependentLane(
        config: ConfigEntity,
        testType: String
    ): XrayTestResult {
        val topology = testTopology ?: throw IllegalStateException("Independent test topology is unavailable")
        val epoch = topology.currentNetworkEpoch()
        val request = IndependentTestTopology.TestRequest(
            configId = config.id,
            config = config.config,
            kind = testType,
            networkEpoch = epoch
        )
        val networkBefore = directNetworkFingerprint()
        val outcome = when {
            testType.contains("RESERVE", ignoreCase = true) -> topology.runReverse(request)
            testType.contains("ACTIVE", ignoreCase = true) ||
                testType.contains("BOOTSTRAP", ignoreCase = true) ->
                topology.runPriorityFull(request)
            else -> topology.runGeneral(request)
        }
        val networkAfter = directNetworkFingerprint()
        if (networkBefore == null || networkAfter == null || networkAfter != networkBefore) {
            topology.onNetworkChanged()
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "NETWORK_CHANGED_DURING_TEST",
                directHealthy = false,
                engine = "HIDDIFY"
            )
        }
        // A stable validated non-VPN Network fingerprint before/after this
        // isolated Core test is the direct-path baseline. Active throughput
        // itself is measured by the dedicated Hiddify worker, not app sockets.
        val directHealthy = true
        return XrayTestResult(
            status = outcome.status,
            downloadSpeedKbps = outcome.downloadKbps,
            pingMs = outcome.latencyMs,
            reason = outcome.reason,
            directHealthy = directHealthy,
            slowThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
            engine = "HIDDIFY",
            target1TransferElapsedMs = (outcome.completedAtMs - outcome.startedAtMs).coerceAtLeast(0L)
        )
    }

    private suspend fun testConfigWithBoundedRetryGuarded(
        config: ConfigEntity,
        testType: String,
        fixedThreshold: Double?
    ): XrayTestResult {
        val threshold = fixedThreshold ?: slowThreshold(config)
        if (testTopology != null) {
            val first = testViaIndependentLane(config, testType)
            if (
                first.isPassed || first.isSlow || first.isCancelled ||
                isNetworkUnavailable(first) || !isRetryableTransportFailure(first)
            ) return first
            Log.w(TAG, "INDEPENDENT_LANE_RETRY id=${config.id} type=$testType status=${first.status} reason=${first.reason}")
            delay(RETRY_DELAY_MS)
            return testViaIndependentLane(config, "${testType}_RETRY")
        }
        val coordinationLockKey = if (service.activeConfigId == config.id) {
            ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
        } else {
            config.id
        }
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
            slowThresholdKbps = threshold,
            coordinationConfigId = config.id,
            coordinationLockKey = coordinationLockKey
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
            slowThresholdKbps = threshold,
            coordinationConfigId = config.id,
            coordinationLockKey = coordinationLockKey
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
        val singBoxTestUnavailable =
            result.reason?.startsWith("SING_BOX_TEST_ENGINE_REQUIRED") == true
        if (result.isInconclusive && result.directHealthy != true && !singBoxTestUnavailable) {
            Log.d(TAG, "NETWORK_INCONCLUSIVE_NOT_PERSISTED id=$configId")
            return
        }
        repository.recordTestResult(
            configId = configId,
            result = result,
            isGeneralTest = false
        )
    }

    // Full role health requires the exact PASS verdict plus the minimum throughput.
    private fun isFullRolePass(result: XrayTestResult): Boolean =
        result.status.equals("PASS", ignoreCase = true) &&
            !result.isFailed &&
            !result.isInconclusive &&
            !result.isCancelled &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_ACTIVE_SPEED_KBPS
            } == true

    // General candidate ranking may still distinguish PASS/SLOW by measured speed.
    private fun isHealthy(result: XrayTestResult): Boolean =
        !result.isFailed &&
            !result.isInconclusive &&
            !result.isCancelled &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_ACTIVE_SPEED_KBPS
            } == true

    private fun isNetworkUnavailable(result: XrayTestResult): Boolean =
        result.isInconclusive && result.directHealthy != true

    private fun isMeaningfullyFaster(
        candidate: XrayTestResult,
        active: XrayTestResult
    ): Boolean {
        if (!isFullRolePass(candidate) || !isFullRolePass(active)) return false

        val candidateSpeed = candidate.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it >= 0.0 } ?: return false
        val activeSpeed = active.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it > 0.0 } ?: return candidateSpeed > 0.0
        return candidateSpeed > activeSpeed * 1.10
    }

    private suspend fun slowThreshold(config: ConfigEntity): Double {
        Log.d(
            TAG,
            "MINIMUM_PROXY_SPEED_REQUIRED id=${config.id} " +
                "threshold=${MINIMUM_ACTIVE_SPEED_KBPS}KB/s"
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
                .takeIf { it.isNotBlank() }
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

        private const val REQUIRED_COMPARISON_SAMPLES = 3
        private const val SLOW_THRESHOLD_FACTOR = 0.5
        private const val MINIMUM_ACTIVE_SPEED_KBPS = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
        private const val BASE_SLOW_THRESHOLD_KBPS = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
        private const val COMPARISON_THRESHOLD_KBPS = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
        private const val ACTIVE_HEALTH_TIMEOUT_MS = 120_000L
        private const val ACTIVE_TUN_EVIDENCE_MAX_BYTES = 16L * 1024L
        private const val ACTIVE_TUN_UPLOAD_EVIDENCE_MIN_BYTES = 512L
        private const val GENERAL_RETEST_INTERVAL_MS = 3_600_000L
        private const val SPEED_SAMPLE_MAX_AGE_MS = 3_600_000L
        private const val RECENCY_HALF_LIFE_MS = 24L * 60L * 60L * 1_000L
        private const val RETRY_DELAY_MS = 1_000L
        private const val MAX_CONSECUTIVE_NETWORK_UNKNOWN_BOOTSTRAP_TESTS = 2
    }
}
