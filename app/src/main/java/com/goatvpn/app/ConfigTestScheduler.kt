package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.content.ComponentCallbacks2
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Foreground test scheduler.
 *
 * Active, Reverse and General work use independent coordinators and Core paths.
 * Active lightweight health uses the verified main Hiddify TUN; full Active health
 * and recovery use a dedicated Core. Reverse uses its own Core; General and
 * Three-way share workers A/B/C.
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
        private const val INITIAL_BOOTSTRAP_RETRY_BASE_MS = 60_000L
        private const val INITIAL_BOOTSTRAP_RETRY_MAX_MS = 21_600_000L
        private const val INITIAL_BOOTSTRAP_RETRY_MAX_ATTEMPTS = 16
        private const val INITIAL_BOOTSTRAP_FEED_CHANGED_RETRY_MS = 5_000L
        private const val GENERAL_INTERVAL_MS = 3_600_000L
        private const val GENERAL_RETRY_DELAY_MS = 10_000L
        private const val THREE_WAY_COMPARISON_KEY = "THREE_WAY_PERIODIC_COMPARISON"
        private const val ACTIVE_HEALTH_COOLDOWN_MS = 60_000L
        private const val REQUIRED_ACTIVE_LIGHTWEIGHT_FAILURES = 1
        private const val FULL_TEST_BUSY_RETRY_MS = 30_000L
        private const val FULL_TEST_HEALTHY_RECHECK_MS = 60_000L
        private const val FULL_TEST_TRANSIENT_RETRY_MS = 10_000L
                private const val TRAFFIC_MISMATCH_HEALTH_COOLDOWN_MS = 60_000L
        
        // A traffic mismatch is meaningful only when there is real volume
        // on one side of the Xray TUN/proxy boundary.
        private const val MIN_DIRECTIONAL_ACTIVITY_BYTES = 16L * 1024L
        private const val MAX_UNMATCHED_DIRECTION_BYTES = 4L * 1024L
        private const val REQUIRED_SUSPICIOUS_WINDOWS = 2
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Independent lanes must not serialize through the process-wide maintenance gate.
    private val activeCoordinator = TestCoordinator(scope, preemptGlobalGate = false, serializeThroughGlobalGate = false)
    private val reverseCoordinator = TestCoordinator(scope, preemptGlobalGate = false, serializeThroughGlobalGate = false)
    private val generalCoordinator = TestCoordinator(scope, preemptGlobalGate = false, serializeThroughGlobalGate = false)
    private val hiddifyActiveHealthTester = HiddifyActiveHealthTester(service)
    private val activeHealthExecutionMutex = Mutex()
    @Volatile private var activeHealthPausedForTunReapply = false
    private var workerShutdownJob: Job? = null
    private val testTopology = GoatTestTopologyFactory.create(
        service.applicationContext,
        hiddifyActiveHealthTester::test
    )
    private val bootstrapManager = BootstrapManager(
        service = service,
        dao = dao,
        repository = repository,
        testClient = testClient,
        testTopology = testTopology,
        onActiveRecoveryRequested = { reason ->
            generalCoordinator.preemptBelow(
                TestCoordinator.Priority.ACTIVE_RECOVERY,
                reason
            )
        }
    )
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

    private var schedulerJob: Job? = null
    private var trafficMonitorJob: Job? = null
    private var healthMonitorJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var generalScanPending = false
    @Volatile private var reserveDiscoveryScheduled = false

    private var nextInitialBootstrapAt = 0L
    private var initialBootstrapRetryAttempt = 0
    private var lastRecoveryInternetOnline: Boolean? = null
    private var nextReserveDiscoveryAt = 0L
    private var nextGeneralAt = 0L
    private var nextThreeWayCheckAt = 0L
    private var nextWorkerMaintenanceAt = 0L
    private var lastRolePriorityMode: String? = null
    private var lastResourcePressureMode: String? = null
    @Volatile private var currentResourcePressureMode = "NORMAL"
    @Volatile private var systemMemoryConstrained = false
    @Volatile private var systemMemoryCritical = false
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

    /** Invalidate in-flight results whenever Android changes the physical default network. */
    fun onPhysicalNetworkChanged() {
        val epoch = testTopology.onNetworkChanged()
        if (service.activeConfigId.isNullOrBlank()) {
            initialBootstrapRetryAttempt = 0
            nextInitialBootstrapAt = 0L
            healthStatePrefs.edit()
                .remove("initial_bootstrap_retry_at_ms")
                .remove("initial_bootstrap_started_at_ms")
                .putInt("initial_bootstrap_retry_attempt", 0)
                .apply()
            DiagnosticLogger.record(
                category = "BOOTSTRAP",
                event = "INITIAL_BOOTSTRAP_BACKOFF_RESET_NETWORK_CHANGE",
                module = "ConfigTestScheduler",
                fields = mapOf("networkEpoch" to epoch)
            )
        }
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "TEST_NETWORK_EPOCH_ADVANCED",
            module = "ConfigTestScheduler",
            fields = mapOf("networkEpoch" to epoch, "reason" to "ANDROID_PHYSICAL_NETWORK_CHANGED")
        )
    }

    /** Wait for any main-TUN health probe to finish, then suppress new ones until resumed. */
    suspend fun pauseActiveHealthForTunReapply() {
        activeHealthPausedForTunReapply = true
        activeHealthExecutionMutex.withLock { /* drain an in-flight main-Core probe */ }
        DiagnosticLogger.record(
            category = "HEALTH", event = "ACTIVE_HEALTH_PAUSED_FOR_TUN_REAPPLY",
            module = "ConfigTestScheduler"
        )
    }

    fun resumeActiveHealthAfterTunReapply() {
        activeHealthPausedForTunReapply = false
        DiagnosticLogger.record(
            category = "HEALTH", event = "ACTIVE_HEALTH_RESUMED_AFTER_TUN_REAPPLY",
            module = "ConfigTestScheduler"
        )
    }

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
        initialBootstrapRetryAttempt = healthStatePrefs.getInt(
            "initial_bootstrap_retry_attempt", 0
        ).coerceIn(0, INITIAL_BOOTSTRAP_RETRY_MAX_ATTEMPTS)
        val interruptedBootstrapAt = healthStatePrefs.getLong("initial_bootstrap_started_at_ms", 0L)
            .coerceAtLeast(0L)
        val interruptedBootstrapRetryAt = if (
            interruptedBootstrapAt > 0L &&
            now - interruptedBootstrapAt < INITIAL_BOOTSTRAP_RETRY_BASE_MS
        ) interruptedBootstrapAt + INITIAL_BOOTSTRAP_RETRY_BASE_MS else 0L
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
        nextThreeWayCheckAt = now + 15_000L
        nextWorkerMaintenanceAt = now + 5_000L
        lastResourcePressureMode = null
        currentResourcePressureMode = "NORMAL"
        systemMemoryConstrained = false
        systemMemoryCritical = false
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
                "active=${service.activeConfigId}"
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
        val feedGenerationBefore = repository.getRecoverySubscriptionFeedGeneration()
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
                    val feedGenerationAfter = repository.getRecoverySubscriptionFeedGeneration()
                    val feedGenerationChanged = feedGenerationAfter != null &&
                        feedGenerationAfter != feedGenerationBefore
                    if (feedGenerationChanged) {
                        initialBootstrapRetryAttempt = 0
                    } else {
                        initialBootstrapRetryAttempt =
                            (initialBootstrapRetryAttempt + 1).coerceAtMost(INITIAL_BOOTSTRAP_RETRY_MAX_ATTEMPTS)
                    }
                    val retryDelayMs = if (feedGenerationChanged) {
                        INITIAL_BOOTSTRAP_FEED_CHANGED_RETRY_MS
                    } else {
                        initialBootstrapRetryDelayMs(initialBootstrapRetryAttempt)
                    }
                    nextInitialBootstrapAt = System.currentTimeMillis() + retryDelayMs
                    healthStatePrefs.edit()
                        .putLong("initial_bootstrap_retry_at_ms", nextInitialBootstrapAt)
                        .putInt("initial_bootstrap_retry_attempt", initialBootstrapRetryAttempt)
                        .remove("initial_bootstrap_started_at_ms")
                        .apply()
                    Log.w(
                        TAG,
                        "INITIAL_BOOTSTRAP_BACKOFF_AFTER_SEARCH retryAt=$nextInitialBootstrapAt " +
                            "delayMs=$retryDelayMs attempt=$initialBootstrapRetryAttempt feedChanged=$feedGenerationChanged"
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
                            "retryDelayMs" to retryDelayMs,
                            "retryAttempt" to initialBootstrapRetryAttempt,
                            "feedGenerationChanged" to feedGenerationChanged,
                            "feedGenerationBefore" to feedGenerationBefore,
                            "feedGenerationAfter" to feedGenerationAfter,
                            "vpnServiceStatus" to GoatVpnService.getCurrentStatus(),
                            "tunServiceStillRunning" to true
                        )
                    )
                } else if (bootstrapSucceeded) {
                    nextInitialBootstrapAt = 0L
                    initialBootstrapRetryAttempt = 0
                    healthStatePrefs.edit()
                        .remove("initial_bootstrap_retry_at_ms")
                        .remove("initial_bootstrap_started_at_ms")
                        .putInt("initial_bootstrap_retry_attempt", 0)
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

    /**
     * Android system memory pressure is distinct from the app's predictive
     * resource heuristic. Drop queued maintenance first; only RUNNING_CRITICAL
     * (or worse) may interrupt a running General/Three-way Core worker.
     */
    fun onSystemMemoryPressure(level: Int) {
        if (!running) return
        // UI_HIDDEN (20) and ordinary background transitions are not memory
        // pressure. Android's trim constants are not monotonically ordered.
        val constrained = when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> true
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> false
            else -> return
        }
        val severe = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        systemMemoryConstrained = constrained
        systemMemoryCritical = severe
        currentResourcePressureMode = when {
            severe -> "SYSTEM_CRITICAL"
            constrained -> "SYSTEM_CONSTRAINED"
            else -> "NORMAL"
        }
        val reason = "ANDROID_TRIM_MEMORY_LEVEL_$level"
        // Memory callbacks are advisory only. Never cancel queued tests or
        // preempt a running Core because of Android trim notifications.
        // Active/Reserve recovery priority rules remain independent of memory.
        DiagnosticLogger.record(
            category = "RESOURCE",
            event = "ANDROID_SYSTEM_MEMORY_PRESSURE_HANDLED",
            level = if (severe) "WARN" else "INFO",
            module = "ConfigTestScheduler",
            fields = mapOf(
                "trimLevel" to level,
                "systemMemoryConstrained" to constrained,
                "systemMemoryCritical" to severe,
                "runningLowPriorityMayBeCancelled" to false,
                "queuedTestsCancelled" to false,
                "runningTestsPreempted" to false,
                "policy" to "PRESERVE_QUEUED_AND_RUNNING_TESTS_MEMORY_ADVISORY_ONLY"
            )
        )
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

        activeCoordinator.shutdown()
        reverseCoordinator.shutdown()
        generalCoordinator.shutdown()
        testClient.disconnect()
        workerShutdownJob = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            testTopology.shutdownAllWorkers()
        }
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
        workerShutdownJob?.join()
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
                val reserveId = state.reserveConfigId
                val activeRolePresent =
                    activeId?.let { dao.getConfigById(it) != null } == true
                val reserveRolePresent =
                    reserveId?.let { dao.getConfigById(it) != null } == true
                val priorityMode = when {
                    !activeRolePresent -> "ACTIVE_RECOVERY"
                    !reserveRolePresent -> "REVERSE_RECOVERY"
                    else -> "NORMAL"
                }
                if (lastRolePriorityMode != priorityMode) {
                    lastRolePriorityMode = priorityMode
                    DiagnosticLogger.record(
                        category = "SCHEDULER",
                        event = "ROLE_PRIORITY_MODE_CHANGED",
                        level = if (priorityMode == "NORMAL") "INFO" else "WARN",
                        module = "ConfigTestScheduler",
                        fields = mapOf(
                            "mode" to priorityMode,
                            "activeId" to activeId,
                            "reserveId" to reserveId,
                            "priorityOrder" to when (priorityMode) {
                                "ACTIVE_RECOVERY" -> 0
                                "REVERSE_RECOVERY" -> 2
                                else -> 99
                            }
                        )
                    )
                }

                // App-observed pressure changes admission and queued work only.
                // Never interrupt a running Core merely because our own heuristic
                // reports CONSTRAINED/CRITICAL; Android's actual trim callbacks
                // are the only resource-pressure signal allowed to preempt running
                // low-priority workers.
                val predictivePressureMode = when {
                    testTopology.isUnderCriticalResourcePressure() -> "CRITICAL"
                    !testTopology.canRunThreeWayNow() -> "CONSTRAINED"
                    else -> "NORMAL"
                }
                val resourcePressureMode = when {
                    systemMemoryCritical -> "SYSTEM_CRITICAL"
                    systemMemoryConstrained -> "SYSTEM_CONSTRAINED"
                    predictivePressureMode != "NORMAL" -> predictivePressureMode
                    else -> "NORMAL"
                }
                currentResourcePressureMode = resourcePressureMode
                if (resourcePressureMode != lastResourcePressureMode) {
                    val previousMode = lastResourcePressureMode
                    lastResourcePressureMode = resourcePressureMode
                    DiagnosticLogger.record(
                        category = "RESOURCE",
                        event = "APP_RESOURCE_PRESSURE_MODE_CHANGED",
                        level = if (resourcePressureMode.contains("CRITICAL")) "WARN" else "INFO",
                        module = "ConfigTestScheduler",
                        fields = mapOf(
                            "previousMode" to previousMode,
                            "currentMode" to resourcePressureMode,
                            "runningCoreInterrupted" to false,
                            "queuedLowPriorityCancelled" to false,
                            "memoryAdmissionThrottleOnly" to (resourcePressureMode != "NORMAL")
                        )
                    )
                }

                if (now >= nextWorkerMaintenanceAt) {
                    nextWorkerMaintenanceAt = now + 5_000L
                    testTopology.shutdownIdleWorkers(now)
                }

                when {
                    !activeRolePresent -> {
                        // A physical-network OFFLINE -> ONLINE transition bypasses
                        // the retry timer so recovery resumes as soon as connectivity returns.
                        val internetOnline = bootstrapManager.isPhysicalInternetOnlineForRecovery()
                        val previousInternetOnline = lastRecoveryInternetOnline
                        lastRecoveryInternetOnline = internetOnline
                        if (previousInternetOnline == false && internetOnline) {
                            nextInitialBootstrapAt = now
                            initialBootstrapRetryAttempt = 0
                            healthStatePrefs.edit()
                                .remove("initial_bootstrap_retry_at_ms")
                                .remove("initial_bootstrap_started_at_ms")
                                .putInt("initial_bootstrap_retry_attempt", 0)
                                .apply()
                            DiagnosticLogger.record(
                                category = "NETWORK",
                                event = "ACTIVE_RECOVERY_NETWORK_RESTORED",
                                module = "ConfigTestScheduler",
                                fields = mapOf("retryBackoffBypassed" to true)
                            )
                        }
                        // Active Recovery owns the only useful work while Active is
                        // absent. Cancel queued maintenance and preempt an in-flight
                        // General/Three-way task; its worker is reconciled before reuse.
                        generalCoordinator.preemptBelow(
                            TestCoordinator.Priority.ACTIVE_RECOVERY,
                            "ACTIVE_ROLE_UNAVAILABLE"
                        )
                        generalCoordinator.cancelQueuedBelow(
                            TestCoordinator.Priority.ACTIVE_RECOVERY
                        )
                        reverseCoordinator.cancelQueuedBelow(
                            TestCoordinator.Priority.ACTIVE_RECOVERY
                        )
                        activeCoordinator.cancelQueuedBelow(
                            TestCoordinator.Priority.ACTIVE_RECOVERY
                        )
                        generalScanPending = false
                        if (now >= nextInitialBootstrapAt) {
                            if (activeId.isNullOrBlank()) {
                                if (!isScheduled("INITIAL_BOOTSTRAP")) {
                                    startBootstrapWithoutActive("NO_ACTIVE_CONFIG")
                                }
                            } else if (!isScheduled("ACTIVE_ROLE_MISSING_RECOVERY")) {
                                nextInitialBootstrapAt = now + GENERAL_RETRY_DELAY_MS
                                submitTask(
                                    key = "ACTIVE_ROLE_MISSING_RECOVERY",
                                    priority = TestCoordinator.Priority.ACTIVE_RECOVERY
                                ) {
                                    val recovered = bootstrapManager.recoverActive(
                                        failedActiveId = activeId,
                                        reason = "ACTIVE_ROLE_CONFIG_MISSING"
                                    )
                                    if (!recovered) {
                                        nextInitialBootstrapAt =
                                            System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                                    }
                                }
                            }
                        }
                    }

                    !reserveRolePresent -> {
                        // Active is valid but Reverse is empty. Reverse Recovery
                        // outranks all General scans and Three-way comparisons.
                        generalCoordinator.cancelQueuedBelow(
                            TestCoordinator.Priority.RESERVE_DISCOVERY
                        )
                        generalScanPending = false
                        if (now >= nextReserveDiscoveryAt && !reserveDiscoveryScheduled) {
                            nextReserveDiscoveryAt = now + RESERVE_DISCOVERY_RETRY_MS
                            reserveDiscoveryScheduled = true
                            val accepted = submitTask(
                                key = "RESERVE_DISCOVERY",
                                priority = TestCoordinator.Priority.RESERVE_DISCOVERY
                            ) {
                                try {
                                    val assigned = bootstrapManager.discoverReserve()
                                    val currentReserveId = repository.getBootstrapState().reserveConfigId
                                    val currentReservePresent =
                                        currentReserveId?.let { dao.getConfigById(it) != null } == true
                                    if (!assigned && !currentReservePresent) {
                                        nextReserveDiscoveryAt =
                                            System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                                    }
                                } catch (cancelled: CancellationException) {
                                    nextReserveDiscoveryAt =
                                        System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                                    throw cancelled
                                } finally {
                                    reserveDiscoveryScheduled = false
                                }
                            }
                            if (!accepted) reserveDiscoveryScheduled = false
                        }
                    }

                    else -> {
                        // Both managed roles are populated: normal cadence resumes.
                        if (now >= nextThreeWayCheckAt) {
                            nextThreeWayCheckAt = now + 15_000L
                            if (!isScheduled("THREE_WAY_CANDIDATE_RECHECK") &&
                                !isScheduled(THREE_WAY_COMPARISON_KEY)
                            ) {
                                submitTask(
                                    key = "THREE_WAY_CANDIDATE_RECHECK",
                                    priority = TestCoordinator.Priority.OPTIMIZATION
                                ) {
                                    val latest = repository.getBootstrapState()
                                    if (service.activeConfigId.isNullOrBlank() ||
                                        latest.reserveConfigId.isNullOrBlank()
                                    ) return@submitTask

                                    val candidateId =
                                        bootstrapManager.findCompetitiveGeneralCandidateForOptimization()
                                    if (candidateId != null) {
                                        queueThreeWayComparison(
                                            generalCandidateId = candidateId,
                                            trigger = "FRESH_ROLE_SNAPSHOT_RECHECK"
                                        )
                                    } else {
                                        DiagnosticLogger.record(
                                            category = "OPTIMIZATION",
                                            event = "THREE_WAY_RECHECK_NO_COMPETITIVE_CANDIDATE",
                                            module = "ConfigTestScheduler",
                                            fields = mapOf(
                                                "activeId" to service.activeConfigId,
                                                "reserveId" to latest.reserveConfigId
                                            )
                                        )
                                    }
                                }
                            }
                        }

                        if (now >= nextGeneralAt) {
                            nextGeneralAt = now + GENERAL_INTERVAL_MS
                            generalScanPending = true
                        }
                        if (generalScanPending && !reserveDiscoveryScheduled &&
                            resourcePressureMode != "CRITICAL" &&
                            resourcePressureMode != "SYSTEM_CRITICAL"
                        ) {
                            queueGeneralScan()
                        }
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
    private suspend fun queueThreeWayComparison(generalCandidateId: String, trigger: String): Boolean {
        if (currentResourcePressureMode != "NORMAL") {
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_RESOURCE_PRESSURE_BYPASSED",
                level = "WARN",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "candidateId" to generalCandidateId,
                    "resourcePressureMode" to currentResourcePressureMode,
                    "runningWorkWillBePreserved" to true
                )
            )
        }
        val roleSnapshot = repository.getBootstrapState()
        val activeId = service.activeConfigId
        val activePresent = activeId?.let { dao.getConfigById(it) != null } == true
        val reservePresent = roleSnapshot.reserveConfigId?.let { dao.getConfigById(it) != null } == true
        if (!activePresent || !reservePresent) {
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_REJECTED_ROLE_RECOVERY_PENDING",
                level = "WARN",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "activeId" to activeId,
                    "activePresent" to activePresent,
                    "reserveId" to roleSnapshot.reserveConfigId,
                    "reservePresent" to reservePresent,
                    "generalCandidateId" to generalCandidateId
                )
            )
            return false
        }
        val accepted = submitTask(
            key = THREE_WAY_COMPARISON_KEY,
            priority = TestCoordinator.Priority.OPTIMIZATION
        ) {
            val state = repository.getBootstrapState()
            val activeId = service.activeConfigId
            val activePresent = activeId?.let { dao.getConfigById(it) != null } == true
            val reservePresent = state.reserveConfigId?.let { dao.getConfigById(it) != null } == true
            if (!activePresent || !reservePresent) {
                DiagnosticLogger.record(
                    category = "OPTIMIZATION",
                    event = "THREE_WAY_ABORTED_ROLE_RECOVERY_PENDING",
                    level = "WARN",
                    module = "ConfigTestScheduler",
                    fields = mapOf(
                        "activeId" to activeId, "activePresent" to activePresent,
                        "reserveId" to state.reserveConfigId, "reservePresent" to reservePresent
                    )
                )
                return@submitTask
            }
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

    private fun initialBootstrapRetryDelayMs(attempt: Int): Long {
        val exponent = (attempt - 1).coerceIn(0, 8)
        return (INITIAL_BOOTSTRAP_RETRY_BASE_MS * (1L shl exponent))
            .coerceAtMost(INITIAL_BOOTSTRAP_RETRY_MAX_MS)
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
     * Every non-PASS lightweight result escalates immediately to the authoritative
     * isolated Full Active test. The lightweight lane never changes roles.
     */
    private fun updateActiveProbeFailureStreak(
        configId: String,
        result: HealthProbeResult
    ): Int = synchronized(healthStateLock) {
        if (activeProbeFailureConfigId != configId) {
            activeProbeFailureConfigId = configId
            activeProbeFailureStreak = 0
        }
        if (result.status != "PASS") {
            activeProbeFailureStreak++
        } else {
            activeProbeFailureStreak = 0
        }
        activeProbeFailureStreak
    }

    private fun isFullTestHealthy(result: XrayTestResult?): Boolean =
        result?.let {
            TestSpeedPolicy.isFullRolePass(
                status = it.status,
                downloadSpeedKbps = it.downloadSpeedKbps,
                failed = it.isFailed,
                inconclusive = it.isInconclusive,
                cancelled = it.isCancelled
            )
        } == true

    private fun isTestServiceBusy(result: XrayTestResult?): Boolean =
        result?.isInconclusive == true &&
            result.reason.orEmpty().contains("another test", ignoreCase = true)

    private fun isActiveProbeAvailable(configId: String?): Boolean {
        if (configId.isNullOrBlank()) return false
        return synchronized(healthStateLock) {
            activeBlockedUntilChangeId != configId &&
                activeFullTestInFlightId != configId
        }
    }

    private fun isReserveProbeAvailable(configId: String?): Boolean {
        if (configId.isNullOrBlank()) return false
        return synchronized(healthStateLock) {
            reserveBlockedUntilChangeId != configId &&
                reserveFullTestInFlightId != configId
        }
    }

    private suspend fun healthMonitorLoop() {
        Log.i(TAG, "LIGHTWEIGHT_HEALTH_MONITOR_STARTED interval=5000ms active=HIDDIFY_OFFICIAL_URLTEST_ACTIVE reverseCoreBytes=524288")

        while (running && scope.isActive) {
            try {
                val activeId = service.activeConfigId
                val reserveId = repository.getBootstrapState().reserveConfigId
                val activePresent = activeId?.let { dao.getConfigById(it) != null } == true
                if (!activePresent) {
                    // The scheduler's Active Recovery owns this state; do not
                    // run a stale Active/Reserve lightweight check in parallel.
                    delay(500L)
                    continue
                }
                if (!reserveRoleInitialized || lastObservedReserveId != reserveId) {
                    // Release the old persistent Core as soon as the Reserve role changes.
                    // Restart the dual-role cadence from Active so a newly assigned
                    // Reserve is never probed ahead of the current Active.
                    lastObservedReserveId = reserveId
                    reserveRoleInitialized = true
                    nextDualHealthRole = "ACTIVE"
                }

                // Active Recovery owns the system while Active is empty.
                // Do not start a Reserve lightweight Core that could contend
                // with the higher-priority recovery candidate tests.
                if (activeId.isNullOrBlank()) {
                    delay(500L)
                    continue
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
                    val result = activeHealthExecutionMutex.withLock {
                        if (activeHealthPausedForTunReapply) null
                        else probeActiveWithTunnelVerification(expectedId)
                    }
                    if (result == null) {
                        delay(250L)
                        continue
                    }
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
                        if (result.status != "PASS") {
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
                        synchronized(healthStateLock) {
                            reserveBlockedUntilChangeId = expectedId
                            persistBlockedHealthStateLocked()
                        }
                        Log.w(TAG, "RESERVE_LIGHTWEIGHT_SKIPPED configMissing=true id=$expectedId")
                        generalCoordinator.cancelQueuedBelow(
                            TestCoordinator.Priority.RESERVE_DISCOVERY
                        )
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
                        val reverseOutcome = testTopology.runReverse(
                            IndependentTestTopology.TestRequest(
                                configId = expectedId,
                                config = reserve.config,
                                kind = "REVERSE_LIGHT",
                                networkEpoch = testTopology.currentNetworkEpoch()
                            )
                        )
                        val result = HealthProbeResult(
                            role = "RESERVE",
                            configId = expectedId,
                            status = reverseOutcome.status,
                            directHealthy = hasValidatedDirectInternet(),
                            successfulTarget = if (reverseOutcome.status == "PASS") "HIDDIFY_CORE_URLTEST" else null,
                            reason = reverseOutcome.reason,
                            bytesRead = 0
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
                            if (result.status != "PASS") {
                                DiagnosticLogger.record(
                                    category = "HEALTH", event = "REVERSE_LIGHTWEIGHT_NON_PASS_ESCALATED",
                                    level = "WARN", module = "ConfigTestScheduler",
                                    fields = mapOf("reserveId" to expectedId, "status" to result.status,
                                        "directHealthy" to result.directHealthy, "reason" to result.reason)
                                )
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
     * The lightweight Active probe uses a normal app socket while the main
     * Hiddify TUN/data plane is verified. Android VPN Network handles and
     * legacy traffic counters are optional corroborating diagnostics only.
     */
    private fun hasValidatedDirectInternet(): Boolean {
        val connectivity = service.getSystemService(ConnectivityManager::class.java) ?: return false
        return connectivity.allNetworks.any { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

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

        if (service.activeConfigId != expectedActiveId) {
            return inconclusive(
                "ACTIVE_CHANGED_BEFORE_LIGHTWEIGHT_PROBE:expected=$expectedActiveId current=${service.activeConfigId}"
            )
        }

        // GoatVPN itself is excluded from its own TUN. Do not use a normal
        // app socket or pretend its direct-network transfer proves VPN health.
        // This lane checks the retained TUN, active profile and official
        // Hiddify UrlTestActive outbound through the production Core.
        val outcome = testTopology.runActive(
            IndependentTestTopology.TestRequest(
                configId = expectedActiveId,
                config = dao.getConfigById(expectedActiveId)?.config.orEmpty(),
                kind = "ACTIVE_LIGHT",
                networkEpoch = testTopology.currentNetworkEpoch()
            )
        )

        if (service.activeConfigId != expectedActiveId) {
            return inconclusive(
                "ACTIVE_CHANGED_DURING_LIGHTWEIGHT_PROBE:expected=$expectedActiveId current=${service.activeConfigId}"
            )
        }

        val directHealthy = hasValidatedDirectInternet()
        val result = HealthProbeResult(
            role = "ACTIVE",
            configId = expectedActiveId,
            status = outcome.status,
            directHealthy = directHealthy,
            successfulTarget = if (outcome.status == "PASS") "HIDDIFY_OFFICIAL_URLTEST_ACTIVE" else null,
            reason = outcome.reason,
            bytesRead = 0,
            networkHandle = null
        )

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "ACTIVE_LIGHTWEIGHT_ROUTE_VALIDATED",
            level = if (outcome.status == "PASS") "INFO" else "WARN",
            module = "ConfigTestScheduler",
            message = outcome.reason.orEmpty(),
            fields = mapOf(
                "activeId" to expectedActiveId,
                "status" to outcome.status,
                "routeEvidence" to "HIDDIFY_TUN_DESCRIPTOR+PROFILE_ID+OFFICIAL_URLTEST_ACTIVE",
                "legacyTunCountersRequired" to false,
                "vpnNetworkHandleRequired" to false,
                "appSocketDownloadUsed" to false,
                "directHealthy" to directHealthy
            )
        )
        return result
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
                generalCoordinator.cancelQueuedBelow(
                    TestCoordinator.Priority.ACTIVE_HEALTH
                )
                fullResult = activeCoordinator.execute(
                    name = "ACTIVE_HEALTH_FULL_$activeId",
                    priority = TestCoordinator.Priority.ACTIVE_HEALTH
                ) {
                    if (service.activeConfigId == activeId) {
                        bootstrapManager.checkActiveHealthFullTest(activeId)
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
                generalCoordinator.cancelQueuedBelow(
                    TestCoordinator.Priority.RESERVE_HEALTH
                )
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

    private suspend fun queueGeneralScan() {
        val pressureMode = currentResourcePressureMode
        if (pressureMode == "CRITICAL" || pressureMode == "SYSTEM_CRITICAL") {
            return
        }
        val roleSnapshot = repository.getBootstrapState()
        val activeId = service.activeConfigId
        val activePresent = activeId?.let { dao.getConfigById(it) != null } == true
        val reservePresent = roleSnapshot.reserveConfigId?.let { dao.getConfigById(it) != null } == true
        if (!activePresent || !reservePresent) {
            generalScanPending = true
            DiagnosticLogger.record(
                category = "GENERAL",
                event = "GENERAL_SCAN_DEFERRED_ROLE_RECOVERY",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "activeId" to activeId, "activePresent" to activePresent,
                    "reserveId" to roleSnapshot.reserveConfigId, "reservePresent" to reservePresent
                )
            )
            return
        }
        val accepted = submitTask(
            key = "GENERAL_SCAN",
            priority = TestCoordinator.Priority.GENERAL
        ) {
            // Re-evaluate pressure at dispatch time: this orchestration task may
            // have been queued just before Android or the resource controller
            // entered a constrained state.
            val dispatchPressure = currentResourcePressureMode
            if (dispatchPressure == "CRITICAL" || dispatchPressure == "SYSTEM_CRITICAL") {
                generalScanPending = true
                return@submitTask
            }
            val maxCandidates = if (dispatchPressure == "NORMAL") 2 else 1
            // Select distinct configs before dispatching; constrained mode uses
            // one General Core, normal mode may use two independent workers.
            val results = bootstrapManager.testNextGeneralCandidates(maxCandidates = maxCandidates)
            var queuedThreeWay = false
            results.filter { it.configId != null && !it.networkUnavailable }.forEach { result ->
                if (!result.healthyCandidate) return@forEach
                val candidateId = result.configId ?: return@forEach
                synchronized(healthStateLock) {
                    var blockedStateChanged = false
                    if (activeBlockedUntilChangeId == candidateId) {
                        activeBlockedUntilChangeId = null
                        blockedStateChanged = true
                    }
                    if (reserveBlockedUntilChangeId == candidateId) {
                        reserveBlockedUntilChangeId = null
                        blockedStateChanged = true
                    }
                    if (blockedStateChanged) persistBlockedHealthStateLocked()
                }
                val latestRoles = repository.getBootstrapState()
                val isManagedRoleCandidate =
                    candidateId == service.activeConfigId ||
                        candidateId == latestRoles.reserveConfigId
                val outranksManagedRole = !isManagedRoleCandidate &&
                    bootstrapManager.shouldOptimizeThreeWay(candidateId)
                DiagnosticLogger.record(
                    category = "OPTIMIZATION",
                    event = "THREE_WAY_GENERAL_CANDIDATE_EVALUATED",
                    level = if (outranksManagedRole) "INFO" else "DEBUG",
                    module = "ConfigTestScheduler",
                    fields = mapOf(
                        "generalCandidateId" to candidateId,
                        "generalHealthy" to true,
                        "isManagedRoleCandidate" to isManagedRoleCandidate,
                        "outranksActiveOrReserve" to outranksManagedRole
                    )
                )
                if (outranksManagedRole && !queuedThreeWay) {
                    queuedThreeWay = queueThreeWayComparison(
                        generalCandidateId = candidateId,
                        trigger = "GENERAL_OUTRANKS_ACTIVE_OR_RESERVE"
                    )
                }
            }

            when {
                results.any { it.networkUnavailable } -> {
                    generalScanPending = false
                    nextGeneralAt = System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                    DiagnosticLogger.record(
                        category = "GENERAL", event = "GENERAL_BATCH_PAUSED_NETWORK",
                        level = "WARN", module = "ConfigTestScheduler",
                        fields = mapOf("candidateIds" to results.mapNotNull { it.configId },
                            "retryAt" to nextGeneralAt)
                    )
                }
                results.any { it.deferred } -> {
                    generalScanPending = false
                    nextGeneralAt = System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                    DiagnosticLogger.record(
                        category = "GENERAL", event = "GENERAL_BATCH_DEFERRED_RETRY_SCHEDULED",
                        module = "ConfigTestScheduler",
                        fields = mapOf("retryAt" to nextGeneralAt,
                            "reason" to "CANDIDATES_ALREADY_IN_FLIGHT")
                    )
                }
                results.isEmpty() -> {
                    generalScanPending = false
                    Log.i(TAG, "GENERAL_SCAN_CAUGHT_UP")
                }
                else -> {
                    generalScanPending = true
                    DiagnosticLogger.record(
                        category = "GENERAL", event = "GENERAL_BATCH_COMPLETED",
                        module = "ConfigTestScheduler",
                        fields = mapOf("candidateIds" to results.mapNotNull { it.configId },
                            "candidateCount" to results.size,
                            "threeWayQueued" to queuedThreeWay,
                            "nextBatchPending" to true)
                    )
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

    private fun coordinatorFor(
        key: String,
        priority: TestCoordinator.Priority
    ): TestCoordinator = when {
        // Initial bootstrap is Active-role work. Keep it out of the General
        // coordinator so it cannot preempt an in-flight General/Three-way task.
        key == "INITIAL_BOOTSTRAP" -> activeCoordinator
        priority == TestCoordinator.Priority.RESERVE_HEALTH ||
            priority == TestCoordinator.Priority.RESERVE_DISCOVERY -> reverseCoordinator
        priority == TestCoordinator.Priority.GENERAL ||
            priority == TestCoordinator.Priority.OPTIMIZATION -> generalCoordinator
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
                if (key == "RESERVE_DISCOVERY" && running) {
                    nextReserveDiscoveryAt = System.currentTimeMillis() + GENERAL_RETRY_DELAY_MS
                    reserveDiscoveryScheduled = false
                    Log.w(TAG, "RESERVE_DISCOVERY_CANCELLED retryAt=$nextReserveDiscoveryAt")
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
                if (key == "RESERVE_DISCOVERY") reserveDiscoveryScheduled = false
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

        // Hiddify Next's official SystemInfo stream exposes Core traffic
        // totals/rates, not an independent Android TUN byte counter. When the
        // TUN counter is unavailable, use Core deltas for activity/idle tracking
        // only; never compare them against themselves or infer a pipeline gap.
        if (
            traffic.tunDownloadBytes > 0L ||
            traffic.tunUploadBytes > 0L ||
            ((!traffic.tunDownloadCounterAvailable && !traffic.tunUploadCounterAvailable) &&
                (traffic.downloadBytes > 0L || traffic.uploadBytes > 0L))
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
            !tunCountersAvailable -> if (proxyActivity >= MIN_DIRECTIONAL_ACTIVITY_BYTES) {
                "CORE_STATS_ONLY"
            } else {
                "CORE_STATS_IDLE_OR_UNAVAILABLE"
            }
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

}
