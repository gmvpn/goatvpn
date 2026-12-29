package com.gmvpn.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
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

class ProbeForegroundService : Service() {
    private var networkController: ProbeNetworkController? = null
    private var runner: ProbeTestRunner? = null
    private val testWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GMVPN-Probe-Test").apply { isDaemon = true }
    }
    private val testRunning = AtomicBoolean(false)
    private val coreInitializationScheduled = AtomicBoolean(false)
    private val queueScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GMVPN-Probe-Queue").apply { isDaemon = true }
        }
    private val leaseRenewalScheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GMVPN-Probe-Lease").apply { isDaemon = true }
        }
    @Volatile private var queuePollingEnabled = false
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
            broadcastStatus(true, "Direct Internet verified; initializing persistent Hiddify Core")
            updateNotification("Direct Internet verified — initializing Hiddify Core")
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
                ensureCoreInitialized()
            } else {
                scheduleNetworkRetry()
            }
        }
    }

    private fun ensureCoreInitialized() {
        if (isServiceStopping || !coreInitializationScheduled.compareAndSet(false, true)) return
        try {
            testWorker.execute {
                val initialized = runner?.initializeCore() == true
                if (!initialized) {
                    coreInitializationScheduled.set(false)
                    broadcastStatus(false, "Hiddify Core initialization failed; Probe queue remains paused")
                    updateNotification("Hiddify Core initialization failed")
                    scheduleNetworkRetry()
                    return@execute
                }
                ProbeCrashLog.mark(this, "SERVICE_HIDDIFY_CORE_READY setupPersistent=true")
                if (isServiceStopping) return@execute
                broadcastStatus(true, "Persistent Hiddify Core ready — Download-only Probe enabled")
                updateNotification("Hiddify Core ready — Download-only Probe")
                runPendingTest()
                if (queuePollingEnabled) startQueuePolling()
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            coreInitializationScheduled.set(false)
            ProbeCrashLog.recordException(this, "SERVICE_CORE_INITIALIZATION_SCHEDULING_FAILED", error)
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

    private fun startQueuePolling() {
        if (!queuePollingEnabled || queueTask != null) return
        if (!ProbeGitHubQueueClient(this) { networkController?.isReady() == true }.hasCredential()) {
            broadcastStatus(false, "GitHub Probe token is missing; configure an Issues-only token")
            updateNotification("GitHub Probe token required")
            return
        }
        // Idle queue polling stays at 30 seconds. When a job completes, the
        // worker explicitly schedules an immediate poll so the next queued
        // config does not wait for the next idle interval.
        queueTask = queueScheduler.scheduleWithFixedDelay(
            { pollGitHubQueueOnce() }, 0, 30, TimeUnit.SECONDS
        )
        // Backend scheduling watchdog is independent of queue depth and
        // runs even when there are no Probe batches waiting.
        if (schedulerWatchdogTask == null) {
            schedulerWatchdogTask = queueScheduler.scheduleWithFixedDelay(
                { checkBackendSchedulerOnce() }, 0, 60, TimeUnit.SECONDS
            )
        }
        broadcastStatus(true, "Connected to GitHub Probe queue; backend watchdog 60s, queue poll 30s")
        updateNotification("Connected to GitHub Probe queue")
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
                queuePollingEnabled = false
                queueTask?.cancel(false)
                queueTask = null
                broadcastStatus(false, "Probe queue paused: Hiddify Core shutdown is not verified; restart the Probe process before resuming")
                updateNotification("Probe queue paused — Hiddify Core state is uncertain")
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
            broadcastStatus(true, "Batch ${initialCheckpoint.optInt("next_index") + 1}/${job.configs.size}: sequential Probe testing")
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

                    val results = initialCheckpoint.optJSONArray("results") ?: JSONArray()
                    var nextIndex = initialCheckpoint.optInt("next_index", 0).coerceIn(0, job.configs.size)
                    while (nextIndex < job.configs.size) {
                        if (isServiceStopping || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Probe service stopping; batch checkpoint retained")
                        }
                        if (runner?.canRunTests() != true) {
                            throw IllegalStateException("Hiddify Core worker is poisoned or unavailable; batch checkpoint retained")
                        }
                        if (!controller.isReady()) {
                            throw IllegalStateException("Direct network binding was lost; batch checkpoint retained")
                        }
                        if (leaseRenewalFailed.get()) {
                            throw IllegalStateException("Probe GitHub claim lease could not be renewed; batch checkpoint retained")
                        }
                        runQueuedManualTests()
                        if (runner?.canRunTests() != true) throw IllegalStateException("Hiddify Core shutdown is not verified after a queued manual test")
                        val config = job.configs[nextIndex]
                        val started = System.nanoTime()
                        ProbeCrashLog.mark(this, "PROBE_CONFIG_STARTED batch=${job.batchId} index=${nextIndex + 1}/${job.configs.size} jobId=${config.jobId}")
                        val queueWaitMs = (System.currentTimeMillis() - job.queuedAtEpochMs).coerceAtLeast(0L)
                        val deadlineNs = started + TimeUnit.SECONDS.toNanos(210)
                        val networkSnapshot = controller.networkMetadataJson()
                        ProbeCrashLog.mark(this, "PROBE_CONFIG_NETWORK_SNAPSHOT batch=${job.batchId} jobId=${config.jobId} network=$networkSnapshot")
                        var health: ProbeTestRunner.Result? = null
                        var speed: ProbeTestRunner.Result? = null
                        var healthDurationMs: Long? = null
                        var speedDurationMs: Long? = null
                        var failure: String? = null
                        try {
                            if (!controller.isReady()) throw IllegalStateException("Direct network is not ready")
                            val remaining = TimeUnit.NANOSECONDS.toMillis(
                                (deadlineNs - System.nanoTime()).coerceAtLeast(1L)
                            )
                            val speedStartedNs = System.nanoTime()
                            speed = runner?.run("SPEED", config.configLink, remaining)
                                ?: throw IllegalStateException("Probe runner is unavailable")
                            speedDurationMs = ((System.nanoTime() - speedStartedNs) / 1_000_000L).coerceAtLeast(0L)
                            // Automatic Probe eligibility and publication use Download only.
                            // Health is deliberately not executed and cannot gate this result.
                            health = null
                            if (!controller.isSameNetwork(networkSnapshot)) {
                                val networkFailure = "Direct network changed during Download test; measurement discarded"
                                speed = speed?.copy(
                                    status = "INCONCLUSIVE",
                                    reason = listOfNotNull(speed?.reason, networkFailure).joinToString("; ")
                                )
                                failure = networkFailure
                            }
                        } catch (error: Exception) {
                            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                        }
                        if (isServiceStopping || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("Probe stopped during combined config test; current config retained for retry")
                        }
                        val healthStatus = "SKIPPED"
                        val speedStatus = ProbeVerdict.speed(healthStatus, speed?.status)
                        val overall = speedStatus
                        val duration = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                        val failureReason = listOfNotNull(failure, health?.reason, speed?.reason)
                            .filter { it.isNotBlank() }.distinct().joinToString(" | ")
                        ProbeCrashLog.mark(this, "PROBE_CONFIG_STAGES batch=${job.batchId} jobId=${config.jobId} mode=DOWNLOAD_ONLY health=SKIPPED speed=$speedStatus speedMs=${speedDurationMs ?: -1L} speedProxyBytes=${speed?.bytesRead ?: 0L} speedKbps=${speed?.speedKbps} directSpeedKbps=${speed?.directSpeedKbps} reason=${failureReason.take(500)}")
                        val result = JSONObject()
                            .put("schema_version", if (config.configSha256 != null) 2 else 1)
                            .put("job_id", config.jobId)
                            .put("link_hash", config.linkHash)
                        if (config.configSha256 != null) {
                            result.put("config_sha256", config.configSha256)
                        }
                        result
                            .put("probe_id", store.probeId())
                            .put("status", overall)
                            .put("health_status", healthStatus)
                            .put("speed_status", speedStatus)
                            .put("health_bytes", 0L)
                            .put("speed_kbps", speed?.speedKbps ?: JSONObject.NULL)
                            .put("speed_bytes", speed?.bytesRead ?: 0L)
                            .put("direct_speed_kbps", speed?.directSpeedKbps ?: JSONObject.NULL)
                            .put("health_ttfb_ms", health?.ttfbMs ?: JSONObject.NULL)
                            .put("speed_ttfb_ms", speed?.ttfbMs ?: JSONObject.NULL)
                            .put("queue_wait_ms", queueWaitMs)
                            .put("health_duration_ms", JSONObject.NULL)
                            .put("speed_duration_ms", speedDurationMs ?: JSONObject.NULL)
                            .put("duration_ms", duration)
                            .put("failure_reason", if (failureReason.isBlank()) JSONObject.NULL else failureReason)
                            .put("network", networkSnapshot)
                            .put("submitted_at", isoTime(System.currentTimeMillis()))
                        results.put(result)
                        nextIndex += 1
                        val updated = JSONObject(initialCheckpoint.toString())
                            .put("next_index", nextIndex).put("results", results)
                        store.saveActiveBatch(updated.toString())
                        broadcastStatus(controller.isReady(),
                            "Batch ${job.batchId}: completed $nextIndex/${job.configs.size} configs; last=$overall")
                        Log.i(TAG, "PROBE_BATCH_CONFIG_FINISHED batch=${job.batchId} index=$nextIndex/${job.configs.size} result=$result")
                        ProbeCrashLog.mark(this, "PROBE_BATCH_CONFIG_FINISHED batch=${job.batchId} index=$nextIndex/${job.configs.size} result=$overall health=SKIPPED speed=$speedStatus speedKbps=${speed?.speedKbps} proxyBytes=${speed?.bytesRead} directSpeedKbps=${speed?.directSpeedKbps} durationMs=$duration")
                        runQueuedManualTests()
                    }
                    runQueuedManualTests()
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
                    testRunning.set(false)
                    ProbeCrashLog.mark(this, "PROBE_BATCH_WORKER_RELEASED batch=${job.batchId} manualQueueDepth=${pendingManualTests.size}")
                }
                if (pendingManualTests.isNotEmpty() && !isServiceStopping) {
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
            .put("configs", configs).put("next_index", 0).put("results", JSONArray())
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
        if (pendingManualTests.isEmpty() || isServiceStopping) return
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
        private const val CHANNEL_ID = "gmvpn_probe_service"
        private const val NOTIFICATION_ID = 2101
        private const val TAG = "GMVPNProbeService"
    }
}
