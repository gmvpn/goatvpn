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
import libXray.LibXray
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
import java.util.concurrent.atomic.AtomicBoolean

class ProbeForegroundService : Service() {
    private var networkController: CellularNetworkController? = null
    private var runner: ProbeTestRunner? = null
    private val testWorker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GMVPN-Probe-Test").apply { isDaemon = true }
    }
    private val testRunning = AtomicBoolean(false)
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
    @Volatile private var cellularRetryTask: ScheduledFuture<*>? = null
    @Volatile private var cellularRetryAttempt = 0

    @Volatile
    private var pendingTest: PendingTest? = null

    private data class PendingTest(val type: String, val shareLink: String)

    override fun onCreate() {
        super.onCreate()
        ProbeCrashLog.mark(this, "SERVICE_ON_CREATE")
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Waiting for verified IranCell mobile network")
        )
        networkController = CellularNetworkController(this)
        runner = ProbeTestRunner(
            this,
            { networkController?.isReady() == true },
            { networkController?.isBoundAndVerified() == true }
        )
        queuePollingEnabled = ProbeSecureStore(this).isQueueEnabled()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        ProbeCrashLog.mark(this, "SERVICE_ON_START_COMMAND action=${action ?: "null"} startId=$startId")
        when (action) {
            ACTION_STOP -> {
                ProbeCrashLog.mark(this, "SERVICE_STOP_ACTION_RECEIVED")
                isServiceStopping = true
                cellularRetryTask?.cancel(false)
                cellularRetryTask = null
                queuePollingEnabled = false
                ProbeSecureStore(this).setQueueEnabled(false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_QUEUE_START -> {
                queuePollingEnabled = true
                ProbeSecureStore(this).setQueueEnabled(true)
                ensureCellularNetwork()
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
                if (pendingTest != null || testRunning.get()) {
                    broadcastResult(
                        ProbeTestRunner.Result(
                            type, "INCONCLUSIVE", null, null, null, null,
                            null, null, 0, null, "Another Probe test is already running"
                        )
                    )
                    return START_STICKY
                }
                pendingTest = PendingTest(type, shareLink)
                ensureCellularNetwork()
            }
            else -> ensureCellularNetwork()
        }
        return START_STICKY
    }

    private fun ensureCellularNetwork() {
        val controller = networkController ?: return
        if (controller.isReady()) {
            broadcastStatus(true, "IranCell verified; Probe process remains bound to cellular")
            updateNotification("IranCell verified — ready for Health and Speed tests")
            runPendingTest()
            if (queuePollingEnabled) startQueuePolling()
            return
        }

        controller.requestCellular { ready, message ->
            broadcastStatus(ready, message)
            updateNotification(message)
            if (ready) {
                cellularRetryAttempt = 0
                cellularRetryTask?.cancel(false)
                cellularRetryTask = null
                runCatching {
                    LibXray.touch()
                    Log.i(TAG, "LIBXRAY_26_10_31_LOADED")
                }.onFailure { error ->
                    Log.e(TAG, "LIBXRAY_LOAD_FAILED", error)
                    broadcastStatus(false, "libXray load failed: ${error.javaClass.simpleName}")
                    updateNotification("Xray core unavailable")
                    pendingTest = null
                    return@requestCellular
                }
                runPendingTest()
                if (queuePollingEnabled) startQueuePolling()
            } else {
                scheduleCellularRetry()
            }
            // Keep a user-requested test pending across transient cellular loss.
            // It starts only after the same strict IranCell verification succeeds.
        }
    }

    /**
     * Reacquire only the explicit cellular NetworkRequest after a loss or
     * unavailable callback. Never clear the process binding to the default
     * network and never use Wi-Fi/VPN as a fallback.
     */
    @Synchronized
    private fun scheduleCellularRetry() {
        if (cellularRetryTask != null || isServiceStopping) return
        val delaySeconds = minOf(5L shl cellularRetryAttempt.coerceAtMost(3), 60L)
        cellularRetryAttempt = (cellularRetryAttempt + 1).coerceAtMost(4)
        cellularRetryTask = try {
            queueScheduler.schedule({
                cellularRetryTask = null
                if (isServiceStopping || networkController == null) return@schedule
                if (!networkController!!.isReady()) {
                    ensureCellularNetwork()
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
        if (!queuePollingEnabled || testRunning.get() || pendingTest != null) return
        if (!controller.isReady()) { ensureCellularNetwork(); return }
        val client = ProbeGitHubQueueClient(this) { networkController?.isReady() == true }
        val store = ProbeSecureStore(this)
        try {
            if (!client.retryPendingReport()) return
            if (runner?.canRunTests() != true) {
                queuePollingEnabled = false
                queueTask?.cancel(false)
                queueTask = null
                broadcastStatus(false, "Probe queue paused: Xray shutdown is not verified; restart the Probe process before resuming")
                updateNotification("Probe queue paused — Xray state is uncertain")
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
                checkpoint = newBatchCheckpoint(claimed)
                store.saveActiveBatch(checkpoint.toString())
                claimed
            }
            if (!testRunning.compareAndSet(false, true)) return
            val initialCheckpoint = checkpoint!!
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
                        if (runner?.canRunTests() != true) {
                            throw IllegalStateException("Xray worker is poisoned or unavailable; batch checkpoint retained")
                        }
                        if (!controller.isReady()) {
                            throw IllegalStateException("IranCell binding was lost; batch checkpoint retained")
                        }
                        if (leaseRenewalFailed.get()) {
                            throw IllegalStateException("Probe GitHub claim lease could not be renewed; batch checkpoint retained")
                        }
                        val config = job.configs[nextIndex]
                        val started = System.nanoTime()
                        val queueWaitMs = (System.currentTimeMillis() - job.queuedAtEpochMs).coerceAtLeast(0L)
                        val deadlineNs = started + TimeUnit.SECONDS.toNanos(120)
                        var health: ProbeTestRunner.Result? = null
                        var speed: ProbeTestRunner.Result? = null
                        var healthDurationMs: Long? = null
                        var speedDurationMs: Long? = null
                        var failure: String? = null
                        var healthProcessBound = false
                        try {
                            if (!controller.isReady()) throw IllegalStateException("IranCell network is not ready")
                            val remaining = TimeUnit.NANOSECONDS.toMillis(
                                (deadlineNs - System.nanoTime()).coerceAtLeast(1L)
                            )
                            val combined = runner?.runHealthAndSpeed(config.configLink, remaining)
                                ?: throw IllegalStateException("Probe runner is unavailable")
                            health = combined.health
                            speed = combined.speed
                            healthDurationMs = combined.healthDurationMs
                            speedDurationMs = combined.speedDurationMs
                            healthProcessBound = controller.isReady()
                            if (health.status == "PASS" && !healthProcessBound) {
                                failure = "IranCell network was lost during the combined Health/Speed test"
                            } else if (health.status != "PASS") {
                                failure = health.reason ?: "Health stage did not pass; Speed stage skipped"
                            } else if (speed == null) {
                                failure = "Health passed but Speed did not produce a result"
                            }
                        } catch (error: Exception) {
                            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                        }
                        val overall = ProbeVerdict.overall(health?.status)
                        val speedStatus = ProbeVerdict.speed(health?.status, speed?.status)
                        val duration = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                        val failureReason = listOfNotNull(failure, health?.reason, speed?.reason).distinct().joinToString(" | ")
                        val result = JSONObject()
                            .put("schema_version", 1)
                            .put("job_id", config.jobId)
                            .put("link_hash", config.linkHash)
                            .put("probe_id", store.probeId())
                            .put("status", overall)
                            .put("health_status", health?.status ?: "INCONCLUSIVE")
                            .put("speed_status", speedStatus)
                            .put("speed_kbps", speed?.speedKbps ?: JSONObject.NULL)
                            .put("direct_speed_kbps", speed?.directSpeedKbps ?: health?.directSpeedKbps ?: JSONObject.NULL)
                            .put("health_ttfb_ms", health?.ttfbMs ?: JSONObject.NULL)
                            .put("speed_ttfb_ms", speed?.ttfbMs ?: JSONObject.NULL)
                            .put("queue_wait_ms", queueWaitMs)
                            .put("health_duration_ms", healthDurationMs ?: JSONObject.NULL)
                            .put("speed_duration_ms", speedDurationMs ?: JSONObject.NULL)
                            .put("duration_ms", duration)
                            .put("failure_reason", if (failureReason.isBlank()) JSONObject.NULL else failureReason)
                            .put("network", JSONObject().put("transport", "CELLULAR").put("plmn", "43235")
                                .put("process_bound", healthProcessBound))
                            .put("submitted_at", isoTime(System.currentTimeMillis()))
                        results.put(result)
                        nextIndex += 1
                        val updated = JSONObject(initialCheckpoint.toString())
                            .put("next_index", nextIndex).put("results", results)
                        store.saveActiveBatch(updated.toString())
                        broadcastStatus(controller.isReady(),
                            "Batch ${job.batchId}: completed $nextIndex/${job.configs.size} configs; last=$overall")
                        Log.i(TAG, "PROBE_BATCH_CONFIG_FINISHED batch=${job.batchId} index=$nextIndex/${job.configs.size} result=$result")
                    }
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
                } catch (error: Exception) {
                    Log.e(TAG, "PROBE_BATCH_WORKER_FAILED batch=${job.batchId}", error)
                    broadcastStatus(controller.isReady(), "Batch paused; completed configs are saved and will resume: ${error.message}")
                    updateNotification("Probe batch paused — saved progress retained")
                } finally {
                    leaseRenewalTask?.cancel(true)
                    leaseRenewalTask = null
                    testRunning.set(false)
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
                .put("protocol", config.protocol).put("config_link", config.configLink))
        }
        return JSONObject().put("issue_number", job.issueNumber).put("batch_id", job.batchId)
            .put("lease_seconds", job.leaseSeconds).put("queued_at", job.queuedAtEpochMs)
            .put("configs", configs).put("next_index", 0).put("results", JSONArray())
    }

    private fun jobFromCheckpoint(checkpoint: JSONObject): ProbeGitHubQueueClient.Job {
        val items = checkpoint.getJSONArray("configs")
        val configs = (0 until items.length()).map { index ->
            val item = items.getJSONObject(index)
            ProbeGitHubQueueClient.Config(item.getString("job_id"), item.getString("link_hash"),
                item.getString("protocol"), item.getString("config_link"))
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
        val request = pendingTest ?: return
        val controller = networkController ?: return
        if (!controller.isReady()) {
            pendingTest = null
            broadcastResult(
                ProbeTestRunner.Result(
                    request.type, "INCONCLUSIVE", false, null, null, null,
                    null, null, 0, null,
                    "IranCell network is not ready; no test was sent through another network"
                )
            )
            return
        }
        if (!testRunning.compareAndSet(false, true)) return
        pendingTest = null
        updateNotification("Running Xray ${request.type} test over IranCell")
        testWorker.execute {
            val result = try {
                if (!controller.isReady()) {
                    ProbeTestRunner.Result(
                        request.type, "INCONCLUSIVE", false, null, null, null,
                        null, null, 0, null, "IranCell binding was lost before test start"
                    )
                } else {
                    runner?.run(request.type, request.shareLink)
                        ?: ProbeTestRunner.Result(
                            request.type, "INCONCLUSIVE", null, null, null, null,
                            null, null, 0, null, "Probe runner is unavailable"
                        )
                }
            } catch (error: Exception) {
                Log.e(TAG, "PROBE_WORKER_FAILED", error)
                ProbeTestRunner.Result(
                    request.type, "INCONCLUSIVE", null, null, null, null,
                    null, null, 0, null,
                    "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                )
            } finally {
                testRunning.set(false)
            }
            broadcastResult(result)
            updateNotification("${result.type}: ${result.status}")
            Log.i(TAG, "PROBE_TEST_FINISHED ${result.toJson()}")
        }
    }

    @Volatile private var isServiceStopping = false

    override fun onDestroy() {
        ProbeCrashLog.mark(this, "SERVICE_ON_DESTROY")
        isServiceStopping = true
        cellularRetryTask?.cancel(true)
        cellularRetryTask = null
        queuePollingEnabled = false
        queueTask?.cancel(true)
        queueTask = null
        schedulerWatchdogTask?.cancel(true)
        schedulerWatchdogTask = null
        queueScheduler.shutdownNow()
        leaseRenewalScheduler.shutdownNow()
        testWorker.shutdownNow()
        val controller = networkController
        val capturedRunner = runner
        // Do not unbind the process while a native Xray call or download is
        // still unwinding. Release the cellular binding after the worker exits.
        Thread({
            try {
                // Wait for both queue HTTP calls and Xray/test work to finish
                // before releasing the process-wide cellular network binding.
                while (!queueScheduler.isTerminated) {
                    queueScheduler.awaitTermination(1, TimeUnit.SECONDS)
                }
                while (!leaseRenewalScheduler.isTerminated) {
                    leaseRenewalScheduler.awaitTermination(1, TimeUnit.SECONDS)
                }
                while (!testWorker.isTerminated) {
                    testWorker.awaitTermination(1, TimeUnit.SECONDS)
                }
                // The runner owns a separate executor because native Xray calls
                // may outlive the service's queue/test worker interruption.
                capturedRunner?.shutdownAndAwait()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                controller?.stop()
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
                description = "Persistent status for cellular network testing"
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

    private fun broadcastStatus(ready: Boolean, message: String) {
        uiSnapshot = UiSnapshot(ready, message, null)
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, ready)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun broadcastResult(result: ProbeTestRunner.Result) {
        uiSnapshot = UiSnapshot(networkController?.isReady() == true, "${result.type}: ${result.status}", result.toJson())
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, networkController?.isReady() == true)
                .putExtra(EXTRA_MESSAGE, "${result.type}: ${result.status}")
                .putExtra(EXTRA_RESULT, result.toJson())
        )
    }

    data class UiSnapshot(val ready: Boolean, val message: String, val resultJson: String?)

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
        private const val CHANNEL_ID = "gmvpn_probe_service"
        private const val NOTIFICATION_ID = 2101
        private const val TAG = "GMVPNProbeService"
    }
}
