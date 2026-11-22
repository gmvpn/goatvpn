package com.goatvpn.app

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
 * All actual test work is submitted to TestCoordinator. Active and Reserve
 * are managed exclusively by BootstrapManager; no Standby queue exists here.
 */
class ConfigTestScheduler(
    private val service: GoatVpnService,
    private val dao: ConfigDao,
    private val repository: ConfigRepository,
    private val testClient: XrayTestClient
) {
    companion object {
        private const val TAG = "ConfigTestScheduler"

        private const val LOOP_DELAY_MS = 500L
        private const val TRAFFIC_MONITOR_INTERVAL_MS = 5_000L
        private const val TRAFFIC_WINDOW_MS = 5_000L
        private const val ACTIVE_HEALTH_INTERVAL_MS = 180_000L
                private const val RESERVE_DISCOVERY_RETRY_MS = 180_000L
        private const val INITIAL_BOOTSTRAP_RETRY_MS = 180_000L
        private const val GENERAL_INTERVAL_MS = 3_600_000L
        private const val GENERAL_RETRY_DELAY_MS = 10_000L
        private const val IPV6_SCAN_INTERVAL_MS = 3_600_000L
        private const val IPV6_RETEST_INTERVAL_MS = 86_400_000L
        private const val IPV6_INCONCLUSIVE_RETRY_MS = 3_600_000L
        private const val IPV6_SERVICE_RETRY_MS = 60_000L
        private const val IPV6_TIMEOUT_MS = 90_000L
        private const val ACTIVE_HEALTH_COOLDOWN_MS = 60_000L
    
        private const val MIN_UPLOAD_BYTES = 16L * 1024L
        // 125 KB/s over one five-second observation window.
        private const val MIN_DOWNLOAD_BYTES_FOR_HEALTH = 125L * 1024L * TRAFFIC_WINDOW_MS / 1_000L
        private const val REQUIRED_SUSPICIOUS_WINDOWS = 2

        private const val MINIMUM_SPEED_KBPS = 40.0
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coordinator = TestCoordinator(scope)
    private val bootstrapManager = BootstrapManager(
        service = service,
        dao = dao,
        repository = repository,
        testClient = testClient
    )

    private val schedulingLock = Any()
    private val scheduledKeys = mutableSetOf<String>()
    private val ipv6Queue = ArrayDeque<String>()

    private var schedulerJob: Job? = null
    private var trafficMonitorJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var generalScanPending = false

    private var nextInitialBootstrapAt = 0L
    private var nextActiveHealthAt = 0L
    private var nextReserveDiscoveryAt = 0L
    private var nextGeneralAt = 0L
    private var nextIpv6ScanAt = 0L
    private var nextIpv6AttemptAt = 0L
    private var lastActiveHealthAt = 0L

    private var trafficWindowStartedAt = 0L
    private var trafficWindowDownloadBytes = 0L
    private var trafficWindowUploadBytes = 0L
    private var suspiciousWindowCount = 0
    private var lastTrafficAt = 0L
    private var lastIdleCheckAt = 0L
    private var lastMonitoredActiveId: String? = null

    fun start() {
        if (running) return
        DiagnosticLogger.initialize(service.applicationContext)
        running = true

        val now = System.currentTimeMillis()
        nextInitialBootstrapAt = now
        nextActiveHealthAt = now
        nextReserveDiscoveryAt = now
        nextGeneralAt = now
        nextIpv6ScanAt = now
        generalScanPending = true

        resetTrafficWindow()
        lastTrafficAt = now
        lastIdleCheckAt = now
        lastMonitoredActiveId = service.activeConfigId

        Log.i(
            TAG,
            "Scheduler started model=ACTIVE_RESERVE " +
                "activeHealthInterval=${ACTIVE_HEALTH_INTERVAL_MS}ms " +
                "reserveValidation=withActiveHealth " +
                "generalInterval=${GENERAL_INTERVAL_MS}ms " +
                "ipv6ScanInterval=${IPV6_SCAN_INTERVAL_MS}ms active=${service.activeConfigId}"
        )

        DiagnosticLogger.record(
            category = "SCHEDULER", event = "FOREGROUND_SCHEDULER_STARTED",
            module = "ConfigTestScheduler",
            fields = mapOf(
                "activeId" to service.activeConfigId,
                "activeHealthIntervalMs" to ACTIVE_HEALTH_INTERVAL_MS,
                "reserveDiscoveryRetryMs" to RESERVE_DISCOVERY_RETRY_MS,
                "generalIntervalMs" to GENERAL_INTERVAL_MS,
                "ipv6IntervalMs" to IPV6_SCAN_INTERVAL_MS
            )
        )
        trafficMonitorJob = scope.launch { trafficMonitorLoop() }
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
            module = "ConfigTestScheduler", fields = mapOf("reason" to reason)
        )
        submitTask(
            key = "INITIAL_BOOTSTRAP",
            priority = TestCoordinator.Priority.ACTIVE_RECOVERY
        ) {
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
                    Log.w(
                        TAG,
                        "INITIAL_BOOTSTRAP_BACKOFF_AFTER_SEARCH " +
                            "retryAt=$nextInitialBootstrapAt"
                    )
                }
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false

        schedulerJob?.cancel()
        trafficMonitorJob?.cancel()
        schedulerJob = null
        trafficMonitorJob = null

        synchronized(schedulingLock) {
            scheduledKeys.clear()
        }

        ipv6Queue.clear()
        coordinator.shutdown()
        testClient.disconnect()
        scope.cancel()

        Log.i(TAG, "Scheduler stopped")
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "FOREGROUND_SCHEDULER_STOPPED",
            module = "ConfigTestScheduler"
        )
    }

    private suspend fun schedulerLoop() {
        try {
            bootstrapManager.initializeRoles()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "BOOTSTRAP_ROLE_INITIALIZATION_FAILED", error)
        }

        // A restored Active must be checked before any lower-priority work.
        service.activeConfigId?.let {
            queueActiveHealth(it, "CONNECT_INITIAL_CHECK", force = true)
        }

        while (running && scope.isActive) {
            try {
                val now = System.currentTimeMillis()
                val activeId = service.activeConfigId
                val state = repository.getBootstrapState()

                if (activeId.isNullOrBlank()) {
                    if (now >= nextInitialBootstrapAt && !isScheduled("INITIAL_BOOTSTRAP")) {
                        startBootstrapWithoutActive("NO_ACTIVE_CONFIG")
                    }
                } else {
                    if (now >= nextActiveHealthAt) {
                        nextActiveHealthAt = now + ACTIVE_HEALTH_INTERVAL_MS
                        queueActiveHealth(activeId, "PERIODIC_ACTIVE_HEALTH")
                    }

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

                if (!generalScanPending && now >= nextGeneralAt) {
                    generalScanPending = true
                }

                if (
                    generalScanPending &&
                    !activeId.isNullOrBlank() &&
                    !testClient.isActiveHealthPending()
                ) {
                    queueGeneralScan()
                }

                if (now >= nextIpv6ScanAt) {
                    nextIpv6ScanAt = now + IPV6_SCAN_INTERVAL_MS
                    loadIpv6Queue()
                }

                if (
                    ipv6Queue.isNotEmpty() &&
                    now >= nextIpv6AttemptAt &&
                    !testClient.isActiveHealthPending()
                ) {
                    queueNextIpv6Test()
                }

            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Scheduler loop error", error)
            }

            delay(LOOP_DELAY_MS)
        }
    }

    private fun queueActiveHealth(
        activeId: String,
        reason: String,
        force: Boolean = false
    ) {
        if (!running || service.activeConfigId != activeId) return

        val now = System.currentTimeMillis()
        if (
            !force &&
            lastActiveHealthAt != 0L &&
            now - lastActiveHealthAt < ACTIVE_HEALTH_COOLDOWN_MS
        ) {
            Log.d(TAG, "ACTIVE_HEALTH_SKIPPED_COOLDOWN active=$activeId reason=$reason")
            return
        }

        lastActiveHealthAt = now
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_HEALTH_SCHEDULED",
            module = "ConfigTestScheduler",
            fields = mapOf("activeId" to activeId, "reason" to reason, "forced" to force)
        )
        submitTask(
            key = "ACTIVE_HEALTH",
            priority = TestCoordinator.Priority.ACTIVE_RECOVERY
        ) {
            if (service.activeConfigId == activeId) {
                bootstrapManager.checkActiveHealth(reason)
            }
            if (service.activeConfigId.isNullOrBlank()) {
                nextInitialBootstrapAt =
                    System.currentTimeMillis() + INITIAL_BOOTSTRAP_RETRY_MS
                Log.w(
                    TAG,
                    "INITIAL_BOOTSTRAP_BACKOFF_AFTER_RECOVERY retryAt=$nextInitialBootstrapAt"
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
                    val now = System.currentTimeMillis()
                    val oldestTestAt = dao.getNextGeneralTestAt()
                    nextGeneralAt = oldestTestAt
                        ?.plus(GENERAL_INTERVAL_MS)
                        ?.coerceAtLeast(now + LOOP_DELAY_MS)
                        ?: (now + GENERAL_INTERVAL_MS)
                    Log.i(
                        TAG,
                        "GENERAL_SCAN_CAUGHT_UP nextDueAt=$nextGeneralAt " +
                            "oldestGeneralTestAt=$oldestTestAt"
                    )
                }

                else -> {
                    Log.i(
                        TAG,
                        "GENERAL_RESULT_STORED config=${result.configId} healthy=${result.healthyCandidate}; " +
                            "drainingDueGeneralQueue=true"
                    )
                    // Keep draining: the next oldest due config is picked after
                    // this task releases its scheduler key. Higher priorities
                    // remain ahead in TestCoordinator.
                    generalScanPending = true
                    nextGeneralAt = System.currentTimeMillis()
                }
            }

            if (result.configId != null && !result.networkUnavailable) {
                // OPTIMIZATION (priority 3) runs ahead of ordinary General (priority 4)
                // and IPv6 (priority 5), while Active/Reserve health retains precedence.
                val comparisonAccepted = submitTask(
                    key = "GENERAL_COMPARISON",
                    priority = TestCoordinator.Priority.OPTIMIZATION
                ) {
                    bootstrapManager.optimizeBestGeneralCandidate()
                }
                Log.i(
                    TAG,
                    "GENERAL_COMPARISON_SUBMITTED accepted=$comparisonAccepted " +
                        "triggerConfig=${result.configId} priority=OPTIMIZATION"
                )
            }
        }
        if (accepted) {
            DiagnosticLogger.record(
                category = "GENERAL", event = "GENERAL_SCAN_SCHEDULED",
                module = "ConfigTestScheduler",
                fields = mapOf(
                    "nextGeneralAt" to nextGeneralAt,
                    "drainingDueQueue" to generalScanPending
                )
            )
        }
    }

    private fun queueNextIpv6Test() {
        val configId = ipv6Queue.firstOrNull() ?: return
        submitTask(
            key = "IPV6_$configId",
            priority = TestCoordinator.Priority.IPV6
        ) {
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
                coordinator.execute(
                    name = key,
                    priority = priority,
                    action = action
                )
            } catch (cancelled: CancellationException) {
                Log.i(TAG, "SCHEDULED_TASK_CANCELLED key=$key")
            } catch (error: Exception) {
                Log.e(TAG, "SCHEDULED_TASK_FAILED key=$key", error)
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
        trafficWindowDownloadBytes += traffic.downloadBytes.coerceAtLeast(0L)
        trafficWindowUploadBytes += traffic.uploadBytes.coerceAtLeast(0L)

        if (traffic.downloadBytes > 0L || traffic.uploadBytes > 0L) {
            lastTrafficAt = now
        }

        if (now - trafficWindowStartedAt >= TRAFFIC_WINDOW_MS) {
            evaluateTrafficWindow(activeId, now)
        }

    }

    private fun evaluateTrafficWindow(activeId: String, now: Long) {
        val download = trafficWindowDownloadBytes
        val upload = trafficWindowUploadBytes
        val suspicious =
            upload >= MIN_UPLOAD_BYTES &&
                download < MIN_DOWNLOAD_BYTES_FOR_HEALTH

        Log.d(
            TAG,
            "ACTIVE_TRAFFIC_WINDOW active=$activeId upload=${upload / 1024}KB " +
                "download=${download / 1024}KB minDownload=${MIN_DOWNLOAD_BYTES_FOR_HEALTH / 1024}KB " +
                "suspicious=$suspicious"
        )
        DiagnosticLogger.record(
            category = "ACTIVE", event = "ACTIVE_TRAFFIC_WINDOW_EVALUATED",
            level = if (suspicious) "WARN" else "DEBUG",
            module = "ConfigTestScheduler",
            fields = mapOf(
                "activeId" to activeId,
                "windowMs" to TRAFFIC_WINDOW_MS,
                "uploadBytes" to upload,
                "downloadBytes" to download,
                "minimumUploadBytes" to MIN_UPLOAD_BYTES,
                "minimumDownloadBytes" to MIN_DOWNLOAD_BYTES_FOR_HEALTH,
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
        trafficWindowDownloadBytes = 0L
        trafficWindowUploadBytes = 0L

        if (suspiciousWindowCount >= REQUIRED_SUSPICIOUS_WINDOWS) {
            Log.w(TAG, "ACTIVE_TRAFFIC_LOW_THROUGHPUT_CONFIRMED active=$activeId windows=$REQUIRED_SUSPICIOUS_WINDOWS")
            DiagnosticLogger.record(
                category = "ACTIVE", event = "ACTIVE_TRAFFIC_SUSPICION_CONFIRMED",
                level = "WARN", module = "ConfigTestScheduler",
                fields = mapOf(
                    "activeId" to activeId,
                    "windows" to REQUIRED_SUSPICIOUS_WINDOWS,
                    "windowMs" to TRAFFIC_WINDOW_MS,
                    "uploadBytes" to upload,
                    "downloadBytes" to download,
                    "minimumDownloadBytes" to MIN_DOWNLOAD_BYTES_FOR_HEALTH
                )
            )
            suspiciousWindowCount = 0
            queueActiveHealth(activeId, "TWO_SUSPICIOUS_WINDOWS")
        }
    }

    private fun resetTrafficWindow() {
        trafficWindowStartedAt = System.currentTimeMillis()
        trafficWindowDownloadBytes = 0L
        trafficWindowUploadBytes = 0L
        suspiciousWindowCount = 0
    }

    private fun resetTrafficMonitorForActiveChange(newActiveId: String?) {
        lastMonitoredActiveId = newActiveId
        lastTrafficAt = System.currentTimeMillis()
        lastIdleCheckAt = lastTrafficAt
        resetTrafficWindow()
    }

    // ---------------------------------------------------------
    // Low-priority IPv6 capability maintenance
    // ---------------------------------------------------------

    private suspend fun loadIpv6Queue() {
        if (!running) return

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
        val config = dao.getConfigById(configId) ?: return

        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            if (running && configId !in ipv6Queue) {
                ipv6Queue.addFirst(configId)
            }
            nextIpv6AttemptAt = System.currentTimeMillis() + IPV6_SERVICE_RETRY_MS
            Log.w(
                TAG,
                "IPV6_TEST_INCONCLUSIVE serviceNotReady=true id=$configId " +
                    "retryAt=$nextIpv6AttemptAt"
            )
            return
        }
        nextIpv6AttemptAt = 0L

        val result = testClient.testIpv6DetailedAwait(
            shareLink = config.config,
            timeoutMs = IPV6_TIMEOUT_MS
        )

        if (result.isCancelled) {
            if (configId !in ipv6Queue) ipv6Queue.addFirst(configId)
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
