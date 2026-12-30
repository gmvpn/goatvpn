package com.gmvpn.probe

import android.app.Notification
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap

class ProbeForegroundService : Service() {
    private var networkController: ProbeNetworkController? = null
    private var runner: ProbeTestRunner? = null
    private val testWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GMVPN-Probe-Test").apply { isDaemon = true }
    }
    private val testRunning = AtomicBoolean(false)
    @Volatile private var workerShutdownVerified = true
    private val coreInitializationScheduled = AtomicBoolean(false)
    private val queueScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GMVPN-Probe-Queue").apply { isDaemon = true }
        }
    private val leaseRenewalScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GMVPN-Probe-Lease").apply { isDaemon = true }
        }
    private val schedulerWatchdogExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GMVPN-Probe-Scheduler-Watchdog").apply { isDaemon = true }
        }
    @Volatile private var queuePollingEnabled = false
    private val queueControlPlaneStarting = AtomicBoolean(false)
    @Volatile private var queueTask: ScheduledFuture<*>? = null
    @Volatile private var schedulerWatchdogTask: ScheduledFuture<*>? = null
    @Volatile private var networkRetryTask: ScheduledFuture<*>? = null
    @Volatile private var networkRetryAttempt = 0

    private val pendingManualTests = ConcurrentLinkedQueue<PendingTest>()
    private data class PendingTest(
        val type: String,
        val shareLink: String,
        val requestId: String = java.util.UUID.randomUUID().toString(),
        val combined: Boolean = false
    )

    override fun onCreate() {
        super.onCreate()
        ProbeCrashLog.mark(this, "SERVICE_ON_CREATE")
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Waiting for direct Wi-Fi or mobile Internet")
        )
        ProbeCrashLog.mark(this, "SERVICE_FOREGROUND_STARTED notificationId=$NOTIFICATION_ID sticky=true")
        networkController = ProbeNetworkController(this)
        ProbeCrashLog.mark(this, "SERVICE_NETWORK_OWNER_CLAIMED token=${ProbeProcessOwnership.currentToken()}")
        runner = ProbeTestRunner(
            context = this,
            isNetworkReady = { networkController?.isReady() == true },
            networkMetadata = { networkController?.networkMetadataJson()?.toString() ?: "{}" },
            isNetworkBindingReady = { networkController?.isBoundAndVerified() == true }
        )
        queuePollingEnabled = ProbeSecureStore(this).isQueueEnabled()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != ACTION_STOP && isServiceStopping) {
            isServiceStopping = false
            ProbeCrashLog.mark(this, "SERVICE_STOP_SUPERSEDED_BY_NEW_START startId=$startId action=${action ?: "null"}")
        }
        if (intent == null) {
            ProbeCrashLog.mark(this, "SERVICE_STICKY_RESTART_NULL_INTENT queueEnabled=$queuePollingEnabled")
        }
        ProbeCrashLog.mark(this, "SERVICE_ON_START_COMMAND action=${action ?: "null"} startId=$startId")
        when (action) {
            ACTION_STOP -> {
                ProbeCrashLog.mark(this, "SERVICE_STOP_ACTION_RECEIVED")
                isServiceStopping = true
                networkRetryTask?.cancel(false)
                networkRetryTask = null
                queuePollingEnabled = false
                ProbeSecureStore(this).setQueueEnabled(false)
                val stopped = stopSelfResult(startId)
                ProbeCrashLog.mark(this, "SERVICE_STOP_SELF_RESULT startId=$startId accepted=$stopped")
                return START_NOT_STICKY
            }
            ACTION_QUEUE_START -> {
                queuePollingEnabled = true
                ProbeSecureStore(this).setQueueEnabled(true)
                ensureNetwork()
            }
            ACTION_TEST_HEALTH, ACTION_TEST_SPEED -> {
                val type = if (action == ACTION_TEST_HEALTH) "HEALTH" else "SPEED"
                val shareLink = intent?.getStringExtra(EXTRA_CONFIG).orEmpty().trim()
                if (shareLink.isBlank()) {
                    broadcastResult(
                        ProbeTestRunner.Result(
                            type, "INCONCLUSIVE", null, null, null, null,
                            null, null, 0, null, "Paste a proxy share link before testing"
                        )
                    )
                    return START_STICKY
                }
                val requestId = intent?.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
                    ?: java.util.UUID.randomUUID().toString()
                val combined = intent?.getBooleanExtra(EXTRA_COMBINED_TEST, false) ?: false
                val request = PendingTest(type, shareLink, requestId, combined)
                pendingManualTests.offer(request)
                ProbeCrashLog.mark(this, "MANUAL_TEST_QUEUED requestId=${request.requestId} type=$type combined=$combined queueDepth=${pendingManualTests.size} automaticRunning=${testRunning.get()} networkReady=${networkController?.isReady() == true}")
                broadcastStatus(networkController?.isReady() == true,
                    if (testRunning.get()) "Manual $type test queued; it will run between automatic config tests"
                    else "Manual $type test queued; waiting for direct Wi-Fi/mobile Internet and Hiddify Core",
                    requestId)
                ensureNetwork()
            }
            else -> ensureNetwork()
        }
        return START_STICKY
    }

    private fun ensureNetwork() {
        val controller = networkController ?: return
        if (controller.isReady()) {
            broadcastStatus(true, "Direct Internet verified")
            if (queuePollingEnabled) startQueuePolling()
            updateNotification(if (queuePollingEnabled) "Connecting to GitHub control plane" else "Initializing Hiddify Core")
            ensureCoreInitialized()
            return
        }
        controller.requestNetwork { ready, message ->
            broadcastStatus(ready, message)
            updateNotification(message)
            if (ready) {
                networkRetryAttempt = 0
                networkRetryTask?.cancel(false)
                networkRetryTask = null
                if (queuePollingEnabled) startQueuePolling()
                ensureCoreInitialized()
            } else {
                scheduleNetworkRetry()
            }
        }
    }

    /** Coordinator owns the queue/network; native cores live in isolated workers. */
    private fun ensureCoreInitialized() {
        if (isServiceStopping || !coreInitializationScheduled.compareAndSet(false, true)) return
        try {
            testWorker.execute {
                if (isServiceStopping) return@execute
                workerShutdownVerified = stopWorkerServices()
                if (!workerShutdownVerified) {
                    coreInitializationScheduled.set(false)
                    broadcastStatus(false, "Probe startup paused: previous worker Core shutdown is unverified; retrying safely")
                    updateNotification("Probe paused — verifying worker shutdown")
                    scheduleNetworkRetry()
                    return@execute
                }
                ProbeCrashLog.mark(this, "SERVICE_PROBE_ORCHESTRATOR_READY workerProcesses=3 mainCore=lazy")
                broadcastStatus(true, "Direct Internet verified — three isolated Hiddify workers available")
                updateNotification("Probe ready — up to 3 configs in parallel")
                runPendingTest()
                if (queuePollingEnabled) {
                    startQueuePolling()
                    try { queueScheduler.execute { pollGitHubQueueOnce() } }
                    catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            coreInitializationScheduled.set(false)
            ProbeCrashLog.recordException(this, "SERVICE_ORCHESTRATOR_SCHEDULING_FAILED", error)
        }
    }
    /**
     * Reacquire only the explicit network NetworkRequest after a loss or
     * unavailable callback. Never clear the process binding to the default
     * network and never use Wi-Fi/VPN as a fallback.
     */
    @Synchronized
    private fun scheduleNetworkRetry() {
        if (networkRetryTask != null || isServiceStopping) return
        val delaySeconds = minOf(5L shl networkRetryAttempt.coerceAtMost(3), 60L)
        networkRetryAttempt = (networkRetryAttempt + 1).coerceAtMost(4)
        networkRetryTask = try {
            queueScheduler.schedule({
                networkRetryTask = null
                if (isServiceStopping || networkController == null) return@schedule
                if (!networkController!!.isReady()) {
                    ensureNetwork()
                }
            }, delaySeconds, TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            null
        }
    }

    /**
     * Starts the GitHub control plane independently from Hiddify Core worker
     * initialization. Queue claiming still waits for a healthy Core, while the
     * scheduler watchdog remains alive even if every native worker is paused.
     */
    private fun startQueuePolling() {
        if (!queuePollingEnabled || isServiceStopping) return
        if (queueTask != null && schedulerWatchdogTask != null) return
        if (!queueControlPlaneStarting.compareAndSet(false, true)) return
        try {
            queueScheduler.execute {
                try {
                    if (!queuePollingEnabled || isServiceStopping) return@execute
                    val controller = networkController ?: return@execute
                    if (!controller.isReady()) {
                        scheduleNetworkRetry()
                        return@execute
                    }
                    val client = ProbeGitHubQueueClient(this) { networkController?.isReady() == true }
                    val validation = client.validateCredential()
                    if (!queuePollingEnabled || isServiceStopping) return@execute
                    ProbeCrashLog.mark(this, "GITHUB_CONTROL_PLANE_READY $validation")

                    if (queueTask == null) {
                        // Polling continues while Core is initializing; the poll
                        // method will defer claiming until workers are healthy.
                        queueTask = queueScheduler.scheduleWithFixedDelay(
                            { pollGitHubQueueOnce() }, 0, 30, TimeUnit.SECONDS
                        )
                    }
                    if (schedulerWatchdogTask == null) {
                        schedulerWatchdogTask = schedulerWatchdogExecutor.scheduleWithFixedDelay(
                            { checkBackendSchedulerOnce() }, 0, 60, TimeUnit.SECONDS
                        )
                    }
                    val coreReady = runner?.canRunTests() == true
                    broadcastStatus(
                        coreReady,
                        if (coreReady) {
                            "GitHub connected; Hiddify workers ready — scheduler watchdog 60s, queue poll 30s"
                        } else {
                            "GitHub control plane connected; Hiddify workers initializing — scheduler watchdog active"
                        }
                    )
                    updateNotification(if (coreReady) "GitHub connected — Probe ready" else "GitHub connected — Hiddify initializing")
                } catch (error: Exception) {
                    ProbeCrashLog.recordException(this, "GITHUB_CONTROL_PLANE_VALIDATION_FAILED", error)
                    broadcastStatus(false, "GitHub connection validation failed: ${error.message ?: error.javaClass.simpleName}")
                    updateNotification("GitHub token or permissions need attention")
                } finally {
                    queueControlPlaneStarting.set(false)
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            queueControlPlaneStarting.set(false)
            ProbeCrashLog.recordException(this, "GITHUB_CONTROL_PLANE_SCHEDULING_FAILED", error)
        }
    }

    private fun checkBackendSchedulerOnce() {
        val controller = networkController ?: return
        if (!queuePollingEnabled || !controller.isReady() || isServiceStopping) return
        try {
            val result = ProbeGitHubQueueClient(this) { networkController?.isReady() == true }.checkBackendSchedulerAndWake()
            if (result != "watchdog_not_due" && result != "watchdog_request_pending") {
                Log.i(TAG, "BACKEND_SCHEDULER_WATCHDOG result=" + result)
            }
        } catch (error: Exception) {
            Log.w(TAG, "BACKEND_SCHEDULER_WATCHDOG_FAILED", error)
        }
    }

    private fun pollGitHubQueueOnce() {
        val controller = networkController ?: return
        if (!queuePollingEnabled || testRunning.get() || pendingManualTests.isNotEmpty()) return
        if (!controller.isReady()) { ensureNetwork(); return }
        val client = ProbeGitHubQueueClient(this) { networkController?.isReady() == true }
        val store = ProbeSecureStore(this)
        try {
            if (!client.retryPendingReport()) return
            if (runner?.canRunTests() != true) {
                // Keep the GitHub control plane and scheduler watchdog alive.
                // Only config claiming/testing is deferred until Core is safe.
                Log.w(TAG, "PROBE_QUEUE_CLAIM_DEFERRED reason=HIDDIFY_CORE_NOT_READY")
                return
            }
            var checkpoint = store.loadActiveBatch()?.let { runCatching { JSONObject(it) }.getOrNull() }
            val job = if (checkpoint != null) {
                val restored = jobFromCheckpoint(checkpoint!!)
                // Never trust a locally saved checkpoint after the GitHub lease
                // has expired or another device has won the claim.
                if (!client.hasActiveClaim(restored.issueNumber, restored.batchId, store.probeId())) {
                    store.clearActiveBatch()
                    broadcastStatus(controller.isReady(), "Saved batch claim expired or was taken over; waiting for backend requeue")
                    return
                }
                restored
            } else {
                val claimed = client.pollAndClaim() ?: return
                ProbeCrashLog.mark(this, "PROBE_BATCH_CLAIMED batch=${claimed.batchId} issue=${claimed.issueNumber} configs=${claimed.configs.size} leaseSeconds=${claimed.leaseSeconds}")
                checkpoint = newBatchCheckpoint(claimed)
                store.saveActiveBatch(checkpoint.toString())
                claimed
            }
            if (!testRunning.compareAndSet(false, true)) return
            val initialCheckpoint = checkpoint!!
            ProbeCrashLog.mark(this, "PROBE_BATCH_STARTED batch=${job.batchId} configs=${job.configs.size} resumeIndex=${initialCheckpoint.optInt("next_index") + 1}")
            broadcastStatus(true, "Batch ${initialCheckpoint.optInt("next_index") + 1}/${job.configs.size}: three-worker parallel Download-only testing")
            updateNotification("Probe batch ${job.batchId}: ${job.configs.size} configs")
            testWorker.execute {
                var leaseRenewalTask: ScheduledFuture<*>? = null
                val leaseRenewalFailed = AtomicBoolean(false)
                try {
                    // Confirm ownership once before work, then renew in the
                    // background. This keeps short leases alive even while a
                    // single config is using its full 120-second test window.
                    if (!client.renewClaim(job, store.probeId())) {
                        throw IllegalStateException("Probe GitHub claim lease was lost; batch checkpoint retained")
                    }
                    val renewalIntervalMs = minOf(
                        TimeUnit.SECONDS.toMillis(job.leaseSeconds).coerceAtLeast(120_000L) / 3L,
                        TimeUnit.MINUTES.toMillis(5L)
                    ).coerceAtLeast(10_000L)
                    leaseRenewalTask = leaseRenewalScheduler.scheduleAtFixedRate({
                        if (!testRunning.get()) return@scheduleAtFixedRate
                        try {
                            if (!controller.isReady() ||
                                !client.renewClaim(job, store.probeId())
                            ) {
                                leaseRenewalFailed.set(true)
                                Log.w(TAG, "PROBE_BATCH_LEASE_RENEWAL_FAILED batch=" + job.batchId)
                            }
                        } catch (error: Exception) {
                            leaseRenewalFailed.set(true)
                            Log.w(TAG, "PROBE_BATCH_LEASE_RENEWAL_ERROR batch=" + job.batchId, error)
                        }
                    }, renewalIntervalMs, renewalIntervalMs, TimeUnit.MILLISECONDS)

                    val initialResults = initialCheckpoint.optJSONArray("results") ?: JSONArray()
                    val queueWaitMs = (System.currentTimeMillis() - job.queuedAtEpochMs).coerceAtLeast(0L)
                    val networkSnapshot = controller.networkMetadataJson()
                    if (!controller.isReady()) throw IllegalStateException("Direct network is not ready before dynamic queue")
                    val concurrency = adaptiveWorkerCount()
                    ProbeCrashLog.mark(this, "PROBE_DYNAMIC_QUEUE_STARTED batch=${job.batchId} configs=${job.configs.size} concurrency=$concurrency completed=${initialResults.length()} network=$networkSnapshot")
                    val results = runDynamicConfigQueue(
                        batchId = job.batchId,
                        configs = job.configs,
                        networkSnapshot = networkSnapshot,
                        queueWaitMs = queueWaitMs,
                        concurrency = concurrency,
                        initialResults = initialResults,
                        shouldContinue = { !isServiceStopping && controller.isReady() && !leaseRenewalFailed.get() }
                    ) { updatedResults, contiguousIndex, completedIds ->
                        // Persist completed work even if the network or lease is
                        // lost; submission remains gated by the lease checks below.
                        val updated = JSONObject(initialCheckpoint.toString())
                            .put("next_index", contiguousIndex)
                            .put("completed_job_ids", completedIds)
                            .put("worker_concurrency", concurrency)
                            .put("results", updatedResults)
                        store.saveActiveBatch(updated.toString())
                        broadcastStatus(controller.isReady(), "Batch ${job.batchId}: completed ${updatedResults.length()}/${job.configs.size} configs")
                    }
                    if (results.length() != job.configs.size) {
                        throw IllegalStateException("Dynamic worker queue returned partial results; completed per-config checkpoints retained")
                    }
                    if (!controller.isSameNetwork(networkSnapshot)) {
                        for (i in 0 until results.length()) {
                            results.optJSONObject(i)?.put("status", "INCONCLUSIVE")
                                ?.put("speed_status", "INCONCLUSIVE")
                                ?.put("failure_reason", "Coordinator direct network changed during batch")
                        }
                        store.saveActiveBatch(JSONObject(initialCheckpoint.toString())
                            .put("next_index", job.configs.size).put("results", results).toString())
                    }
                    ProbeCrashLog.mark(this, "PROBE_DYNAMIC_QUEUE_FINISHED batch=${job.batchId} completed=${results.length()} total=${job.configs.size}")
                    leaseRenewalTask?.cancel(false)
                    leaseRenewalTask = null
                    if (leaseRenewalFailed.get() || !client.renewClaim(job, store.probeId())) {
                        throw IllegalStateException("Probe GitHub claim lease was lost before result submission; checkpoint retained")
                    }
                    val uploaded = client.persistAndSubmit(job.issueNumber, job.batchId, results)
                    if (uploaded) {
                        store.clearActiveBatch()
                        broadcastStatus(controller.isReady(), "Batch ${job.batchId} completed; ${results.length()} per-config results submitted")
                        updateNotification("Probe batch submitted — ${results.length()} configs")
                    } else {
                        broadcastStatus(controller.isReady(), "Batch results checkpointed locally; GitHub upload will retry")
                        updateNotification("Probe batch saved — upload pending")
                    }
                    Log.i(TAG, "PROBE_BATCH_FINISHED batch=${job.batchId} configs=${results.length()} uploaded=$uploaded")
                    ProbeCrashLog.mark(this, "PROBE_BATCH_FINISHED batch=${job.batchId} configs=${results.length()} uploaded=$uploaded")
                } catch (error: Exception) {
                    ProbeCrashLog.recordException(this, "PROBE_BATCH_WORKER_FAILED batch=${job.batchId}", error)
                    broadcastStatus(controller.isReady(), "Batch paused; completed configs are saved and will resume: ${error.message}")
                    updateNotification("Probe batch paused — saved progress retained")
                } finally {
                    leaseRenewalTask?.cancel(true)
                    leaseRenewalTask = null
                    workerShutdownVerified = stopWorkerServices()
                    if (!workerShutdownVerified) {
                        queueTask?.cancel(false)
                        queueTask = null
                        coreInitializationScheduled.set(false)
                        broadcastStatus(false, "Probe paused: worker Core shutdown is unverified; retrying shutdown before new work")
                        updateNotification("Probe paused — verifying worker shutdown")
                        scheduleNetworkRetry()
                    }
                    testRunning.set(false)
                    ProbeCrashLog.mark(this, "PROBE_BATCH_WORKER_RELEASED batch=${job.batchId} manualQueueDepth=${pendingManualTests.size}")
                }
                if (pendingManualTests.isNotEmpty() && !isServiceStopping && workerShutdownVerified) {
                    try { queueScheduler.execute { runPendingTest() } } catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
                if (runner?.canRunTests() == true && queuePollingEnabled && !isServiceStopping) {
                    try { queueScheduler.execute { pollGitHubQueueOnce() } }
                    catch (_: java.util.concurrent.RejectedExecutionException) { }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "PROBE_QUEUE_POLL_FAILED", error)
            broadcastStatus(controller.isReady(), "GitHub queue unavailable; retrying: ${error.javaClass.simpleName}")
        }
    }


    /**
     * Work-conserving dispatcher: every free persistent Core worker immediately
     * receives the next config. Results are checkpointed independently, so a
     * process death never forces already completed configs to be repeated.
     */
    private fun runDynamicConfigQueue(
        batchId: String,
        configs: List<ProbeGitHubQueueClient.Config>,
        networkSnapshot: JSONObject,
        queueWaitMs: Long,
        concurrency: Int,
        initialResults: JSONArray,
        shouldContinue: () -> Boolean,
        onCheckpoint: (JSONArray, Int, JSONArray) -> Unit
    ): JSONArray {
        require(configs.isNotEmpty())
        require(concurrency in 1..WORKER_COUNT)
        val workerIds = listOf("worker_1", "worker_2", "worker_3").take(concurrency)
        val expectedNetwork = JSONObject(networkSnapshot.toString())
        data class Assignment(val index: Int, val config: ProbeGitHubQueueClient.Config, val runId: String)
        val assignments = ConcurrentHashMap<String, Assignment>()
        val completed = ConcurrentHashMap<Int, JSONObject>()
        val pending = java.util.ArrayDeque<Int>()
        val lock = Any()

        for (i in 0 until initialResults.length()) {
            val item = initialResults.optJSONObject(i) ?: continue
            val index = configs.indexOfFirst { it.jobId == item.optString("job_id") && it.linkHash == item.optString("link_hash") }
            if (index >= 0) completed.putIfAbsent(index, JSONObject(item.toString()))
        }
        for (i in configs.indices) if (!completed.containsKey(i)) pending.addLast(i)
        val remaining = pending.size
        if (remaining == 0) return orderedResults(configs.size, completed)

        val latch = CountDownLatch(remaining)
        val aborted = AtomicBoolean(false)
        fun abortQueue() {
            if (aborted.compareAndSet(false, true)) {
                pending.clear()
                stopWorkerServices(cancel = true)
                while (latch.count > 0L) latch.countDown()
            }
        }
        fun checkpoint() {
            val ordered = orderedResults(configs.size, completed)
            val ids = JSONArray()
            completed.keys.sorted().forEach { ids.put(configs[it].jobId) }
            val contiguous = generateSequence(0) { it + 1 }.takeWhile { completed.containsKey(it) }.count()
            try {
                onCheckpoint(ordered, contiguous, ids)
            } catch (error: Exception) {
                ProbeCrashLog.recordException(this, "PROBE_PER_CONFIG_CHECKPOINT_FAILED batch=$batchId", error)
                abortQueue()
            }
        }

        lateinit var dispatch: (String) -> Unit
        dispatch = { workerId ->
            synchronized(lock) {
                if (aborted.get()) return@synchronized
                if (!shouldContinue()) {
                    abortQueue()
                    return@synchronized
                }
                if (assignments.containsKey(workerId)) return@synchronized
                val index = pending.pollFirst() ?: return@synchronized
                val config = configs[index]
                val runId = java.util.UUID.randomUUID().toString()
                assignments[workerId] = Assignment(index, config, runId)
                val component = when (workerId) {
                    "worker_1" -> ProbeWorkerOneService::class.java
                    "worker_2" -> ProbeWorkerTwoService::class.java
                    else -> ProbeWorkerThreeService::class.java
                }
                val request = Intent(this, component)
                    .putExtra(EXTRA_WORKER_ID, workerId)
                    .putExtra(EXTRA_WORKER_RUN_ID, runId)
                    .putExtra(EXTRA_WORKER_BATCH_ID, batchId)
                    .putExtra(EXTRA_WORKER_JOB_ID, config.jobId)
                    .putExtra(EXTRA_WORKER_LINK_HASH, config.linkHash)
                    .putExtra(EXTRA_WORKER_CONFIG_SHA256, config.configSha256)
                    .putExtra(EXTRA_WORKER_PROBE_ID, ProbeSecureStore(this).probeId())
                    .putExtra(EXTRA_WORKER_CONFIG, config.configLink)
                    .putExtra(EXTRA_WORKER_NETWORK, expectedNetwork.toString())
                    .putExtra(EXTRA_WORKER_QUEUE_WAIT_MS, queueWaitMs)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(request) else startService(request)
                    ProbeCrashLog.mark(this, "PROBE_DYNAMIC_DISPATCH batch=${batchId} worker=${workerId} index=${index} jobId=${config.jobId} runId=${runId} pending=${pending.size}")
                } catch (error: Exception) {
                    assignments.remove(workerId)
                    val failed = workerFailurePayload(workerId, runId, config, queueWaitMs, expectedNetwork,
                        "Worker service could not start: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                    if (completed.putIfAbsent(index, failed) == null) {
                        checkpoint()
                        latch.countDown()
                    }
                    ProbeCrashLog.recordException(this, "PROBE_DYNAMIC_WORKER_START_FAILED worker=${workerId} runId=${runId}", error)
                    if (shouldContinue()) dispatch(workerId) else abortQueue()
                }
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_WORKER_RESULT) return
                val workerId = intent.getStringExtra(EXTRA_WORKER_ID).orEmpty()
                synchronized(lock) {
                    val assignment = assignments[workerId] ?: return
                    if (intent.getStringExtra(EXTRA_WORKER_RUN_ID) != assignment.runId) return
                    val config = assignment.config
                    val parsed = runCatching { JSONObject(intent.getStringExtra(EXTRA_WORKER_PAYLOAD).orEmpty()) }.getOrNull()
                    val reportedNetwork = parsed?.optJSONObject("network")
                    val identityMatches = parsed != null &&
                        parsed.optString("job_id") == config.jobId &&
                        parsed.optString("link_hash") == config.linkHash &&
                        parsed.optString("parallel_run_id") == assignment.runId &&
                        parsed.optString("worker_id") == workerId &&
                        (config.configSha256 == null || parsed.optString("config_sha256") == config.configSha256)
                    val networkMatches = reportedNetwork != null &&
                        reportedNetwork.optString("network_id") == expectedNetwork.optString("network_id") &&
                        reportedNetwork.optString("transport") == expectedNetwork.optString("transport") &&
                        reportedNetwork.optInt("subscription_id", -1) == expectedNetwork.optInt("subscription_id", -1) &&
                        reportedNetwork.optBoolean("process_bound") && reportedNetwork.optBoolean("vpn_bypassed")
                    val payload = if (identityMatches && networkMatches) parsed!! else {
                        workerFailurePayload(workerId, assignment.runId, config, queueWaitMs, expectedNetwork,
                            if (!identityMatches) "Worker result identity did not match the assigned config"
                            else "Worker result network evidence did not match the coordinator network")
                    }
                    assignments.remove(workerId)
                    if (completed.putIfAbsent(assignment.index, payload) == null) {
                        checkpoint()
                        latch.countDown()
                        ProbeCrashLog.mark(this@ProbeForegroundService, "PROBE_DYNAMIC_RESULT batch=${batchId} worker=${workerId} index=${assignment.index} jobId=${config.jobId} status=${payload.optString("status")} completed=${completed.size}/${configs.size}")
                    }
                    if (shouldContinue()) {
                        dispatch(workerId)
                    } else {
                        abortQueue()
                    }
                }
            }
        }
        val filter = IntentFilter(ACTION_WORKER_RESULT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
        try {
            workerIds.forEach(dispatch)
            val timeoutSeconds = (WORKER_GROUP_TIMEOUT_SECONDS * ((remaining + concurrency - 1) / concurrency)).coerceAtMost(3600L)
            if (!latch.await(timeoutSeconds, TimeUnit.SECONDS)) {
                val missing = assignments.mapValues { it.value.config.jobId }
                ProbeCrashLog.mark(this, "PROBE_DYNAMIC_QUEUE_TIMEOUT batch=${batchId} missing=${missing} completed=${completed.size}/${configs.size}; checkpoint retained")
                stopWorkerServices(cancel = true)
                throw IllegalStateException("Dynamic worker queue timed out; completed per-config checkpoints retained")
            }
            if (aborted.get()) throw IllegalStateException("Dynamic worker queue paused after service, network, or lease state changed; per-config checkpoints retained")
        } catch (interrupted: InterruptedException) {
            stopWorkerServices(cancel = true)
            throw interrupted
        } catch (error: Exception) {
            stopWorkerServices(cancel = true)
            throw error
        } finally {
            runCatching { unregisterReceiver(receiver) }
        }
        return orderedResults(configs.size, completed)
    }

    private fun orderedResults(
        configCount: Int,
        completed: Map<Int, JSONObject>
    ): JSONArray = JSONArray().apply {
        for (index in 0 until configCount) completed[index]?.let { put(JSONObject(it.toString())) }
    }

    /** Select a safe concurrency from current device memory, not a fixed assumption. */
    private fun adaptiveWorkerCount(): Int {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val workers = when {
            manager.isLowRamDevice || memory.lowMemory || memory.availMem < 512L * 1024L * 1024L -> 1
            memory.availMem < 1024L * 1024L * 1024L -> 2
            else -> WORKER_COUNT
        }
        ProbeCrashLog.mark(this, "PROBE_ADAPTIVE_CONCURRENCY selected=${workers} lowRam=${manager.isLowRamDevice} lowMemory=${memory.lowMemory} availableBytes=${memory.availMem} totalBytes=${memory.totalMem}")
        return workers
    }

    private fun stopWorkerServices(cancel: Boolean = false): Boolean {
        val components = listOf(
            ProbeWorkerOneService::class.java,
            ProbeWorkerTwoService::class.java,
            ProbeWorkerThreeService::class.java
        )
        if (cancel) {
            components.forEach { component ->
                runCatching { startService(Intent(this, component).setAction(ACTION_WORKER_CANCEL)) }
                    .onFailure { ProbeCrashLog.recordException(this, "PROBE_WORKER_CANCEL_REQUEST_FAILED", it) }
            }
            return false
        }
        val stopped = ConcurrentHashMap.newKeySet<String>()
        val latch = CountDownLatch(components.size)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_WORKER_STOPPED) return
                val id = intent.getStringExtra(EXTRA_WORKER_ID).orEmpty()
                if (id.isNotBlank() && stopped.add(id)) latch.countDown()
            }
        }
        val filter = IntentFilter(ACTION_WORKER_STOPPED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
        try {
            components.forEach { component ->
                runCatching { startService(Intent(this, component).setAction(ACTION_WORKER_STOP)) }
                    .onFailure { ProbeCrashLog.recordException(this, "PROBE_WORKER_STOP_REQUEST_FAILED", it) }
            }
            val verified = latch.await(45L, TimeUnit.SECONDS)
            if (!verified) {
                ProbeCrashLog.mark(this, "PROBE_WORKER_STOP_UNCONFIRMED missing=" + listOf("worker_1", "worker_2", "worker_3").filterNot(stopped::contains))
            } else {
                ProbeCrashLog.mark(this, "PROBE_WORKERS_STOPPED allThree=true")
            }
            return verified
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            ProbeCrashLog.recordException(this, "PROBE_WORKER_STOP_WAIT_INTERRUPTED", error)
            return false
        } finally {
            runCatching { unregisterReceiver(receiver) }
        }
    }

    private fun workerFailurePayload(
        workerId: String,
        runId: String,
        config: ProbeGitHubQueueClient.Config,
        queueWaitMs: Long,
        network: JSONObject,
        reason: String
    ): JSONObject {
        val payload = JSONObject()
            .put("schema_version", if (config.configSha256 != null) 2 else 1)
            .put("job_id", config.jobId).put("link_hash", config.linkHash)
            .put("probe_id", ProbeSecureStore(this).probeId())
            .put("parallel_run_id", runId).put("worker_id", workerId)
            .put("status", "INCONCLUSIVE").put("health_status", "SKIPPED").put("speed_status", "INCONCLUSIVE")
            .put("health_bytes", 0L).put("speed_kbps", JSONObject.NULL).put("speed_bytes", 0L)
            .put("direct_speed_kbps", JSONObject.NULL).put("health_ttfb_ms", JSONObject.NULL)
            .put("speed_ttfb_ms", JSONObject.NULL).put("queue_wait_ms", queueWaitMs)
            .put("health_duration_ms", JSONObject.NULL).put("speed_duration_ms", JSONObject.NULL)
            .put("duration_ms", 0L).put("failure_reason", reason)
            .put("network", network).put("submitted_at", isoTime(System.currentTimeMillis()))
        config.configSha256?.let { payload.put("config_sha256", it) }
        return payload
    }

    private fun newBatchCheckpoint(job: ProbeGitHubQueueClient.Job): JSONObject {
        val configs = JSONArray()
        job.configs.forEach { config ->
            configs.put(JSONObject().put("job_id", config.jobId).put("link_hash", config.linkHash)
                .put("config_sha256", config.configSha256 ?: "")
                .put("protocol", config.protocol).put("config_link", config.configLink))
        }
        val checkpointSchema = if (job.configs.all { it.configSha256 != null }) 3 else 2
        return JSONObject().put("schema_version", checkpointSchema)
            .put("issue_number", job.issueNumber).put("batch_id", job.batchId)
            .put("lease_seconds", job.leaseSeconds).put("queued_at", job.queuedAtEpochMs)
            .put("configs", configs).put("next_index", 0).put("completed_job_ids", JSONArray())
            .put("worker_concurrency", 0).put("results", JSONArray())
    }

    private fun jobFromCheckpoint(checkpoint: JSONObject): ProbeGitHubQueueClient.Job {
        val checkpointSchema = checkpoint.optInt("schema_version", 1)
        val items = checkpoint.getJSONArray("configs")
        val configs = (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            val config = ProbeGitHubQueueClient.Config(
                item.getString("job_id"), item.getString("link_hash"),
                item.getString("protocol"), item.getString("config_link"),
                item.optString("config_sha256").takeIf { it.isNotBlank() && it != "null" }
            )
            require(checkpointSchema < 3 || config.configSha256 != null) {
                "CONFIG_INTEGRITY_MISMATCH: new Probe checkpoint lost its SHA-256 fingerprint"
            }
            require(ProbeConfigIntegrity.matches(
                config.configLink, config.linkHash, config.configSha256
            )) {
                "CONFIG_INTEGRITY_MISMATCH: saved Probe checkpoint config identity changed"
            }
            config
        }
        require(configs.isNotEmpty() && configs.size <= 20) { "Saved Probe batch has invalid config count" }
        return ProbeGitHubQueueClient.Job(checkpoint.getInt("issue_number"), checkpoint.getString("batch_id"),
            configs, checkpoint.optLong("lease_seconds", 3600L), checkpoint.optLong("queued_at", System.currentTimeMillis()))
    }

    private fun isoTime(epochMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(epochMs))
    }

    private fun runPendingTest() {
        if (pendingManualTests.isEmpty() || isServiceStopping || !workerShutdownVerified) return
        val controller = networkController ?: return
        if (!controller.isReady()) {
            // Preserve the request through temporary Wi-Fi/mobile loss. The
            // network callback will resume it after a validated direct route
            // is rebound; do not turn a handover into a false test failure.
            return
        }
        if (!testRunning.compareAndSet(false, true)) return
        try {
            testWorker.execute {
                try { runQueuedManualTests() }
                finally {
                    testRunning.set(false)
                    if (pendingManualTests.isNotEmpty() && !isServiceStopping) runPendingTest()
                }
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            testRunning.set(false)
            ProbeCrashLog.recordException(this, "MANUAL_TEST_SCHEDULING_FAILED", error)
        }
    }

    // Called only on the single testWorker thread: manual requests are run at
    // safe boundaries between automatic configs, never concurrently with Hiddify Core.
    private fun runQueuedManualTests() {
        val controller = networkController ?: return
        while (!isServiceStopping) {
            if (!controller.isReady()) break
            val request = pendingManualTests.poll() ?: break
            ProbeCrashLog.mark(this, "MANUAL_TEST_STARTED requestId=${request.requestId} type=${request.type} remaining=${pendingManualTests.size}")
            broadcastStatus(controller.isReady(), "Manual ${request.type} test started", request.requestId)
            updateNotification("Running manual Download-only test over direct Internet")
            if (!controller.isReady()) {
                pendingManualTests.offer(request)
                ProbeCrashLog.mark(this, "MANUAL_TEST_REQUEUED requestId=${request.requestId} reason=DIRECT_NETWORK_CHANGED_BEFORE_START")
                broadcastStatus(false, "Manual test paused: direct network changed; waiting to retry", request.requestId)
                break
            }
            val networkSnapshot = controller.networkMetadataJson()
            ProbeCrashLog.recordEnvironment(this, "MANUAL_TEST_START requestId=${request.requestId}")
            ProbeCrashLog.mark(this, "MANUAL_TEST_NETWORK_SNAPSHOT requestId=${request.requestId} network=$networkSnapshot combined=${request.combined}")
            val measuredResult = try {
                val activeRunner = runner
                if (activeRunner == null) {
                    ProbeTestRunner.Result(request.type, "INCONCLUSIVE", null, null, null, null,
                        null, null, 0, null, "Probe runner is unavailable")
                } else {
                    val speedStartedNs = System.nanoTime()
                    val speedResult = activeRunner.run("SPEED", request.shareLink)
                    val speedDurationMs = ((System.nanoTime() - speedStartedNs) / 1_000_000L).coerceAtLeast(0L)
                    speedResult.copy(
                        healthStatus = "SKIPPED",
                        speedStatus = speedResult.status,
                        healthDurationMs = null,
                        speedDurationMs = speedDurationMs,
                        reason = listOfNotNull(
                            "Health=SKIPPED (Download-only Probe policy)",
                            speedResult.reason ?: if (speedResult.status == "PASS") {
                                "Official Hiddify Core DownloadTest completed"
                            } else {
                                "Download test finished with ${speedResult.status}"
                            }
                        ).joinToString(" | ")
                    )
                }
            } catch (error: Exception) {
                Log.e(TAG, "MANUAL_TEST_FAILED requestId=${request.requestId}", error)
                ProbeCrashLog.mark(this, "MANUAL_TEST_FAILED requestId=${request.requestId} error=${error.javaClass.simpleName} message=${error.message.orEmpty().replace(request.shareLink, "[redacted]").take(400)}")
                ProbeTestRunner.Result(request.type, "INCONCLUSIVE", null, null, null, null,
                    null, null, 0, null, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            }
            val sameNetwork = controller.isSameNetwork(networkSnapshot)
            val result = if (sameNetwork) measuredResult else measuredResult.copy(
                status = "INCONCLUSIVE",
                speedStatus = "INCONCLUSIVE",
                reason = listOfNotNull(measuredResult.reason, "Default network changed during manual test; result discarded").joinToString("; ")
            )
            ProbeCrashLog.mark(this, "MANUAL_TEST_NETWORK_VALIDATION requestId=${request.requestId} sameNetwork=$sameNetwork startNetwork=$networkSnapshot")
            ProbeCrashLog.mark(this, "MANUAL_TEST_FINISHED requestId=${request.requestId} result=${result.toJson()}")
            broadcastResult(result, request.requestId)
            updateNotification("Manual ${result.type}: ${result.status}")
            Log.i(TAG, "PROBE_MANUAL_TEST_FINISHED requestId=${request.requestId} ${result.toJson()}")
        }
    }

    @Volatile private var isServiceStopping = false

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Removing the app from Recents is not a request to stop this foreground service.
        ProbeCrashLog.mark(
            this,
            "SERVICE_TASK_REMOVED testRunning=${testRunning.get()} queueEnabled=$queuePollingEnabled manualQueueDepth=${pendingManualTests.size}"
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        ProbeCrashLog.mark(this, "SERVICE_ON_DESTROY")
        isServiceStopping = true
        while (true) {
            val request = pendingManualTests.poll() ?: break
            val cancelled = ProbeTestRunner.Result(
                request.type, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null, "Probe was stopped before the queued manual test could start"
            )
            ProbeCrashLog.mark(this, "MANUAL_TEST_CANCELLED_ON_STOP requestId=${request.requestId}")
            broadcastResult(cancelled)
        }
        networkRetryTask?.cancel(true)
        networkRetryTask = null
        queuePollingEnabled = false
        queueTask?.cancel(true)
        queueTask = null
        schedulerWatchdogTask?.cancel(true)
        schedulerWatchdogTask = null
        schedulerWatchdogExecutor.shutdownNow()
        ProbeCrashLog.mark(this, "SERVICE_SHUTDOWN_BEGIN ownerToken=${ProbeProcessOwnership.currentToken()} testRunning=${testRunning.get()} manualQueueDepth=${pendingManualTests.size} runnerCanRun=${runner?.canRunTests()}")
        queueScheduler.shutdownNow()
        leaseRenewalScheduler.shutdownNow()
        testWorker.shutdownNow()
        val controller = networkController
        val capturedRunner = runner
        // Do not unbind the process while a native Hiddify Core call or download is
        // still unwinding. Release the network binding after the worker exits.
        Thread({
            try {
                // Wait for both queue HTTP calls and Hiddify Core/test work to finish
                // before releasing the process-wide network network binding.
                while (!queueScheduler.isTerminated) {
                    queueScheduler.awaitTermination(1, TimeUnit.SECONDS)
                }
                while (!leaseRenewalScheduler.isTerminated) {
                    leaseRenewalScheduler.awaitTermination(1, TimeUnit.SECONDS)
                }
                while (!schedulerWatchdogExecutor.isTerminated) {
                    schedulerWatchdogExecutor.awaitTermination(1, TimeUnit.SECONDS)
                }
                while (!testWorker.isTerminated) {
                    testWorker.awaitTermination(1, TimeUnit.SECONDS)
                }
                // The runner owns a separate executor because native Hiddify Core calls
                // may outlive the service's queue/test worker interruption.
                capturedRunner?.shutdownAndAwait()
                ProbeCrashLog.mark(this, "SERVICE_SHUTDOWN_RUNNER_FINISHED canRun=${capturedRunner?.canRunTests()}")
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                ProbeCrashLog.mark(this, "SERVICE_CELLULAR_UNBIND_BEGIN ownerToken=${ProbeProcessOwnership.currentToken()}")
                controller?.stop()
                ProbeCrashLog.mark(this, "SERVICE_CELLULAR_UNBIND_FINISHED ownerToken=${ProbeProcessOwnership.currentToken()}")
            }
        }, "GMVPN-Probe-Shutdown").apply {
            isDaemon = true
            start()
        }
        networkController = null
        runner = null
        broadcastStatus(false, "Probe service stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "GMVPN Probe",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Persistent status for network network testing"
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("GMVPN Probe active")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun broadcastStatus(ready: Boolean, message: String, requestId: String? = null) {
        uiSnapshot = UiSnapshot(ready, message, null, requestId)
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, ready)
                .putExtra(EXTRA_MESSAGE, message)
                .putExtra(EXTRA_REQUEST_ID, requestId)
        )
    }

    private fun broadcastResult(result: ProbeTestRunner.Result, requestId: String? = null) {
        val message = "${result.type}: ${result.status}"
        uiSnapshot = UiSnapshot(networkController?.isReady() == true, message, result.toJson(), requestId)
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, networkController?.isReady() == true)
                .putExtra(EXTRA_MESSAGE, message)
                .putExtra(EXTRA_RESULT, result.toJson())
                .putExtra(EXTRA_REQUEST_ID, requestId)
        )
    }

    data class UiSnapshot(
        val ready: Boolean,
        val message: String,
        val resultJson: String?,
        val requestId: String? = null
    )

    companion object {
        @Volatile private var uiSnapshot = UiSnapshot(false, "Probe service has not reported status", null)
        fun currentUiSnapshot(): UiSnapshot = uiSnapshot

        const val ACTION_START = "com.gmvpn.probe.START"
        const val ACTION_STOP = "com.gmvpn.probe.STOP"
        const val ACTION_TEST_HEALTH = "com.gmvpn.probe.TEST_HEALTH"
        const val ACTION_TEST_SPEED = "com.gmvpn.probe.TEST_SPEED"
        const val ACTION_QUEUE_START = "com.gmvpn.probe.QUEUE_START"
        const val ACTION_STATUS = "com.gmvpn.probe.STATUS"
        const val EXTRA_CONFIG = "config"
        const val EXTRA_READY = "ready"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_RESULT = "result"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_COMBINED_TEST = "combined_test"
        const val ACTION_WORKER_RESULT = "com.gmvpn.probe.WORKER_RESULT"
        const val ACTION_WORKER_CANCEL = "com.gmvpn.probe.WORKER_CANCEL"
        const val ACTION_WORKER_STOP = "com.gmvpn.probe.WORKER_STOP"
        const val ACTION_WORKER_STOPPED = "com.gmvpn.probe.WORKER_STOPPED"
        const val EXTRA_WORKER_ID = "worker_id"
        const val EXTRA_WORKER_RUN_ID = "worker_run_id"
        const val EXTRA_WORKER_BATCH_ID = "worker_batch_id"
        const val EXTRA_WORKER_JOB_ID = "worker_job_id"
        const val EXTRA_WORKER_LINK_HASH = "worker_link_hash"
        const val EXTRA_WORKER_CONFIG_SHA256 = "worker_config_sha256"
        const val EXTRA_WORKER_PROBE_ID = "worker_probe_id"
        const val EXTRA_WORKER_CONFIG = "worker_config"
        const val EXTRA_WORKER_NETWORK = "worker_network"
        const val EXTRA_WORKER_QUEUE_WAIT_MS = "worker_queue_wait_ms"
        const val EXTRA_WORKER_PAYLOAD = "worker_payload"
        private const val WORKER_COUNT = 3
        private const val WORKER_GROUP_TIMEOUT_SECONDS = 270L
        private const val CHANNEL_ID = "gmvpn_probe_service"
        private const val NOTIFICATION_ID = 2101
        private const val TAG = "GMVPNProbeService"
    }
}
