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
    @Volatile private var queuePollingEnabled = false
    @Volatile private var queueTask: ScheduledFuture<*>? = null
    @Volatile private var cellularRetryTask: ScheduledFuture<*>? = null
    @Volatile private var cellularRetryAttempt = 0

    @Volatile
    private var pendingTest: PendingTest? = null

    private data class PendingTest(val type: String, val shareLink: String)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification("Waiting for verified IranCell mobile network")
        )
        networkController = CellularNetworkController(this)
        runner = ProbeTestRunner(this) { networkController?.isReady() == true }
        queuePollingEnabled = ProbeSecureStore(this).isQueueEnabled()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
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
        if (!ProbeGitHubQueueClient(this).hasCredential()) {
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
        broadcastStatus(true, "Connected to GitHub Probe queue; immediate after each result, 30s when idle")
        updateNotification("Connected to GitHub Probe queue")
    }

    private fun pollGitHubQueueOnce() {
        val controller = networkController ?: return
        if (!queuePollingEnabled) return
        if (!controller.isReady()) {
            // Re-request the mobile network after a disconnect. The controller
            // remains fail-closed and never binds the default/Wi-Fi/VPN route.
            ensureCellularNetwork()
            return
        }

        val client = ProbeGitHubQueueClient(this)
        try {
            runCatching { client.fetchQueueStatus() }
                .onSuccess(::broadcastQueueStatus)
                .onFailure { error ->
                    Log.w(TAG, "PROBE_QUEUE_STATUS_REFRESH_FAILED", error)
                }
            // Queue counts continue refreshing every 30 seconds even while a
            // previously claimed job is being tested on the single Probe worker.
            if (testRunning.get() || pendingTest != null) return

            // Always retry a previously saved result before pausing a poisoned
            // runner; do not claim another config when Xray state is uncertain.
            if (!client.retryPendingReport()) return
            if (runner?.canRunTests() != true) {
                queuePollingEnabled = false
                queueTask?.cancel(false)
                queueTask = null
                broadcastStatus(false, "Probe queue paused: Xray shutdown is not verified; restart the Probe process before resuming")
                updateNotification("Probe queue paused — Xray state is uncertain")
                return
            }
            val job = client.pollAndClaim() ?: return
            if (!testRunning.compareAndSet(false, true)) return
            getSharedPreferences("probe_runtime_status", MODE_PRIVATE).edit()
                .putString("active_job_id", job.jobId)
                .putString("active_job_message", "Running GitHub job ${job.jobId}: Health then Speed")
                .apply()
            updateNotification("Claimed Probe job ${job.jobId}; running Health then Speed")
            broadcastStatus(true, "Claimed GitHub job ${job.jobId}; running Health then Speed")
            testWorker.execute {
                val started = System.nanoTime()
                val queueWaitMs = (System.currentTimeMillis() - job.queuedAtEpochMs).coerceAtLeast(0L)
                val configDeadlineNs = started + TimeUnit.SECONDS.toNanos(120)
                var health: ProbeTestRunner.Result? = null
                var speed: ProbeTestRunner.Result? = null
                var healthDurationMs: Long? = null
                var speedDurationMs: Long? = null
                var failure: String? = null
                var healthProcessBound = false
                try {
                    if (!controller.isReady()) {
                        throw IllegalStateException("IranCell network is not ready")
                    }
                    val healthStartedNs = System.nanoTime()
                    health = runner?.run(
                        "HEALTH", job.configLink, TimeUnit.NANOSECONDS.toMillis(
                            (configDeadlineNs - System.nanoTime()).coerceAtLeast(1L)
                        )
                    ) ?: throw IllegalStateException("Probe runner is unavailable")
                    healthDurationMs = TimeUnit.NANOSECONDS.toMillis(
                        (System.nanoTime() - healthStartedNs).coerceAtLeast(0L)
                    )
                    healthProcessBound = controller.isReady()
                    if (health.status == "PASS" && healthProcessBound) {
                        val remainingMillis = TimeUnit.NANOSECONDS.toMillis(
                            configDeadlineNs - System.nanoTime()
                        )
                        speed = if (remainingMillis > 0L) {
                            val speedStartedNs = System.nanoTime()
                            runner?.run("SPEED", job.configLink, remainingMillis).also {
                                speedDurationMs = TimeUnit.NANOSECONDS.toMillis(
                                    (System.nanoTime() - speedStartedNs).coerceAtLeast(0L)
                                )
                            }
                        } else {
                            ProbeTestRunner.Result(
                                "SPEED", "INCONCLUSIVE", null, null, null, null,
                                null, null, 0, null,
                                "INCONCLUSIVE: total per-config hard timeout after 120 seconds; Speed stage not started"
                            )
                        }
                    } else if (health.status == "PASS") {
                        failure = "IranCell network was lost before Speed stage"
                    } else {
                        failure = health.reason ?: "Health stage did not pass; Speed stage skipped"
                    }
                } catch (error: Exception) {
                    failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
                }

                // Health is the acceptance gate. Once Health has passed,
                // a Speed failure/timeout only affects the metric and never
                // erases the already-confirmed Health PASS.
                val overall = ProbeVerdict.overall(health?.status)
                val speedStatus = ProbeVerdict.speed(health?.status, speed?.status)
                val duration = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                val failureReason = listOfNotNull(
                    failure, health?.reason, speed?.reason
                ).distinct().joinToString(" | ")
                val resultPayload = JSONObject()
                    .put("schema_version", 1)
                    .put("job_id", job.jobId)
                    .put("link_hash", job.linkHash)
                    .put("probe_id", ProbeSecureStore(this).probeId())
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
                    .put("network", JSONObject()
                        .put("transport", "CELLULAR")
                        .put("plmn", "43235")
                        // This records the verified binding immediately after
                        // Health, not a later state after the optional Speed run.
                        .put("process_bound", healthProcessBound))
                    .put("submitted_at", isoTime(System.currentTimeMillis()))

                try {
                    client.persistAndSubmit(job.issueNumber, resultPayload)
                } catch (error: Exception) {
                    Log.e(TAG, "PROBE_RESULT_PENDING job=${job.jobId}", error)
                    broadcastStatus(
                        controller.isReady(),
                        "Job result saved locally; GitHub upload will retry: ${error.message}"
                    )
                } finally {
                    testRunning.set(false)
                }

                val display = ProbeTestRunner.Result(
                    "JOB", overall, null, null, speed?.speedKbps, null,
                    null, null, (health?.bytesRead ?: 0L) + (speed?.bytesRead ?: 0L),
                    health?.ttfbMs, listOfNotNull(failure, health?.reason, speed?.reason)
                        .distinct().joinToString(" | ").let { if (it.isBlank()) null else it }
                )
                getSharedPreferences("probe_runtime_status", MODE_PRIVATE).edit()
                    .remove("active_job_id")
                    .remove("active_job_message")
                    .putString("last_job_id", job.jobId)
                    .putString("last_job_result", display.toJson())
                    .putLong("last_job_completed_at", System.currentTimeMillis())
                    .apply()
                broadcastResult(display)
                if (runner?.canRunTests() == false) {
                    // Keep one final queue poll so any encrypted pending report
                    // is retried before the poisoned runner stops claiming jobs.
                    broadcastStatus(false, "Xray state is uncertain; saved report retry will run before the queue pauses")
                    updateNotification("Probe result saved — queue will pause after report retry")
                } else {
                    updateNotification("GitHub job ${job.jobId}: $overall")
                }
                Log.i(
                    TAG,
                    "PROBE_STAGE_TIMING job=${job.jobId} queue_wait_ms=${queueWaitMs} " +
                        "health_ms=${healthDurationMs} speed_ms=${speedDurationMs} total_ms=${duration}"
                )
                Log.i(TAG, "PROBE_JOB_FINISHED ${resultPayload}")
                if (runner?.canRunTests() == true && queuePollingEnabled && !isServiceStopping) {
                    try {
                        queueScheduler.execute { pollGitHubQueueOnce() }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                        // Service is shutting down; the normal scheduler is cancelled.
                    }
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "PROBE_QUEUE_POLL_FAILED", error)
            broadcastStatus(
                controller.isReady(),
                "GitHub queue unavailable; retrying: ${error.javaClass.simpleName}"
            )
        }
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
        isServiceStopping = true
        cellularRetryTask?.cancel(true)
        cellularRetryTask = null
        queuePollingEnabled = false
        queueTask?.cancel(true)
        queueTask = null
        queueScheduler.shutdownNow()
        testWorker.shutdownNow()
        val controller = networkController
        // Do not unbind the process while a native Xray call or download is
        // still unwinding. Release the cellular binding after the worker exits.
        Thread({
            try {
                // Wait for both queue HTTP calls and Xray/test work to finish
                // before releasing the process-wide cellular network binding.
                while (!queueScheduler.isTerminated) {
                    queueScheduler.awaitTermination(1, TimeUnit.SECONDS)
                }
                while (!testWorker.isTerminated) {
                    testWorker.awaitTermination(1, TimeUnit.SECONDS)
                }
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
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, ready)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun broadcastQueueStatus(status: ProbeGitHubQueueClient.QueueStatus) {
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_QUEUE_QUEUED, status.queued)
                .putExtra(EXTRA_QUEUE_CLAIMED, status.claimed)
                .putExtra(EXTRA_QUEUE_UPDATED_AT, status.updatedAtEpochMs)
        )
    }

    private fun broadcastResult(result: ProbeTestRunner.Result) {
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_READY, networkController?.isReady() == true)
                .putExtra(EXTRA_MESSAGE, "${result.type}: ${result.status}")
                .putExtra(EXTRA_RESULT, result.toJson())
        )
    }

    companion object {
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
        const val EXTRA_QUEUE_QUEUED = "queue_queued"
        const val EXTRA_QUEUE_CLAIMED = "queue_claimed"
        const val EXTRA_QUEUE_UPDATED_AT = "queue_updated_at"
        private const val CHANNEL_ID = "gmvpn_probe_service"
        private const val NOTIFICATION_ID = 2101
        private const val TAG = "GMVPNProbeService"
    }
}
