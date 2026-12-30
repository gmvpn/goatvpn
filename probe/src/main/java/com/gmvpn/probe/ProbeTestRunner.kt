package com.gmvpn.probe

import com.gmvpn.engine.ShareLinkParser

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Runs Hiddify Core-backed Probe measurements. Automatic queue execution is Download-only.
 *
 * The Probe process must already be bound to the verified direct network.
 * No request is allowed to use Android's default route unless the network
 * binding is still verified immediately before the request.
 */
class ProbeTestRunner(
    context: Context,
    private val isNetworkReady: () -> Boolean,
    private val networkMetadata: () -> String = { "{}" },
    private val isNetworkBindingReady: () -> Boolean = isNetworkReady,
    coreInstanceId: String = "main"
) {
    private val appContext = context.applicationContext
    private val coreExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "GMVPN-Probe-Core").apply { isDaemon = true } }
    private val corePoisoned: Boolean get() = PROCESS_CORE_POISONED.get() || !hiddifyProbeCore.canRun()
    @Volatile private var healthFailureDetails: String = ""
    private val activeDownloadCall = AtomicReference<Call?>(null)
    private val hiddifyProbeCore = HiddifyProbeCore(appContext, networkMetadata, { isNetworkBindingReady() }, coreInstanceId)

    data class Result(
        val type: String,
        val status: String,
        val directHealthy: Boolean?,
        val selectedTarget: String?,
        val speedKbps: Double?,
        val directSpeedKbps: Double?,
        val target1SpeedKbps: Double?,
        val target2SpeedKbps: Double?,
        val bytesRead: Long,
        val ttfbMs: Long?,
        val reason: String?,
        val healthStatus: String? = null,
        val speedStatus: String? = null,
        val healthDurationMs: Long? = null,
        val speedDurationMs: Long? = null
    ) {
        fun toJson(): String = JSONObject().apply {
            put("type", type)
            put("status", status)
            put("directHealthy", directHealthy ?: JSONObject.NULL)
            put("selectedTarget", selectedTarget ?: JSONObject.NULL)
            put("speedKbps", speedKbps ?: JSONObject.NULL)
            put("directSpeedKbps", directSpeedKbps ?: JSONObject.NULL)
            put("target1SpeedKbps", target1SpeedKbps ?: JSONObject.NULL)
            put("target2SpeedKbps", target2SpeedKbps ?: JSONObject.NULL)
            put("bytesRead", bytesRead)
            put("ttfbMs", ttfbMs ?: JSONObject.NULL)
            put("reason", reason ?: JSONObject.NULL)
            put("healthStatus", healthStatus ?: JSONObject.NULL)
            put("speedStatus", speedStatus ?: JSONObject.NULL)
            put("healthDurationMs", healthDurationMs ?: JSONObject.NULL)
            put("speedDurationMs", speedDurationMs ?: JSONObject.NULL)
        }.toString()
    }

    data class CombinedResult(
        val health: Result,
        val speed: Result?,
        val healthDurationMs: Long?,
        val speedDurationMs: Long?
    )

    private data class Measurement(
        val complete: Boolean,
        val bytes: Long,
        val speedKbps: Double?,
        val ttfbMs: Long?,
        val transferMs: Long?,
        val reason: String?
    )

    private data class CoreSession(val port: Int, val engine: String, val hiddifyRuntime: HiddifyProbeCore.Session? = null)

    companion object {
        private const val TAG = "GMVPNProbeRunner"
        private val PROCESS_CORE_POISONED = java.util.concurrent.atomic.AtomicBoolean(false)
        private val PROCESS_CORE_LOCK = ReentrantLock()
        private const val HEALTH_BYTES = 8L * 1024L
        private const val PROXY_SPEED_BYTES = ProbeSpeedPolicy.PROXY_TARGET_BYTES
        private const val DIRECT_SPEED_BYTES = ProbeSpeedPolicy.DIRECT_CONTROL_TARGET_BYTES
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val HEALTH_CONNECT_TIMEOUT_MS = 3_000
        private const val RESPONSE_TIMEOUT_MS = 8_000
        // Per-read inactivity timeout is distinct from the total target deadline.
        private const val TRANSFER_TIMEOUT_MS = 15_000
        private const val MAX_TARGET_TRANSFER_MS = 35_000L
        private const val HARD_CONFIG_TIMEOUT_SECONDS = 210L
        private const val DOWNLOAD_CLOUDFLARE =
            "https://speed.cloudflare.com/__down?bytes=524288"
        private const val HEALTH_DOWNLOAD_CLOUDFLARE =
            "https://speed.cloudflare.com/__down?bytes=8192"
        private const val HEALTH_URL_PRIMARY = "https://www.gstatic.com/generate_204"
        private const val HEALTH_URL_SECONDARY = "https://cp.cloudflare.com/generate_204"
        private const val DOWNLOAD_CACHEFLY =
            "https://cachefly.cachefly.net/1mb.test"
    }

    fun run(type: String, shareLink: String, timeoutMillis: Long = TimeUnit.SECONDS.toMillis(HARD_CONFIG_TIMEOUT_SECONDS)): Result {
        val normalizedType = type.uppercase()
        val task = coreExecutor.submit<Result> { PROCESS_CORE_LOCK.withLock { runInternal(normalizedType, shareLink) } }
        return try {
            val boundedTimeoutMillis = timeoutMillis.coerceIn(
                1L, TimeUnit.SECONDS.toMillis(HARD_CONFIG_TIMEOUT_SECONDS)
            )
            task.get(boundedTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            ProbeCrashLog.mark(appContext, "RUNNER_TIMEOUT type=$normalizedType; cancelling active RPC and requesting orderly Hiddify Core stop")
            cancelActiveDownload("per-config timeout")
            hiddifyProbeCore.cancelStart()
            hiddifyProbeCore.markPoisoned("Per-config test timed out or was interrupted; active Core operation state is uncertain")
            PROCESS_CORE_POISONED.set(true)
            task.cancel(true)
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Per-config Health+Speed hard timeout reached; Hiddify Core shutdown requested"
            )
        } catch (_: InterruptedException) {
            ProbeCrashLog.mark(appContext, "RUNNER_INTERRUPTED type=$normalizedType; shutdown verification delegated to core worker")
            cancelActiveDownload("caller interrupted")
            hiddifyProbeCore.cancelStart()
            hiddifyProbeCore.markPoisoned("Per-config test timed out or was interrupted; active Core operation state is uncertain")
            PROCESS_CORE_POISONED.set(true)
            task.cancel(true)
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Probe stage was interrupted; Hiddify Core shutdown requested"
            )
        } catch (error: Exception) {
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Probe stage worker failed: ${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            )
        }
    }

    /**
     * Runs independent Health and Speed measurements through one core session.
     * The same SOCKS listener is reused; Hiddify Core is shut down once at the end.
     */
    fun runHealthAndSpeed(
        shareLink: String,
        timeoutMillis: Long = TimeUnit.SECONDS.toMillis(HARD_CONFIG_TIMEOUT_SECONDS)
    ): CombinedResult {
        val boundedTimeoutMillis = timeoutMillis.coerceIn(
            1L, TimeUnit.SECONDS.toMillis(HARD_CONFIG_TIMEOUT_SECONDS)
        )
        val task = coreExecutor.submit<CombinedResult> {
            PROCESS_CORE_LOCK.withLock { runHealthAndSpeedInternal(shareLink, boundedTimeoutMillis) }
        }
        return try {
            task.get(boundedTimeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            ProbeCrashLog.mark(appContext, "RUNNER_COMBINED_TIMEOUT; cancelling active RPC and requesting orderly Hiddify Core stop")
            cancelActiveDownload("combined test timeout")
            hiddifyProbeCore.cancelStart()
            hiddifyProbeCore.markPoisoned("Combined test timed out or was interrupted; active Core operation state is uncertain")
            PROCESS_CORE_POISONED.set(true)
            task.cancel(true)
            CombinedResult(
                inconclusive("HEALTH", "Per-config Health+Speed hard timeout reached; Hiddify Core shutdown requested"),
                null, null, null
            )
        } catch (_: InterruptedException) {
            ProbeCrashLog.mark(appContext, "RUNNER_COMBINED_INTERRUPTED; shutdown verification delegated to core worker")
            cancelActiveDownload("combined caller interrupted")
            hiddifyProbeCore.cancelStart()
            hiddifyProbeCore.markPoisoned("Combined test timed out or was interrupted; active Core operation state is uncertain")
            PROCESS_CORE_POISONED.set(true)
            task.cancel(true)
            CombinedResult(
                inconclusive("HEALTH", "Probe stage was interrupted; Hiddify Core shutdown requested"),
                null, null, null
            )
        } catch (error: Exception) {
            CombinedResult(
                inconclusive("HEALTH", "Probe stage worker failed: " +
                    ProbeFailureClassifier.explain(error.message ?: error.javaClass.simpleName)),
                null, null, null
            )
        }
    }

    private fun runHealthAndSpeedInternal(
        shareLink: String,
        timeoutMillis: Long
    ): CombinedResult {
        val diagnosticId = java.util.UUID.randomUUID().toString()
        ProbeCrashLog.recordEnvironment(appContext, "TEST_START id=$diagnosticId mode=combined")
        ProbeCrashLog.mark(appContext, "DIAGNOSTIC_RUN_START id=$diagnosticId type=HEALTH mode=combined")
        require(shareLink.isNotBlank()) { "Paste a proxy share link first" }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        requireNetworkReady()
        if (corePoisoned) {
            return CombinedResult(
                inconclusive("HEALTH", "Previous native core shutdown could not be verified; refusing to start another core"),
                null, null, null
            )
        }

        var core: CoreSession? = null
        var health: Result? = null
        var speed: Result? = null
        var healthDurationMs: Long? = null
        var speedDurationMs: Long? = null
        val healthStartedNs = System.nanoTime()
        try {
            Log.i(TAG, "PROBE_COMBINED_TEST_START")
            ProbeCrashLog.mark(appContext, "CORE_TEST_START id=$diagnosticId combined=true")
            val coreStartStartedNs = System.nanoTime()
            core = startCore(shareLink)
            val coreStartDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - coreStartStartedNs).coerceAtLeast(0L)
            ProbeCrashLog.mark(appContext, "CORE_TEST_READY id=$diagnosticId engine=${core.engine} port=${core.port} profileSwitchDurationMs=$coreStartDurationMs")
            requireNetworkReady()
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_STARTED id=$diagnosticId port=${core.port}")
            // An endpoint/HTTP Health failure is diagnostic, not a reason to
            // skip the independent Core DownloadTest. Continue only while the
            // Probe remains bound to its verified physical network.
            val healthResult = try {
                runHealth(core.port, diagnosticId)
            } catch (error: Exception) {
                requireNetworkReady()
                inconclusive(
                    "HEALTH",
                    ProbeFailureClassifier.explain(error.message ?: error.javaClass.simpleName)
                )
            }
            health = healthResult
            healthDurationMs = elapsedSinceMs(healthStartedNs)
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_FINISHED id=$diagnosticId status=${healthResult.status} ttfbMs=${healthResult.ttfbMs} bytes=${healthResult.bytesRead} speedKbps=${healthResult.speedKbps} reason=${healthResult.reason?.take(400)}")

            // Always run Speed independently of Health PASS/FAIL/INCONCLUSIVE.
            // Network-binding loss remains fail-closed and aborts both stages.
            requireNetworkReady()
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainingMs > 0L) {
                val speedStartedNs = System.nanoTime()
                try {
                    ProbeCrashLog.mark(
                        appContext,
                        "SPEED_STAGE_STARTED port=${core.port} healthStatus=${healthResult.status} independent=true"
                    )
                    speed = runSpeed(core, diagnosticId, remainingMs)
                    ProbeCrashLog.mark(appContext, "SPEED_STAGE_FINISHED id=$diagnosticId status=${speed?.status} target=${speed?.selectedTarget} bytes=${speed?.bytesRead} speedKbps=${speed?.speedKbps} ttfbMs=${speed?.ttfbMs} reason=${speed?.reason?.take(400)}")
                } finally {
                    speedDurationMs = elapsedSinceMs(speedStartedNs)
                }
            } else {
                speed = inconclusive("SPEED", "Per-config 210-second timeout; Speed stage not started")
                speedDurationMs = 0L
            }
        } catch (error: Exception) {
            Log.e(TAG, "PROBE_COMBINED_TEST_ERROR", error)
            ProbeCrashLog.mark(appContext, "PROBE_COMBINED_TEST_ERROR code=${ProbeFailureClassifier.classify(error.message)} type=${error.javaClass.simpleName} message=${error.message.orEmpty().replace(shareLink, "[redacted]").take(400)}")
            if (health == null) {
                health = inconclusive(
                    "HEALTH",
                    ProbeFailureClassifier.explain(error.message ?: error.javaClass.simpleName)
                )
                if (healthDurationMs == null) healthDurationMs = elapsedSinceMs(healthStartedNs)
            } else if (speed == null) {
                speed = inconclusive(
                    "SPEED",
                    ProbeFailureClassifier.explain(error.message ?: error.javaClass.simpleName)
                )
                if (speedDurationMs == null) speedDurationMs = 0L
            }
        }


        val finalHealth = health ?: inconclusive("HEALTH", "Health stage did not produce a result")
        Log.i(TAG, "PROBE_COMBINED_TEST_RESULT health=" + finalHealth.status +
            " speed=" + (speed?.status ?: "SKIPPED") +
            " healthMs=" + (healthDurationMs ?: -1L) +
            " speedMs=" + (speedDurationMs ?: -1L))
        ProbeCrashLog.mark(appContext, "COMBINED_RESULT id=$diagnosticId health=${finalHealth.status} speed=${speed?.status ?: "SKIPPED"} healthMs=${healthDurationMs ?: -1L} speedMs=${speedDurationMs ?: -1L} healthReason=${finalHealth.reason?.take(400)} speedReason=${speed?.reason?.take(400)}")
        ProbeCrashLog.mark(appContext, "DIAGNOSTIC_RUN_END id=$diagnosticId type=HEALTH status=${finalHealth.status}")
        return CombinedResult(finalHealth, speed, healthDurationMs, speedDurationMs)
    }

    private fun inconclusive(type: String, reason: String): Result = Result(
        type, "INCONCLUSIVE", null, null, null, null,
        null, null, 0, null, reason
    )

    private fun elapsedSinceMs(startedNs: Long): Long =
        ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)

    fun initializeCore(timeoutMillis: Long = 30_000L): Boolean {
        if (corePoisoned || coreExecutor.isShutdown) return false
        val task = coreExecutor.submit<Boolean> {
            PROCESS_CORE_LOCK.withLock {
                requireNetworkReady()
                hiddifyProbeCore.initialize()
                true
            }
        }
        return try {
            task.get(timeoutMillis.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            hiddifyProbeCore.markPoisoned("Core Setup did not finish within ${timeoutMillis}ms")
            task.cancel(true)
            PROCESS_CORE_POISONED.set(true)
            false
        } catch (error: Exception) {
            ProbeCrashLog.recordException(appContext, "RUNNER_CORE_INITIALIZE_FAILED", error)
            false
        }
    }

    fun shutdownAndAwait(): Boolean {
        ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_BEGIN poisoned=$corePoisoned executorShutdown=${coreExecutor.isShutdown}")
        cancelActiveDownload("runner shutdown")
        coreExecutor.shutdown()
        try {
            if (!coreExecutor.awaitTermination(15, TimeUnit.SECONDS)) {
                ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_GRACE_TIMEOUT; forcing executor interruption")
                coreExecutor.shutdownNow()
                if (!coreExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    PROCESS_CORE_POISONED.set(true)
                    hiddifyProbeCore.markPoisoned("Core worker did not terminate during service shutdown")
                    ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_UNVERIFIED executorDidNotTerminate=true")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            PROCESS_CORE_POISONED.set(true)
            hiddifyProbeCore.markPoisoned("Service shutdown waiter was interrupted")
            ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_WAITER_INTERRUPTED")
        }
        var coreStopped = false
        if (coreExecutor.isTerminated) {
            coreStopped = runCatching { PROCESS_CORE_LOCK.withLock { hiddifyProbeCore.shutdown() } }
                .onFailure { ProbeCrashLog.recordException(appContext, "RUNNER_CORE_SHUTDOWN_FAILED", it) }
                .getOrDefault(false)
            PROCESS_CORE_POISONED.set(!coreStopped)
            ProbeCrashLog.mark(appContext, "RUNNER_CORE_SHUTDOWN_RESULT stopped=$coreStopped")
        }
        val verified = coreExecutor.isTerminated && coreStopped
        ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_TERMINATED=${coreExecutor.isTerminated} coreStopped=$coreStopped verified=$verified poisoned=$corePoisoned")
        return verified
    }

    fun canRunTests(): Boolean = !corePoisoned && !coreExecutor.isShutdown

    private fun runInternal(type: String, shareLink: String): Result {
        val normalizedType = type.uppercase()
        val diagnosticId = java.util.UUID.randomUUID().toString()
        ProbeCrashLog.recordEnvironment(appContext, "TEST_START id=$diagnosticId type=$normalizedType")
        ProbeCrashLog.mark(appContext, "DIAGNOSTIC_RUN_START id=$diagnosticId type=$normalizedType mode=single")
        require(normalizedType == "HEALTH" || normalizedType == "SPEED") {
            "Unsupported Probe test type: $type"
        }
        require(shareLink.isNotBlank()) { "Paste a proxy share link first" }
        requireNetworkReady()
        if (corePoisoned) {
            return Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Previous Hiddify Core shutdown could not be verified; refusing to start another core"
            )
        }

        var core: CoreSession? = null
        var result: Result
        try {
            Log.i(TAG, "PROBE_TEST_START type=$normalizedType")
            ProbeCrashLog.mark(appContext, "CORE_TEST_START id=$diagnosticId type=$normalizedType combined=false")
            val coreStartStartedNs = System.nanoTime()
            core = startCore(shareLink)
            val coreStartDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - coreStartStartedNs).coerceAtLeast(0L)
            ProbeCrashLog.mark(appContext, "CORE_TEST_READY id=$diagnosticId engine=${core.engine} port=${core.port} profileSwitchDurationMs=$coreStartDurationMs")
            requireNetworkReady()
            result = if (normalizedType == "HEALTH") {
                runHealth(core.port, diagnosticId)
            } else {
                runSpeed(core, diagnosticId)
            }
        } catch (error: Exception) {
            Log.e(TAG, "PROBE_TEST_ERROR type=$normalizedType", error)
            ProbeCrashLog.mark(appContext, "PROBE_TEST_ERROR type=$normalizedType code=${ProbeFailureClassifier.classify(error.message)} error=${error.javaClass.simpleName} message=${error.message.orEmpty().replace(shareLink, "[redacted]").take(400)}")
            result = Result(
                type = normalizedType,
                // Local parser/converter/startup failures do not prove that the
                // remote proxy is dead. FAIL is emitted only by runHealth/
                // runSpeed after a successful direct-network control.
                status = "INCONCLUSIVE",
                directHealthy = null,
                selectedTarget = null,
                speedKbps = null,
                directSpeedKbps = null,
                target1SpeedKbps = null,
                target2SpeedKbps = null,
                bytesRead = 0,
                ttfbMs = null,
                reason = ProbeFailureClassifier.explain(error.message ?: error.javaClass.simpleName)
            )
        }

        Log.i(TAG, "PROBE_TEST_RESULT type=$normalizedType status=${result.status} " +
            "target=${result.selectedTarget} bytes=${result.bytesRead} " +
            "speedKbps=${result.speedKbps} reason=${result.reason}")
        ProbeCrashLog.mark(appContext, "TEST_RESULT id=$diagnosticId type=$normalizedType status=${result.status} target=${result.selectedTarget} bytes=${result.bytesRead} speedKbps=${result.speedKbps} ttfbMs=${result.ttfbMs} directHealthy=${result.directHealthy} directSpeedKbps=${result.directSpeedKbps} reason=${result.reason?.replace(shareLink, "[redacted]")?.take(500)}")
        ProbeCrashLog.mark(appContext, "DIAGNOSTIC_RUN_END id=$diagnosticId type=$normalizedType status=${result.status}")
        return result
    }

    private fun runHealth(port: Int, diagnosticId: String): Result {
        healthFailureDetails = ""
        ProbeCrashLog.mark(appContext, "HEALTH_STAGE_START id=$diagnosticId port=$port")
        val socksHandshakeReady = isSocksReady(port)
        ProbeCrashLog.mark(appContext, "SOCKS_LOCAL_HANDSHAKE id=$diagnosticId stage=health port=$port passed=$socksHandshakeReady")
        if (!socksHandshakeReady) {
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_END id=$diagnosticId verdict=INCONCLUSIVE stage=LOCAL_SOCKS_HANDSHAKE")
            return Result(
                "HEALTH", "INCONCLUSIVE", null, null, null, null, null, null, 0, null,
                "LOCAL_SOCKS_HANDSHAKE_FAILED: local SOCKS5 greeting failed; remote proxy health was not tested"
            )
        }
        val proxy204TtfbMs = health204Latency(HEALTH_URL_PRIMARY, port, diagnosticId)
            ?: health204Latency(HEALTH_URL_SECONDARY, port, diagnosticId)
        val proxyFailureDetails = healthFailureDetails.ifBlank { "no HTTP 204 failure detail captured" }
        val proxy204 = proxy204TtfbMs != null
        ProbeCrashLog.mark(appContext, "HEALTH_204_RESULT id=$diagnosticId proxyPassed=$proxy204 ttfbMs=$proxy204TtfbMs failures=${proxyFailureDetails.take(400)}")
        requireNetworkReady()
        if (!proxy204) {
            ProbeCrashLog.mark(appContext, "HEALTH_DIRECT_CONTROL_START id=$diagnosticId reason=proxy-204-failed")
            val directHealthy = health204(HEALTH_URL_PRIMARY, null, diagnosticId) ||
                health204(HEALTH_URL_SECONDARY, null, diagnosticId)
            ProbeCrashLog.mark(appContext, "HEALTH_DIRECT_CONTROL_RESULT id=$diagnosticId healthy=$directHealthy")
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_END id=$diagnosticId verdict=${if (directHealthy) "FAIL" else "INCONCLUSIVE"} stage=PROXY_HTTP_204")
            return Result(
                type = "HEALTH",
                status = if (directHealthy) "FAIL" else "INCONCLUSIVE",
                directHealthy = directHealthy,
                selectedTarget = null,
                speedKbps = null,
                directSpeedKbps = null,
                target1SpeedKbps = null,
                target2SpeedKbps = null,
                bytesRead = 0,
                ttfbMs = null,
                reason = if (directHealthy) {
                    "Both proxied HTTP 204 health endpoints failed ($proxyFailureDetails) while direct network HTTP 204 succeeded"
                } else {
                    "Proxy HTTP 204 failed ($proxyFailureDetails) and direct network HTTP 204 control could not be verified"
                }
            )
        }

        ProbeCrashLog.mark(appContext, "HEALTH_TRANSFER_START id=$diagnosticId target=CLOUDFLARE targetBytes=$HEALTH_BYTES")
        val primary = download(HEALTH_DOWNLOAD_CLOUDFLARE, HEALTH_BYTES, port)
        ProbeCrashLog.mark(appContext, "HEALTH_TRANSFER_RESULT id=$diagnosticId target=CLOUDFLARE complete=${primary.complete} bytes=${primary.bytes} ttfbMs=${primary.ttfbMs} transferMs=${primary.transferMs} reason=${primary.reason?.take(240)}")
        if (primary.complete) {
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_END id=$diagnosticId verdict=PASS target=CLOUDFLARE")
            return Result(
                "HEALTH", "PASS", null, "CLOUDFLARE", null, null,
                null, null, primary.bytes, proxy204TtfbMs,
                "Proxied HTTP 204 and complete 8 KiB health transfer succeeded"
            )
        }

        requireNetworkReady()
        ProbeCrashLog.mark(appContext, "HEALTH_TRANSFER_START id=$diagnosticId target=CACHEFLY targetBytes=$HEALTH_BYTES")
        val secondary = download(DOWNLOAD_CACHEFLY, HEALTH_BYTES, port, useRange = true)
        ProbeCrashLog.mark(appContext, "HEALTH_TRANSFER_RESULT id=$diagnosticId target=CACHEFLY complete=${secondary.complete} bytes=${secondary.bytes} ttfbMs=${secondary.ttfbMs} transferMs=${secondary.transferMs} reason=${secondary.reason?.take(240)}")
        if (secondary.complete) {
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_END id=$diagnosticId verdict=PASS target=CACHEFLY")
            return Result(
                "HEALTH", "PASS", null, "CACHEFLY", null, null,
                null, null, primary.bytes + secondary.bytes, proxy204TtfbMs,
                "Proxied HTTP 204 and CacheFly completed the 8 KiB health transfer"
            )
        }

        ProbeCrashLog.mark(appContext, "HEALTH_DIRECT_CONTROL_START id=$diagnosticId reason=proxy-transfer-failed")
        val directHealthy = health204(HEALTH_URL_PRIMARY, null, diagnosticId) ||
            health204(HEALTH_URL_SECONDARY, null, diagnosticId)
        ProbeCrashLog.mark(appContext, "HEALTH_DIRECT_CONTROL_RESULT id=$diagnosticId healthy=$directHealthy")
        ProbeCrashLog.mark(appContext, "HEALTH_STAGE_END id=$diagnosticId verdict=${if (directHealthy) "FAIL" else "INCONCLUSIVE"}")
        return Result(
            type = "HEALTH",
            status = if (directHealthy) "FAIL" else "INCONCLUSIVE",
            directHealthy = directHealthy,
            selectedTarget = null,
            speedKbps = null,
            directSpeedKbps = null,
            target1SpeedKbps = null,
            target2SpeedKbps = null,
            bytesRead = primary.bytes + secondary.bytes,
            ttfbMs = proxy204TtfbMs,
            reason = if (directHealthy) {
                "Proxied HTTP 204 succeeded but neither proxy completed the 8 KiB health transfer (Cloudflare=${primary.reason}; CacheFly=${secondary.reason}); direct network control succeeded"
            } else {
                "Proxy health transfer failed (Cloudflare=${primary.reason}; CacheFly=${secondary.reason}) and direct network HTTP 204 control could not be verified"
            }
        )
    }


    /**
     * Probe keeps its combined Health + Speed verdict, but throughput is measured
     * by the pinned Hiddify Core DownloadTest RPC, not a second OkHttp proxy client.
     */
    private fun runSpeed(
        core: CoreSession,
        diagnosticId: String,
        availableTimeoutMs: Long = TimeUnit.SECONDS.toMillis(HARD_CONFIG_TIMEOUT_SECONDS)
    ): Result {
        requireNetworkReady()
        requireNetworkBindingReady()
        val socksHandshakeReady = isSocksReady(core.port)
        ProbeCrashLog.mark(appContext, "SOCKS_LOCAL_HANDSHAKE stage=speed port=${core.port} passed=$socksHandshakeReady")
        if (!socksHandshakeReady) return Result(
            "SPEED", "INCONCLUSIVE", null, null, null, null, null, null, 0, null,
            "LOCAL_SOCKS_HANDSHAKE_FAILED: Hiddify Core local listener is not ready"
        )

        var coreRpcFailure: String? = null
        val coreDownloadStartedNs = System.nanoTime()
        val coreResult = try {
            check(core.hiddifyRuntime != null) {
                "Hiddify Core runtime session is unavailable for official DownloadTest"
            }
            val requiredTimeoutMs = ProbeSpeedPolicy.hiddifyResultTimeoutMillis(PROXY_SPEED_BYTES)
            val coreWaitTimeoutMs = minOf(requiredTimeoutMs, availableTimeoutMs.coerceAtLeast(1L))
            ProbeCrashLog.mark(appContext, "SPEED_CORE_WAIT_BUDGET id=$diagnosticId requiredMs=$requiredTimeoutMs availableMs=$availableTimeoutMs selectedMs=$coreWaitTimeoutMs network=${networkMetadata()}")
            // All isolated Core processes share the same physical radio. Serialize
            // the actual throughput measurement so workers do not divide bandwidth
            // and report artificially low per-config speeds.
            val lockFile = java.io.File(appContext.filesDir, "probe-speed-test.lock")
            RandomAccessFile(lockFile, "rw").use { lockHandle ->
                val channel = lockHandle.channel
                val lockWaitStarted = System.nanoTime()
                ProbeCrashLog.mark(appContext, "SPEED_RADIO_LOCK_WAIT id=$diagnosticId")
                val radioLock = channel.lock()
                try {
                    val lockWaitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lockWaitStarted)
                    ProbeCrashLog.mark(appContext, "SPEED_RADIO_LOCK_ACQUIRED id=$diagnosticId waitMs=$lockWaitMs")
                    hiddifyProbeCore.downloadSpeedTest(
                        sizeBytes = PROXY_SPEED_BYTES,
                        timeoutMillis = coreWaitTimeoutMs,
                        diagnosticId = diagnosticId
                    )
                } finally {
                    radioLock.release()
                    ProbeCrashLog.mark(appContext, "SPEED_RADIO_LOCK_RELEASED id=$diagnosticId")
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: Exception) {
            coreRpcFailure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            ProbeCrashLog.recordException(appContext, "CORE_DOWNLOAD_TEST_FAILED id=$diagnosticId category=${ProbeFailureClassifier.classify(coreRpcFailure)}", error)
            null
        }

        val coreDownloadDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - coreDownloadStartedNs).coerceAtLeast(0L)
        ProbeCrashLog.mark(appContext, "SPEED_CORE_DOWNLOAD_DURATION id=$diagnosticId durationMs=$coreDownloadDurationMs result=${if (coreResult == null) "no-result" else "result"} failure=${coreRpcFailure?.take(240)}")
        if (coreResult != null && coreResult.bytesPerSecond > 0L) {
            val speedKbps = coreResult.bytesPerSecond / 1000.0
            ProbeCrashLog.mark(
                appContext,
                "SPEED_CORE_API_RESULT id=$diagnosticId api=DownloadTest tag=${coreResult.outboundTag} " +
                    "target=Cloudflare targetBytes=$PROXY_SPEED_BYTES bytesPerSecond=${coreResult.bytesPerSecond} network=${networkMetadata()} " +
                    "speedKbps=$speedKbps parallel=1"
            )
            return Result(
                type = "SPEED",
                status = "PASS",
                directHealthy = null,
                selectedTarget = "HIDDIFY_CORE_CLOUDFLARE",
                speedKbps = speedKbps,
                directSpeedKbps = null,
                target1SpeedKbps = speedKbps,
                target2SpeedKbps = null,
                bytesRead = PROXY_SPEED_BYTES,
                ttfbMs = null,
                reason = "Official pinned Hiddify Core DownloadTest completed: tag=${coreResult.outboundTag}, " +
                    "size=$PROXY_SPEED_BYTES bytes, parallel=1"
            )
        }

        val coreFailure = when {
            coreResult == null -> "Hiddify Core DownloadTest did not return a completed result: " +
                ProbeFailureClassifier.explain(coreRpcFailure ?: "No RPC exception detail was captured")
            coreResult.bytesPerSecond < 0L -> {
                val detail = coreResult.outboundError
                    ?: "Core returned download_speed=${coreResult.bytesPerSecond} without an outbound error detail"
                val category = ProbeFailureClassifier.classify(detail)
                ProbeCrashLog.mark(
                    appContext,
                    "CORE_OUTBOUND_TEST_FAILED id=$diagnosticId tag=${coreResult.outboundTag} category=$category detail=${detail.take(350)}"
                )
                "Hiddify Core DownloadTest failed for selected outbound ${coreResult.outboundTag} " +
                    ProbeFailureClassifier.explain(detail)
            }
            else -> "Hiddify Core DownloadTest returned no measurable throughput"
        }
        requireNetworkReady()
        ProbeCrashLog.mark(
            appContext,
            "DIRECT_CONTROL_START bytes=$DIRECT_SPEED_BYTES policy=more-than-50-percent reason=core-speedtest-failed network=${networkMetadata()}"
        )
        val directPrimary = download(DOWNLOAD_CLOUDFLARE, DIRECT_SPEED_BYTES, null)
        val direct = if (directPrimary.complete) {
            directPrimary
        } else {
            val alternate = download(DOWNLOAD_CACHEFLY, DIRECT_SPEED_BYTES, null, useRange = true)
            if (alternate.complete || (alternate.speedKbps ?: 0.0) > (directPrimary.speedKbps ?: 0.0)) {
                alternate
            } else {
                directPrimary
            }
        }
        val directHealthy = direct.complete
        ProbeCrashLog.mark(
            appContext,
            "DIRECT_CONTROL_RESULT passed=$directHealthy speedKbps=${direct.speedKbps} " +
                "bytes=${direct.bytes} ttfbMs=${direct.ttfbMs} network=${networkMetadata()} reason=${direct.reason?.take(350)}"
        )
        val status = if (directHealthy) "FAIL" else "INCONCLUSIVE"
        return Result(
            type = "SPEED",
            status = status,
            directHealthy = directHealthy,
            selectedTarget = null,
            speedKbps = null,
            directSpeedKbps = direct.speedKbps,
            target1SpeedKbps = null,
            target2SpeedKbps = null,
            bytesRead = 0L,
            ttfbMs = null,
            reason = if (directHealthy) {
                "$coreFailure; direct-network download control succeeded, so the proxy speed test is FAIL"
            } else {
                "$coreFailure; direct-network download control also failed, so the result is INCONCLUSIVE"
            }
        )
    }

    /**
     * Every Probe config now uses the same pinned Hiddify Core parser and
     * runtime as the production VPN. The Probe APK is a separate Android app
     * process already bound to its selected physical Wi-Fi/cellular Network;
     * Hiddify's default non-TUN mode exposes a local mixed/SOCKS listener.
     */
    private fun startCore(shareLink: String): CoreSession {
        requireNetworkReady()
        val inputHash = MessageDigest.getInstance("SHA-256")
            .digest(shareLink.toByteArray()).joinToString("") { "%02x".format(it) }
        ProbeCrashLog.mark(appContext, "ENGINE_ROUTE selected=hiddify mode=persistent-core-official-hot-reload sha256=$inputHash")
        val runtime = hiddifyProbeCore.start(shareLink)
        val session = CoreSession(runtime.port, "hiddify", runtime)
        if (!isSocksReady(session.port)) {
            hiddifyProbeCore.markPoisoned("Mixed listener failed validation after profile activation")
            PROCESS_CORE_POISONED.set(true)
            throw IllegalStateException("Hiddify Probe SOCKS listener did not remain ready after profile activation")
        }
        ProbeCrashLog.mark(appContext, "CORE_PROFILE_ACTIVE engine=hiddify port=${session.port} profileSha256=${runtime.profileSha256} persistent=true")
        return session
    }



    private fun isSocksReady(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 700)
                socket.soTimeout = 700
                socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                socket.getOutputStream().flush()
                socket.getInputStream().read() == 0x05 &&
                    socket.getInputStream().read() == 0x00
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun health204(
        urlString: String,
        socksPort: Int?,
        diagnosticId: String? = null
    ): Boolean = health204Latency(urlString, socksPort, diagnosticId) != null

    /**
     * Returns response-header latency for an HTTP 204, matching the backend's
     * probe_latency_ms metric. Null means the endpoint did not pass.
     */
    private fun httpClient(
        socksPort: Int?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        followRedirects: Boolean
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .retryOnConnectionFailure(false)
        if (socksPort != null) {
            // OkHttp deliberately creates an unresolved destination address for
            // SOCKS proxies. The hostname is sent in the SOCKS5 request and is
            // resolved by the proxy core, not by Android's network resolver.
            builder.proxy(
                Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            )
        } else {
            // Direct-control measurements must bypass any device-wide proxy.
            builder.proxy(Proxy.NO_PROXY)
        }
        return builder.build()
    }

    private fun closeHttpClient(client: OkHttpClient?) {
        if (client == null) return
        runCatching { client.connectionPool.evictAll() }
        runCatching { client.dispatcher.executorService.shutdown() }
    }

    /**
     * Returns response-header latency for an HTTP 204, matching the backend's
     * probe_latency_ms metric. SOCKS requests keep the URL hostname unresolved
     * until it reaches the proxy core.
     */
    private fun health204Latency(
        urlString: String,
        socksPort: Int?,
        diagnosticId: String? = null
    ): Long? {
        requireNetworkReady()
        val started = System.nanoTime()
        val route = if (socksPort == null) "DIRECT_NETWORK" else "LOCAL_SOCKS"
        val idField = diagnosticId?.let { " id=$it" }.orEmpty()
        ProbeCrashLog.mark(appContext, "HEALTH_HTTP_START$idField route=$route host=${runCatching { URL(urlString).host }.getOrDefault("unknown")} proxyPort=${socksPort ?: 0}")
        var client: OkHttpClient? = null
        return try {
            val request = Request.Builder()
                .url(urlString)
                .get()
                .header("Cache-Control", "no-cache")
                .build()
            val createdClient = httpClient(
                socksPort,
                HEALTH_CONNECT_TIMEOUT_MS,
                RESPONSE_TIMEOUT_MS,
                followRedirects = false
            )
            client = createdClient
            createdClient.newCall(request).execute().use { response ->
                val responseCode = response.code
                val elapsed = elapsedMs(started)
                val passed = responseCode == 204
                requireNetworkReady()
                ProbeCrashLog.mark(appContext, "HEALTH_HTTP_RESULT$idField route=$route code=$responseCode passed=$passed elapsedMs=$elapsed")
                if (passed) elapsed else {
                    recordHealthFailure("$route HTTP_$responseCode elapsedMs=$elapsed")
                    null
                }
            }
        } catch (error: Exception) {
            requireNetworkReady()
            val elapsed = elapsedMs(started)
            val failureStage = classifyHealthFailure(error, elapsed, route)
            recordHealthFailure("$route $failureStage ${error.javaClass.simpleName} elapsedMs=$elapsed")
            ProbeCrashLog.mark(appContext, "HEALTH_HTTP_FAILURE$idField route=$route stage=$failureStage errorType=${error.javaClass.simpleName} elapsedMs=$elapsed")
            ProbeCrashLog.recordException(appContext, "HEALTH_204_FAILED$idField route=$route stage=$failureStage", error)
            null
        } finally {
            closeHttpClient(client)
        }
    }

    /**
     * Classifies the observable failure stage without claiming which remote hop
     * failed. A timeout near the configured connect deadline is separated from
     * a later response/body timeout; native Hiddify Core dial errors remain in the
     * redacted HIDDIFY_NATIVE diagnostic stream.
     */
    private fun classifyHealthFailure(error: Throwable, elapsedMs: Long, route: String): String {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        return when {
            chain.any { it is java.net.UnknownHostException } -> "DNS_RESOLUTION"
            chain.any { it is javax.net.ssl.SSLException } -> "TLS_HANDSHAKE_OR_SESSION"
            chain.any { it is java.net.NoRouteToHostException } -> "NO_ROUTE"
            chain.any { it is java.net.ConnectException } -> "TCP_CONNECT"
            chain.any { it is java.net.SocketTimeoutException } &&
                route == "LOCAL_SOCKS" && elapsedMs <= HEALTH_CONNECT_TIMEOUT_MS + 750L ->
                "PROXY_CONNECT_OR_SOCKS_HANDSHAKE_TIMEOUT"
            chain.any { it is java.net.SocketTimeoutException } &&
                elapsedMs <= HEALTH_CONNECT_TIMEOUT_MS + 750L -> "TCP_CONNECT_TIMEOUT"
            chain.any { it is java.net.SocketTimeoutException } -> "HTTP_RESPONSE_OR_READ_TIMEOUT"
            else -> "HTTP_CLIENT_OR_PROXY"
        }
    }


    /** Cancel the active HTTP call on timeout/cancellation. */
    private fun cancelActiveDownload(reason: String) {
        val call = activeDownloadCall.getAndSet(null) ?: return
        runCatching { call.cancel() }
        ProbeCrashLog.mark(appContext, "DOWNLOAD_CANCEL reason=" + reason + " callCanceled=true")
    }

    private fun download(
        urlString: String,
        targetBytes: Long,
        socksPort: Int?,
        useRange: Boolean = false
    ): Measurement {
        requireNetworkReady()
        var call: Call? = null
        var client: OkHttpClient? = null
        var bytes = 0L
        var ttfb: Long? = null
        var transferStartedNs = 0L
        val started = System.nanoTime()
        try {
            val requestBuilder = Request.Builder()
                .url(urlString)
                .get()
                .header("User-Agent", "GMVPN-Probe/1.0")
                .header("Cache-Control", "no-cache")
                .header("Accept", "*/*")
                .header("Accept-Encoding", "identity")
            // Match backend behavior: Cloudflare uses the exact-size query;
            // CacheFly uses a bounded Range request.
            if (useRange) {
                requestBuilder.header("Range", "bytes=0-${targetBytes - 1}")
            }

            val request = requestBuilder.build()
            val createdClient = httpClient(
                socksPort,
                CONNECT_TIMEOUT_MS,
                TRANSFER_TIMEOUT_MS,
                followRedirects = true
            )
            client = createdClient
            val createdCall = createdClient.newCall(request)
            call = createdCall
            activeDownloadCall.set(createdCall)
            requireNetworkReady()
            createdCall.execute().use { response ->
                val responseCode = response.code
                ttfb = elapsedMs(started)
                val body = response.body
                ProbeCrashLog.mark(
                    appContext,
                    "DOWNLOAD_HTTP_RESULT route=" + (if (socksPort == null) "DIRECT_NETWORK" else "LOCAL_SOCKS") +
                        " host=" + URL(urlString).host + " status=" + responseCode +
                        " contentLength=" + (body?.contentLength() ?: -1L) +
                        " contentRange=" + response.header("Content-Range").orEmpty().take(100) +
                        " contentEncoding=" + response.header("Content-Encoding").orEmpty().take(40) +
                        " acceptRanges=" + response.header("Accept-Ranges").orEmpty().take(40) +
                        " ttfbMs=" + ttfb + " readTimeoutMs=$TRANSFER_TIMEOUT_MS"
                )
                if (responseCode !in 200..299) {
                    return Measurement(false, 0, null, ttfb, null, "HTTP $responseCode")
                }
                if (body == null) {
                    return Measurement(false, 0, null, ttfb, null, "HTTP response has no body")
                }

                val transferStarted = System.nanoTime()
                transferStartedNs = transferStarted
                val input = body.byteStream()
                val buffer = ByteArray(16 * 1024)
                val transferDeadlineNs = transferStarted + TimeUnit.MILLISECONDS.toNanos(MAX_TARGET_TRANSFER_MS)
                var lastProgressLogBytes = 0L
                var lastProgressLogNs = transferStarted
                ProbeCrashLog.mark(
                    appContext,
                    "DOWNLOAD_BODY_BEGIN route=" + (if (socksPort == null) "DIRECT_NETWORK" else "LOCAL_SOCKS") +
                        " host=${URL(urlString).host} target=$targetBytes inactivityTimeoutMs=$TRANSFER_TIMEOUT_MS totalDeadlineMs=$MAX_TARGET_TRANSFER_MS"
                )
                while (bytes < targetBytes) {
                    requireNetworkBindingReady()
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(transferDeadlineNs - System.nanoTime())
                    if (remainingMs <= 0L) {
                        throw java.net.SocketTimeoutException("total target transfer deadline elapsed")
                    }
                    val count = input.read(
                        buffer, 0, minOf(buffer.size.toLong(), targetBytes - bytes).toInt()
                    )
                    if (count < 0) break
                    if (count > 0) {
                        bytes += count
                        if (bytes == count.toLong() || bytes - lastProgressLogBytes >= 16L * 1024L || bytes >= targetBytes) {
                            val nowNs = System.nanoTime()
                            val deltaBytes = bytes - lastProgressLogBytes
                            val deltaMs = ((nowNs - lastProgressLogNs) / 1_000_000L).coerceAtLeast(1L)
                            val averageKbps = ProbeSpeedPolicy.throughputKbps(
                                bytes, ((nowNs - transferStarted) / 1_000_000L).coerceAtLeast(1L)
                            )
                            val intervalKbps = ProbeSpeedPolicy.throughputKbps(deltaBytes, deltaMs)
                            lastProgressLogBytes = bytes
                            lastProgressLogNs = nowNs
                            ProbeCrashLog.mark(
                                appContext,
                                "DOWNLOAD_BODY_PROGRESS route=" + (if (socksPort == null) "DIRECT_NETWORK" else "LOCAL_SOCKS") +
                                    " host=${URL(urlString).host} bytes=$bytes target=$targetBytes deltaBytes=$deltaBytes " +
                                    "elapsedMs=${elapsedMs(transferStarted)} deltaMs=$deltaMs intervalKbps=$intervalKbps averageKbps=$averageKbps"
                            )
                        }
                    }
                }
                val measuredTransferMs =
                    ((System.nanoTime() - transferStarted) / 1_000_000L).coerceAtLeast(1L)
                val speed = ProbeSpeedPolicy.throughputKbps(bytes, measuredTransferMs)
                val complete = ProbeSpeedPolicy.isPass(bytes, targetBytes)
                val reason = if (complete) null else "Incomplete body: $bytes/$targetBytes bytes"
                return Measurement(complete, bytes, speed, ttfb, measuredTransferMs, reason)
            }
        } catch (error: Exception) {
            val elapsedTransfer = if (transferStartedNs > 0L) {
                ((System.nanoTime() - transferStartedNs) / 1_000_000L).coerceAtLeast(1L)
            } else null
            val speed = elapsedTransfer?.let { ProbeSpeedPolicy.throughputKbps(bytes, it) }
            ProbeCrashLog.mark(
                appContext,
                "DOWNLOAD_BODY_FAILED route=" + (if (socksPort == null) "DIRECT_NETWORK" else "LOCAL_SOCKS") +
                    " host=" + runCatching { URL(urlString).host }.getOrDefault("unknown") +
                    " bytes=$bytes target=$targetBytes elapsedMs=${elapsedTransfer ?: -1L} " +
                    "ttfbMs=${ttfb ?: -1L} inactivityTimeoutMs=$TRANSFER_TIMEOUT_MS " +
                    "totalDeadlineMs=$MAX_TARGET_TRANSFER_MS errorType=${error.javaClass.simpleName} " +
                    "reason=${error.message.orEmpty().take(180)}"
            )
            val accepted = ProbeSpeedPolicy.isPass(bytes, targetBytes)
            val readFailure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            return Measurement(
                accepted, bytes, speed, ttfb, elapsedTransfer,
                if (accepted) "Accepted partial body: $bytes/$targetBytes bytes (>50%); read ended: $readFailure"
                else readFailure
            )
        } finally {
            call?.let { activeDownloadCall.compareAndSet(it, null) }
            runCatching { call?.cancel() }
            closeHttpClient(client)
        }
    }

    private fun recordHealthFailure(detail: String) {
        synchronized(this) {
            healthFailureDetails = listOf(healthFailureDetails, detail)
                .filter { it.isNotBlank() }.joinToString(" | ").take(1200)
        }
    }

    private fun elapsedMs(startedNs: Long): Long =
        ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)

    private fun requireNetworkReady() {
        check(isNetworkReady()) {
            "direct network is no longer bound and verified; test aborted fail-closed"
        }
    }

    private fun requireNetworkBindingReady() {
        check(isNetworkBindingReady()) {
            "direct network binding changed or was lost; download aborted fail-closed"
        }
    }
}
