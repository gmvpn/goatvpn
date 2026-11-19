package com.goatvpn.app

import android.util.Log
import com.goatvpn.app.data.ActiveSpeedHistoryEntity
import com.goatvpn.app.data.ConfigDao
import com.goatvpn.app.data.ConfigEntity
import com.goatvpn.app.data.ConfigRepository
import com.goatvpn.app.data.ConfigRankedCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart

class ConfigTestScheduler(
    private val service: GoatVpnService,
    private val dao: ConfigDao,
    private val repository: ConfigRepository,
    private val testClient: XrayTestClient
) {

    companion object {
        private const val TAG = "ConfigTestScheduler"

        private const val TEST_TYPE_ACTIVE = "ACTIVE"
        private const val TEST_TYPE_ACTIVE_SPEED = "ACTIVE_SPEED"
        private const val TEST_TYPE_STANDBY = "STANDBY"
        private const val TEST_TYPE_GENERAL = "GENERAL"
        private const val TEST_TYPE_BOOTSTRAP = "BOOTSTRAP"
        private const val TEST_TYPE_IPV6 = "IPV6"

        private const val ACTIVE_SPEED_INTERVAL = 300_000L
        private const val ACTIVE_SPEED_TIMEOUT = 120_000L

        private const val STANDBY_REPLACEMENT_ADVANTAGE = 10.0
        private const val STANDBY_INTERVAL = 300_000L
        private const val GENERAL_INTERVAL = 3_600_000L
        private const val GENERAL_CUTOFF = 3_600_000L

        private const val RETRY_DELAY = 5_000L
        private const val LOOP_DELAY = 500L

        private const val MINIMUM_SPEED = 40.0
        private const val BASE_SLOW_THRESHOLD = 125.0
        private const val SLOW_THRESHOLD_FACTOR = 0.5

        private const val MINIMUM_SWITCH_ADVANTAGE = 10.0
        private const val ACTIVE_SPEED_SWITCH_MARGIN = 1.10
        private const val REQUIRED_COMPARISON_SAMPLES = 3

        private const val MAX_STANDBY = 5

        private const val BOOTSTRAP_PASS_ADVANTAGE = 1.40
        private const val BOOTSTRAP_SLOW_ADVANTAGE = 1.20

        private const val TRAFFIC_MONITOR_INTERVAL = 5_000L
        private const val TRAFFIC_WINDOW_MS = 5_000L

        private const val MIN_UPLOAD_BYTES = 16L * 1024L
        private const val MAX_DOWNLOAD_BYTES = 1L * 1024L

        private const val REQUIRED_SUSPICIOUS_WINDOWS = 2
        private const val IDLE_CHECK_INTERVAL = 30_000L

        private const val ACTIVE_HEALTH_COOLDOWN = 60_000L
        private const val ACTIVE_HEALTH_TIMEOUT = 45_000L

        // -----------------------------------------------------
        // IPv6 scheduler
        // -----------------------------------------------------

        // هر یک ساعت فهرست کانفیگ‌های نیازمند تست IPv6 بررسی می‌شود.
        private const val IPV6_SCAN_INTERVAL = 3_600_000L

        // نتایج قطعی هر 24 ساعت دوباره بررسی می‌شوند.
        private const val IPV6_RETEST_INTERVAL = 86_400_000L

        // نتیجه INCONCLUSIVE پس از یک ساعت دوباره قابل تست است.
        private const val IPV6_INCONCLUSIVE_RETRY_INTERVAL = 3_600_000L

        private const val IPV6_TEST_TIMEOUT = 90_000L

        // Bootstrap score configuration
        private const val BOOTSTRAP_PASS_BASE_SCORE = 300.0
        private const val BOOTSTRAP_NEVER_TESTED_BASE_SCORE = 200.0
        private const val BOOTSTRAP_INCONCLUSIVE_BASE_SCORE = 100.0

        private const val BOOTSTRAP_SPEED_MAX_SCORE = 60.0
        private const val BOOTSTRAP_FRESHNESS_MAX_SCORE = 40.0
        private const val BOOTSTRAP_RANK_MAX_SCORE = 60.0
    }

    private data class ActiveSpeedStandbyCandidate(
        val config: ConfigEntity,
        val averageSpeedKbps: Double,
        val sampleCount: Int
    )

    private var scope = createScope()

    private fun createScope() = CoroutineScope(
        SupervisorJob() + Dispatchers.IO
    )

    private var worker: Job? = null
    private var monitorWorker: Job? = null

    /*
     * Only the currently executing low-priority test is preemptible.
     *
     * These fields are guarded by trafficMonitorLock so that registering
     * a test and requesting Active Health cannot race with each other.
     */
    private var currentPreemptibleTestJob: Job? = null
    private var currentPreemptibleTestType: String? = null

    private var nextActiveSpeedAt = 0L
    private var nextStandbyAt = 0L
    private var nextGeneralAt = 0L
    private var nextIpv6ScanAt = 0L

    @Volatile
    private var activeSpeedPending = false

    /*
     * Forces one Active Health test immediately after each scheduler start.
     *
     * The scheduler waits until an Active config becomes available.
     * No normal scheduler test is allowed to start before this initial
     * health check has been queued.
     */
    @Volatile
    private var initialActiveHealthCheckPending = false

    private val standbyQueue = mutableListOf<String>()
    private val generalQueue = mutableListOf<String>()
    private val bootstrapQueue = mutableListOf<String>()
    private val ipv6Queue = mutableListOf<String>()

    private val standbyIds = linkedSetOf<String>()
    private val standbyValidatedIds = linkedSetOf<String>()
    private val standbyExcludedIds = linkedSetOf<String>()

    @Volatile
    private var initialBootstrapCompleted = true

    @Volatile
    private var bootstrapRunning = false

    /*
     * Prevents schedulerLoop from interpreting an empty queue as an
     * exhausted Bootstrap while the initial queue is still being built.
     */
    @Volatile
    private var bootstrapPreparing = false

    private val bootstrapHealthyIds = linkedSetOf<String>()

    @Volatile
    private var bootstrapTriggerReason: String? = null

    @Volatile
    private var running = false

    // ---------------------------------------------------------
    // Traffic monitor state
    // ---------------------------------------------------------

    private val trafficMonitorLock = Any()

    private var trafficWindowStartedAt = 0L
    private var trafficWindowDownloadBytes = 0L
    private var trafficWindowUploadBytes = 0L

    private var suspiciousWindowCount = 0

    private var lastTrafficAt = 0L
    private var lastIdleCheckAt = 0L
    private var lastActiveHealthAt = 0L

    @Volatile
    private var activeHealthRunning = false

    @Volatile
    private var pendingActiveHealthId: String? = null

    private var lastMonitoredActiveId: String? = null

    // ---------------------------------------------------------
    // Logging
    // ---------------------------------------------------------

    private fun logStandbyStatus() {
        Log.i(
            "STANDBY_STATS",
            """
            ==============================
            STANDBY STATUS
            ==============================
            STANDBY_TOTAL       : ${standbyIds.size}
            STANDBY_VALIDATED   : ${standbyValidatedIds.size}
            STANDBY_QUEUED      : ${standbyQueue.size}
            STANDBY_TESTING     : ${(standbyIds.size - standbyQueue.size).coerceAtLeast(0)}
            STANDBY_EXCLUDED    : ${standbyExcludedIds.size}
            ACTIVE_SPEED_PENDING: $activeSpeedPending
            ACTIVE_HEALTH_PENDING: ${pendingActiveHealthId != null}
            INITIAL_ACTIVE_HEALTH_PENDING: $initialActiveHealthCheckPending
            BOOTSTRAP_RUNNING   : $bootstrapRunning
            BOOTSTRAP_PREPARING : $bootstrapPreparing
            BOOTSTRAP_HEALTHY   : ${bootstrapHealthyIds.size}/3
            BOOTSTRAP_QUEUED    : ${bootstrapQueue.size}
            IPV6_QUEUED         : ${ipv6Queue.size}
            ==============================
            """.trimIndent()
        )
    }

    // ---------------------------------------------------------
    // Start / Stop
    // ---------------------------------------------------------

    fun start() {

        if (running) return

        if (!scope.isActive) {
            scope = createScope()
        }

        running = true

        val now = System.currentTimeMillis()

        nextActiveSpeedAt = now + ACTIVE_SPEED_INTERVAL
        nextStandbyAt = now + STANDBY_INTERVAL
        nextGeneralAt = now
        nextIpv6ScanAt = now

        activeSpeedPending = false

        /*
         * Every new scheduler start must perform exactly one initial
         * Active Health check before any normal scheduler test.
         */
        initialActiveHealthCheckPending = true

        initialBootstrapCompleted = true
        bootstrapRunning = false
        bootstrapPreparing = false
        bootstrapTriggerReason = null
        bootstrapHealthyIds.clear()

        bootstrapQueue.clear()
        generalQueue.clear()
        ipv6Queue.clear()

        synchronized(trafficMonitorLock) {
            resetTrafficWindowLocked()

            lastTrafficAt = now
            lastIdleCheckAt = now
            lastActiveHealthAt = 0L

            pendingActiveHealthId = null
            activeHealthRunning = false

            currentPreemptibleTestJob = null
            currentPreemptibleTestType = null

            lastMonitoredActiveId = service.activeConfigId
        }

        Log.i(
            TAG,
            "Scheduler started " +
                "activeSpeedInterval=${ACTIVE_SPEED_INTERVAL}ms " +
                "initialActiveHealth=true " +
                "ipv6ScanInterval=${IPV6_SCAN_INTERVAL}ms " +
                "ipv6RetestInterval=${IPV6_RETEST_INTERVAL}ms " +
                "active=${service.activeConfigId}"
        )

        monitorWorker = scope.launch {
            trafficMonitorLoop()
        }

        worker = scope.launch {
            schedulerLoop()
        }
    }

    /*
     * Public entry point for the initial-connection failure path.
     *
     * GoatVpnService can call this after the scheduler has started
     * when the TUN is available but no initial config became Active.
     */
    fun startBootstrapWithoutActive(
        reason: String = "INITIAL_ACTIVE_CONFIG_FAILED"
    ) {

        if (!running) {
            Log.w(
                TAG,
                "BOOTSTRAP_WITHOUT_ACTIVE_REJECTED reason=SCHEDULER_NOT_RUNNING"
            )
            return
        }

        if (!service.activeConfigId.isNullOrBlank()) {
            Log.w(
                TAG,
                "BOOTSTRAP_WITHOUT_ACTIVE_REJECTED " +
                    "reason=ACTIVE_ALREADY_EXISTS active=${service.activeConfigId}"
            )
            return
        }

        if (bootstrapRunning || bootstrapPreparing) {
            Log.w(
                TAG,
                "BOOTSTRAP_WITHOUT_ACTIVE_IGNORED_ALREADY_RUNNING"
            )
            return
        }

        /*
         * Bootstrap itself takes responsibility for finding and validating
         * the first Active config. The initial Active Health check is no
         * longer needed in this connection attempt.
         */
        initialActiveHealthCheckPending = false

        /*
         * Set these flags synchronously, before launching preparation.
         * This immediately blocks all other scheduler work.
         */
        bootstrapRunning = true
        bootstrapPreparing = true
        bootstrapTriggerReason = reason
        bootstrapHealthyIds.clear()

        activeSpeedPending = false

        synchronized(trafficMonitorLock) {
            pendingActiveHealthId = null
            activeHealthRunning = false
        }

        Log.e(
            TAG,
            "BOOTSTRAP_WITHOUT_ACTIVE_REQUESTED reason=$reason"
        )

        scope.launch {

            try {
                prepareBootstrap(
                    failedActiveId = null,
                    reason = reason
                )

            } catch (e: CancellationException) {
                throw e

            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "BOOTSTRAP_WITHOUT_ACTIVE_PREPARATION_ERROR",
                    e
                )

                finishBootstrap("PREPARATION_ERROR")

            } finally {
                bootstrapPreparing = false
            }
        }
    }

    fun stop() {

        if (!running) return

        running = false
        activeSpeedPending = false
        initialActiveHealthCheckPending = false
        bootstrapRunning = false
        bootstrapPreparing = false

        monitorWorker?.cancel()
        monitorWorker = null

        worker?.cancel()
        worker = null

        synchronized(trafficMonitorLock) {
            pendingActiveHealthId = null
            activeHealthRunning = false

            currentPreemptibleTestJob = null
            currentPreemptibleTestType = null
        }

        bootstrapQueue.clear()
        ipv6Queue.clear()

        testClient.disconnect()
        scope.cancel()

        Log.i(TAG, "Scheduler stopped")
    }

    // ---------------------------------------------------------
    // Traffic monitoring helpers
    // ---------------------------------------------------------

    private fun resetTrafficWindowLocked() {
        trafficWindowStartedAt = System.currentTimeMillis()
        trafficWindowDownloadBytes = 0L
        trafficWindowUploadBytes = 0L
        suspiciousWindowCount = 0
    }

    private fun resetTrafficWindow() {
        synchronized(trafficMonitorLock) {
            resetTrafficWindowLocked()
        }
    }

    private fun resetTrafficMonitorForActiveChange(newActiveId: String?) {

        synchronized(trafficMonitorLock) {

            lastMonitoredActiveId = newActiveId

            val now = System.currentTimeMillis()

            lastTrafficAt = now
            lastIdleCheckAt = now
            lastActiveHealthAt = 0L

            pendingActiveHealthId = null

            resetTrafficWindowLocked()
        }

        Log.i(TAG, "TRAFFIC_MONITOR_RESET active=$newActiveId")
    }

    // ---------------------------------------------------------
    // Active Health request
    // ---------------------------------------------------------

    private fun requestActiveHealth(
        activeId: String,
        reason: String
    ) {

        if (!running || bootstrapRunning || bootstrapPreparing) return
        if (service.activeConfigId != activeId) return

        synchronized(trafficMonitorLock) {

            if (!running || bootstrapRunning || bootstrapPreparing) return
            if (service.activeConfigId != activeId) return
            if (activeHealthRunning) return
            if (pendingActiveHealthId == activeId) return

            val now = System.currentTimeMillis()

            if (
                lastActiveHealthAt != 0L &&
                now - lastActiveHealthAt < ACTIVE_HEALTH_COOLDOWN
            ) {
                Log.d(
                    TAG,
                    "ACTIVE_HEALTH_SKIPPED_COOLDOWN active=$activeId reason=$reason"
                )
                return
            }

            lastActiveHealthAt = now
            pendingActiveHealthId = activeId
            suspiciousWindowCount = 0

            Log.w(
                TAG,
                "ACTIVE_HEALTH_QUEUED active=$activeId reason=$reason"
            )

            /*
             * Immediately preempt the currently running lower-priority test.
             *
             * Do not cancel the scheduler worker or traffic monitor.
             * Bootstrap is intentionally excluded.
             */
            val currentType = currentPreemptibleTestType
            val currentJob = currentPreemptibleTestJob

            if (
                currentJob != null &&
                currentJob.isActive &&
                (
                    currentType == TEST_TYPE_ACTIVE_SPEED ||
                        currentType == TEST_TYPE_STANDBY ||
                        currentType == TEST_TYPE_GENERAL ||
                        currentType == TEST_TYPE_IPV6
                    )
            ) {

                Log.w(
                    TAG,
                    "ACTIVE_HEALTH_PREEMPTING_TEST " +
                        "active=$activeId " +
                        "testType=$currentType " +
                        "reason=$reason"
                )

                currentJob.cancel(
                    CancellationException(
                        "Preempted by Active Health: $reason"
                    )
                )
            }
        }
    }

    private suspend fun runPreemptibleTest(
        testType: String,
        configId: String?,
        block: suspend () -> Unit
    ) {

        val testJob = scope.launch(
            start = CoroutineStart.LAZY
        ) {
            block()
        }

        val registered = synchronized(trafficMonitorLock) {

            if (
                !running ||
                bootstrapRunning ||
                bootstrapPreparing ||
                pendingActiveHealthId != null
            ) {
                false
            } else {

                currentPreemptibleTestJob = testJob
                currentPreemptibleTestType = testType

                true
            }
        }

        if (!registered) {

            testJob.cancel()

            requeuePreemptedTest(
                testType = testType,
                configId = configId,
                reason = "HIGHER_PRIORITY_TASK_PENDING"
            )

            return
        }

        Log.d(
            TAG,
            "PREEMPTIBLE_TEST_REGISTERED type=$testType id=$configId"
        )

        try {

            testJob.start()
            testJob.join()

        } finally {

            val wasCancelled = testJob.isCancelled

            synchronized(trafficMonitorLock) {

                if (currentPreemptibleTestJob === testJob) {
                    currentPreemptibleTestJob = null
                    currentPreemptibleTestType = null
                }
            }

            if (wasCancelled) {

                requeuePreemptedTest(
                    testType = testType,
                    configId = configId,
                    reason = "TEST_JOB_CANCELLED"
                )
            }
        }
    }

    private fun requeuePreemptedTest(
        testType: String,
        configId: String?,
        reason: String
    ) {

        if (!running || bootstrapRunning || bootstrapPreparing) {
            return
        }

        when (testType) {

            TEST_TYPE_ACTIVE_SPEED -> {

                activeSpeedPending = true

                Log.w(
                    TAG,
                    "ACTIVE_SPEED_PREEMPTED_REQUEUED reason=$reason"
                )
            }

            TEST_TYPE_STANDBY -> {

                if (configId.isNullOrBlank()) return

                if (
                    configId in standbyIds &&
                    configId !in standbyQueue
                ) {
                    standbyQueue.add(0, configId)
                }

                Log.w(
                    TAG,
                    "STANDBY_PREEMPTED_REQUEUED " +
                        "id=$configId reason=$reason"
                )
            }

            TEST_TYPE_GENERAL -> {

                if (configId.isNullOrBlank()) return

                if (
                    configId !in standbyIds &&
                    configId !in standbyExcludedIds &&
                    configId != service.activeConfigId &&
                    configId !in generalQueue
                ) {
                    generalQueue.add(0, configId)
                }

                Log.w(
                    TAG,
                    "GENERAL_PREEMPTED_REQUEUED " +
                        "id=$configId reason=$reason"
                )
            }

            TEST_TYPE_IPV6 -> {

                if (configId.isNullOrBlank()) return

                if (daoConfigStillEligibleForIpv6Queue(configId)) {

                    if (configId !in ipv6Queue) {
                        ipv6Queue.add(0, configId)
                    }

                    Log.w(
                        TAG,
                        "IPV6_TEST_PREEMPTED_REQUEUED " +
                            "id=$configId reason=$reason"
                    )
                }
            }
        }

        logStandbyStatus()
    }

    /*
     * The scheduler can requeue an interrupted IPv6 test without
     * changing its database result. The config may have been deleted
     * while the worker was being cancelled, so verify it still exists.
     */
    private fun daoConfigStillEligibleForIpv6Queue(
        configId: String
    ): Boolean {
        return configId.isNotBlank()
    }

    // ---------------------------------------------------------
    // Independent traffic monitor
    // ---------------------------------------------------------

    private suspend fun trafficMonitorLoop() {

        Log.i(
            TAG,
            "TRAFFIC_MONITOR_STARTED interval=${TRAFFIC_MONITOR_INTERVAL}ms"
        )

        while (running && scope.isActive) {

            try {
                monitorActiveTraffic()

            } catch (e: CancellationException) {
                throw e

            } catch (e: Exception) {
                Log.e(TAG, "TRAFFIC_MONITOR_ERROR", e)
            }

            delay(TRAFFIC_MONITOR_INTERVAL)
        }

        Log.i(TAG, "TRAFFIC_MONITOR_STOPPED")
    }

    private suspend fun monitorActiveTraffic() {

        if (!running || bootstrapRunning || bootstrapPreparing) return

        val activeId = service.activeConfigId

        if (activeId.isNullOrBlank()) {

            val shouldReset = synchronized(trafficMonitorLock) {
                lastMonitoredActiveId != null
            }

            if (shouldReset) {
                resetTrafficMonitorForActiveChange(null)
            }

            return
        }

        val activeChanged = synchronized(trafficMonitorLock) {
            lastMonitoredActiveId != activeId
        }

        if (activeChanged) {

            Log.i(
                TAG,
                "ACTIVE_CHANGED_FOR_TRAFFIC_MONITOR old=$lastMonitoredActiveId new=$activeId"
            )

            resetTrafficMonitorForActiveChange(activeId)
            return
        }

        val traffic = service.consumeTrafficForHealth()

        synchronized(trafficMonitorLock) {

            if (!running || bootstrapRunning || bootstrapPreparing) return
            if (service.activeConfigId != activeId) return
            if (lastMonitoredActiveId != activeId) return

            val now = System.currentTimeMillis()

            val downloadBytes = traffic.downloadBytes.coerceAtLeast(0L)
            val uploadBytes = traffic.uploadBytes.coerceAtLeast(0L)

            trafficWindowDownloadBytes += downloadBytes
            trafficWindowUploadBytes += uploadBytes

            if (downloadBytes > 0L || uploadBytes > 0L) {
                lastTrafficAt = now
            }

            if (now - trafficWindowStartedAt >= TRAFFIC_WINDOW_MS) {
                evaluateTrafficWindow(activeId, now)
            }

            if (
                now - lastTrafficAt >= IDLE_CHECK_INTERVAL &&
                now - lastIdleCheckAt >= IDLE_CHECK_INTERVAL
            ) {

                lastIdleCheckAt = now

                Log.d(
                    TAG,
                    "ACTIVE_IDLE_CHECK active=$activeId idleFor=${now - lastTrafficAt}ms"
                )

                requestActiveHealth(activeId, "IDLE_CHECK")
            }
        }
    }

    private fun evaluateTrafficWindow(
        activeId: String,
        now: Long
    ) {

        val windowDownload = trafficWindowDownloadBytes
        val windowUpload = trafficWindowUploadBytes

        val suspicious =
            windowUpload >= MIN_UPLOAD_BYTES &&
                windowDownload < MAX_DOWNLOAD_BYTES

        Log.d(
            TAG,
            "ACTIVE_TRAFFIC_WINDOW active=$activeId " +
                "upload=${windowUpload / 1024}KB " +
                "download=${windowDownload / 1024}KB " +
                "suspicious=$suspicious"
        )

        if (suspicious) {
            suspiciousWindowCount++

            Log.w(
                TAG,
                "ACTIVE_TRAFFIC_SUSPICIOUS count=$suspiciousWindowCount/$REQUIRED_SUSPICIOUS_WINDOWS"
            )
        } else {
            suspiciousWindowCount = 0
        }

        trafficWindowStartedAt = now
        trafficWindowDownloadBytes = 0L
        trafficWindowUploadBytes = 0L

        if (suspiciousWindowCount < REQUIRED_SUSPICIOUS_WINDOWS) return

        Log.w(TAG, "ACTIVE_TRAFFIC_TWO_SUSPICIOUS_WINDOWS active=$activeId")

        requestActiveHealth(activeId, "TWO_SUSPICIOUS_WINDOWS")
    }

    // ---------------------------------------------------------
    // Scheduler loop
    // ---------------------------------------------------------

    private suspend fun schedulerLoop() {

        try {
            initializeStandbyMembers()

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Log.e(TAG, "STANDBY_INITIALIZATION_ERROR", e)
        }

        while (scope.isActive && running) {

            try {

                /*
                 * Bootstrap has absolute priority.
                 * While it is active, no other test or failover is allowed.
                 */
                if (bootstrapRunning) {

                    /*
                     * The queue may still be under construction.
                     * Do not finish Bootstrap during that period.
                     */
                    if (bootstrapPreparing) {
                        delay(LOOP_DELAY)
                        continue
                    }

                    if (bootstrapQueue.isNotEmpty()) {

                        val configId = bootstrapQueue.removeAt(0)
                        runBootstrapTest(configId)

                    } else {
                        finishBootstrap("QUEUE_EXHAUSTED")
                    }

                    logStandbyStatus()
                    continue
                }

                /*
                 * Initial Active Health has priority over every normal
                 * scheduler task.
                 *
                 * Wait until an Active config exists. This also prevents
                 * Standby and General tests from starting while the initial
                 * connection is still selecting its Active config.
                 *
                 * Once queued, the next scheduler iteration executes the
                 * normal Priority 1 Active Health branch below.
                 */
                if (initialActiveHealthCheckPending) {

                    val initialActiveId = service.activeConfigId

                    if (initialActiveId.isNullOrBlank()) {
                        delay(LOOP_DELAY)
                        continue
                    }

                    val queued = synchronized(trafficMonitorLock) {

                        if (
                            running &&
                            !bootstrapRunning &&
                            !bootstrapPreparing &&
                            initialActiveHealthCheckPending &&
                            service.activeConfigId == initialActiveId
                        ) {

                            pendingActiveHealthId = initialActiveId
                            initialActiveHealthCheckPending = false

                            true

                        } else {
                            false
                        }
                    }

                    if (queued) {

                        Log.w(
                            TAG,
                            "INITIAL_ACTIVE_HEALTH_QUEUED " +
                                "active=$initialActiveId " +
                                "reason=CONNECT_INITIAL_CHECK"
                        )
                    }

                    /*
                     * Always return to the top of the loop.
                     * If the initial check was queued, Bootstrap or Active
                     * Health is handled before any normal scheduler task.
                     * If the Active changed during the operation, the next
                     * iteration checks the current Active ID again.
                     */
                    continue
                }

                updateDueTasks()

                // Priority 1: Active Health, executed only by this scheduler.
                val healthId = synchronized(trafficMonitorLock) {
                    pendingActiveHealthId
                }

                if (!healthId.isNullOrBlank()) {

                    synchronized(trafficMonitorLock) {
                        if (pendingActiveHealthId == healthId) {
                            pendingActiveHealthId = null
                            activeHealthRunning = true
                        }
                    }

                    if (service.activeConfigId == healthId) {
                        runActiveHealthTest(healthId)
                    } else {
                        synchronized(trafficMonitorLock) {
                            activeHealthRunning = false
                        }
                    }

                    logStandbyStatus()
                    continue
                }

                // Priority 2: Active Speed
                if (activeSpeedPending) {

                    activeSpeedPending = false

                    val activeId = service.activeConfigId

                    if (activeId.isNullOrBlank()) {

                        Log.w(TAG, "ACTIVE_SPEED_SKIPPED_NO_ACTIVE_CONFIG")

                    } else {

                        runPreemptibleTest(
                            testType = TEST_TYPE_ACTIVE_SPEED,
                            configId = activeId
                        ) {
                            runActiveSpeedTest(activeId)
                        }
                    }

                    logStandbyStatus()
                    continue
                }

                // Priority 3: Standby
                if (standbyQueue.isNotEmpty()) {

                    val configId = standbyQueue.removeAt(0)

                    runPreemptibleTest(
                        testType = TEST_TYPE_STANDBY,
                        configId = configId
                    ) {
                        runStandbyTest(configId)
                    }

                    logStandbyStatus()
                    continue
                }

                // Priority 4: General
                if (
                    initialBootstrapCompleted &&
                    generalQueue.isNotEmpty()
                ) {

                    val configId = generalQueue.removeAt(0)

                    runPreemptibleTest(
                        testType = TEST_TYPE_GENERAL,
                        configId = configId
                    ) {
                        runGeneralTest(configId)
                    }

                    logStandbyStatus()
                    continue
                }

                // Priority 5: IPv6 capability testing
                // IPv6 probing never blocks higher-priority checks.
                if (ipv6Queue.isNotEmpty()) {

                    val configId = ipv6Queue.removeAt(0)

                    runPreemptibleTest(
                        testType = TEST_TYPE_IPV6,
                        configId = configId
                    ) {
                        runIpv6Test(configId)
                    }

                    logStandbyStatus()
                    continue
                }

                delay(LOOP_DELAY)

            } catch (e: CancellationException) {
                throw e

            } catch (e: Exception) {

                Log.e(TAG, "Scheduler loop error", e)
                delay(LOOP_DELAY)
            }
        }
    }

    // ---------------------------------------------------------
    // Due task management
    // ---------------------------------------------------------

    private suspend fun updateDueTasks() {

        if (bootstrapRunning || bootstrapPreparing) return

        val now = System.currentTimeMillis()

        if (now >= nextActiveSpeedAt) {

            nextActiveSpeedAt = now + ACTIVE_SPEED_INTERVAL
            activeSpeedPending = true

            Log.i(
                TAG,
                "ACTIVE_SPEED_QUEUED nextInterval=${ACTIVE_SPEED_INTERVAL}ms"
            )
        }

        if (now >= nextStandbyAt) {
            nextStandbyAt = now + STANDBY_INTERVAL
            loadStandbyQueue()
        }

        if (
            initialBootstrapCompleted &&
            now >= nextGeneralAt
        ) {
            nextGeneralAt = now + GENERAL_INTERVAL
            loadGeneralQueue()
        }

        if (now >= nextIpv6ScanAt) {

            nextIpv6ScanAt = now + IPV6_SCAN_INTERVAL

            loadIpv6Queue()
        }
    }

    // ---------------------------------------------------------
    // IPv6 queue
    // ---------------------------------------------------------

    private suspend fun loadIpv6Queue() {

        if (bootstrapRunning || bootstrapPreparing || !running) return

        val now = System.currentTimeMillis()

        val normalCutoff = now - IPV6_RETEST_INTERVAL
        val inconclusiveCutoff =
            now - IPV6_INCONCLUSIVE_RETRY_INTERVAL

        val allConfigs = dao.getAllConfigs()

        val candidates = allConfigs.filter { config ->

            if (config.id in ipv6Queue) {
                return@filter false
            }

            val lastTestAt = config.lastIpv6TestAt

            when (config.ipv6SupportStatus.uppercase()) {

                "UNKNOWN" -> true

                "INCONCLUSIVE" -> {
                    lastTestAt == null ||
                        lastTestAt <= inconclusiveCutoff
                }

                "SUPPORTED", "UNSUPPORTED" -> {
                    lastTestAt == null ||
                        lastTestAt <= normalCutoff
                }

                else -> {
                    // وضعیت ناشناخته یا ناسازگار، مانند UNKNOWN رفتار می‌کند.
                    true
                }
            }
        }.sortedWith(
            compareBy<ConfigEntity> {
                when (it.ipv6SupportStatus.uppercase()) {
                    "UNKNOWN" -> 0
                    "INCONCLUSIVE" -> 1
                    "SUPPORTED", "UNSUPPORTED" -> 2
                    else -> 0
                }
            }
                .thenBy { it.lastIpv6TestAt ?: 0L }
                .thenBy { it.addedAt }
                .thenBy { it.id }
        )

        var added = 0

        for (config in candidates) {

            if (config.id !in ipv6Queue) {
                ipv6Queue.add(config.id)
                added++
            }
        }

        Log.i(
            TAG,
            "IPV6_QUEUE_LOADED " +
                "totalConfigs=${allConfigs.size} " +
                "eligible=${candidates.size} " +
                "added=$added " +
                "queued=${ipv6Queue.size} " +
                "normalRetestInterval=${IPV6_RETEST_INTERVAL}ms " +
                "inconclusiveRetryInterval=${IPV6_INCONCLUSIVE_RETRY_INTERVAL}ms"
        )
    }

    // ---------------------------------------------------------
    // IPv6 test cycle
    // ---------------------------------------------------------

    private suspend fun runIpv6Test(configId: String) {

        if (bootstrapRunning || bootstrapPreparing || !running) return

        val config = dao.getConfigById(configId)

        if (config == null) {
            Log.w(
                TAG,
                "IPV6_TEST_CONFIG_NOT_FOUND id=$configId"
            )
            return
        }

        Log.i(
            TAG,
            "IPV6_TEST_START " +
                "id=$configId " +
                "previousStatus=${config.ipv6SupportStatus} " +
                "previousTestAt=${config.lastIpv6TestAt}"
        )

        val result = try {

            val ready = testClient.connectAndAwaitReady()

            if (!ready) {

                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not ready"
                )

            } else {

                testClient.testIpv6DetailedAwait(
                    shareLink = config.config,
                    timeoutMs = IPV6_TEST_TIMEOUT
                )
            }

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {

            Log.e(
                TAG,
                "IPV6_TEST_EXECUTION_ERROR id=$configId",
                e
            )

            XrayTestResult(
                status = "INCONCLUSIVE",
                reason = e.message ?: "IPv6 test execution exception"
            )
        }

        /*
         * A cancelled or preempted test is not a test result.
         * Do not update status or lastIpv6TestAt.
         *
         * runPreemptibleTest also requeues this config when its Job
         * is cancelled by Active Health.
         */
        if (result.isCancelled) {

            Log.w(
                TAG,
                "IPV6_TEST_CANCELLED " +
                    "id=$configId reason=${result.reason}"
            )

            if (
                running &&
                !bootstrapRunning &&
                !bootstrapPreparing &&
                configId !in ipv6Queue
            ) {
                ipv6Queue.add(0, configId)
            }

            return
        }

        val finalStatus = when (result.status.uppercase()) {

            "SUPPORTED" -> "SUPPORTED"

            "UNSUPPORTED" -> "UNSUPPORTED"

            "INCONCLUSIVE" -> "INCONCLUSIVE"

            else -> {
                Log.w(
                    TAG,
                    "IPV6_TEST_UNKNOWN_STATUS " +
                        "id=$configId status=${result.status}"
                )
                "INCONCLUSIVE"
            }
        }

        val testedAt = System.currentTimeMillis()

        /*
         * Only SUPPORTED results provide a new IPv6 latency sample.
         *
         * For UNSUPPORTED and INCONCLUSIVE, latencyMs is null.
         * DAO should preserve the last valid latency unless a newer
         * successful SUPPORTED result replaces it.
         */
        val latencyMs = result.pingMs.takeIf {
            finalStatus == "SUPPORTED" &&
                it != null &&
                it >= 0L
        }

        dao.updateIpv6TestResult(
            configId,
            finalStatus,
            latencyMs,
            testedAt
        )

        Log.i(
            TAG,
            "IPV6_TEST_RESULT_SAVED " +
                "id=$configId " +
                "status=$finalStatus " +
                "latency=${latencyMs}ms " +
                "testedAt=$testedAt " +
                "reason=${result.reason}"
        )
    }

    // ---------------------------------------------------------
    // Bootstrap lifecycle
    // ---------------------------------------------------------

    private suspend fun startBootstrap(
        failedActiveId: String,
        reason: String
    ) {

        if (!running || bootstrapRunning || bootstrapPreparing) return

        if (service.activeConfigId != failedActiveId) {
            Log.w(
                TAG,
                "BOOTSTRAP_START_ABORTED_ACTIVE_CHANGED " +
                    "failed=$failedActiveId current=${service.activeConfigId}"
            )
            return
        }

        /*
         * Bootstrap replaces the initial health-check flow.
         * Do not run another initial health check after Bootstrap finishes.
         */
        initialActiveHealthCheckPending = false

        bootstrapRunning = true
        bootstrapPreparing = true
        bootstrapTriggerReason = reason
        bootstrapHealthyIds.clear()

        activeSpeedPending = false
        pendingEmergencyClear()

        synchronized(trafficMonitorLock) {
            pendingActiveHealthId = null
            activeHealthRunning = false
        }

        try {
            prepareBootstrap(
                failedActiveId = failedActiveId,
                reason = reason
            )
        } finally {
            bootstrapPreparing = false
        }
    }

    /*
     * Shared preparation path for:
     * 1. Bootstrap after an existing Active fails.
     * 2. Initial Bootstrap when no Active config exists.
     */
    private suspend fun prepareBootstrap(
        failedActiveId: String?,
        reason: String
    ) {

        if (!running || !bootstrapRunning) return

        if (
            !failedActiveId.isNullOrBlank() &&
            service.activeConfigId != failedActiveId
        ) {
            Log.w(
                TAG,
                "BOOTSTRAP_PREPARATION_ABORTED_ACTIVE_CHANGED " +
                    "failed=$failedActiveId current=${service.activeConfigId}"
            )

            finishBootstrap("ACTIVE_CHANGED_BEFORE_PREPARATION")
            return
        }

        /*
         * The failed Active must never be considered a Standby candidate.
         * In initial Bootstrap there is no failed Active to exclude.
         */
        if (!failedActiveId.isNullOrBlank()) {

            standbyExcludedIds.add(failedActiveId)
            standbyIds.remove(failedActiveId)
            standbyValidatedIds.remove(failedActiveId)
            standbyQueue.remove(failedActiveId)

            dao.setStandbyStatus(
                configId = failedActiveId,
                isStandby = false
            )
        }

        /*
         * Existing Standby members are temporarily released so Bootstrap
         * can independently test every available non-excluded config.
         */
        for (standbyId in standbyIds.toList()) {
            dao.setStandbyStatus(
                configId = standbyId,
                isStandby = false
            )
        }

        standbyIds.clear()
        standbyValidatedIds.clear()
        standbyQueue.clear()

        generalQueue.clear()
        bootstrapQueue.clear()

        Log.e(
            TAG,
            "BOOTSTRAP_STARTED " +
                "failedActive=$failedActiveId " +
                "currentActive=${service.activeConfigId} " +
                "reason=$reason"
        )

        rebuildBootstrapQueue()

        if (!bootstrapRunning) return

        if (bootstrapQueue.isEmpty()) {
            finishBootstrap("NO_CANDIDATES")
        }
    }

    private fun pendingEmergencyClear() {
        Log.d(TAG, "BOOTSTRAP_EMERGENCY_STATE_CLEARED")
    }

    private suspend fun finishBootstrap(reason: String) {

        if (!bootstrapRunning) return

        val healthyCount = bootstrapHealthyIds.size
        val activeId = service.activeConfigId

        bootstrapRunning = false
        bootstrapPreparing = false
        initialActiveHealthCheckPending = false
        bootstrapQueue.clear()
        bootstrapTriggerReason = null

        initialBootstrapCompleted = true
        nextGeneralAt = System.currentTimeMillis()

        synchronized(trafficMonitorLock) {
            pendingActiveHealthId = null
            activeHealthRunning = false
            lastMonitoredActiveId = activeId
            lastTrafficAt = System.currentTimeMillis()
            lastIdleCheckAt = lastTrafficAt
            lastActiveHealthAt = 0L
            resetTrafficWindowLocked()
        }

        Log.e(
            TAG,
            "BOOTSTRAP_FINISHED " +
                "reason=$reason " +
                "healthy=$healthyCount/3 " +
                "active=$activeId " +
                "standby=${standbyIds.size}"
        )
    }

    // ---------------------------------------------------------
    // Bootstrap queue construction
    // ---------------------------------------------------------

    private suspend fun rebuildBootstrapQueue() {

        bootstrapQueue.clear()

        /*
         * Active is optional during initial Bootstrap.
         * If it exists, exclude it; otherwise rank all eligible configs.
         */
        val activeId = service.activeConfigId

        val allConfigs = dao.getAllConfigs()

        val excludedIds = linkedSetOf<String>()

        if (!activeId.isNullOrBlank()) {
            excludedIds.add(activeId)
        }

        excludedIds.addAll(standbyExcludedIds)

        val candidates = allConfigs.filter {
            it.id !in excludedIds
        }

        if (candidates.isEmpty()) {
            Log.i(
                TAG,
                "BOOTSTRAP_QUEUE_EMPTY " +
                    "totalConfigs=${allConfigs.size} active=$activeId"
            )
            return
        }

        /*
         * Only the latest Local outcome is used to determine the group.
         *
         * config_test_outcomes contains PASS, SLOW, FAIL and INCONCLUSIVE.
         * General outcomes are stored separately and are intentionally
         * excluded from Bootstrap ranking.
         */
        val latestOutcomeById =
            mutableMapOf<String, com.goatvpn.app.data.ConfigTestOutcomeEntity?>()

        for (config in candidates) {
            latestOutcomeById[config.id] =
                dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()
        }

        val neverTested = mutableListOf<ConfigEntity>()
        val passedOrSlow = mutableListOf<ConfigEntity>()
        val inconclusive = mutableListOf<ConfigEntity>()
        val failed = mutableListOf<ConfigEntity>()
        for (config in candidates) {

            val latestOutcome = latestOutcomeById[config.id]

            when (latestOutcome?.status?.uppercase()) {

                null -> {
                    neverTested.add(config)
                }

                "PASS", "SLOW" -> {
                    passedOrSlow.add(config)
                }

                "INCONCLUSIVE" -> {
                    inconclusive.add(config)
                }

                "FAIL" -> {
                    failed.add(config)
                }

                else -> {

                    /*
                     * Unexpected status values are kept at the end,
                     * alongside FAIL candidates, instead of being treated
                     * as Never Tested or as a healthy result.
                     */
                    Log.w(
                        TAG,
                        "BOOTSTRAP_UNKNOWN_LOCAL_STATUS " +
                            "id=${config.id} " +
                            "status=${latestOutcome.status} " +
                            "testedAt=${latestOutcome.testedAt}"
                    )

                    failed.add(config)
                }
            }
        }

        // -----------------------------------------------------
        // Group 1: PASS / SLOW
        // Base score: 300
        // Speed score: 0..60
        // Freshness score: 0..40
        // -----------------------------------------------------

        val passSpeedById = mutableMapOf<String, Double>()

        for (config in passedOrSlow) {

            val latestOutcome = latestOutcomeById[config.id] ?: continue

            /*
             * ConfigEntity.downloadSpeedKbps and lastTestedAt are updated
             * together for valid Local results.
             *
             * Require the timestamp to match the latest Local outcome
             * before using the stored speed for this Bootstrap score.
             */
            val speed = if (config.lastTestedAt == latestOutcome.testedAt) {

                config.downloadSpeedKbps
                    ?.takeIf {
                        it.isFinite() && it >= MINIMUM_SPEED
                    }

            } else {

                Log.w(
                    TAG,
                    "BOOTSTRAP_SPEED_TIMESTAMP_MISMATCH " +
                        "id=${config.id} " +
                        "outcomeAt=${latestOutcome.testedAt} " +
                        "configLastTestedAt=${config.lastTestedAt} " +
                        "storedSpeed=${config.downloadSpeedKbps}"
                )

                null
            }

            passSpeedById[config.id] = speed ?: 0.0
        }

        val maxPassSpeed = passSpeedById.values
            .filter { it.isFinite() && it > 0.0 }
            .maxOrNull()
            ?: 0.0

        val passTestTimes = passedOrSlow.mapNotNull {
            latestOutcomeById[it.id]?.testedAt
        }

        val minPassTestedAt = passTestTimes.minOrNull()
        val maxPassTestedAt = passTestTimes.maxOrNull()

        val passScores = mutableMapOf<String, Double>()

        for (config in passedOrSlow) {

            val latestOutcome = latestOutcomeById[config.id] ?: continue

            val speed = passSpeedById[config.id] ?: 0.0

            val speedScore = if (maxPassSpeed > 0.0 && speed > 0.0) {
                (speed / maxPassSpeed) * BOOTSTRAP_SPEED_MAX_SCORE
            } else {
                0.0
            }

            val freshnessScore = when {

                minPassTestedAt == null || maxPassTestedAt == null -> {
                    0.0
                }

                maxPassTestedAt == minPassTestedAt -> {
                    BOOTSTRAP_FRESHNESS_MAX_SCORE
                }

                else -> {

                    val freshnessRatio =
                        (latestOutcome.testedAt - minPassTestedAt).toDouble() /
                            (maxPassTestedAt - minPassTestedAt).toDouble()

                    freshnessRatio
                        .coerceIn(0.0, 1.0) *
                        BOOTSTRAP_FRESHNESS_MAX_SCORE
                }
            }

            val totalScore =
                BOOTSTRAP_PASS_BASE_SCORE +
                    speedScore +
                    freshnessScore

            passScores[config.id] = totalScore

            Log.d(
                TAG,
                "BOOTSTRAP_SCORE_PASS " +
                    "id=${config.id} " +
                    "status=${latestOutcome.status} " +
                    "speed=$speed " +
                    "speedScore=$speedScore " +
                    "testedAt=${latestOutcome.testedAt} " +
                    "freshnessScore=$freshnessScore " +
                    "totalScore=$totalScore"
            )
        }

        // -----------------------------------------------------
        // Group 2: Never Tested
        // Base score: 200
        // Newest addedAt receives 60, then one point less per rank.
        // -----------------------------------------------------

        val neverTestedSorted = neverTested.sortedWith(
            compareByDescending<ConfigEntity> { it.addedAt }
                .thenBy { it.id }
        )

        val neverTestedScores = mutableMapOf<String, Double>()

        neverTestedSorted.forEachIndexed { index, config ->

            val rankScore = (
                BOOTSTRAP_RANK_MAX_SCORE - index.toDouble()
                ).coerceAtLeast(0.0)

            val totalScore =
                BOOTSTRAP_NEVER_TESTED_BASE_SCORE + rankScore

            neverTestedScores[config.id] = totalScore

            Log.d(
                TAG,
                "BOOTSTRAP_SCORE_NEVER_TESTED " +
                    "id=${config.id} " +
                    "addedAt=${config.addedAt} " +
                    "rank=$index " +
                    "rankScore=$rankScore " +
                    "totalScore=$totalScore"
            )
        }

        // -----------------------------------------------------
        // Group 3: INCONCLUSIVE
        // Base score: 100
        // Oldest test receives 60, then one point less per rank.
        // -----------------------------------------------------

        val inconclusiveSorted = inconclusive.sortedWith(
            compareBy<ConfigEntity> {
                latestOutcomeById[it.id]?.testedAt ?: Long.MAX_VALUE
            }.thenBy { it.id }
        )

        val inconclusiveScores = mutableMapOf<String, Double>()

        inconclusiveSorted.forEachIndexed { index, config ->

            val rankScore = (
                BOOTSTRAP_RANK_MAX_SCORE - index.toDouble()
                ).coerceAtLeast(0.0)

            val totalScore =
                BOOTSTRAP_INCONCLUSIVE_BASE_SCORE + rankScore

            inconclusiveScores[config.id] = totalScore

            Log.d(
                TAG,
                "BOOTSTRAP_SCORE_INCONCLUSIVE " +
                    "id=${config.id} " +
                    "testedAt=${latestOutcomeById[config.id]?.testedAt} " +
                    "rank=$index " +
                    "rankScore=$rankScore " +
                    "totalScore=$totalScore"
            )
        }

        // -----------------------------------------------------
        // Group 4: FAIL
        // Base score: 0
        // Oldest test receives 60, then one point less per rank.
        // -----------------------------------------------------

        val failedSorted = failed.sortedWith(
            compareBy<ConfigEntity> {
                latestOutcomeById[it.id]?.testedAt ?: Long.MAX_VALUE
            }.thenBy { it.id }
        )

        val failedScores = mutableMapOf<String, Double>()

        failedSorted.forEachIndexed { index, config ->

            val rankScore = (
                BOOTSTRAP_RANK_MAX_SCORE - index.toDouble()
                ).coerceAtLeast(0.0)

            failedScores[config.id] = rankScore

            Log.d(
                TAG,
                "BOOTSTRAP_SCORE_FAIL " +
                    "id=${config.id} " +
                    "testedAt=${latestOutcomeById[config.id]?.testedAt} " +
                    "rank=$index " +
                    "rankScore=$rankScore " +
                    "totalScore=$rankScore"
            )
        }

        // -----------------------------------------------------
        // Final queue
        // Sort by score descending.
        // The score ranges guarantee the requested group priority.
        // -----------------------------------------------------

        val finalScores = mutableMapOf<String, Double>()

        finalScores.putAll(passScores)
        finalScores.putAll(neverTestedScores)
        finalScores.putAll(inconclusiveScores)
        finalScores.putAll(failedScores)

        val orderedCandidates = candidates.sortedWith(
            compareByDescending<ConfigEntity> {
                finalScores[it.id] ?: Double.NEGATIVE_INFINITY
            }
                .thenByDescending {
                    latestOutcomeById[it.id]?.testedAt ?: 0L
                }
                .thenByDescending {
                    passSpeedById[it.id] ?: 0.0
                }
                .thenBy { it.id }
        )

        bootstrapQueue.addAll(
            orderedCandidates.map { it.id }
        )

        Log.i(
            TAG,
            "BOOTSTRAP_QUEUE_BUILT " +
                "total=${bootstrapQueue.size} " +
                "passOrSlow=${passedOrSlow.size} " +
                "neverTested=${neverTested.size} " +
                "inconclusive=${inconclusive.size} " +
                "fail=${failed.size} " +
                "maxPassSpeed=$maxPassSpeed " +
                "active=$activeId"
        )

        Log.i(
            TAG,
            "BOOTSTRAP_QUEUE_ORDER " +
                orderedCandidates.mapIndexed { index, config ->
                    val outcome = latestOutcomeById[config.id]

                    "${index + 1}:${config.id}" +
                        "[status=${outcome?.status ?: "NEVER_TESTED"}" +
                        ",score=${finalScores[config.id]}]"
                }.joinToString(" | ")
        )
    }

    // ---------------------------------------------------------
    // Bootstrap test cycle
    // ---------------------------------------------------------

    private suspend fun runBootstrapTest(configId: String) {

        if (!bootstrapRunning || bootstrapPreparing) return

        val activeId = service.activeConfigId

        /*
         * A missing Active is valid during initial Bootstrap.
         * The queue item is still a test candidate.
         */
        if (configId == activeId || configId in standbyExcludedIds) {
            Log.d(
                TAG,
                "BOOTSTRAP_SKIPPED_NO_LONGER_CANDIDATE id=$configId"
            )
            return
        }

        val config = dao.getConfigById(configId)

        if (config == null) {
            Log.w(TAG, "BOOTSTRAP_CONFIG_NOT_FOUND id=$configId")
            return
        }

        Log.i(
            TAG,
            "BOOTSTRAP_TEST_START " +
                "id=$configId " +
                "remaining=${bootstrapQueue.size} " +
                "healthy=${bootstrapHealthyIds.size}/3 " +
                "active=$activeId " +
                "reason=$bootstrapTriggerReason"
        )

        val result = executeWithRetry(
            config = config,
            testType = TEST_TYPE_BOOTSTRAP
        )

        if (result.status == "CANCELLED") {

            Log.w(
                TAG,
                "BOOTSTRAP_TEST_CANCELLED id=$configId"
            )

            if (
                bootstrapRunning &&
                configId != service.activeConfigId &&
                configId !in bootstrapQueue
            ) {
                bootstrapQueue.add(0, configId)
            }

            return
        }

        repository.recordTestResult(
            configId = config.id,
            result = result,
            isGeneralTest = false
        )

        Log.i(
            TAG,
            "BOOTSTRAP_TEST_RESULT " +
                "id=$configId " +
                "status=${result.status} " +
                "speed=${result.downloadSpeedKbps} " +
                "reason=${result.reason}"
        )

        if (!bootstrapRunning) return

        val candidateStatus = result.status.uppercase()
        val candidateSpeed = result.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it >= MINIMUM_SPEED }

        val healthy =
            (candidateStatus == "PASS" || candidateStatus == "SLOW") &&
                candidateSpeed != null

        if (!healthy) {

            Log.w(
                TAG,
                "BOOTSTRAP_CANDIDATE_UNHEALTHY " +
                    "id=$configId " +
                    "status=$candidateStatus " +
                    "speed=${result.downloadSpeedKbps} " +
                    "minimum=$MINIMUM_SPEED"
            )

            return
        }

        if (!bootstrapHealthyIds.add(configId)) {
            Log.w(TAG, "BOOTSTRAP_DUPLICATE_HEALTHY_CANDIDATE id=$configId")
            return
        }

        Log.i(
            TAG,
            "BOOTSTRAP_HEALTHY_FOUND " +
                "id=$configId " +
                "status=$candidateStatus " +
                "speed=$candidateSpeed " +
                "count=${bootstrapHealthyIds.size}/3"
        )

        processBootstrapHealthyCandidate(
            candidate = config,
            candidateStatus = candidateStatus,
            candidateSpeed = candidateSpeed
        )

        if (bootstrapRunning && bootstrapHealthyIds.size >= 3) {
            finishBootstrap("THREE_HEALTHY_CONFIGS_FOUND")
        }
    }

    private suspend fun processBootstrapHealthyCandidate(
        candidate: ConfigEntity,
        candidateStatus: String,
        candidateSpeed: Double
    ) {

        val currentActiveId = service.activeConfigId

        /*
         * Initial Bootstrap:
         * the first healthy candidate must become Active immediately.
         *
         * If switching that candidate fails, a later healthy candidate
         * must also be allowed to become Active while no Active exists.
         */
        if (currentActiveId.isNullOrBlank()) {

            Log.i(
                TAG,
                "BOOTSTRAP_NO_ACTIVE_SELECTING_HEALTHY_CANDIDATE " +
                    "candidate=${candidate.id} " +
                    "status=$candidateStatus speed=$candidateSpeed " +
                    "healthyCount=${bootstrapHealthyIds.size}/3"
            )

            switchBootstrapActive(
                candidate = candidate,
                oldActiveId = null,
                candidateStatus = candidateStatus,
                candidateSpeed = candidateSpeed,
                firstHealthy = true
            )

            return
        }

        /*
         * When recovering from an existing failed Active,
         * the first healthy candidate always becomes Active.
         */
        if (bootstrapHealthyIds.size == 1) {

            switchBootstrapActive(
                candidate = candidate,
                oldActiveId = currentActiveId,
                candidateStatus = candidateStatus,
                candidateSpeed = candidateSpeed,
                firstHealthy = true
            )

            return
        }

        /*
         * The second and third healthy candidates use the existing
         * Bootstrap comparison thresholds.
         */
        val activeConfig = dao.getConfigById(currentActiveId)

        if (activeConfig == null) {
            addBootstrapCandidateToStandby(candidate)
            return
        }

        val activeStatus =
            dao.getLastTwoLocalTestOutcomes(currentActiveId)
                .firstOrNull()
                ?.status
                ?: activeConfig.lastOverallTestStatus

        val activeSpeed = activeConfig.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it > 0.0 }

        val shouldSwitch = when (activeStatus) {

            "PASS" -> {
                activeSpeed != null &&
                    candidateSpeed >=
                    activeSpeed * BOOTSTRAP_PASS_ADVANTAGE
            }

            "SLOW" -> {
                activeSpeed != null &&
                    candidateSpeed >=
                    activeSpeed * BOOTSTRAP_SLOW_ADVANTAGE
            }

            "FAIL" -> candidateSpeed >= MINIMUM_SPEED

            else -> false
        }

        Log.i(
            TAG,
            "BOOTSTRAP_SWITCH_EVALUATION " +
                "active=$currentActiveId " +
                "activeStatus=$activeStatus " +
                "activeSpeed=$activeSpeed " +
                "candidate=${candidate.id} " +
                "candidateStatus=$candidateStatus " +
                "candidateSpeed=$candidateSpeed " +
                "shouldSwitch=$shouldSwitch"
        )

        if (shouldSwitch) {

            val switched = switchBootstrapActive(
                candidate = candidate,
                oldActiveId = currentActiveId,
                candidateStatus = candidateStatus,
                candidateSpeed = candidateSpeed,
                firstHealthy = false
            )

            if (switched) return
        }

        addBootstrapCandidateToStandby(candidate)
    }

    private suspend fun switchBootstrapActive(
        candidate: ConfigEntity,
        oldActiveId: String?,
        candidateStatus: String,
        candidateSpeed: Double,
        firstHealthy: Boolean
    ): Boolean {

        if (!bootstrapRunning) return false

        if (service.activeConfigId != oldActiveId) {
            Log.w(
                TAG,
                "BOOTSTRAP_SWITCH_ABORTED_ACTIVE_CHANGED " +
                    "expected=$oldActiveId current=${service.activeConfigId} " +
                    "candidate=${candidate.id}"
            )
            return false
        }

        val switched = service.switchActiveConfig(
            newConfig = candidate,
            allowBootstrapSwitch = true
        )

        if (!switched) {

            Log.e(
                TAG,
                "BOOTSTRAP_ACTIVE_SWITCH_FAILED " +
                    "old=$oldActiveId new=${candidate.id} " +
                    "firstHealthy=$firstHealthy"
            )

            /*
             * Do not permanently block initial recovery if the first
             * healthy candidate could not be started.
             */
            addBootstrapCandidateToStandby(candidate)
            return false
        }

        standbyIds.remove(candidate.id)
        standbyValidatedIds.remove(candidate.id)
        standbyQueue.remove(candidate.id)
        standbyExcludedIds.remove(candidate.id)

        dao.setStandbyStatus(
            configId = candidate.id,
            isStandby = false
        )

        generalQueue.remove(candidate.id)

        resetTrafficMonitorForActiveChange(candidate.id)

        Log.e(
            TAG,
            "BOOTSTRAP_ACTIVE_SWITCH_SUCCESS " +
                "old=$oldActiveId " +
                "new=${candidate.id} " +
                "status=$candidateStatus " +
                "speed=$candidateSpeed " +
                "firstHealthy=$firstHealthy"
        )

        return true
    }

    private suspend fun addBootstrapCandidateToStandby(
        config: ConfigEntity
    ) {

        if (!bootstrapRunning) return
        if (config.id == service.activeConfigId) return

        if (config.id in standbyIds) {
            standbyValidatedIds.add(config.id)
            return
        }

        if (standbyIds.size >= MAX_STANDBY) {

            Log.w(
                TAG,
                "BOOTSTRAP_HEALTHY_NOT_ADDED_STANDBY_CAPACITY_FULL " +
                    "id=${config.id}"
            )

            return
        }

        standbyIds.add(config.id)
        standbyValidatedIds.add(config.id)
        standbyQueue.remove(config.id)
        generalQueue.remove(config.id)

        dao.setStandbyStatus(
            configId = config.id,
            isStandby = true
        )

        Log.i(
            TAG,
            "BOOTSTRAP_HEALTHY_ADDED_TO_STANDBY " +
                "id=${config.id} " +
                "validated=true " +
                "standbyCount=${standbyIds.size}"
        )
    }

    // ---------------------------------------------------------
    // Dynamic SLOW threshold
    // ---------------------------------------------------------

    private suspend fun getSlowThreshold(
        config: ConfigEntity
    ): Double {

        return try {

            val localHistory = dao.getLastThreeLocalTests(config.id)

            val validSamples = localHistory
                .mapNotNull { it.downloadSpeedKbps }
                .filter {
                    it.isFinite() && it >= MINIMUM_SPEED
                }

            if (validSamples.size >= REQUIRED_COMPARISON_SAMPLES) {

                val localAverage = validSamples
                    .take(REQUIRED_COMPARISON_SAMPLES)
                    .average()

                val threshold = maxOf(
                    BASE_SLOW_THRESHOLD,
                    localAverage * SLOW_THRESHOLD_FACTOR
                )

                Log.d(
                    TAG,
                    "DYNAMIC_SLOW_THRESHOLD " +
                        "id=${config.id} " +
                        "source=LOCAL_HISTORY " +
                        "samples=${validSamples.size} " +
                        "localAverage=$localAverage " +
                        "threshold=$threshold"
                )

                threshold

            } else {

                Log.d(
                    TAG,
                    "DEFAULT_SLOW_THRESHOLD " +
                        "id=${config.id} " +
                        "localSamples=${validSamples.size} " +
                        "threshold=$BASE_SLOW_THRESHOLD"
                )

                BASE_SLOW_THRESHOLD
            }

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {

            Log.e(
                TAG,
                "SLOW_THRESHOLD_CALCULATION_ERROR id=${config.id}",
                e
            )

            BASE_SLOW_THRESHOLD
        }
    }

    // ---------------------------------------------------------
    // Active Speed test
    // ---------------------------------------------------------

    private suspend fun runActiveSpeedTest(activeId: String) {

        try {

            if (bootstrapRunning || bootstrapPreparing) return

            if (service.activeConfigId != activeId) {
                Log.w(
                    TAG,
                    "ACTIVE_SPEED_ABORTED_ACTIVE_CHANGED " +
                        "tested=$activeId current=${service.activeConfigId}"
                )
                return
            }

            val activeConfig = dao.getConfigById(activeId)

            if (activeConfig == null) {
                Log.e(TAG, "ACTIVE_SPEED_CONFIG_NOT_FOUND id=$activeId")
                return
            }

            val slowThreshold = getSlowThreshold(activeConfig)

            Log.i(
                TAG,
                "ACTIVE_SPEED_TEST_START " +
                    "id=$activeId " +
                    "slowThreshold=$slowThreshold " +
                    "timeout=$ACTIVE_SPEED_TIMEOUT"
            )

            val ready = testClient.connectAndAwaitReady()

            if (!ready) {
                Log.w(
                    TAG,
                    "ACTIVE_SPEED_INCONCLUSIVE " +
                        "id=$activeId reason=TEST_SERVICE_NOT_READY"
                )
                return
            }

            val result = testClient.testActiveSpeedDetailedAwait(
                timeoutMs = ACTIVE_SPEED_TIMEOUT,
                slowThresholdKbps = slowThreshold
            )

            Log.i(
                TAG,
                "ACTIVE_SPEED_TEST_RESULT " +
                    "id=$activeId " +
                    "status=${result.status} " +
                    "speed=${result.downloadSpeedKbps} " +
                    "target1=${result.target1SpeedKbps} " +
                    "target2=${result.target2SpeedKbps} " +
                    "successfulTarget=${result.successfulDownloadTarget} " +
                    "direct=${result.directSpeedKbps} " +
                    "directHealthy=${result.directHealthy} " +
                    "threshold=$slowThreshold " +
                    "reason=${result.reason}"
            )

            if (service.activeConfigId != activeId) {
                Log.w(
                    TAG,
                    "ACTIVE_SPEED_RESULT_IGNORED_ACTIVE_CHANGED " +
                        "tested=$activeId current=${service.activeConfigId}"
                )
                return
            }

            when {

                result.isPassed || result.isSlow -> {

                    val speed = result.downloadSpeedKbps

                    if (
                        speed == null ||
                        !speed.isFinite() ||
                        speed < MINIMUM_SPEED
                    ) {
                        Log.w(
                            TAG,
                            "ACTIVE_SPEED_SAMPLE_REJECTED id=$activeId speed=$speed"
                        )
                        return
                    }

                    saveActiveSpeedSample(
                        configId = activeId,
                        speedKbps = speed
                    )

                    Log.i(
                        TAG,
                        "ACTIVE_SPEED_SAMPLE_RECORDED " +
                            "id=$activeId speed=$speed status=${result.status}"
                    )

                    compareActiveSpeedWithStandby(activeId)
                }

                result.isFailed && result.directHealthy == true -> {

                    Log.e(
                        TAG,
                        "ACTIVE_SPEED_CONFIRMED_FAILURE " +
                            "id=$activeId directHealthy=true reason=${result.reason}"
                    )

                    startBootstrap(
                        failedActiveId = activeId,
                        reason = "ACTIVE_SPEED_FAILED_DIRECT_HEALTHY"
                    )
                }

                result.isInconclusive -> {

                    Log.w(
                        TAG,
                        "ACTIVE_SPEED_INCONCLUSIVE_NO_SAMPLE " +
                            "id=$activeId " +
                            "directHealthy=${result.directHealthy} " +
                            "reason=${result.reason}"
                    )
                }

                result.status == "CANCELLED" -> {

                    activeSpeedPending = true

                    Log.w(
                        TAG,
                        "ACTIVE_SPEED_CANCELLED_REQUEUED " +
                            "id=$activeId reason=${result.reason}"
                    )
                }

                else -> {

                    Log.w(
                        TAG,
                        "ACTIVE_SPEED_UNKNOWN_STATUS " +
                            "id=$activeId status=${result.status} " +
                            "reason=${result.reason}"
                    )
                }
            }

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Log.e(TAG, "ACTIVE_SPEED_TEST_ERROR id=$activeId", e)
        }
    }

    // ---------------------------------------------------------
    // Active Speed history
    // ---------------------------------------------------------

    private suspend fun saveActiveSpeedSample(
        configId: String,
        speedKbps: Double
    ) {

        if (!speedKbps.isFinite() || speedKbps < MINIMUM_SPEED) return

        val testedAt = System.currentTimeMillis()

        dao.insertActiveSpeedHistory(
            ActiveSpeedHistoryEntity(
                configId = configId,
                downloadSpeedKbps = speedKbps,
                testedAt = testedAt
            )
        )

        dao.pruneActiveSpeedHistory(configId)

        Log.i(
            TAG,
            "ACTIVE_SPEED_HISTORY_SAVED " +
                "id=$configId speed=$speedKbps testedAt=$testedAt"
        )
    }

    // ---------------------------------------------------------
    // Active Speed / Standby comparison
    // ---------------------------------------------------------

    private suspend fun compareActiveSpeedWithStandby(activeId: String) {

        if (bootstrapRunning || bootstrapPreparing) return
        if (service.activeConfigId != activeId) return

        val activeHistory = dao.getLastThreeActiveSpeedTests(activeId)

        val activeSamples = activeHistory
            .map { it.downloadSpeedKbps }
            .filter {
                it.isFinite() && it >= MINIMUM_SPEED
            }

        if (activeSamples.size < REQUIRED_COMPARISON_SAMPLES) {
            Log.d(
                TAG,
                "ACTIVE_SPEED_COMPARISON_SKIPPED " +
                    "reason=INSUFFICIENT_ACTIVE_SAMPLES " +
                    "id=$activeId samples=${activeSamples.size} " +
                    "required=$REQUIRED_COMPARISON_SAMPLES"
            )
            return
        }

        val activeAverage = activeSamples
            .take(REQUIRED_COMPARISON_SAMPLES)
            .average()

        val standbyConfigs = getCurrentStandbyConfigs(activeId)

        if (standbyConfigs.isEmpty()) {
            Log.d(TAG, "ACTIVE_SPEED_COMPARISON_NO_VALID_STANDBY id=$activeId")
            return
        }

        val standbyCandidates = mutableListOf<ActiveSpeedStandbyCandidate>()

        for (config in standbyConfigs) {

            val localHistory = dao.getLastThreeLocalTests(config.id)

            val validSamples = localHistory
                .mapNotNull { it.downloadSpeedKbps }
                .filter {
                    it.isFinite() && it >= MINIMUM_SPEED
                }
                .take(REQUIRED_COMPARISON_SAMPLES)

            if (validSamples.size < REQUIRED_COMPARISON_SAMPLES) {
                Log.d(
                    TAG,
                    "ACTIVE_SPEED_STANDBY_SKIPPED " +
                        "id=${config.id} samples=${validSamples.size}"
                )
                continue
            }

            standbyCandidates.add(
                ActiveSpeedStandbyCandidate(
                    config = config,
                    averageSpeedKbps = validSamples.average(),
                    sampleCount = validSamples.size
                )
            )
        }

        val bestStandby = standbyCandidates
            .maxByOrNull { it.averageSpeedKbps }

        if (bestStandby == null) {
            Log.d(
                TAG,
                "ACTIVE_SPEED_COMPARISON_NO_STANDBY_WITH_THREE_SAMPLES active=$activeId"
            )
            return
        }

        val requiredStandbySpeed =
            activeAverage * ACTIVE_SPEED_SWITCH_MARGIN

        val advantagePercent =
            ((bestStandby.averageSpeedKbps - activeAverage) /
                activeAverage) * 100.0

        Log.i(
            TAG,
            "ACTIVE_SPEED_AVERAGE_COMPARISON " +
                "active=$activeId " +
                "activeAverage=$activeAverage " +
                "activeSamples=${activeSamples.size} " +
                "standby=${bestStandby.config.id} " +
                "standbyAverage=${bestStandby.averageSpeedKbps} " +
                "standbySamples=${bestStandby.sampleCount} " +
                "advantage=${advantagePercent}% requiredMargin=10%"
        )

        if (bestStandby.averageSpeedKbps >= requiredStandbySpeed) {

            Log.i(
                TAG,
                "ACTIVE_SPEED_STANDBY_OUTPERFORMED_ACTIVE " +
                    "active=$activeId standby=${bestStandby.config.id} " +
                    "activeAverage=$activeAverage " +
                    "standbyAverage=${bestStandby.averageSpeedKbps}"
            )

            switchToSpecificStandby(
                replacement = bestStandby.config,
                returnOldActiveToStandby = true
            )

        } else {

            Log.d(
                TAG,
                "ACTIVE_SPEED_RETAINED " +
                    "active=$activeId standby=${bestStandby.config.id} " +
                    "activeAverage=$activeAverage " +
                    "standbyAverage=${bestStandby.averageSpeedKbps} " +
                    "requiredStandbySpeed=$requiredStandbySpeed"
            )
        }
    }

    // ---------------------------------------------------------
    // Active Health test
    // ---------------------------------------------------------

    private suspend fun runActiveHealthTest(activeId: String) {

        try {

            if (bootstrapRunning || bootstrapPreparing) return

            if (service.activeConfigId != activeId) {
                Log.w(TAG, "ACTIVE_HEALTH_ABORTED_ACTIVE_CHANGED id=$activeId")
                return
            }

            val activeConfig = dao.getConfigById(activeId)

            if (activeConfig == null) {
                Log.e(TAG, "ACTIVE_CONFIG_NOT_FOUND id=$activeId")
                return
            }

            val slowThreshold = getSlowThreshold(activeConfig)

            Log.i(
                TAG,
                "ACTIVE_PASSIVE_HEALTH_START id=$activeId slowThreshold=$slowThreshold"
            )

            val ready = testClient.connectAndAwaitReady()

            if (!ready) {
                Log.w(
                    TAG,
                    "ACTIVE_PASSIVE_HEALTH_INCONCLUSIVE reason=TEST_SERVICE_NOT_READY"
                )
                return
            }

            val result = testClient.testActiveHealthDetailedAwait(
                timeoutMs = ACTIVE_HEALTH_TIMEOUT,
                slowThresholdKbps = slowThreshold
            )

            Log.i(
                TAG,
                "ACTIVE_PASSIVE_HEALTH_RESULT " +
                    "id=$activeId " +
                    "status=${result.status} " +
                    "direct=${result.directSpeedKbps} " +
                    "vpn=${result.downloadSpeedKbps} " +
                    "directHealthy=${result.directHealthy} " +
                    "threshold=$slowThreshold " +
                    "reason=${result.reason}"
            )

            if (service.activeConfigId != activeId) {
                Log.w(
                    TAG,
                    "ACTIVE_HEALTH_RESULT_IGNORED_ACTIVE_CHANGED " +
                        "tested=$activeId current=${service.activeConfigId}"
                )
                return
            }

            when {

                result.isPassed -> {
                    Log.i(TAG, "ACTIVE_HEALTH_PASSED id=$activeId")
                    compareActiveWithStandby(activeId)
                }

                result.isSlow -> {

                    if (result.directHealthy != true) {
                        Log.w(
                            TAG,
                            "ACTIVE_SLOW_DIRECT_NOT_CONFIRMED_NO_SWITCH " +
                                "id=$activeId directHealthy=${result.directHealthy}"
                        )
                    } else {
                        Log.w(
                            TAG,
                            "ACTIVE_HEALTH_SLOW id=$activeId speed=${result.downloadSpeedKbps}"
                        )
                        compareActiveWithStandby(activeId)
                    }
                }

                result.isFailed || result.isInconclusive -> {

                    if (result.directHealthy != true) {

                        Log.w(
                            TAG,
                            "ACTIVE_HEALTH_NO_SWITCH_DIRECT_UNHEALTHY_OR_UNKNOWN " +
                                "id=$activeId " +
                                "status=${result.status} " +
                                "directHealthy=${result.directHealthy} " +
                                "reason=${result.reason}"
                        )

                    } else {

                        Log.e(
                            TAG,
                            "ACTIVE_HEALTH_CONFIRMED_FAILURE " +
                                "id=$activeId status=${result.status} directHealthy=true"
                        )

                        startBootstrap(
                            failedActiveId = activeId,
                            reason = if (result.isInconclusive) {
                                "ACTIVE_HEALTH_INCONCLUSIVE_DIRECT_HEALTHY"
                            } else {
                                "ACTIVE_HEALTH_FAILED_DIRECT_HEALTHY"
                            }
                        )
                    }
                }

                else -> {
                    Log.w(
                        TAG,
                        "ACTIVE_HEALTH_UNKNOWN_STATUS id=$activeId status=${result.status}"
                    )
                }
            }

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {
            Log.e(TAG, "ACTIVE_PASSIVE_HEALTH_ERROR id=$activeId", e)

        } finally {

            synchronized(trafficMonitorLock) {

                activeHealthRunning = false

                if (pendingActiveHealthId == activeId) {
                    pendingActiveHealthId = null
                }

                resetTrafficWindowLocked()

                val now = System.currentTimeMillis()
                lastTrafficAt = now
                lastIdleCheckAt = now
            }

            Log.i(TAG, "ACTIVE_HEALTH_FINISHED id=$activeId")
        }
    }

    private suspend fun excludeActiveFromStandby(activeId: String) {

        standbyExcludedIds.add(activeId)
        standbyValidatedIds.remove(activeId)

        standbyIds.remove(activeId)
        standbyQueue.remove(activeId)

        dao.setStandbyStatus(
            configId = activeId,
            isStandby = false
        )
    }

    // ---------------------------------------------------------
    // Standby initialization
    // ---------------------------------------------------------

    private suspend fun initializeStandbyMembers() {

        standbyIds.clear()
        standbyValidatedIds.clear()
        standbyQueue.clear()
        standbyExcludedIds.clear()

        val savedMembers = dao.getStandbyConfigs()
        val activeId = service.activeConfigId

        for (config in savedMembers) {

            if (config.id == activeId || standbyIds.size >= MAX_STANDBY) {

                dao.setStandbyStatus(
                    configId = config.id,
                    isStandby = false
                )

                Log.i(TAG, "RESTORED_STANDBY_REMOVED id=${config.id}")
                continue
            }

            standbyIds.add(config.id)
            standbyValidatedIds.remove(config.id)
        }

        Log.i(
            TAG,
            "STANDBY_RESTORED_FROM_DATABASE count=${standbyIds.size} validated=0"
        )

        loadStandbyQueue()
        logStandbyStatus()
    }

    // ---------------------------------------------------------
    // Standby queue
    // ---------------------------------------------------------

    private suspend fun loadStandbyQueue() {

        if (bootstrapRunning || bootstrapPreparing) return

        val activeId = service.activeConfigId

        if (activeId.isNullOrBlank()) {
            Log.w(TAG, "Cannot load standby: no active config")
            return
        }

        standbyQueue.clear()

        if (standbyIds.remove(activeId)) {

            standbyValidatedIds.remove(activeId)

            dao.setStandbyStatus(
                configId = activeId,
                isStandby = false
            )
        }

        for (excludedId in standbyExcludedIds.toList()) {

            if (standbyIds.remove(excludedId)) {

                standbyValidatedIds.remove(excludedId)

                dao.setStandbyStatus(
                    configId = excludedId,
                    isStandby = false
                )
            }
        }

        for (configId in standbyIds.toList()) {

            val config = dao.getConfigById(configId)

            if (config == null) {

                standbyIds.remove(configId)
                standbyValidatedIds.remove(configId)

                dao.setStandbyStatus(
                    configId = configId,
                    isStandby = false
                )

                Log.w(TAG, "STANDBY_MEMBER_REMOVED_NOT_FOUND id=$configId")
            }
        }

        while (standbyIds.size > MAX_STANDBY) {

            val removed = standbyIds.last()

            standbyIds.remove(removed)
            standbyValidatedIds.remove(removed)

            dao.setStandbyStatus(
                configId = removed,
                isStandby = false
            )
        }

        standbyQueue.addAll(standbyIds)

        val capacity = MAX_STANDBY - standbyIds.size

        if (capacity > 0) {

            val candidates = repository.getStandbyVacancyCandidates(
                activeId = activeId
            )

            for (candidate in candidates) {

                if (standbyIds.size >= MAX_STANDBY) break

                val config = candidate.config

                if (config.id == activeId) continue
                if (config.id in standbyIds) continue
                if (config.id in standbyExcludedIds) continue

                standbyIds.add(config.id)
                standbyQueue.add(config.id)
                standbyValidatedIds.remove(config.id)

                dao.setStandbyStatus(
                    configId = config.id,
                    isStandby = true
                )

                Log.i(
                    TAG,
                    "STANDBY_VACANCY_FILLED " +
                        "id=${config.id} " +
                        "latestLocalSpeed=${candidate.speedKbps} " +
                        "source=${candidate.source} validated=false"
                )
            }
        }

        if (standbyIds.size == MAX_STANDBY) {
            compareStandbyPoolWithCandidates()
        }

        Log.i(
            TAG,
            "STANDBY_QUEUE_LOADED " +
                "total=${standbyIds.size} " +
                "validated=${standbyValidatedIds.size} " +
                "queued=${standbyQueue.size}"
        )

        logStandbyStatus()
    }

    private suspend fun compareStandbyPoolWithCandidates() {

        if (bootstrapRunning || bootstrapPreparing) return

        val activeId = service.activeConfigId ?: return

        if (standbyIds.size != MAX_STANDBY) return

        val standbyConfigs = standbyIds.mapNotNull {
            dao.getConfigById(it)
        }

        if (standbyConfigs.size != MAX_STANDBY) {
            Log.d(TAG, "STANDBY_REPLACEMENT_SKIPPED reason=MEMBER_NOT_FOUND")
            return
        }

        val rankedMembers = repository.getStandbyLocalAverageRanking(
            standbyConfigs
        )

        if (rankedMembers.size != MAX_STANDBY) {
            Log.d(
                TAG,
                "STANDBY_REPLACEMENT_SKIPPED reason=INCOMPLETE_MEMBER_LOCAL_HISTORY"
            )
            return
        }

        val weakestMember = rankedMembers.minByOrNull {
            it.speedKbps
        } ?: return

        val excluded = linkedSetOf<String>()

        excluded.add(activeId)
        excluded.addAll(standbyIds)
        excluded.addAll(standbyExcludedIds)

        val candidates = repository.getStandbyLocalAverageCandidates(
            activeId = activeId
        )

        val bestCandidate = candidates
            .filter {
                it.config.id !in excluded &&
                    !it.config.isStandby &&
                    it.localSampleCount >= REQUIRED_COMPARISON_SAMPLES &&
                    it.speedKbps.isFinite() &&
                    it.speedKbps >= MINIMUM_SPEED
            }
            .maxByOrNull {
                it.speedKbps
            }

        if (bestCandidate == null) {
            Log.d(TAG, "STANDBY_REPLACEMENT_SKIPPED reason=NO_VALID_LOCAL_CANDIDATE")
            return
        }

        val difference =
            bestCandidate.speedKbps - weakestMember.speedKbps

        Log.i(
            TAG,
            "STANDBY_POOL_LOCAL_COMPARISON " +
                "weakest=${weakestMember.config.id} " +
                "weakestAverage=${weakestMember.speedKbps} " +
                "weakestSamples=${weakestMember.localSampleCount} " +
                "candidate=${bestCandidate.config.id} " +
                "candidateAverage=${bestCandidate.speedKbps} " +
                "candidateSamples=${bestCandidate.localSampleCount} " +
                "difference=$difference required=$STANDBY_REPLACEMENT_ADVANTAGE"
        )

        if (difference < STANDBY_REPLACEMENT_ADVANTAGE) {
            Log.d(
                TAG,
                "STANDBY_POOL_RETAINED " +
                    "weakest=${weakestMember.config.id} " +
                    "candidate=${bestCandidate.config.id} difference=$difference"
            )
            return
        }

        val removedId = weakestMember.config.id
        val candidateId = bestCandidate.config.id

        standbyIds.remove(removedId)
        standbyValidatedIds.remove(removedId)
        standbyQueue.remove(removedId)

        dao.setStandbyStatus(
            configId = removedId,
            isStandby = false
        )

        if (standbyIds.size >= MAX_STANDBY) {
            Log.e(TAG, "STANDBY_REPLACEMENT_ABORTED reason=CAPACITY_FULL")
            return
        }

        standbyIds.add(candidateId)
        standbyValidatedIds.remove(candidateId)

        dao.setStandbyStatus(
            configId = candidateId,
            isStandby = true
        )

        standbyQueue.remove(candidateId)
        standbyQueue.add(candidateId)

        Log.i(
            TAG,
            "STANDBY_MEMBER_REPLACED " +
                "removed=$removedId replacement=$candidateId " +
                "oldAverage=${weakestMember.speedKbps} " +
                "newAverage=${bestCandidate.speedKbps} " +
                "difference=$difference historyPreserved=true validated=false"
        )
    }

    // ---------------------------------------------------------
    // General queue
    // ---------------------------------------------------------

    private suspend fun loadGeneralQueue() {

        if (bootstrapRunning || bootstrapPreparing || !initialBootstrapCompleted) return

        val cutoff = System.currentTimeMillis() - GENERAL_CUTOFF
        val candidates = dao.getGeneralTestCandidates(cutoff)
        val activeId = service.activeConfigId

        for (config in candidates) {

            if (config.id == activeId) continue
            if (config.id in standbyIds) continue
            if (config.id in standbyQueue) continue
            if (config.id in standbyExcludedIds) continue
            if (config.id in bootstrapQueue) continue
            if (config.id in generalQueue) continue

            generalQueue.add(config.id)
        }

        Log.i(TAG, "GENERAL_QUEUE_LOADED size=${generalQueue.size}")
    }

    // ---------------------------------------------------------
    // Current standby members
    // ---------------------------------------------------------

    private suspend fun getCurrentStandbyConfigs(
        activeId: String?
    ): List<ConfigEntity> {

        val members = mutableListOf<ConfigEntity>()

        for (configId in standbyIds.toList()) {

            if (configId == activeId) {

                standbyIds.remove(configId)
                standbyValidatedIds.remove(configId)

                dao.setStandbyStatus(
                    configId = configId,
                    isStandby = false
                )

                continue
            }

            if (configId in standbyExcludedIds) continue
            if (configId !in standbyValidatedIds) continue

            val config = dao.getConfigById(configId)

            if (config == null) {

                standbyIds.remove(configId)
                standbyValidatedIds.remove(configId)

                dao.setStandbyStatus(
                    configId = configId,
                    isStandby = false
                )

                continue
            }

            members.add(config)
        }

        return members
    }

    // ---------------------------------------------------------
    // Repository ranking helpers
    // ---------------------------------------------------------

    private suspend fun getRankedStandbyCandidates(
        activeId: String?
    ): List<ConfigRankedCandidate> {

        val excluded = linkedSetOf<String>()

        activeId?.let { excluded.add(it) }
        excluded.addAll(standbyExcludedIds)

        val ranked = repository.getRankedCandidates(
            excludedIds = excluded,
            limit = 50
        )

        return ranked.filter {
            it.config.id in standbyIds &&
                it.config.id in standbyValidatedIds
        }
    }

    private suspend fun getBestStandbyRanking(
        activeId: String?
    ): ConfigRankedCandidate? {
        return getRankedStandbyCandidates(activeId)
            .maxByOrNull { it.speedKbps }
    }

    // ---------------------------------------------------------
    // Test execution
    // ---------------------------------------------------------

    private suspend fun executeTest(
        config: ConfigEntity,
        testType: String,
        isRetry: Boolean
    ): XrayTestResult {

        return try {

            val slowThreshold = getSlowThreshold(config)

            Log.d(
                TAG,
                "TEST_THRESHOLD " +
                    "id=${config.id} type=$testType retry=$isRetry " +
                    "threshold=$slowThreshold"
            )

            val ready = testClient.connectAndAwaitReady()

            if (!ready) {

                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not ready"
                )

            } else {

                testClient.testConfigDetailedAwait(
                    shareLink = config.config,
                    testType = testType,
                    isRetry = isRetry,
                    slowThresholdKbps = slowThreshold
                )
            }

        } catch (e: CancellationException) {
            throw e

        } catch (e: Exception) {

            Log.e(
                TAG,
                "Test execution failed " +
                    "id=${config.id} type=$testType retry=$isRetry",
                e
            )

            XrayTestResult(
                status = "INCONCLUSIVE",
                reason = e.message ?: "Test execution exception"
            )
        }
    }

    private suspend fun executeWithRetry(
        config: ConfigEntity,
        testType: String
    ): XrayTestResult {

        val firstResult = executeTest(
            config = config,
            testType = testType,
            isRetry = false
        )

        if (firstResult.isPassed || firstResult.isSlow) {
            return firstResult
        }

        if (!firstResult.isFailed && !firstResult.isInconclusive) {

            Log.w(
                TAG,
                "FIRST_TEST_UNKNOWN_NO_RETRY " +
                    "id=${config.id} type=$testType status=${firstResult.status}"
            )

            return firstResult
        }

        Log.w(
            TAG,
            "FIRST_TEST_NOT_PASSED_RETRYING " +
                "id=${config.id} type=$testType " +
                "status=${firstResult.status} " +
                "reason=${firstResult.reason} retryDelay=${RETRY_DELAY}ms"
        )

        delay(RETRY_DELAY)

        val secondResult = executeTest(
            config = config,
            testType = testType,
            isRetry = true
        )

        Log.i(
            TAG,
            "SECOND_TEST_RESULT " +
                "id=${config.id} type=$testType " +
                "status=${secondResult.status} reason=${secondResult.reason}"
        )

        return secondResult
    }

    // ---------------------------------------------------------
    // Active / Standby comparison
    // ---------------------------------------------------------

    private suspend fun compareActiveWithStandby(activeId: String) {

        if (bootstrapRunning || bootstrapPreparing) return

        val activeConfig = dao.getConfigById(activeId) ?: return
        val activeRanking = repository.getConfigRanking(activeConfig)

        if (activeRanking == null) {
            Log.d(
                TAG,
                "ACTIVE_COMPARISON_SKIPPED_NO_VALID_RANKING id=$activeId"
            )
            return
        }

        val bestStandby = getBestStandbyRanking(activeId)

        if (bestStandby == null) {
            Log.d(TAG, "ACTIVE_COMPARISON_NO_RANKED_STANDBY")
            return
        }

        val difference =
            bestStandby.speedKbps - activeRanking.speedKbps

        Log.i(
            TAG,
            "ACTIVE_STANDBY_SPEED_COMPARISON " +
                "active=$activeId " +
                "activeAverage=${activeRanking.speedKbps} " +
                "standby=${bestStandby.config.id} " +
                "standbyAverage=${bestStandby.speedKbps} " +
                "difference=$difference"
        )

        if (difference > MINIMUM_SWITCH_ADVANTAGE) {

            Log.i(
                TAG,
                "STANDBY_OUTPERFORMED_ACTIVE " +
                    "active=$activeId standby=${bestStandby.config.id}"
            )

            switchToSpecificStandby(
                replacement = bestStandby.config,
                returnOldActiveToStandby = true
            )

        } else {

            Log.d(
                TAG,
                "ACTIVE_RETAINED difference=$difference required=$MINIMUM_SWITCH_ADVANTAGE"
            )
        }
    }

    // ---------------------------------------------------------
    // Emergency / normal failover
    // ---------------------------------------------------------

    private suspend fun switchToBestStandby(
        returnOldActiveToStandby: Boolean,
        emergency: Boolean
    ): Boolean {

        if (bootstrapRunning || bootstrapPreparing) return false

        val activeId = service.activeConfigId
        val candidates = getCurrentStandbyConfigs(activeId)

        if (candidates.isEmpty()) {

            Log.w(TAG, "NO_VALID_STANDBY_MEMBERS_RELOADING_QUEUE")

            loadStandbyQueue()

            Log.w(
                TAG,
                "FAILOVER_DEFERRED_UNTIL_NEW_STANDBY_VALIDATION emergency=$emergency"
            )

            return false
        }

        val rankedCandidates = getRankedStandbyCandidates(activeId)

        val bestRanked = rankedCandidates.maxByOrNull {
            it.speedKbps
        }

        val replacement = bestRanked?.config
            ?: candidates.firstOrNull { config ->

                (
                    config.lastOverallTestStatus == "PASS" ||
                        config.lastOverallTestStatus == "SLOW"
                    ) &&
                    config.downloadSpeedKbps != null &&
                    config.downloadSpeedKbps >= MINIMUM_SPEED
            }

        if (replacement == null) {
            Log.e(TAG, "NO_HEALTHY_STANDBY_AVAILABLE emergency=$emergency")
            return false
        }

        Log.i(
            TAG,
            "BEST_STANDBY_SELECTED " +
                "id=${replacement.id} averageSpeed=${bestRanked?.speedKbps} " +
                "emergency=$emergency"
        )

        return switchToSpecificStandby(
            replacement = replacement,
            returnOldActiveToStandby = returnOldActiveToStandby
        )
    }

    // ---------------------------------------------------------
    // Switch to specific standby
    // ---------------------------------------------------------

    private suspend fun switchToSpecificStandby(
        replacement: ConfigEntity,
        returnOldActiveToStandby: Boolean
    ): Boolean {

        if (bootstrapRunning || bootstrapPreparing) return false

        val oldActiveId = service.activeConfigId

        if (oldActiveId == replacement.id) return false

        if (replacement.id !in standbyValidatedIds) {

            Log.e(
                TAG,
                "ACTIVE_SWITCH_REJECTED_UNVALIDATED_STANDBY id=${replacement.id}"
            )

            return false
        }

        Log.i(
            TAG,
            "ACTIVE_SWITCH_START old=$oldActiveId new=${replacement.id}"
        )

        val switched = service.switchActiveConfig(replacement)

        if (!switched) {
            Log.e(TAG, "ACTIVE_SWITCH_FAILED new=${replacement.id}")
            return false
        }

        standbyIds.remove(replacement.id)
        standbyValidatedIds.remove(replacement.id)
        standbyQueue.remove(replacement.id)
        standbyExcludedIds.remove(replacement.id)

        dao.setStandbyStatus(
            configId = replacement.id,
            isStandby = false
        )

        resetTrafficMonitorForActiveChange(replacement.id)

        Log.i(
            TAG,
            "ACTIVE_SWITCH_SUCCESS old=$oldActiveId new=${replacement.id}"
        )

        if (
            !oldActiveId.isNullOrBlank() &&
            oldActiveId != replacement.id
        ) {

            dao.setStandbyStatus(
                configId = oldActiveId,
                isStandby = false
            )

            if (returnOldActiveToStandby) {

                val oldConfig = dao.getConfigById(oldActiveId)

                if (
                    oldConfig != null &&
                    oldActiveId !in standbyExcludedIds &&
                    oldActiveId !in standbyIds &&
                    standbyIds.size < MAX_STANDBY
                ) {

                    standbyIds.add(oldActiveId)
                    standbyValidatedIds.remove(oldActiveId)

                    standbyQueue.remove(oldActiveId)
                    standbyQueue.add(oldActiveId)

                    dao.setStandbyStatus(
                        configId = oldActiveId,
                        isStandby = true
                    )

                    generalQueue.remove(oldActiveId)
                    bootstrapQueue.remove(oldActiveId)

                    Log.i(
                        TAG,
                        "FORMER_ACTIVE_RETURNED_TO_STANDBY " +
                            "id=$oldActiveId validated=false queued=true"
                    )
                }
            }
        }

        return true
    }

    // ---------------------------------------------------------
    // Standby test cycle
    // ---------------------------------------------------------

    private suspend fun runStandbyTest(configId: String) {

        if (bootstrapRunning || bootstrapPreparing) return

        val activeId = service.activeConfigId

        if (configId == activeId) {

            standbyIds.remove(configId)
            standbyValidatedIds.remove(configId)

            dao.setStandbyStatus(
                configId = configId,
                isStandby = false
            )

            return
        }

        if (configId in standbyExcludedIds) {

            standbyIds.remove(configId)
            standbyValidatedIds.remove(configId)

            dao.setStandbyStatus(
                configId = configId,
                isStandby = false
            )

            return
        }

        val config = dao.getConfigById(configId)

        if (config == null) {

            standbyIds.remove(configId)
            standbyValidatedIds.remove(configId)

            dao.setStandbyStatus(
                configId = configId,
                isStandby = false
            )

            Log.w(TAG, "STANDBY_CONFIG_NOT_FOUND id=$configId")
            return
        }

        Log.i(TAG, "STANDBY_TEST_START id=$configId")

        val result = executeWithRetry(
            config = config,
            testType = TEST_TYPE_STANDBY
        )

        if (result.status == "CANCELLED") {

            Log.i(TAG, "STANDBY_TEST_CANCELLED id=$configId")

            if (configId !in standbyQueue && configId in standbyIds) {
                standbyQueue.add(0, configId)
            }

            return
        }

        repository.recordTestResult(
            configId = config.id,
            result = result,
            isGeneralTest = false
        )

        when {

            result.isPassed || result.isSlow -> {

                Log.i(
                    TAG,
                    "STANDBY_TEST_VALID " +
                        "id=$configId status=${result.status} " +
                        "speed=${result.downloadSpeedKbps}"
                )

                if (
                    result.downloadSpeedKbps == null ||
                    !result.downloadSpeedKbps.isFinite() ||
                    result.downloadSpeedKbps < MINIMUM_SPEED
                ) {

                    standbyIds.remove(configId)
                    standbyValidatedIds.remove(configId)
                    standbyQueue.remove(configId)
                    standbyExcludedIds.add(configId)

                    dao.setStandbyStatus(
                        configId = configId,
                        isStandby = false
                    )

                    Log.w(TAG, "STANDBY_SPEED_BELOW_MINIMUM id=$configId")
                    replaceStandby(configId)

                } else {

                    standbyValidatedIds.add(configId)

                    Log.i(TAG, "STANDBY_VALIDATED id=$configId")

                    compareStandbyPoolWithCandidates()
                }
            }

            result.isInconclusive || result.isFailed -> {

                val finalStatus = result.status

                standbyIds.remove(configId)
                standbyValidatedIds.remove(configId)
                standbyQueue.remove(configId)
                standbyExcludedIds.add(configId)

                dao.setStandbyStatus(
                    configId = configId,
                    isStandby = false
                )

                Log.w(
                    TAG,
                    "STANDBY_REPLACED_AFTER_SECOND_UNSUCCESSFUL_TEST " +
                        "id=$configId finalStatus=$finalStatus reason=${result.reason}"
                )

                replaceStandby(configId)
            }

            else -> {

                Log.w(
                    TAG,
                    "STANDBY_TEST_UNKNOWN_STATUS id=$configId status=${result.status}"
                )
            }
        }
    }

    // ---------------------------------------------------------
    // Replace failed / slow Standby
    // ---------------------------------------------------------

    private suspend fun replaceStandby(removedId: String) {

        if (bootstrapRunning || bootstrapPreparing) return

        val activeId = service.activeConfigId

        if (activeId.isNullOrBlank()) {
            Log.w(
                TAG,
                "STANDBY_REPLACEMENT_SKIPPED_NO_ACTIVE removed=$removedId"
            )
            return
        }

        val capacity = MAX_STANDBY - standbyIds.size

        if (capacity <= 0) {
            Log.w(
                TAG,
                "STANDBY_REPLACEMENT_SKIPPED_CAPACITY_FULL removed=$removedId"
            )
            return
        }

        val candidates = repository.getStandbyVacancyCandidates(
            activeId = activeId
        )

        val excluded = linkedSetOf<String>()

        excluded.add(activeId)
        excluded.addAll(standbyIds)
        excluded.addAll(standbyExcludedIds)
        excluded.add(removedId)

        var added = 0

        for (candidate in candidates) {

            if (added >= capacity) break

            val config = candidate.config

            if (config.id in excluded) continue
            if (config.id == activeId) continue
            if (config.isStandby) continue

            standbyIds.add(config.id)
            standbyValidatedIds.remove(config.id)

            dao.setStandbyStatus(
                configId = config.id,
                isStandby = true
            )

            standbyQueue.remove(config.id)
            standbyQueue.add(config.id)

            Log.i(
                TAG,
                "STANDBY_LOCAL_REPLACEMENT_ADDED " +
                    "id=${config.id} " +
                    "latestLocalSpeed=${candidate.speedKbps} " +
                    "historyPreserved=true validated=false"
            )

            added++
            excluded.add(config.id)
        }

        if (added == 0) {
            Log.w(TAG, "NO_LOCAL_STANDBY_REPLACEMENT_AVAILABLE removed=$removedId")
        }

        logStandbyStatus()
    }

    // ---------------------------------------------------------
    // General test cycle
    // ---------------------------------------------------------

    private suspend fun runGeneralTest(configId: String) {

        if (bootstrapRunning || bootstrapPreparing || !initialBootstrapCompleted) return
        if (configId == service.activeConfigId) return
        if (configId in standbyIds || configId in standbyQueue) return
        if (configId in standbyExcludedIds) return
        if (configId in bootstrapQueue) return

        val config = dao.getConfigById(configId)

        if (config == null) {
            Log.d(TAG, "GENERAL_CONFIG_NOT_FOUND id=$configId")
            return
        }

        Log.i(TAG, "GENERAL_TEST_START id=$configId")

        val result = executeTest(
            config = config,
            testType = TEST_TYPE_GENERAL,
            isRetry = false
        )

        if (result.status == "CANCELLED") {

            Log.i(TAG, "GENERAL_TEST_CANCELLED id=$configId")

            if (configId !in generalQueue) {
                generalQueue.add(0, configId)
            }

            return
        }

        repository.recordTestResult(
            configId = config.id,
            result = result,
            isGeneralTest = true
        )

        when {

            result.isPassed -> {

                standbyExcludedIds.remove(configId)

                Log.i(
                    TAG,
                    "GENERAL_TEST_PASSED id=$configId speed=${result.downloadSpeedKbps}"
                )
            }

            result.isSlow -> {

                standbyExcludedIds.remove(configId)

                Log.i(
                    TAG,
                    "GENERAL_TEST_SLOW id=$configId speed=${result.downloadSpeedKbps}"
                )
            }

            result.isFailed -> {
                Log.w(TAG, "GENERAL_TEST_FAILED id=$configId")
            }

            result.isInconclusive -> {
                Log.w(
                    TAG,
                    "GENERAL_TEST_INCONCLUSIVE id=$configId reason=${result.reason}"
                )
            }

            else -> {
                Log.w(
                    TAG,
                    "GENERAL_TEST_UNKNOWN_STATUS id=$configId status=${result.status}"
                )
            }
        }

        val currentActiveId = service.activeConfigId

        if (!currentActiveId.isNullOrBlank()) {

            val activeStillExists = dao.getConfigById(currentActiveId)

            if (activeStillExists == null) {

                Log.e(
                    TAG,
                    "ACTIVE_CONFIG_DELETED_BY_GENERAL_TEST id=$currentActiveId"
                )

                switchToBestStandby(
                    returnOldActiveToStandby = false,
                    emergency = true
                )
            }
        }
    }
}
