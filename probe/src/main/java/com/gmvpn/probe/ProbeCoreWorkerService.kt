package com.gmvpn.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Dedicated Android process: one Hiddify Core runtime and one network binding. */
abstract class ProbeCoreWorkerService : Service() {
    protected abstract val workerId: String
    protected abstract val notificationId: Int
    private val executor = Executors.newSingleThreadExecutor()
    private val started = AtomicBoolean(false)
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleStop = Runnable { if (!started.get()) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() } }
    @Volatile private var runner: ProbeTestRunner? = null
    @Volatile private var controller: ProbeNetworkController? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ProbeForegroundService.ACTION_WORKER_CANCEL) {
            idleHandler.removeCallbacks(idleStop)
            executor.shutdownNow()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ProbeForegroundService.ACTION_WORKER_STOP) {
            idleHandler.removeCallbacks(idleStop)
            started.set(true)
            try {
                executor.execute {
                    try {
                        runner?.shutdownAndAwait()
                        controller?.stop()
                        runner = null
                        controller = null
                    } finally {
                        sendBroadcast(Intent(ProbeForegroundService.ACTION_WORKER_STOPPED)
                            .setPackage(packageName)
                            .putExtra(ProbeForegroundService.EXTRA_WORKER_ID, workerId))
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(startId)
                    }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                runner?.let { runCatching { it.shutdownAndAwait() } }
                controller?.stop()
                runner = null
                controller = null
                sendBroadcast(Intent(ProbeForegroundService.ACTION_WORKER_STOPPED)
                    .setPackage(packageName)
                    .putExtra(ProbeForegroundService.EXTRA_WORKER_ID, workerId))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        idleHandler.removeCallbacks(idleStop)
        foreground()
        if (!started.compareAndSet(false, true)) return START_NOT_STICKY
        val runId = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_RUN_ID).orEmpty()
        val config = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_CONFIG).orEmpty()
        val jobId = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_JOB_ID).orEmpty()
        val linkHash = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_LINK_HASH).orEmpty()
        val configSha = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_CONFIG_SHA256)
        val probeId = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_PROBE_ID).orEmpty()
        val batchId = intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_BATCH_ID).orEmpty()
        val queueWait = intent?.getLongExtra(ProbeForegroundService.EXTRA_WORKER_QUEUE_WAIT_MS, 0L) ?: 0L
        val expected = runCatching { JSONObject(intent?.getStringExtra(ProbeForegroundService.EXTRA_WORKER_NETWORK).orEmpty()) }.getOrElse { JSONObject() }
        if (runId.isBlank() || config.isBlank() || jobId.isBlank() || linkHash.isBlank() || probeId.isBlank()) {
            report(runId, JSONObject().put("status", "INCONCLUSIVE").put("reason", "Missing worker request identity"))
            stopSelf(startId)
            return START_NOT_STICKY
        }
        executor.execute { execute(startId, runId, batchId, jobId, linkHash, configSha, probeId, config, expected, queueWait) }
        return START_NOT_STICKY
    }

    private fun foreground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel("probe_core_workers", "Probe Core workers", NotificationManager.IMPORTANCE_MIN))
        val pending = PendingIntent.getActivity(this, notificationId, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "probe_core_workers") else Notification.Builder(this)
        val notification = builder.setContentTitle("GMVPN Probe").setContentText("Testing with Core worker " + workerId)
            .setSmallIcon(android.R.drawable.stat_sys_upload).setContentIntent(pending).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(notificationId, notification)
    }

    private fun execute(
        startId: Int, runId: String, batchId: String, jobId: String, linkHash: String,
        configSha: String?, probeId: String, link: String, expected: JSONObject, queueWait: Long
    ) {
        var localController: ProbeNetworkController? = null
        var localRunner: ProbeTestRunner? = null
        val ready = CountDownLatch(1)
        val startedAt = System.nanoTime()
        var resultToReport: JSONObject? = null
        try {
            ProbeCrashLog.mark(this, "PARALLEL_WORKER_START worker=" + workerId + " runId=" + runId + " jobId=" + jobId + " pid=" + android.os.Process.myPid())
            val activeController = controller ?: ProbeNetworkController(this).also { controller = it }
            localController = activeController
            if (!activeController.isReady()) {
                activeController.requestNetwork { isReady, message ->
                    ProbeCrashLog.mark(this, "PARALLEL_WORKER_NETWORK worker=" + workerId + " ready=" + isReady + " message=" + message)
                    if (isReady) ready.countDown()
                }
                check(ready.await(45, TimeUnit.SECONDS)) { "Worker direct network binding timed out" }
            }
            val networkStart = activeController.networkMetadataJson()
            check(sameNetwork(expected, networkStart)) { "Worker selected a different physical network" }
            val activeRunner = runner ?: ProbeTestRunner(this, { controller?.isReady() == true },
                { controller?.networkMetadataJson()?.toString() ?: "{}" },
                { controller?.isBoundAndVerified() == true }, workerId).also { runner = it }
            localRunner = activeRunner
            val downloadStarted = System.nanoTime()
            val measured = activeRunner.run("SPEED", link, TimeUnit.SECONDS.toMillis(210))
            val downloadDurationMs = ((System.nanoTime() - downloadStarted) / 1000000L).coerceAtLeast(1L)
            if (!activeRunner.canRunTests()) {
                ProbeCrashLog.mark(this, "PARALLEL_WORKER_CORE_RECYCLE_BEGIN worker=$workerId runId=$runId")
                val shutdownVerified = runCatching { activeRunner.shutdownAndAwait() }.getOrDefault(false)
                if (shutdownVerified) {
                    if (runner === activeRunner) runner = null
                    ProbeCrashLog.mark(this, "PARALLEL_WORKER_CORE_RECYCLE_VERIFIED worker=$workerId runId=$runId nextConfigWillSetupFreshCore=true")
                } else {
                    ProbeCrashLog.mark(this, "PARALLEL_WORKER_CORE_RECYCLE_UNVERIFIED worker=$workerId runId=$runId")
                    throw IllegalStateException("Hiddify Core became unhealthy and its shutdown could not be verified; refusing another profile")
                }
            }
            val stable = activeController.isSameNetwork(networkStart) && sameNetwork(expected, activeController.networkMetadataJson())
            val finalResult = if (stable) measured else measured.copy(
                status = "INCONCLUSIVE", speedStatus = "INCONCLUSIVE",
                reason = listOfNotNull(measured.reason, "Physical network changed during download").joinToString("; "))
            val elapsed = ((System.nanoTime() - startedAt) / 1000000L).coerceAtLeast(1L)
            val payload = JSONObject()
                .put("schema_version", if (configSha.isNullOrBlank()) 1 else 2)
                .put("job_id", jobId).put("link_hash", linkHash)
                .put("probe_id", probeId)
                .put("parallel_run_id", runId).put("batch_id", batchId)
                .put("worker_id", workerId).put("worker_pid", android.os.Process.myPid())
                .put("status", finalResult.status).put("health_status", "SKIPPED").put("speed_status", finalResult.status)
                .put("health_bytes", 0L).put("speed_kbps", finalResult.speedKbps ?: JSONObject.NULL)
                .put("speed_bytes", finalResult.bytesRead).put("direct_speed_kbps", finalResult.directSpeedKbps ?: JSONObject.NULL)
                .put("health_ttfb_ms", JSONObject.NULL).put("speed_ttfb_ms", finalResult.ttfbMs ?: JSONObject.NULL)
                .put("queue_wait_ms", queueWait).put("health_duration_ms", JSONObject.NULL)
                .put("speed_duration_ms", downloadDurationMs).put("duration_ms", elapsed)
                .put("failure_reason", finalResult.reason ?: JSONObject.NULL)
                .put("network", controller?.networkMetadataJson() ?: networkStart)
                .put("submitted_at", java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date()))
            if (!configSha.isNullOrBlank()) payload.put("config_sha256", configSha)
            resultToReport = payload
            ProbeCrashLog.mark(this, "PARALLEL_WORKER_FINISHED worker=" + workerId + " runId=" + runId + " status=" + finalResult.status + " bytes=" + finalResult.bytesRead)
        } catch (error: Exception) {
            ProbeCrashLog.recordException(this, "PARALLEL_WORKER_FAILED worker=" + workerId + " runId=" + runId, error)
            val payload = JSONObject()
                .put("schema_version", if (configSha.isNullOrBlank()) 1 else 2)
                .put("job_id", jobId).put("link_hash", linkHash)
                .put("probe_id", probeId)
                .put("parallel_run_id", runId).put("batch_id", batchId).put("worker_id", workerId)
                .put("status", "INCONCLUSIVE").put("health_status", "SKIPPED").put("speed_status", "INCONCLUSIVE")
                .put("health_bytes", 0L).put("speed_bytes", 0L)
                .put("health_duration_ms", JSONObject.NULL).put("speed_duration_ms", JSONObject.NULL)
                .put("duration_ms", ((System.nanoTime() - startedAt) / 1000000L).coerceAtLeast(1L))
                .put("failure_reason", error.javaClass.simpleName + ": " + error.message.orEmpty().take(500))
                .put("network", localController?.networkMetadataJson() ?: expected)
            if (!configSha.isNullOrBlank()) payload.put("config_sha256", configSha)
            resultToReport = payload
        } finally {
            // Keep the worker Core and physical-network binding alive for the
            // next assigned config. The next run() invokes official HotReload.
            started.set(false)
            idleHandler.removeCallbacks(idleStop)
            idleHandler.postDelayed(idleStop, TimeUnit.MINUTES.toMillis(5L))
            report(runId, resultToReport ?: JSONObject().put("status", "INCONCLUSIVE").put("reason", "Worker produced no result payload"))
        }
    }

    private fun sameNetwork(expected: JSONObject, actual: JSONObject): Boolean =
        expected.length() > 0 &&
            expected.optString("network_id") == actual.optString("network_id") &&
            expected.optString("transport") == actual.optString("transport") &&
            expected.optInt("subscription_id", -1) == actual.optInt("subscription_id", -1) &&
            actual.optBoolean("process_bound") && actual.optBoolean("vpn_bypassed")

    private fun report(runId: String, payload: JSONObject) {
        sendBroadcast(Intent(ProbeForegroundService.ACTION_WORKER_RESULT).setPackage(packageName)
            .putExtra(ProbeForegroundService.EXTRA_WORKER_ID, workerId)
            .putExtra(ProbeForegroundService.EXTRA_WORKER_RUN_ID, runId)
            .putExtra(ProbeForegroundService.EXTRA_WORKER_PAYLOAD, payload.toString()))
    }

    override fun onDestroy() {
        idleHandler.removeCallbacks(idleStop)
        executor.shutdownNow()
        runner?.let { runCatching { it.shutdownAndAwait() } }
        controller?.stop()
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}

class ProbeWorkerOneService : ProbeCoreWorkerService() {
    override val workerId = "worker_1"
    override val notificationId = 2201
}
class ProbeWorkerTwoService : ProbeCoreWorkerService() {
    override val workerId = "worker_2"
    override val notificationId = 2202
}
class ProbeWorkerThreeService : ProbeCoreWorkerService() {
    override val workerId = "worker_3"
    override val notificationId = 2203
}
