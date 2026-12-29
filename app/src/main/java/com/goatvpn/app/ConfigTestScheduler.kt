package com.goatvpn.app

import android.content.Context
import android.util.Log
import com.goatvpn.app.data.ConfigDao
import com.goatvpn.app.data.ConfigEntity
import com.goatvpn.app.data.ConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground test scheduler.
 *
 * Full tests are submitted to TestCoordinator. Lightweight Active/Reserve
 * probes use the isolated XrayHealthService and never enter that queue.
 * Active and Reserve roles remain managed by BootstrapManager.
 */
class ConfigTestScheduler(
    private val service: GoatVpnService,
    private val dao: ConfigDao,
    private val repository: ConfigRepository,
    private val testClient: XrayTestClient
) {
    companion object {
        private const val TAG = "ConfigTestScheduler"

        private const val MINIMUM_ACTIVE_SPEED_KBPS = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
        private const val LOOP_DELAY_MS = 500L
        private const val TRAFFIC_MONITOR_INTERVAL_MS = 5_000L
        private const val TRAFFIC_WINDOW_MS = 5_000L
        private const val RESERVE_DISCOVERY_RETRY_MS = 180_000L
        private const val INITIAL_BOOTSTRAP_RETRY_MS = 180_000L
        private const val GENERAL_INTERVAL_MS = 3_600_000L
        private const val GENERAL_RETRY_DELAY_MS = 10_000L
        private const val THREE_WAY_COMPARISON_KEY = "THREE_WAY_PERIODIC_COMPARISON"
        private const val IPV6_SCAN_INTERVAL_MS = 3_600_000L
        private const val IPV6_RETEST_INTERVAL_MS = 86_400_000L
        private const val IPV6_INCONCLUSIVE_RETRY_MS = 3_600_000L
        private const val IPV6_TIMEOUT_MS = 90_000L
        private const val ACTIVE_HEALTH_COOLDOWN_MS = 60_000L
        private const val REQUIRED_ACTIVE_LIGHTWEIGHT_FAILURES = 2
        private const val FULL_TEST_BUSY_RETRY_MS = 30_000L
        private const val FULL_TEST_HEALTHY_RECHECK_MS = 60_000L
        private const val FULL_TEST_TRANSIENT_RETRY_MS = 60_000L
        private const val ACTIVE_PROBE_EVIDENCE_MAX_BYTES = 4L * 1024L
        private const val ACTIVE_PROBE_UPLOAD_EVIDENCE_MIN_BYTES = 512L
        private const val TRAFFIC_MISMATCH_HEALTH_COOLDOWN_MS = 60_000L
        
        // A traffic mismatch is meaningful only when there is real volume
        // on one side of the Xray TUN/proxy boundary.
        private const val MIN_DIRECTIONAL_ACTIVITY_BYTES = 16L * 1024L
        private const val MAX_UNMATCHED_DIRECTION_BYTES = 4L * 1024L
        private const val REQUIRED_SUSPICIOUS_WINDOWS = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeCoordinator = TestCoordinator(scope, preemptGlobalGate = false)
    private val reverseCoordinator = TestCoordinator(scope, preemptGlobalGate = false)
    private val generalCoordinator = TestCoordinator(scope, preemptGlobalGate = false)
    private val mainVpnPathTester = MainVpnPathTester(service.applicationContext) { service.activeConfigId }
    private val testTopology = GoatTestTopologyFactory.create(
        service.applicationContext,
        mainVpnPathTester::test
    )
    private val bootstrapManager = BootstrapManager(
        service = service,
        dao = dao,
        repository = repository,
        testClient = testClient,
        testTopology = testTopology
    )
    private val healthClient = XrayHealthClient(service.applicationContext)
    private val healthStatePrefs = service.applicationContext.getSharedPreferences(
        "goatvpn_health_monitor",
        Context.MODE_PRIVATE
    )

    private val healthStateLock = Any()
    private var activeFullTestInFlightId: String? = null
    private var reserveFullTestInFlightId: String? = null
    private var activeFullTestRetryConfigId: String? = null
    private var reserveFullTestRetryConfigId: String? = null
    private var activeFullTestRetryAtMs = 0L
    private var reserveFullTestRetryAtMs = 0L
    private var activeProbeFailureConfigId: String? = null
    private var activeProbeFailureStreak = 0
    private var activeBlockedUntilChangeId: String? = null
    private var reserveBlockedUntilChangeId: String? = null
    private var nextDualHealthRole = "ACTIVE"
    private var lastObservedReserveId: String? = null
    private var reserveRoleInitialized = false
    @Volatile
    private var forceActiveProbeRequested = false

    private val schedulingLock = Any()
    private val scheduledKeys = mutableSetOf<String>()
    private val ipv6Queue = ArrayDeque<String>()

    private var schedulerJob: Job? = null
    private var trafficMonitorJob: Job? = null
    private var healthMonitorJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var generalScanPending = false

    private var nextInitialBootstrapAt = 0L
    private var nextReserveDiscoveryAt = 0L
    private var nextGeneralAt = 0L
    private var nextWorkerMaintenanceAt = 0L
    private var nextIpv6ScanAt = 0L
    private var lastActiveHealthAt = 0L
    private var lastTrafficMismatchHealthAt = 0L

    private var trafficWindowStartedAt = 0L
    private var trafficWindowProxyDownloadBytes = 0L
    private var trafficWindowProxyUploadBytes = 0L
    private var trafficWindowTunDownloadBytes = 0L
    private var trafficWindowTunUploadBytes = 0L
    private var trafficWindowTunDownloadCounterAvailable = false
    private var trafficWindowTunUploadCounterAvailable = false
    private var suspiciousWindowCount = 0
    private var lastTrafficAt = 0L
    private var lastMonitoredActiveId: String? = null

    fun start() {
        if (running) return
        if (!scope.isActive) {
            Log.w(TAG, "SCHEDULER_START_REJECTED reason=ALREADY_STOPPED")
            return
        }
        DiagnosticLogger.initialize(service.applicationContext)
        running = true
        synchronized(healthStateLock) {
            activeBlockedUntilChangeId =
                healthStatePrefs.getString("active_blocked_config_id", null)
            reserveBlockedUntilChangeId =
                healthStatePrefs.getString("reserve_blocked_config_id", null)
        }

        val now = System.currentTimeMillis()
        // Preserve the post-failure Bootstrap backoff across service/process
        // recreation. Resetting this to "now" on every start caused repeated
        // full scans immediately after an app restart.
        val persistedRetryAt = healthStatePrefs.getLong("initial_bootstrap_retry_at_ms", 0L)
            .coerceAtLeast(0L)
        val interruptedBootstrapAt = healthStatePrefs.getLong("initial_bootstrap_started_at_ms", 0L)
            .coerceAtLeast(0L)
        val interruptedBootstrapRetryAt = if (
            interruptedBootstrapAt > 0L &&
            now - interruptedBootstrapAt < INITIAL_BOOTSTRAP_RETRY_MS
        ) interruptedBootstrapAt + INITIAL_BOOTSTRAP_RETRY_MS else 0L
        nextInitialBootstrapAt = maxOf(persistedRetryAt, interruptedBootstrapRetryAt)
        if (nextInitialBootstrapAt <= now) {
            nextInitialBootstrapAt = now
            healthStatePrefs.edit()
                .remove("initial_bootstrap_retry_at_ms")
                .remove("initial_bootstrap_started_at_ms")
                .apply()
        }
        nextReserveDiscoveryAt = now
        nextGeneralAt = now
        nextWorkerMaintenanceAt = now + 5_000L
        nextIpv6ScanAt = now
        generalScanPending = true

        resetTrafficWindow()
        lastTrafficAt = now
        lastTrafficMismatchHealthAt = 0L
        lastMonitoredActiveId = service.activeConfigId

        Log.i(
            TAG,
            "Scheduler started model=ACTIVE_RESERVE " +
                "lightweightHealthInterval=5000ms dualRoleGap=2500ms " +
                "reserveCore=persistent " +
                "generalInterval=${GENERAL_INTERVAL_MS}ms " +
                "ipv6ScanInterval=${IPV6_SCAN_INTERVAL_MS}ms active=${service.activeConfigId}"
        )

        DiagnosticLogger.record(
            category = "SCHEDULER", event = "FOREGROUND_SCHEDULER_STARTED",
            module = "ConfigTestScheduler",
            fields = mapOf(
                "activeId" to service.activeConfigId,
                "lightweightHealthIntervalMs" to 5_000L,
                "dualRoleHealthGapMs" to 2_500L,
                "reserveCorePersistent" to true,
                "reserveDiscoveryRetryMs" to RESERVE_DISCOVERY_RETRY_MS,
                "generalIntervalMs" to GENERAL_INTERVAL_MS,
                "ipv6IntervalMs" to IPV6_SCAN_INTERVAL_MS
            )
        )
        trafficMonitorJob = scope.launch { trafficMonitorLoop() }
        healthMonitorJob = scope.launch { healthMonitorLoop() }
        schedulerJob = scope.launch { schedulerLoop() }
    }

    /**
     * Called by GoatVpnService after TUN startup if no persisted Active
     * could be restored. The first healthy config is activated immediately.
     */
    fun startBootstrapWithoutActive(
        reason: String = "INITIAL_ACTIVE_CONFIG_FAILED"
    ) {
        if (!running) {
            Log.w(TAG, "INITIAL_BOOTSTRAP_REJECTED schedulerNotRunning=true")
            return
        }

        val now = System.currentTimeMillis()
        if (now < nextInitialBootstrapAt) {
            Log.d(TAG, "INITIAL_BOOTSTRAP_BACKOFF remaining=${nextInitialBootstrapAt - now}ms reason=$reason")
            return
        }
        DiagnosticLogger.record(
            category = "BOOTSTRAP", event = "INITIAL_BOOTSTRAP_SCHEDULED",
            module = "ConfigTestScheduler", fields = mapOf(
                "reason" to reason,
                "activeId" to service.activeConfigId,
                "vpnServiceStatus" to GoatVpnService.getCurrentStatus(),
                "attemptAt" to now
            )
        )
        submitTask(
            key = "INITIAL_BOOTSTRAP",
            priority = TestCoordinator.Priority.ACTIVE_RECOVERY
        ) {
            healthStatePrefs.edit()
                .putLong("initial_bootstrap_started_at_ms", System.currentTimeMillis())
                .apply()
            DiagnosticLogger.record(
                category = "BOOTSTRAP", event = "INITIAL_BOOTSTRAP_EXECUTION_STARTED",
                module = "ConfigTestScheduler",
                fields = mapOf("reason" to reason, "persistedStartMarker" to true)
            )
            var bootstrapSucceeded = false
            try {
                bootstrapManager.initializeRoles()
                Log.i(TAG, "INITIAL_BOOTSTRAP_REQUESTED reason=$reason")
                bootstrapSucceeded = bootstrapManager.bootstrapInitialConnection()
            } finally {
                // Start the retry interval after the failed search finishes,
                // not when a potentially long search begins.
                if (
                    !bootstrapSucceeded &&
                    running &&
                    service.activeConfigId.isNullOrBlank()
                ) {
                    nextInitialBootstrapAt =
                        System.currentTimeMillis() + INITIAL_BOOTSTRAP_RETRY_MS
                    healthStatePrefs.edit()
                        .putLong("initial_bootstrap_retry_at_ms", nextInitialBootstrapAt)
                        .remove("initial_bootstrap_started_at_ms")
                        .apply()
                    Log.w(
                        TAG,
                        "INITIAL_BOOTSTRAP_BACKOFF_AFTER_SEARCH " +
                            "retryAt=$nextInitialBootstrapAt"
                    )
                    DiagnosticLogger.record(
                        category = "BOOTSTRAP",
                        event = "INITIAL_BOOTSTRAP_FAILED_WAITING_RETRY",
                        level = "WARN",
                        module = "ConfigTestScheduler",
                        fields = mapOf(
                            "reason" to reason,
                            "activeId" to service.activeConfigId,
                            "retryAt" to nextInitialBootstrapAt,
                            "retryDelayMs" to INITIAL_BOOTSTRAP_RETRY_MS,
                            "vpnServiceStatus" to GoatVpnService.getCurrentStatus(),
                            "tunServiceStillRunning" to true
                        )
                    )
                } else if (bootstrapSucceeded) {
                    nextInitialBootstrapAt = 0L
                    healthStatePrefs.edit()
                        .remove("initial_bootstrap_retry_at_ms")
                        .remove("initial_bootstrap_started_at_ms")
                        .apply()
                    DiagnosticLogger.record(
                        category = "BOOTSTRAP",
                        event = "INITIAL_BOOTSTRAP_ACTIVE_ESTABLISHED",
                        module = "ConfigTestScheduler",
                        fields = mapOf(
                            "activeId" to service.activeConfigId,
                            "vpnServiceStatus" to GoatVpnService.getCurrentStatus()
                        )
                    )
                }
            }
        }
    }

    fun stop() {
        // Also shut down before start() if service destruction races scheduler
        // initialization. All shutdown operations below are idempotent.
        running = false

        schedulerJob?.cancel()
        trafficMonitorJob?.cancel()
        healthMonitorJob?.cancel()
        schedulerJob = null
        trafficMonitorJob = null
        healthMonitorJob = null

        synchronized(schedulingLock) {
            scheduledKeys.clear()
        }

        ipv6Queue.clear()
        activeCoordinator.shutdown()
        reverseCoordinator.shutdown()
        generalCoordinator.shutdown()
        testClient.disconnect()
        healthClient.disconnect()
        scope.cancel()

        Log.i(TAG, "Scheduler stopped")
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "FOREGROUND_SCHEDULER_STOPPED",
            module = "ConfigTestScheduler"
        )
    }

    /**
     * Waits for scheduler loops and any in-flight coordinator action to exit.
     * Call stop() first; this is a teardown barrier, not a restart operation.
     */
    suspend fun awaitStopped() {
        activeCoordinator.awaitTermination()
        reverseCoordinator.awaitTermination()
        generalCoordinator.awaitTermination()
        scope.coroutineContext[Job]?.join()
    }

    private suspend fun schedulerLoop() {
        try {
            bootstrapManager.initializeRoles()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "BOOTSTRAP_ROLE_INITIALIZATION_FAILED", error)
        }

        while (running && scope.isActive) {
            try {
                val now = System.currentTimeMillis()
                val activeId = service.activeConfigId
                val state = repository.getBootstrapState()
                if (now >= nextWorkerMaintenanceAt) {
                    nextWorkerMaintenanceAt = now + 5_000L
                    testTopology.shutdownIdleWorkers(now)
                }

                if (activeId.isNullOrBlank()) {
                    if (now >= nextInitialBootstrapAt && !isScheduled("INITIAL_BOOTSTRAP")) {
                        startBootstrapWithoutActive("NO_ACTIVE_CONFIG")
                    }
                } else {
                    if (state.reserveConfigId.isNullOrBlank()) {
                        if (now >= nextReserveDiscoveryAt) {
                            nextReserveDiscoveryAt = now + RESERVE_DISCOVERY_RETRY_MS
                            submitTask(
                                key = "RESERVE_DISCOVERY",
                                priority = TestCoordinator.Priority.RESERVE_DISCOVERY
                            ) {
                                bootstrapManager.discoverReserve()
                            }
                        }
                    }
                }

                if (now >= nextGeneralAt) {
                    nextGeneralAt = now + GENERAL_INTERVAL_MS
                    generalScanPending = true
                }

                if (generalScanPending && !activeId.isNullOrBlank()) {
                    queueGeneralScan()
                }

                if (activeId.isNullOrBlank()) {
                    // IPv6 capability tests are meaningful only while a usable
                    // Active exists. Drop stale work and rescan immediately
                    // after Bootstrap/Recovery assigns a new Active.
                    if (ipv6Queue.isNotEmpty()) {
                        Log.i(TAG, "IPV6_QUEUE_PAUSED activeMissing=true dropped=${ipv6Queue.size}")
                        ipv6Queue.clear()
                    }
                    nextIpv6ScanAt = now
                } else {
                    if (now >= nextIpv6ScanAt) {
                        nextIpv6ScanAt = now + IPV6_SCAN_INTERVAL_MS
                        loadIpv6Queue()
                    }

                    if (ipv6Queue.isNotEmpty()) {
                        queueNextIpv6Test()
                    }
                }

            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Scheduler loop error", error)
            }

            delay(LOOP_DELAY_MS)
        }
    }

    /**
     * Queue one atomic Active/Reserve/General comparison only after a freshly
     * completed General test has beaten at least one recent managed-role test.
     */
    private fun queueThreeWayComparison(generalCandidateId: String, trigger: String): Boolean {
        val accepted = submitTask(
            key = THREE_WAY_COMPARISON_KEY,
            priority = TestCoordinator.Priority.OPTIMIZATION
        ) {
            val state = repository.getBootstrapState()
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_TRIGGER_RECHECK",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "trigger" to trigger,
                    "generalCandidateId" to generalCandidateId,
                    "activeId" to service.activeConfigId,
                    "reserveId" to state.reserveConfigId
                )
            )
            if (!bootstrapManager.shouldOptimizeThreeWay(generalCandidateId)) {
                DiagnosticLogger.record(
                    category = "OPTIMIZATION",
                    event = "THREE_WAY_TRIGGER_REJECTED",
                    level = "WARN",
                    module = "ConfigTestScheduler",
                    fields = mapOf(
                        "trigger" to trigger,
                        "generalCandidateId" to generalCandidateId,
                        "reason" to "NO_LONGER_OUTRANKS_FRESH_ACTIVE_OR_RESERVE_TEST"
                    )
                )
                return@submitTask
            }

            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_PERIODIC_STARTED",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "trigger" to trigger,
                    "generalCandidateId" to generalCandidateId
                )
            )
            val optimized = bootstrapManager.optimizeThreeWay(generalCandidateId)
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_PERIODIC_RESULT",
                level = if (optimized) "INFO" else "WARN",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "trigger" to trigger,
                    "generalCandidateId" to generalCandidateId,
                    "optimized" to optimized
                )
            )
        }
        if (!accepted) {
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_TRIGGER_NOT_QUEUED",
                level = "WARN",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "trigger" to trigger,
                    "generalCandidateId" to generalCandidateId,
                    "reason" to "COMPARISON_ALREADY_QUEUED_OR_SCHEDULER_STOPPED"
                )
            )
        }
        return accepted
    }

    private fun queueActiveHealth(
        activeId: String,
        reason: String,
        force: Boolean = false
    ) {
        if (!running || service.activeConfigId != activeId) return

        val now = System.currentTimeMillis()
        synchronized(healthStateLock) {
            if (
                !force &&
                lastActiveHealthAt != 0L &&
                now - lastActiveHealthAt < ACTIVE_HEALTH_COOLDOWN_MS
            ) {
                Log.d(TAG, "ACTIVE_PROBE_SKIPPED_COOLDOWN active=$activeId reason=$reason")
                return
            }
            lastActiveHealthAt = now
            forceActiveProbeRequested = true
        }
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "ACTIVE_LIGHTWEIGHT_PROBE_REQUESTED",
            module = "ConfigTestScheduler",
            fields = mapOf("activeId" to activeId, "reason" to reason, "forced" to force)
        )
    }

    /** Must be called while holding healthStateLock. */
    private fun persistBlockedHealthStateLocked() {
        val editor = healthStatePrefs.edit()
        if (activeBlockedUntilChangeId.isNullOrBlank()) {
            editor.remove("active_blocked_config_id")
        } else {
            editor.putString("active_blocked_config_id", activeBlockedUntilChangeId)
        }
        if (reserveBlockedUntilChangeId.isNullOrBlank()) {
            editor.remove("reserve_blocked_config_id")
        } else {
            editor.putString("reserve_blocked_config_id", reserveBlockedUntilChangeId)
        }
        if (!editor.commit()) {
            Log.e(TAG, "HEALTH_BLOCKED_STATE_PERSIST_FAILED")
        }
    }

    /**
     * A single failed lightweight sample is not enough to queue the full test
     * pipeline. Require two consecutive failures for the same Active while
     * the direct path is known healthy; any other result resets the streak.
     */
    private fun updateActiveProbeFailureStreak(
        configId: String,
        result: XrayTestResult
    ): Int = synchronized(healthStateLock) {
        if (activeProbeFailureConfigId != configId) {
            activeProbeFailureConfigId = configId
            activeProbeFailureStreak = 0
        }
        if (result.isFailed && result.directHealthy == true) {
            activeProbeFailureStreak++
        } else {
            activeProbeFailureStreak = 0
        }
        activeProbeFailureStreak
    }

    private fun isFullTestHealthy(result: XrayTestResult?): Boolean {
        return result != null &&
            !result.isFailed &&
            !result.isInconclusive &&
            !result.isCancelled &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_ACTIVE_SPEED_KBPS
            } == true
    }

    private fun isTestServiceBusy(result: XrayTestResult?): Boolean =
        result?.isInconclusive == true &&
            result.reason.orEmpty().contains("another test", ignoreCase = true)

    private fun isActiveProbeAvailable(configId: String?): Boolean {
        if (configId.isNullOrBlank()) return false
        return synchronized(healthStateLock) {
            activeBlockedUntilChangeId != configId &&
                activeFullTestInFlightId != configId &&
                !ConfigFullTestRegistry.isInFlight(configId)
        }
    }

    private fun isReserveProbeAvailable(configId: String?): Boolean {
        if (configId.isNullOrBlank()) return false
        return synchronized(healthStateLock) {
            reserveBlockedUntilChangeId != configId &&
                reserveFullTestInFlightId != configId &&
                !ConfigFullTestRegistry.isInFlight(configId)
        }
    }

    private suspend fun healthMonitorLoop() {
        Log.i(TAG, "LIGHTWEIGHT_HEALTH_MONITOR_STARTED interval=5000ms probeBytes=16384")

        while (running && scope.isActive) {
            try {
                if (!healthClient.connectAndAwaitReady()) {
                    DiagnosticLogger.record(
                        category = "HEALTH",
                        event = "HEALTH_CLIENT_NOT_READY",
                        level = "WARN",
                        module = "ConfigTestScheduler"
                    )
                    delay(1_000L)
                    continue
                }

                val activeId = service.activeConfigId
                val reserveId = repository.getBootstrapState().reserveConfigId
                if (!reserveRoleInitialized || lastObservedReserveId != reserveId) {
                    // Release the old persistent Core as soon as the Reserve role changes.
                    // Restart the dual-role cadence from Active so a newly assigned
                    // Reserve is never probed ahead of the current Active.
                    healthClient.clearReserveCore()
                    lastObservedReserveId = reserveId
                    reserveRoleInitialized = true
                    nextDualHealthRole = "ACTIVE"
                }

                synchronized(healthStateLock) {
                    var blockedStateChanged = false
                    if (activeBlockedUntilChangeId != null &&
                        activeBlockedUntilChangeId != activeId
                    ) {
                        activeBlockedUntilChangeId = null
                        blockedStateChanged = true
                    }
                    if (reserveBlockedUntilChangeId != null &&
                        reserveBlockedUntilChangeId != reserveId
                    ) {
                        reserveBlockedUntilChangeId = null
                        blockedStateChanged = true
                    }
                    if (blockedStateChanged) persistBlockedHealthStateLocked()
                }

                val activeAvailable = isActiveProbeAvailable(activeId)
                val reserveAvailable = isReserveProbeAvailable(reserveId)

                // Consume a forced Active probe atomically with the scheduler
                // state lock. A request arriving after this point must remain set
                // for the next cycle rather than being cleared by the current one.
                val forceActiveProbe = synchronized(healthStateLock) {
                    if (activeAvailable && forceActiveProbeRequested) {
                        forceActiveProbeRequested = false
                        true
                    } else {
                        false
                    }
                }
                val role = when {
                    activeAvailable && forceActiveProbe -> "ACTIVE"
                    activeAvailable && reserveAvailable -> nextDualHealthRole
                    activeAvailable -> "ACTIVE"
                    reserveAvailable -> "RESERVE"
                    else -> null
                }

                if (role == null) {
                    delay(500L)
                    continue
                }

                if (role == "ACTIVE") {
                    val expectedId = activeId ?: continue
                    DiagnosticLogger.record(
                        category = "HEALTH",
                        event = "ACTIVE_LIGHTWEIGHT_PROBE_STARTED",
                        module = "ConfigTestScheduler",
                        fields = mapOf("activeId" to expectedId)
                    )
                    val result = probeActiveWithTunnelVerification(expectedId)
                    if (service.activeConfigId != expectedId) {
                        Log.w(
                            TAG,
                            "ACTIVE_LIGHTWEIGHT_RESULT_IGNORED stale=true tested=$expectedId current=${service.activeConfigId}"
                        )
                    } else {
                        Log.i(
                            TAG,
                            "ACTIVE_LIGHTWEIGHT_RESULT id=$expectedId status=${result.status} directHealthy=${result.directHealthy} target=${result.successfulTarget} reason=${result.reason}"
                        )
                        val failureStreak = updateActiveProbeFailureStreak(expectedId, result)
                        DiagnosticLogger.record(
                            category = "HEALTH",
                            event = "ACTIVE_LIGHTWEIGHT_FAILURE_STREAK",
                            level = if (failureStreak >= REQUIRED_ACTIVE_LIGHTWEIGHT_FAILURES) "WARN" else "INFO",
                            module = "ConfigTestScheduler",
                            message = result.reason.orEmpty(),
                            fields = mapOf(
                                "activeId" to expectedId,
                                "status" to result.status,
                                "directHealthy" to result.directHealthy,
                                "consecutiveFailures" to failureStreak,
                                "requiredFailures" to REQUIRED_ACTIVE_LIGHTWEIGHT_FAILURES,
                                "fullHealthQueued" to (failureStreak >= REQUIRED_ACTIVE_LIGHTWEIGHT_FAILURES)
                            )
                        )
                        if (failureStreak >= REQUIRED_ACTIVE_LIGHTWEIGHT_FAILURES) {
                            synchronized(healthStateLock) {
                                if (activeProbeFailureConfigId == expectedId) {
                                    activeProbeFailureStreak = 0
                                }
                            }
                            launchActiveFullTest(expectedId)
                        }
                    }
                } else {
                    val expectedId = reserveId ?: continue
                    val reserve = dao.getConfigById(expectedId)
                    if (reserve == null) {
                        healthClient.clearReserveCore()
                        synchronized(healthStateLock) {
                            reserveBlockedUntilChangeId = expectedId
                            persistBlockedHealthStateLocked()
                        }
                        Log.w(TAG, "RESERVE_LIGHTWEIGHT_SKIPPED configMissing=true id=$expectedId")
                        submitTask(
                            key = "RESERVE_MISSING_$expectedId",
                            priority = TestCoordinator.Priority.RESERVE_DISCOVERY
                        ) {
                            bootstrapManager.validateReserve()
                        }
                    } else {
                        DiagnosticLogger.record(
                            category = "HEALTH",
                            event = "RESERVE_LIGHTWEIGHT_PROBE_STARTED",
                            module = "ConfigTestScheduler",
                            fields = mapOf("reserveId" to expectedId)
                        )
                        val result = healthClient.probeReserve(
                            configId = expectedId,
                            shareLink = reserve.config
                        )
                        val currentReserveId = repository.getBootstrapState().reserveConfigId
                        if (currentReserveId != expectedId) {
                            Log.w(
                                TAG,
                                "RESERVE_LIGHTWEIGHT_RESULT_IGNORED stale=true tested=$expectedId current=$currentReserveId"
                            )
                        } else {
                            Log.i(
                                TAG,
                                "RESERVE_LIGHTWEIGHT_RESULT id=$expectedId status=${result.status} directHealthy=${result.directHealthy} target=${result.successfulTarget} reason=${result.reason}"
                            )
                            if (result.isFailed && result.directHealthy == true) {
                                launchReserveFullTest(expectedId)
                            }
                        }
                    }
                }

                val activeStillAvailable = isActiveProbeAvailable(service.activeConfigId)
                val reserveStillAvailable = isReserveProbeAvailable(
                    repository.getBootstrapState().reserveConfigId
                )
                if (activeStillAvailable && reserveStillAvailable) {
                    nextDualHealthRole = if (role == "ACTIVE") "RESERVE" else "ACTIVE"
                    delay(2_500L)
                } else if (activeStillAvailable || reserveStillAvailable) {
                    delay(5_000L)
                } else {
                    delay(500L)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "LIGHTWEIGHT_HEALTH_MONITOR_ERROR", error)
                DiagnosticLogger.error(
                    category = "HEALTH",
                    event = "LIGHTWEIGHT_HEALTH_MONITOR_ERROR",
                    module = "ConfigTestScheduler",
                    error = error
                )
                delay(1_000L)
            }
        }

        Log.i(TAG, "LIGHTWEIGHT_HEALTH_MONITOR_STOPPED")
    }

    /**
     * The lightweight Active probe is explicitly bound to Android's VPN
     * Network. Counter deltas provide a second diagnostic signal; when they
     * are unavailable, preserve any independent direct-connectivity result
     * rather than erasing evidence that can trigger a full Active check.
     */
    private suspend fun probeActiveWithTunnelVerification(
        expectedActiveId: String
    ): HealthProbeResult {
        fun inconclusive(reason: String) = HealthProbeResult(
            role = "ACTIVE",
            configId = expectedActiveId,
            status = "INCONCLUSIVE",
            directHealthy = null,
            successfulTarget = null,
            reason = reason,
            bytesRead = 0
        )

        if (!service.awaitActiveTunnelReady()) {
            return inconclusive(
                "Live TUN/Core data plane was not ready before lightweight Active probe"
            )
        }
        if (service.activeConfigId != expectedActiveId) {
            return inconclusive(
                "Active changed before lightweight probe: expected=$expectedActiveId current=${service.activeConfigId}"
            )
        }

        val before = service.captureActiveTunnelTrafficSnapshot()
            ?: return inconclusive("Active TUN metrics unavailable before lightweight probe")
        if (!before.tunDownloadCounterAvailable || !before.tunUploadCounterAvailable) {
            return inconclusive("Active TUN counters unavailable before lightweight probe")
        }

        val result = healthClient.probeActive(expectedActiveId)
        if (service.activeConfigId != expectedActiveId) return result

        val after = service.captureActiveTunnelTrafficSnapshot()
        if (
            after == null ||
            !after.tunDownloadCounterAvailable ||
            !after.tunUploadCounterAvailable
        ) {
            DiagnosticLogger.record(
                category = "HEALTH",
                event = "ACTIVE_LIGHTWEIGHT_TUN_METRICS_UNAVAILABLE",
                level = "WARN",
                module = "ConfigTestScheduler",
                message = if (result.networkHandle != null) {
                    "VPN Network-bound probe completed; counters unavailable and retained as diagnostic-only evidence"
                } else {
                    "VPN Network counters unavailable and the route could not be confirmed"
                },
                fields = mapOf(
                    "activeId" to expectedActiveId,
                    "probeStatus" to result.status,
                    "networkHandle" to result.networkHandle,
                    "vpnNetworkBound" to (result.networkHandle != null)
                )
            )
            return if (result.networkHandle != null) {
                result
            } else {
                result.copy(
                    status = "INCONCLUSIVE",
                    directHealthy = result.directHealthy,
                    reason = "Active TUN metrics unavailable and no explicit VPN Network binding was reported; originalStatus=${result.status}"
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

        val successfulProxyProbe =
            result.status == "PASS" && !result.successfulTarget.isNullOrBlank()
        val requiredDownloadBytes = if (successfulProxyProbe) {
            minOf(maxOf(result.bytesRead.toLong() / 4L, 1L), ACTIVE_PROBE_EVIDENCE_MAX_BYTES)
        } else {
            0L
        }
        val downloadPathConfirmed =
            successfulProxyProbe &&
                tunDownloadDelta >= requiredDownloadBytes &&
                outboundDownloadDelta >= requiredDownloadBytes
        val uploadPathConfirmed =
            tunUploadDelta >= ACTIVE_PROBE_UPLOAD_EVIDENCE_MIN_BYTES &&
                outboundUploadDelta >= ACTIVE_PROBE_UPLOAD_EVIDENCE_MIN_BYTES
        // Network.openConnection() was created from a Network whose
        // capabilities include TRANSPORT_VPN. A successful request on that
        // Network is stronger route evidence than a possibly stale/missing
        // Xray counter snapshot; keep counters as independent diagnostics.
        val explicitVpnRoute = result.networkHandle != null
        val routeConfirmed = explicitVpnRoute || if (successfulProxyProbe) {
            downloadPathConfirmed
        } else {
            uploadPathConfirmed
        }

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "ACTIVE_LIGHTWEIGHT_TUN_EVIDENCE",
            level = if (routeConfirmed) "INFO" else "WARN",
            module = "ConfigTestScheduler",
            message = when {
                explicitVpnRoute && (downloadPathConfirmed || uploadPathConfirmed) ->
                    "VPN-bound Active probe completed and TUN/Xray counter deltas corroborate the route"
                explicitVpnRoute ->
                    "Active probe socket was explicitly bound to the VPN Network; counter deltas are diagnostic only"
                routeConfirmed ->
                    "Active lightweight probe traffic was observed at the TUN and Xray outbound boundaries"
                else ->
                    "Active lightweight probe route could not be confirmed; result downgraded"
            },
            fields = mapOf(
                "activeId" to expectedActiveId,
                "probeStatus" to result.status,
                "successfulTarget" to result.successfulTarget,
                "probeBytesRead" to result.bytesRead,
                "tunDownloadDelta" to tunDownloadDelta,
                "tunUploadDelta" to tunUploadDelta,
                "outboundDownloadDelta" to outboundDownloadDelta,
                "outboundUploadDelta" to outboundUploadDelta,
                "requiredDownloadBytes" to requiredDownloadBytes,
                "vpnNetworkBound" to explicitVpnRoute,
                "vpnNetworkHandle" to result.networkHandle,
                "confirmed" to routeConfirmed
            )
        )

        if (routeConfirmed) return result

        return result.copy(
            status = "INCONCLUSIVE",
            directHealthy = result.directHealthy,
            reason = "Neither explicit VPN Network binding nor TUN counter evidence verified the lightweight Active route; " +
                "originalStatus=${result.status}; tunDownload=$tunDownloadDelta; " +
                "tunUpload=$tunUploadDelta; outboundDownload=$outboundDownloadDelta; " +
                "outboundUpload=$outboundUploadDelta. Config was not judged."
        )
    }

    private fun launchActiveFullTest(activeId: String) {
        synchronized(healthStateLock) {
            if (activeFullTestInFlightId == activeId ||
                activeBlockedUntilChangeId == activeId
            ) return
            if (activeFullTestRetryConfigId != activeId) {
                activeFullTestRetryConfigId = activeId
                activeFullTestRetryAtMs = 0L
            }
            val now = System.currentTimeMillis()
            if (now < activeFullTestRetryAtMs) {
                DiagnosticLogger.record(
                    category = "HEALTH", event = "ACTIVE_FULL_TEST_BACKOFF",
                    module = "ConfigTestScheduler",
                    fields = mapOf("activeId" to activeId, "remainingMs" to (activeFullTestRetryAtMs - now))
                )
                return
            }
            activeFullTestInFlightId = activeId
        }

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "ACTIVE_LIGHTWEIGHT_FAILURE_FULL_TEST_QUEUED",
            level = "WARN",
            module = "ConfigTestScheduler",
            fields = mapOf("activeId" to activeId)
        )

        scope.launch {
            var fullResult: XrayTestResult? = null
            try {
                fullResult = activeCoordinator.execute(
                    name = "ACTIVE_HEALTH_FULL_$activeId",
                    priority = TestCoordinator.Priority.ACTIVE_HEALTH
                ) {
                    if (service.activeConfigId == activeId) {
                        bootstrapManager.checkActiveHealth(
                            reason = "LIGHTWEIGHT_PROBE_FAILED",
                            validateReserveAfterHealthy = false
                        )
                    } else null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "ACTIVE_FULL_TEST_AFTER_PROBE_FAILED id=$activeId", error)
            } finally {
                synchronized(healthStateLock) {
                    if (activeFullTestInFlightId == activeId) {
                        activeFullTestInFlightId = null
                    }
                    val blockUntilReplacement =
                        service.activeConfigId == activeId &&
                            fullResult != null &&
                            fullResult?.isCancelled != true &&
                            !isTestServiceBusy(fullResult) &&
                            !isFullTestHealthy(fullResult) &&
                            fullResult?.directHealthy == true
                    activeBlockedUntilChangeId = if (blockUntilReplacement) activeId else
                        activeBlockedUntilChangeId.takeUnless { it == activeId }
                    activeFullTestRetryAtMs = when {
                        isFullTestHealthy(fullResult) -> System.currentTimeMillis() + FULL_TEST_HEALTHY_RECHECK_MS
                        blockUntilReplacement -> 0L
                        fullResult == null || fullResult?.isCancelled == true ->
                            System.currentTimeMillis() + FULL_TEST_TRANSIENT_RETRY_MS
                        else -> System.currentTimeMillis() +
                            if (isTestServiceBusy(fullResult)) FULL_TEST_BUSY_RETRY_MS
                            else FULL_TEST_TRANSIENT_RETRY_MS
                    }
                    persistBlockedHealthStateLocked()
                }
                DiagnosticLogger.record(
                    category = "HEALTH",
                    event = "ACTIVE_LIGHTWEIGHT_FAILURE_FULL_TEST_FINISHED",
                    level = if (isFullTestHealthy(fullResult)) "INFO" else "WARN",
                    module = "ConfigTestScheduler",
                    fields = mapOf(
                        "testedActiveId" to activeId,
                        "currentActiveId" to service.activeConfigId,
                        "status" to fullResult?.status,
                        "directHealthy" to fullResult?.directHealthy,
                        "blockedUntilReplacement" to (
                            service.activeConfigId == activeId &&
                                fullResult != null &&
                                fullResult?.isCancelled != true &&
                                !isTestServiceBusy(fullResult) &&
                            !isFullTestHealthy(fullResult) &&
                                fullResult?.directHealthy == true
                            )
                    )
                )
            }
        }
    }

    private fun launchReserveFullTest(reserveId: String) {
        synchronized(healthStateLock) {
            if (reserveFullTestInFlightId == reserveId ||
                reserveBlockedUntilChangeId == reserveId
            ) return
            if (reserveFullTestRetryConfigId != reserveId) {
                reserveFullTestRetryConfigId = reserveId
                reserveFullTestRetryAtMs = 0L
            }
            val now = System.currentTimeMillis()
            if (now < reserveFullTestRetryAtMs) {
                DiagnosticLogger.record(
                    category = "HEALTH", event = "RESERVE_FULL_TEST_BACKOFF",
                    module = "ConfigTestScheduler",
                    fields = mapOf("reserveId" to reserveId, "remainingMs" to (reserveFullTestRetryAtMs - now))
                )
                return
            }
            reserveFullTestInFlightId = reserveId
        }

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "RESERVE_LIGHTWEIGHT_FAILURE_FULL_TEST_QUEUED",
            level = "WARN",
            module = "ConfigTestScheduler",
            fields = mapOf("reserveId" to reserveId)
        )

        scope.launch {
            var fullResult: XrayTestResult? = null
            var currentReserveId: String? = reserveId
            try {
                fullResult = reverseCoordinator.execute(
                    name = "RESERVE_HEALTH_FULL_$reserveId",
                    priority = TestCoordinator.Priority.RESERVE_HEALTH
                ) {
                    bootstrapManager.checkReserveHealthFullTest(
                        expectedReserveId = reserveId
                    )
                }
                currentReserveId = repository.getBootstrapState().reserveConfigId
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "RESERVE_FULL_TEST_AFTER_PROBE_FAILED id=$reserveId", error)
            } finally {
                synchronized(healthStateLock) {
                    if (reserveFullTestInFlightId == reserveId) {
                        reserveFullTestInFlightId = null
                    }
                    val blockUntilReplacement =
                        currentReserveId == reserveId &&
                            fullResult != null &&
                            fullResult?.isCancelled != true &&
                            !isTestServiceBusy(fullResult) &&
                            !isFullTestHealthy(fullResult) &&
                            fullResult?.directHealthy == true
                    reserveBlockedUntilChangeId = if (blockUntilReplacement) reserveId else
                        reserveBlockedUntilChangeId.takeUnless { it == reserveId }
                    reserveFullTestRetryAtMs = when {
                        isFullTestHealthy(fullResult) -> System.currentTimeMillis() + FULL_TEST_HEALTHY_RECHECK_MS
                        blockUntilReplacement -> 0L
                        fullResult == null || fullResult?.isCancelled == true ->
                            System.currentTimeMillis() + FULL_TEST_TRANSIENT_RETRY_MS
                        else -> System.currentTimeMillis() +
                            if (isTestServiceBusy(fullResult)) FULL_TEST_BUSY_RETRY_MS
                            else FULL_TEST_TRANSIENT_RETRY_MS
                    }
                    persistBlockedHealthStateLocked()
                }
                DiagnosticLogger.record(
                    category = "HEALTH",
                    event = "RESERVE_LIGHTWEIGHT_FAILURE_FULL_TEST_FINISHED",
                    level = if (isFullTestHealthy(fullResult)) "INFO" else "WARN",
                    module = "ConfigTestScheduler",
                    fields = mapOf(
                        "testedReserveId" to reserveId,
                        "currentReserveId" to currentReserveId,
                        "status" to fullResult?.status,
                        "directHealthy" to fullResult?.directHealthy,
                        "blockedUntilReplacement" to (
                            currentReserveId == reserveId &&
                                fullResult != null &&
                                fullResult?.isCancelled != true &&
                                !isTestServiceBusy(fullResult) &&
                            !isFullTestHealthy(fullResult) &&
                                fullResult?.directHealthy == true
                            )
                    )
                )
            }
        }
    }

    private fun queueGeneralScan() {
        val accepted = submitTask(
            key = "GENERAL_SCAN",
            priority = TestCoordinator.Priority.GENERAL
        ) {
            val result = bootstrapManager.testNextGeneralCandidate()

            when {
                result.networkUnavailable -> {
                    generalScanPending = false
                    nextGeneralAt = System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                    Log.w(TAG, "GENERAL_SCAN_PAUSED retryAt=$nextGeneralAt")
                }

                result.configId == null -> {
                    generalScanPending = false
                    Log.i(TAG, "GENERAL_SCAN_CAUGHT_UP")
                }

                else -> {
                    var threeWayQueued = false
                    if (result.healthyCandidate) {
                        val recoveredConfigId = result.configId
                        synchronized(healthStateLock) {
                            var blockedStateChanged = false
                            if (activeBlockedUntilChangeId == recoveredConfigId) {
                                activeBlockedUntilChangeId = null
                                blockedStateChanged = true
                            }
                            if (reserveBlockedUntilChangeId == recoveredConfigId) {
                                reserveBlockedUntilChangeId = null
                                blockedStateChanged = true
                            }
                            if (blockedStateChanged) persistBlockedHealthStateLocked()
                        }

                        // A General PASS alone is not sufficient. Compare its
                        // measured speed with the latest fresh Active and Reserve
                        // full-test snapshots; queue only if it beats either one.
                        val outranksManagedRole = bootstrapManager.shouldOptimizeThreeWay(recoveredConfigId)
                        DiagnosticLogger.record(
                            category = "OPTIMIZATION",
                            event = "THREE_WAY_GENERAL_CANDIDATE_EVALUATED",
                            level = if (outranksManagedRole) "INFO" else "DEBUG",
                            module = "ConfigTestScheduler",
                            fields = mapOf(
                                "generalCandidateId" to recoveredConfigId,
                                "generalHealthy" to true,
                                "outranksActiveOrReserve" to outranksManagedRole
                            )
                        )
                        if (outranksManagedRole) {
                            threeWayQueued = queueThreeWayComparison(
                                generalCandidateId = recoveredConfigId,
                                trigger = "GENERAL_OUTRANKS_ACTIVE_OR_RESERVE"
                            )
                        }
                    }
                    Log.i(
                        TAG,
                        "GENERAL_RESULT_STORED config=${result.configId} healthy=${result.healthyCandidate}; " +
                            "threeWayOptimizationQueued=$threeWayQueued"
                    )
                    // Continue the normal General inventory scan. The comparison
                    // is a separate atomic priority-3 task and runs before the next
                    // lower-priority General/IPv6 maintenance item.
                    generalScanPending = true
                }
            }
        }
        if (accepted) {
            DiagnosticLogger.record(
                category = "GENERAL", event = "GENERAL_SCAN_SCHEDULED",
                module = "ConfigTestScheduler",
                fields = mapOf("nextGeneralAt" to nextGeneralAt, "accepted" to true)
            )
        }
    }

    private fun queueNextIpv6Test() {
        val configId = ipv6Queue.firstOrNull() ?: return
        submitTask(
            key = "IPV6_$configId",
            priority = TestCoordinator.Priority.IPV6
        ) {
            // Re-check at execution time: Active may have disappeared after
            // this low-priority task was queued.
            if (service.activeConfigId.isNullOrBlank()) {
                if (configId !in ipv6Queue) ipv6Queue.addFirst(configId)
                Log.i(TAG, "IPV6_TEST_DEFERRED activeMissing=true id=$configId")
                return@submitTask
            }
            if (ipv6Queue.firstOrNull() == configId) {
                ipv6Queue.removeFirst()
            }

            try {
                runIpv6Test(configId)
            } catch (cancelled: CancellationException) {
                if (running && configId !in ipv6Queue) {
                    ipv6Queue.addFirst(configId)
                }
                throw cancelled
            }
        }
    }

    private fun coordinatorFor(
        key: String,
        priority: TestCoordinator.Priority
    ): TestCoordinator = when {
        key == "INITIAL_BOOTSTRAP" -> generalCoordinator
        priority == TestCoordinator.Priority.RESERVE_HEALTH ||
            priority == TestCoordinator.Priority.RESERVE_DISCOVERY -> reverseCoordinator
        priority == TestCoordinator.Priority.GENERAL ||
            priority == TestCoordinator.Priority.OPTIMIZATION ||
            priority == TestCoordinator.Priority.IPV6 -> generalCoordinator
        else -> activeCoordinator
    }

    private fun submitTask(
        key: String,
        priority: TestCoordinator.Priority,
        action: suspend () -> Unit
    ): Boolean {
        if (!running) return false
        val accepted = synchronized(schedulingLock) {
            if (key in scheduledKeys) {
                false
            } else {
                scheduledKeys.add(key)
                true
            }
        }
        if (!accepted) return false

        scope.launch {
            try {
                coordinatorFor(key, priority).execute(
                    name = key,
                    priority = priority,
                    action = action
                )
            } catch (cancelled: CancellationException) {
                if (key == "GENERAL_SCAN" && running) {
                    generalScanPending = false
                    nextGeneralAt = System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                    Log.w(TAG, "GENERAL_SCAN_CANCELLED retryAt=$nextGeneralAt")
                }
                Log.i(TAG, "SCHEDULED_TASK_CANCELLED key=$key")
            } catch (error: Exception) {
                if (key == "GENERAL_SCAN" && running) {
                    generalScanPending = false
                    nextGeneralAt = System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                    Log.e(TAG, "GENERAL_SCAN_FAILED retryAt=$nextGeneralAt", error)
                } else {
                    Log.e(TAG, "SCHEDULED_TASK_FAILED key=$key", error)
                }
            } finally {
                synchronized(schedulingLock) {
                    scheduledKeys.remove(key)
                }
            }
        }
        return true
    }

    private fun isScheduled(key: String): Boolean =
        synchronized(schedulingLock) { key in scheduledKeys }

    // ---------------------------------------------------------
    // Traffic-based Active monitoring
    // ---------------------------------------------------------

    private suspend fun trafficMonitorLoop() {
        Log.i(TAG, "TRAFFIC_MONITOR_STARTED interval=${TRAFFIC_MONITOR_INTERVAL_MS}ms")

        while (running && scope.isActive) {
            try {
                monitorActiveTraffic()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "TRAFFIC_MONITOR_ERROR", error)
            }
            delay(TRAFFIC_MONITOR_INTERVAL_MS)
        }

        Log.i(TAG, "TRAFFIC_MONITOR_STOPPED")
    }

    private suspend fun monitorActiveTraffic() {
        if (!running) return
        val activeId = service.activeConfigId

        if (activeId.isNullOrBlank()) {
            if (lastMonitoredActiveId != null) {
                resetTrafficMonitorForActiveChange(null)
            }
            return
        }

        if (lastMonitoredActiveId != activeId) {
            Log.i(TAG, "ACTIVE_CHANGED_FOR_TRAFFIC_MONITOR old=$lastMonitoredActiveId new=$activeId")
            resetTrafficMonitorForActiveChange(activeId)
            return
        }

        val traffic = service.consumeTrafficForHealth()
        val now = System.currentTimeMillis()

        trafficWindowProxyDownloadBytes += traffic.downloadBytes.coerceAtLeast(0L)
        trafficWindowProxyUploadBytes += traffic.uploadBytes.coerceAtLeast(0L)
        trafficWindowTunDownloadBytes += traffic.tunDownloadBytes.coerceAtLeast(0L)
        trafficWindowTunUploadBytes += traffic.tunUploadBytes.coerceAtLeast(0L)
        trafficWindowTunDownloadCounterAvailable =
            trafficWindowTunDownloadCounterAvailable || traffic.tunDownloadCounterAvailable
        trafficWindowTunUploadCounterAvailable =
            trafficWindowTunUploadCounterAvailable || traffic.tunUploadCounterAvailable

        // User demand is established from the TUN side, not from proxy
        // traffic alone. No user-side traffic means IDLE/LOW_DEMAND, not failure.
        if (
            traffic.tunDownloadBytes > 0L ||
            traffic.tunUploadBytes > 0L
        ) {
            lastTrafficAt = now
        }

        if (now - trafficWindowStartedAt >= TRAFFIC_WINDOW_MS) {
            evaluateTrafficWindow(activeId, now)
        }
    }

    private fun evaluateTrafficWindow(activeId: String, now: Long) {
        val proxyDownload = trafficWindowProxyDownloadBytes
        val proxyUpload = trafficWindowProxyUploadBytes
        val tunDownload = trafficWindowTunDownloadBytes
        val tunUpload = trafficWindowTunUploadBytes
        val tunDownloadCounterAvailable = trafficWindowTunDownloadCounterAvailable
        val tunUploadCounterAvailable = trafficWindowTunUploadCounterAvailable
        val tunCountersAvailable =
            tunDownloadCounterAvailable || tunUploadCounterAvailable

        val tunActivity = tunDownload + tunUpload
        val proxyActivity = proxyDownload + proxyUpload
        val idleForMs = (now - lastTrafficAt).coerceAtLeast(0L)

        // Detect only a directional accounting gap across the same Xray path:
        // TUN upload with no matching proxy upload, or proxy download that
        // never reaches the TUN inbound. Upload-only user sessions are valid
        // and are deliberately not classified as slow by themselves.
        val uploadForwardingGap =
            tunUploadCounterAvailable &&
                tunUpload >= MIN_DIRECTIONAL_ACTIVITY_BYTES &&
                proxyUpload < MAX_UNMATCHED_DIRECTION_BYTES

        val downloadDeliveryGap =
            tunDownloadCounterAvailable &&
                proxyDownload >= MIN_DIRECTIONAL_ACTIVITY_BYTES &&
                tunDownload < MAX_UNMATCHED_DIRECTION_BYTES

        val suspicious = uploadForwardingGap || downloadDeliveryGap
        val classification = when {
            !tunCountersAvailable -> "TUN_COUNTERS_UNAVAILABLE"
            suspicious -> "PIPELINE_MISMATCH"
            tunActivity < MIN_DIRECTIONAL_ACTIVITY_BYTES &&
                proxyActivity < MIN_DIRECTIONAL_ACTIVITY_BYTES -> "IDLE_OR_LOW_DEMAND"
            else -> "FLOWING_OR_INCONCLUSIVE"
        }

        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_TRAFFIC_WINDOW_EVALUATED",
            level = if (suspicious) "WARN" else "DEBUG",
            module = "ConfigTestScheduler",
            fields = mapOf(
                "activeId" to activeId,
                "windowMs" to TRAFFIC_WINDOW_MS,
                "classification" to classification,
                // Compatibility aliases: these were the original outbound-only fields.
                "downloadBytes" to proxyDownload,
                "uploadBytes" to proxyUpload,
                "proxyDownloadBytes" to proxyDownload,
                "proxyUploadBytes" to proxyUpload,
                "tunDownloadBytes" to tunDownload,
                "tunUploadBytes" to tunUpload,
                "tunCountersAvailable" to tunCountersAvailable,
                "tunDownloadCounterAvailable" to tunDownloadCounterAvailable,
                "tunUploadCounterAvailable" to tunUploadCounterAvailable,
                "tunActivityBytes" to tunActivity,
                "proxyActivityBytes" to proxyActivity,
                "uploadForwardingGap" to uploadForwardingGap,
                "downloadDeliveryGap" to downloadDeliveryGap,
                "minimumDirectionalActivityBytes" to MIN_DIRECTIONAL_ACTIVITY_BYTES,
                "maximumUnmatchedDirectionBytes" to MAX_UNMATCHED_DIRECTION_BYTES,
                "idleForMs" to idleForMs,
                "suspicious" to suspicious,
                "consecutiveSuspiciousWindows" to if (suspicious) suspiciousWindowCount + 1 else 0
            )
        )

        if (suspicious) {
            suspiciousWindowCount++
        } else {
            suspiciousWindowCount = 0
        }

        trafficWindowStartedAt = now
        trafficWindowProxyDownloadBytes = 0L
        trafficWindowProxyUploadBytes = 0L
        trafficWindowTunDownloadBytes = 0L
        trafficWindowTunUploadBytes = 0L
        trafficWindowTunDownloadCounterAvailable = false
        trafficWindowTunUploadCounterAvailable = false

        if (suspiciousWindowCount >= REQUIRED_SUSPICIOUS_WINDOWS) {
            Log.w(
                TAG,
                "ACTIVE_TRAFFIC_PIPELINE_MISMATCH_CONFIRMED active=$activeId " +
                    "windows=$REQUIRED_SUSPICIOUS_WINDOWS uploadGap=$uploadForwardingGap " +
                    "downloadGap=$downloadDeliveryGap"
            )
            DiagnosticLogger.record(
                category = "ACTIVE", event = "ACTIVE_TRAFFIC_SUSPICION_CONFIRMED",
                level = "WARN", module = "ConfigTestScheduler",
                fields = mapOf(
                    "activeId" to activeId,
                    "windows" to REQUIRED_SUSPICIOUS_WINDOWS,
                    "windowMs" to TRAFFIC_WINDOW_MS,
                    "downloadBytes" to proxyDownload,
                    "uploadBytes" to proxyUpload,
                    "proxyDownloadBytes" to proxyDownload,
                    "proxyUploadBytes" to proxyUpload,
                    "tunDownloadBytes" to tunDownload,
                    "tunUploadBytes" to tunUpload,
                    "uploadForwardingGap" to uploadForwardingGap,
                    "downloadDeliveryGap" to downloadDeliveryGap
                )
            )
            suspiciousWindowCount = 0

            val triggerAt = System.currentTimeMillis()
            if (
                lastTrafficMismatchHealthAt == 0L ||
                triggerAt - lastTrafficMismatchHealthAt >= TRAFFIC_MISMATCH_HEALTH_COOLDOWN_MS
            ) {
                lastTrafficMismatchHealthAt = triggerAt
                queueActiveHealth(
                    activeId,
                    "TRAFFIC_PIPELINE_MISMATCH",
                    force = true
                )
            } else {
                DiagnosticLogger.record(
                    category = "ACTIVE",
                    event = "ACTIVE_TRAFFIC_TRIGGER_THROTTLED",
                    module = "ConfigTestScheduler",
                    fields = mapOf(
                        "activeId" to activeId,
                        "cooldownMs" to TRAFFIC_MISMATCH_HEALTH_COOLDOWN_MS,
                        "remainingMs" to (
                            TRAFFIC_MISMATCH_HEALTH_COOLDOWN_MS -
                                (triggerAt - lastTrafficMismatchHealthAt)
                            ).coerceAtLeast(0L)
                    )
                )
            }
        }
    }

    private fun resetTrafficWindow() {
        trafficWindowStartedAt = System.currentTimeMillis()
        trafficWindowProxyDownloadBytes = 0L
        trafficWindowProxyUploadBytes = 0L
        trafficWindowTunDownloadBytes = 0L
        trafficWindowTunUploadBytes = 0L
        trafficWindowTunDownloadCounterAvailable = false
        trafficWindowTunUploadCounterAvailable = false
        suspiciousWindowCount = 0
    }

    private fun resetTrafficMonitorForActiveChange(newActiveId: String?) {
        lastMonitoredActiveId = newActiveId
        lastTrafficAt = System.currentTimeMillis()
        lastTrafficMismatchHealthAt = 0L
        resetTrafficWindow()
    }

    // ---------------------------------------------------------
    // Low-priority IPv6 capability maintenance
    // ---------------------------------------------------------

    private suspend fun loadIpv6Queue() {
        if (!running || service.activeConfigId.isNullOrBlank()) return

        val now = System.currentTimeMillis()
        val normalCutoff = now - IPV6_RETEST_INTERVAL_MS
        val inconclusiveCutoff = now - IPV6_INCONCLUSIVE_RETRY_MS
        val alreadyQueued = ipv6Queue.toSet()

        val allConfigs = dao.getAllConfigs()
        val candidates = allConfigs.filter { config ->
            if (config.id in alreadyQueued) return@filter false
            when (config.ipv6SupportStatus.uppercase()) {
                "UNKNOWN" -> true
                "INCONCLUSIVE" ->
                    config.lastIpv6TestAt == null ||
                        config.lastIpv6TestAt <= inconclusiveCutoff
                "SUPPORTED", "UNSUPPORTED" ->
                    config.lastIpv6TestAt == null ||
                        config.lastIpv6TestAt <= normalCutoff
                else -> true
            }
        }.sortedWith(
            compareBy<ConfigEntity> {
                when (it.ipv6SupportStatus.uppercase()) {
                    "UNKNOWN" -> 0
                    "INCONCLUSIVE" -> 1
                    "SUPPORTED", "UNSUPPORTED" -> 2
                    else -> 0
                }
            }.thenBy { it.lastIpv6TestAt ?: 0L }
                .thenBy { it.backendRank ?: Int.MAX_VALUE }
                .thenBy { it.addedAt }
        )

        candidates.forEach { ipv6Queue.addLast(it.id) }

        Log.i(
            TAG,
            "IPV6_QUEUE_LOADED totalConfigs=${dao.getConfigCount()} " +
                "eligible=${candidates.size} queued=${ipv6Queue.size}"
        )
        DiagnosticLogger.record(
            category = "IPV6", event = "IPV6_QUEUE_LOADED",
            module = "ConfigTestScheduler",
            fields = mapOf(
                "totalConfigs" to allConfigs.size,
                "unknown" to allConfigs.count { it.ipv6SupportStatus.equals("UNKNOWN", true) },
                "inconclusive" to allConfigs.count { it.ipv6SupportStatus.equals("INCONCLUSIVE", true) },
                "supported" to allConfigs.count { it.ipv6SupportStatus.equals("SUPPORTED", true) },
                "unsupported" to allConfigs.count { it.ipv6SupportStatus.equals("UNSUPPORTED", true) },
                "newlyEligible" to candidates.size,
                "queued" to ipv6Queue.size
            )
        )
    }

    private suspend fun runIpv6Test(configId: String) {
        if (service.activeConfigId.isNullOrBlank()) {
            Log.i(TAG, "IPV6_TEST_SKIPPED activeMissing=true id=$configId")
            return
        }
        val config = dao.getConfigById(configId) ?: return

        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            Log.w(TAG, "IPV6_TEST_INCONCLUSIVE serviceNotReady=true id=$configId")
            return
        }

        val result = testClient.testIpv6DetailedAwait(
            shareLink = config.config,
            timeoutMs = IPV6_TIMEOUT_MS
        )

        if (result.isCancelled) {
            if (configId !in ipv6Queue) ipv6Queue.addFirst(configId)
            return
        }

        if (service.activeConfigId.isNullOrBlank()) {
            Log.i(TAG, "IPV6_TEST_RESULT_DISCARDED activeLostDuringTest=true id=$configId")
            return
        }

        val status = when (result.status.uppercase()) {
            "SUPPORTED" -> "SUPPORTED"
            "UNSUPPORTED" -> "UNSUPPORTED"
            else -> "INCONCLUSIVE"
        }

        val latency = result.pingMs.takeIf {
            status == "SUPPORTED" && it != null && it >= 0L
        }

        dao.updateIpv6TestResult(
            id = configId,
            status = status,
            latencyMs = latency,
            testedAt = System.currentTimeMillis()
        )

        Log.i(TAG, "IPV6_TEST_RESULT id=$configId status=$status latency=$latency reason=${result.reason}")
        DiagnosticLogger.record(
            category = "IPV6", event = "IPV6_TEST_RESULT",
            level = if (status == "INCONCLUSIVE") "WARN" else "INFO",
            module = "ConfigTestScheduler", message = result.reason.orEmpty(),
            fields = mapOf(
                "configId" to configId, "status" to status,
                "latencyMs" to latency, "cancelled" to result.isCancelled
            )
        )
    }
}
