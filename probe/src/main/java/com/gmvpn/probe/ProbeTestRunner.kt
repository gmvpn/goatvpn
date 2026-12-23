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
 * Runs real sing-box-backed Health and Speed checks.
 *
 * The Probe process must already be bound to the verified direct network.
 * No request is allowed to use Android's default route unless the network
 * binding is still verified immediately before the request.
 */
class ProbeTestRunner(
    context: Context,
    private val isNetworkReady: () -> Boolean,
    private val isNetworkBindingReady: () -> Boolean = isNetworkReady
) {
    private val appContext = context.applicationContext
    private val coreExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "GMVPN-Probe-Core").apply { isDaemon = true } }
    private val corePoisoned: Boolean get() = PROCESS_CORE_POISONED.get()
    @Volatile private var healthFailureDetails: String = ""
    private val activeDownloadCall = AtomicReference<Call?>(null)
    private val singBoxCore = SingBoxProbeCore(appContext)
    private val xrayProbeCore = XrayProbeCore(appContext)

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

    private data class CoreSession(val port: Int, val engine: String, val singBoxRuntime: SingBoxProbeCore.Session? = null)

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
        private const val HARD_CONFIG_TIMEOUT_SECONDS = 120L
        private const val DOWNLOAD_CLOUDFLARE =
            "https://speed.cloudflare.com/__down?bytes=262144"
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
            ProbeCrashLog.mark(appContext, "RUNNER_TIMEOUT type=$normalizedType; cancelling active RPC and requesting orderly sing-box stop")
            cancelActiveDownload("per-config timeout")
            task.cancel(true)
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Per-config Health+Speed hard timeout reached; sing-box shutdown requested"
            )
        } catch (_: InterruptedException) {
            ProbeCrashLog.mark(appContext, "RUNNER_INTERRUPTED type=$normalizedType; shutdown verification delegated to core worker")
            cancelActiveDownload("caller interrupted")
            task.cancel(true)
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Probe stage was interrupted; sing-box shutdown requested"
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
     * The same SOCKS listener is reused; sing-box is shut down once at the end.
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
            ProbeCrashLog.mark(appContext, "RUNNER_COMBINED_TIMEOUT; cancelling active RPC and requesting orderly sing-box stop")
            cancelActiveDownload("combined test timeout")
            task.cancel(true)
            CombinedResult(
                inconclusive("HEALTH", "Per-config Health+Speed hard timeout reached; sing-box shutdown requested"),
                null, null, null
            )
        } catch (_: InterruptedException) {
            ProbeCrashLog.mark(appContext, "RUNNER_COMBINED_INTERRUPTED; shutdown verification delegated to core worker")
            cancelActiveDownload("combined caller interrupted")
            task.cancel(true)
            CombinedResult(
                inconclusive("HEALTH", "Probe stage was interrupted; sing-box shutdown requested"),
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
            core = startCore(shareLink)
            ProbeCrashLog.mark(appContext, "CORE_TEST_READY id=$diagnosticId engine=${core.engine} port=${core.port}")
            requireNetworkReady()
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_STARTED id=$diagnosticId port=${core.port}")
            val healthResult = runHealth(core.port, diagnosticId)
            health = healthResult
            healthDurationMs = elapsedSinceMs(healthStartedNs)
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_FINISHED id=$diagnosticId status=${healthResult.status} ttfbMs=${healthResult.ttfbMs} bytes=${healthResult.bytesRead} speedKbps=${healthResult.speedKbps} reason=${healthResult.reason?.take(400)}")

            // Health and Speed are independent measurements. A failed Health
            // endpoint must not hide whether the proxy can transfer data from
            // the speed targets; keep the same core session and record both.
            requireNetworkReady()
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
            if (remainingMs > 0L) {
                val speedStartedNs = System.nanoTime()
                try {
                    ProbeCrashLog.mark(
                        appContext,
                        "SPEED_STAGE_STARTED port=${core.port} healthStatus=${healthResult.status} independent=true"
                    )
                    speed = runSpeed(core)
                    ProbeCrashLog.mark(appContext, "SPEED_STAGE_FINISHED status=${speed?.status} target=${speed?.selectedTarget} bytes=${speed?.bytesRead} speedKbps=${speed?.speedKbps} ttfbMs=${speed?.ttfbMs} reason=${speed?.reason?.take(400)}")
                } finally {
                    speedDurationMs = elapsedSinceMs(speedStartedNs)
                }
            } else {
                speed = inconclusive("SPEED", "Per-config 120-second timeout; Speed stage not started")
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
            } else if (health?.status == "PASS" && speed == null) {
                speed = inconclusive(
                    "SPEED",
                    ProbeFailureClassifier.explain(error.message ?: error.javaClass.simpleName)
                )
                if (speedDurationMs == null) speedDurationMs = 0L
            }
        }

        if (core != null && !stopCore(core)) {
            PROCESS_CORE_POISONED.set(true)
            ProbeCrashLog.mark(appContext, "CORE_SHUTDOWN_UNVERIFIED port=${core.port}; runner poisoned")
            val shutdownReason = "native core shutdown could not be verified; further tests are blocked"
            health = health?.copy(
                status = "INCONCLUSIVE",
                reason = listOfNotNull(health?.reason, shutdownReason).joinToString("; ")
            )
            speed = speed?.copy(
                status = "INCONCLUSIVE",
                reason = listOfNotNull(speed?.reason, shutdownReason).joinToString("; ")
            )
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

    fun shutdownAndAwait() {
        ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_BEGIN poisoned=$corePoisoned executorShutdown=${coreExecutor.isShutdown}")
        cancelActiveDownload("runner shutdown")
        // Let the active core task finish its stopCore() verification without
        // injecting a second interrupt into the native shutdown sequence.
        coreExecutor.shutdown()
        try {
            if (!coreExecutor.awaitTermination(15, TimeUnit.SECONDS)) {
                ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_GRACE_TIMEOUT; forcing executor interruption")
                coreExecutor.shutdownNow()
                if (!coreExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                    PROCESS_CORE_POISONED.set(true)
                    ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_UNVERIFIED executorDidNotTerminate=true")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            PROCESS_CORE_POISONED.set(true)
            ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_WAITER_INTERRUPTED")
        }
        ProbeCrashLog.mark(appContext, "RUNNER_SHUTDOWN_TERMINATED=${coreExecutor.isTerminated} poisoned=$corePoisoned")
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
                "Previous sing-box shutdown could not be verified; refusing to start another core"
            )
        }

        var core: CoreSession? = null
        var result: Result
        try {
            Log.i(TAG, "PROBE_TEST_START type=$normalizedType")
            ProbeCrashLog.mark(appContext, "CORE_TEST_START id=$diagnosticId type=$normalizedType combined=false")
            core = startCore(shareLink)
            ProbeCrashLog.mark(appContext, "CORE_TEST_READY id=$diagnosticId engine=${core.engine} port=${core.port}")
            requireNetworkReady()
            result = if (normalizedType == "HEALTH") {
                runHealth(core.port, diagnosticId)
            } else {
                runSpeed(core)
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

        if (core != null && !stopCore(core)) {
            PROCESS_CORE_POISONED.set(true)
            result = result.copy(
                status = "INCONCLUSIVE",
                reason = listOfNotNull(
                    result.reason,
                    "sing-box shutdown could not be verified; further tests are blocked"
                ).joinToString("; ")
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


    private fun runSpeed(core: CoreSession): Result {
        if (core.engine == "sing-box") {
            val runtime = core.singBoxRuntime
                ?: return inconclusive("SPEED", "Sing-box runtime handle is missing for native speed test")
            return runSingBoxNativeSpeed(runtime)
        }
        return runSpeedViaSocks(core.port)
    }

    /**
     * Hiddify-compatible native speed test for Sing-box only. The Go libbox
     * method calls the selected Outbound.DialContext directly; Xray retains
     * its existing SOCKS-based measurement path below.
     */
    private fun runSingBoxNativeSpeed(runtime: SingBoxProbeCore.Session): Result {
        requireNetworkReady()
        requireNetworkBindingReady()
        val targetBytes = ProbeSpeedPolicy.SINGBOX_PROXY_TARGET_BYTES
        ProbeCrashLog.mark(
            appContext,
            "SINGBOX_SPEED_STAGE_START route=NATIVE_OUTBOUND outbound=${runtime.outboundTag} " +
                "target=CLOUDFLARE targetBytes=$targetBytes timeoutMs=${ProbeSpeedPolicy.hiddifyTimeoutMillis(targetBytes)}"
        )
        val networkLost = java.util.concurrent.atomic.AtomicBoolean(false)
        val networkGuard = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "GMVPN-Probe-SingBox-NetworkGuard").apply { isDaemon = true }
        }
        val networkGuardTask = networkGuard.scheduleAtFixedRate({
            try {
                if (!isNetworkBindingReady() && networkLost.compareAndSet(false, true)) {
                    ProbeCrashLog.mark(
                        appContext,
                        "SINGBOX_NATIVE_SPEED_ABORT reason=selected-direct-network-binding-changed"
                    )
                    singBoxCore.abortSpeedTest(runtime)
                }
            } catch (error: Throwable) {
                if (networkLost.compareAndSet(false, true)) {
                    ProbeCrashLog.mark(
                        appContext,
                        "SINGBOX_NATIVE_SPEED_ABORT reason=network-guard-error type=${error.javaClass.simpleName}"
                    )
                    singBoxCore.abortSpeedTest(runtime)
                }
            }
        }, 250L, 250L, TimeUnit.MILLISECONDS)
        var primary: SingBoxProbeCore.NativeSpeedMeasurement? = null
        var nativeError: Exception? = null
        try {
            primary = singBoxCore.downloadSpeedTest(runtime, targetBytes)
        } catch (error: Exception) {
            nativeError = error
        } finally {
            networkGuardTask.cancel(true)
            networkGuard.shutdownNow()
        }
        if (networkLost.get()) {
            return inconclusive("SPEED", "Selected direct network changed during native Sing-box download; measurement discarded")
        }
        if (nativeError != null) {
            val message = nativeError.message ?: nativeError.javaClass.simpleName
            ProbeCrashLog.mark(
                appContext,
                "SINGBOX_NATIVE_SPEED_CALL_FAILED outbound=${runtime.outboundTag} " +
                    "errorType=${nativeError.javaClass.simpleName} reason=${message.take(300)}"
            )
            if (message.contains("NATIVE_SPEED_API_UNAVAILABLE") ||
                message.contains("NATIVE_SPEED_LOCAL_ERROR") ||
                message.contains("NATIVE_SPEED_EMPTY_RESULT")
            ) {
                return inconclusive("SPEED", message)
            }
            return singBoxSpeedFailure(
                bytes = 0L,
                speedKbps = null,
                ttfbMs = null,
                reason = message
            )
        }
        val measured = primary
            ?: return inconclusive("SPEED", "Native Sing-box speed test returned no measurement")
        val speedKbps = measured.speedBytesPerSecond.takeIf { it > 0.0 }?.div(1000.0)
        ProbeCrashLog.mark(
            appContext,
            "SPEED_TARGET_RESULT target=CLOUDFLARE route=NATIVE_OUTBOUND complete=${measured.complete} " +
                "bytes=${measured.bytesRead}/$targetBytes speedKbps=$speedKbps ttfbMs=${measured.ttfbMs} " +
                "transferMs=${measured.transferMs} status=${measured.statusCode} " +
                "warmupBytes=${measured.warmupBytes} countedBytes=${measured.countedBytes} " +
                "timeoutMs=${measured.timeoutMs} reason=${measured.error?.take(300)}"
        )
        if (measured.complete && measured.bytesRead > 0L) {
            val partialNote = if (measured.bytesRead < targetBytes) {
                "Accepted partial transfer: ${measured.bytesRead}/$targetBytes bytes (>50%)"
            } else null
            return Result(
                "SPEED", "PASS", null, "CLOUDFLARE", speedKbps, null,
                speedKbps, null, measured.bytesRead, measured.ttfbMs, partialNote
            )
        }
        return singBoxSpeedFailure(
            bytes = measured.bytesRead,
            speedKbps = speedKbps,
            ttfbMs = measured.ttfbMs.takeIf { it > 0L },
            reason = measured.error ?: "Native Cloudflare transfer ended without a complete response"
        )
    }

    private fun singBoxSpeedFailure(
        bytes: Long,
        speedKbps: Double?,
        ttfbMs: Long?,
        reason: String
    ): Result {
        requireNetworkReady()
        requireNetworkBindingReady()
        val directPrimary = download(DOWNLOAD_CLOUDFLARE, DIRECT_SPEED_BYTES, null)
        val direct = if (directPrimary.complete) directPrimary else {
            val alternate = download(DOWNLOAD_CACHEFLY, DIRECT_SPEED_BYTES, null, useRange = true)
            if (alternate.complete ||
                (alternate.speedKbps ?: 0.0) > (directPrimary.speedKbps ?: 0.0)
            ) alternate else directPrimary
        }
        val directHealthy = direct.complete
        val status = if (directHealthy) "FAIL" else "INCONCLUSIVE"
        ProbeCrashLog.mark(
            appContext,
            "SINGBOX_SPEED_DIRECT_CONTROL directControlPassed=$directHealthy directBytes=${direct.bytes} " +
                "directSpeedKbps=${direct.speedKbps} proxyBytes=$bytes proxySpeedKbps=$speedKbps"
        )
        return Result(
            type = "SPEED",
            status = status,
            directHealthy = directHealthy,
            selectedTarget = if (bytes > 0L) "CLOUDFLARE" else null,
            speedKbps = speedKbps,
            directSpeedKbps = direct.speedKbps,
            target1SpeedKbps = speedKbps,
            target2SpeedKbps = null,
            bytesRead = bytes,
            ttfbMs = ttfbMs ?: direct.ttfbMs,
            reason = if (directHealthy) {
                "Native Sing-box Cloudflare download did not exceed 50% while direct download control passed: $reason"
            } else {
                "Native Sing-box Cloudflare download did not exceed 50%; direct download control also failed: $reason"
            }
        )
    }

    private fun runSpeedViaSocks(port: Int): Result {
        val socksHandshakeReady = isSocksReady(port)
        ProbeCrashLog.mark(appContext, "SOCKS_LOCAL_HANDSHAKE stage=speed port=$port passed=$socksHandshakeReady")
        if (!socksHandshakeReady) return Result(
            "SPEED", "INCONCLUSIVE", null, null, null, null, null, null, 0, null,
            "LOCAL_SOCKS_HANDSHAKE_FAILED: local SOCKS5 greeting failed; remote download was not tested"
        )
        val primary = download(DOWNLOAD_CLOUDFLARE, PROXY_SPEED_BYTES, port)
        Log.i(TAG, "PROBE_SPEED_TARGET_RESULT target=CLOUDFLARE complete=${primary.complete} bytes=${primary.bytes} speedKbps=${primary.speedKbps} ttfbMs=${primary.ttfbMs} reason=${primary.reason}")
        ProbeCrashLog.mark(appContext, "SPEED_TARGET_RESULT target=CLOUDFLARE complete=${primary.complete} bytes=${primary.bytes}/$PROXY_SPEED_BYTES speedKbps=${primary.speedKbps} ttfbMs=${primary.ttfbMs} transferMs=${primary.transferMs} reason=${primary.reason?.take(350)}")
        if (primary.complete) {
            return Result(
                "SPEED", "PASS", null, "CLOUDFLARE", primary.speedKbps, null,
                primary.speedKbps, null, primary.bytes, primary.ttfbMs, null
            )
        }

        requireNetworkReady()
        val secondary = download(DOWNLOAD_CACHEFLY, PROXY_SPEED_BYTES, port, useRange = true)
        Log.i(TAG, "PROBE_SPEED_TARGET_RESULT target=CACHEFLY complete=${secondary.complete} bytes=${secondary.bytes} speedKbps=${secondary.speedKbps} ttfbMs=${secondary.ttfbMs} reason=${secondary.reason}")
        ProbeCrashLog.mark(appContext, "SPEED_TARGET_RESULT target=CACHEFLY complete=${secondary.complete} bytes=${secondary.bytes}/$PROXY_SPEED_BYTES speedKbps=${secondary.speedKbps} ttfbMs=${secondary.ttfbMs} transferMs=${secondary.transferMs} reason=${secondary.reason?.take(350)}")
        if (secondary.complete) {
            return Result(
                "SPEED", "PASS", null, "CACHEFLY", secondary.speedKbps, null,
                primary.speedKbps, secondary.speedKbps,
                secondary.bytes, secondary.ttfbMs,
                if (secondary.bytes < PROXY_SPEED_BYTES) "CacheFly accepted partial transfer: ${secondary.bytes}/$PROXY_SPEED_BYTES bytes (>50%)"
                else "Cloudflare did not complete; CacheFly completed the speed test"
            )
        }

        // Both proxy speed targets failed, so always attempt an independent
        // direct-network speed measurement. The direct result is diagnostic
        // only and must never turn a failed proxy speed test into PASS.
        ProbeCrashLog.mark(appContext, "DIRECT_CONTROL_START bytes=$DIRECT_SPEED_BYTES policy=more-than-50-percent")
        // Direct control uses the same URL and exact byte target as the best
        // observed proxy target; the alternate endpoint is also measured at 256 KiB.
        val directTargetUrl = if ((primary.speedKbps ?: 0.0) >= (secondary.speedKbps ?: 0.0)) {
            DOWNLOAD_CLOUDFLARE
        } else {
            DOWNLOAD_CACHEFLY
        }
        val directPrimary = download(
            directTargetUrl, DIRECT_SPEED_BYTES, null,
            useRange = directTargetUrl == DOWNLOAD_CACHEFLY
        )
        val alternateDirectUrl = if (directTargetUrl == DOWNLOAD_CLOUDFLARE) DOWNLOAD_CACHEFLY else DOWNLOAD_CLOUDFLARE
        val direct = if (directPrimary.complete) {
            directPrimary
        } else {
            val alternate = download(
                alternateDirectUrl, DIRECT_SPEED_BYTES, null,
                useRange = alternateDirectUrl == DOWNLOAD_CACHEFLY
            )
            if (alternate.complete ||
                (alternate.speedKbps ?: 0.0) > (directPrimary.speedKbps ?: 0.0)
            ) alternate else directPrimary
        }
        val directHealthy = direct.complete
        ProbeCrashLog.mark(appContext, "DIRECT_CONTROL_RESULT passed=$directHealthy speedKbps=${direct.speedKbps} bytes=${direct.bytes} ttfbMs=${direct.ttfbMs} reason=${direct.reason?.take(350)}")
        val partialSpeed = listOfNotNull(primary.speedKbps, secondary.speedKbps).maxOrNull()
        val selected = if (directHealthy) "FAIL" else "INCONCLUSIVE"
        return Result(
            type = "SPEED",
            status = selected,
            directHealthy = directHealthy,
            selectedTarget = when {
                partialSpeed == null -> null
                primary.speedKbps != null && primary.speedKbps == partialSpeed -> "CLOUDFLARE"
                else -> "CACHEFLY"
            },
            speedKbps = partialSpeed,
            directSpeedKbps = direct.speedKbps,
            target1SpeedKbps = primary.speedKbps,
            target2SpeedKbps = secondary.speedKbps,
            bytesRead = if ((primary.speedKbps ?: 0.0) >= (secondary.speedKbps ?: 0.0)) primary.bytes else secondary.bytes,
            ttfbMs = when {
                partialSpeed == null -> direct.ttfbMs
                primary.speedKbps != null && primary.speedKbps == partialSpeed -> primary.ttfbMs
                else -> secondary.ttfbMs
            },
            reason = when {
                partialSpeed != null && listOfNotNull(primary.reason, secondary.reason)
                    .any { it.contains("5-second download window elapsed") } ->
                    "5-second download window elapsed; partial throughput retained: ${partialSpeed} KB/s; " +
                        if (selected == "INCONCLUSIVE") {
                            "direct download control did not exceed 50%"
                        } else {
                            "direct download control passed (>50%)"
                        }
                selected == "INCONCLUSIVE" ->
                    "Proxy targets did not exceed 50% and direct download control did not pass: ${direct.reason}"
                else ->
                    "Neither proxy target exceeded 50% while direct download control passed; " +
                        "Cloudflare=${primary.bytes}/${PROXY_SPEED_BYTES} bytes, ${primary.speedKbps} KB/s (${primary.reason}); " +
                        "CacheFly=${secondary.bytes}/${PROXY_SPEED_BYTES} bytes, ${secondary.speedKbps} KB/s (${secondary.reason})"
            }
        )
    }

    /**
     * Engine routing is capability-based:
     * - sing-box is the preferred runtime whenever the GM descriptor can be
     *   rendered and validated.
     * - libXray is used only when the link cannot be represented by the current
     *   GM/sing-box adapter. Native startup failures are never retried in Xray.
     */
    private fun startCore(shareLink: String): CoreSession {
        requireNetworkReady()
        val inputHash = MessageDigest.getInstance("SHA-256")
            .digest(shareLink.toByteArray()).joinToString("") { "%02x".format(it) }
        ProbeCrashLog.mark(appContext, "CORE_INPUT_ANALYSIS_BEGIN chars=${shareLink.length} sha256=$inputHash")

        // Native JSON is classified by its outbound schema, not by filename
        // or a brittle first-field assumption. Both full configs and single
        // outbound documents are supported.
        val normalizedShareText = SubscriptionTextNormalizer.decode(shareLink)
        val wireGuardConfig = WireGuardConfigParser.parse(normalizedShareText)
        val yamlOrClashConfig = if (wireGuardConfig == null) ClashYamlParser.parse(normalizedShareText) else null
        val extendedSingBoxConfig = if (wireGuardConfig == null && yamlOrClashConfig == null)
            com.gmvpn.engine.SingBoxSubscriptionAdapter.parse(normalizedShareText) else null
        val extendedXrayConfig = if (wireGuardConfig == null && yamlOrClashConfig == null && extendedSingBoxConfig == null)
            ExtendedXrayUriParser.parse(normalizedShareText) else null
        val nativeConfigText = wireGuardConfig ?: yamlOrClashConfig ?: extendedSingBoxConfig ?: extendedXrayConfig ?: normalizedShareText
        val nativeConfig = NativeConfigClassifier.classify(nativeConfigText)
        ProbeCrashLog.mark(
            appContext,
            "CORE_INPUT_CLASSIFIED decodedChars=${normalizedShareText.length} wireGuard=${wireGuardConfig != null} yamlOrClash=${yamlOrClashConfig != null} " +
                "singBoxAdapter=${extendedSingBoxConfig != null} xrayAdapter=${extendedXrayConfig != null} nativeKind=${nativeConfig?.kind ?: "SHARE_URI_OR_UNKNOWN"}"
        )
        if (nativeConfig?.kind == NativeConfigClassifier.Kind.SING_BOX) {
            ProbeCrashLog.mark(appContext, "ENGINE_ROUTE selected=sing-box mode=native-json")
            val runtime = singBoxCore.startRawConfig(nativeConfigText)
            val session = CoreSession(runtime.port, "sing-box", runtime)
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (System.nanoTime() < deadline) {
                    requireNetworkReady()
                    if (isSocksReady(session.port)) {
                        ProbeCrashLog.mark(appContext, "CORE_READY engine=sing-box mode=native-json port=${session.port}")
                        return session
                    }
                    Thread.sleep(100L)
                }
                throw IllegalStateException("sing-box native JSON SOCKS listener did not become ready")
            } catch (error: Exception) {
                if (!stopCore(session)) {
                    PROCESS_CORE_POISONED.set(true)
                    throw IllegalStateException("sing-box native JSON startup failed and shutdown is unconfirmed", error)
                }
                throw error
            }
        }
        if (nativeConfig?.kind == NativeConfigClassifier.Kind.XRAY) {
            ProbeCrashLog.mark(appContext, "ENGINE_ROUTE selected=xray mode=native-json")
            val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val boundNetwork = connectivity.boundNetworkForProcess
                ?: throw IllegalStateException("Probe has no process-bound direct Network for Xray JSON")
            val runtime = xrayProbeCore.startRawConfig(nativeConfigText, boundNetwork)
            val session = CoreSession(runtime.port, "xray")
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (System.nanoTime() < deadline) {
                    requireNetworkReady()
                    if (isSocksReady(session.port)) {
                        ProbeCrashLog.mark(appContext, "CORE_READY engine=xray mode=native-json port=${session.port}")
                        return session
                    }
                    Thread.sleep(100L)
                }
                throw IllegalStateException("Xray native JSON SOCKS listener did not become ready")
            } catch (error: Exception) {
                if (!stopCore(session)) {
                    PROCESS_CORE_POISONED.set(true)
                    throw IllegalStateException("Xray native JSON startup failed and shutdown is unconfirmed", error)
                }
                throw error
            }
        }
        var descriptor: Map<String, Any?>? = null
        var audit: ProbeEngineShadow.Audit? = null
        var singBoxCapabilityFailure: String? = null
        // Keep the locally decoded VMess outbound for lossless Xray fallback.
        val legacyVmessOutbound = runCatching {
            LegacyVmessDecoder.buildLegacyVmessOutbound(normalizedShareText)
        }.onFailure { error ->
            ProbeCrashLog.mark(appContext, "LEGACY_VMESS_DECODE_FAILED type=${error.javaClass.simpleName} message=${(error.message ?: "").take(120)}")
        }.getOrNull()

        try {
            descriptor = if (legacyVmessOutbound != null) {
                ProbeEngineShadow.descriptorFromParserOutbound(legacyVmessOutbound)
            } else {
                ShareLinkParser.parseDescriptor(LegacyVmessDecoder.normalizeShareText(normalizedShareText))
            }
            audit = ProbeEngineShadow.auditDescriptor(descriptor)
            ProbeCrashLog.mark(
                appContext,
                "ENGINE_CAPABILITY_CHECK engine=sing-box protocol=${descriptor["protocol"]} status=${audit.status} code=${audit.errorCode ?: "none"} field=${audit.errorField ?: "none"}"
            )
            if (audit.status != "RENDERED") {
                singBoxCapabilityFailure = "${audit.errorCode ?: audit.status}:${audit.errorField ?: "unknown"}"
            }
        } catch (error: Exception) {
            // Parsing is a local capability check. Let the Xray converter make
            // an independent attempt; conversion errors remain INCONCLUSIVE.
            singBoxCapabilityFailure = error.javaClass.simpleName + ":" +
                (error.message ?: "sing-box adapter rejected the link").take(160)
            ProbeCrashLog.mark(
                appContext,
                "ENGINE_CAPABILITY_CHECK engine=sing-box status=UNAVAILABLE errorType=${error.javaClass.simpleName}"
            )
        }

        if (descriptor != null && audit?.status == "RENDERED") {
            try {
                singBoxCore.validateDescriptor(descriptor)
            } catch (error: Exception) {
                singBoxCapabilityFailure = "LIBBOX_CONFIG_REJECTED:" + error.javaClass.simpleName
                ProbeCrashLog.mark(
                    appContext,
                    "ENGINE_CAPABILITY_CHECK engine=sing-box status=CONFIG_REJECTED errorType=${error.javaClass.simpleName}"
                )
                descriptor = null
            }
        }

        if (descriptor != null && audit?.status == "RENDERED") {
            val d = descriptor
            val realityKey = d["publicKey"]?.toString()
            val realityKeyFingerprint = if (realityKey.isNullOrBlank()) "none" else
                MessageDigest.getInstance("SHA-256").digest(realityKey.toByteArray(Charsets.UTF_8))
                    .take(6).joinToString("") { "%02x".format(it) }
            val realityShortIdLength = d["shortId"]?.toString()?.length ?: 0
            ProbeCrashLog.mark(
                appContext,
                "GM_ENGINE_RENDER status=RENDERED protocol=${d["protocol"]} engineVersion=1.14.9 " +
                    "realityKeyFingerprint=$realityKeyFingerprint realityShortIdLength=$realityShortIdLength"
            )
            var session: CoreSession? = null
            try {
                val runtime = singBoxCore.start(d)
                session = CoreSession(runtime.port, "sing-box", runtime)
                ProbeCrashLog.mark(appContext, "CORE_START_REQUEST engine=sing-box port=${session.port} protocol=${d["protocol"]}")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (System.nanoTime() < deadline) {
                    requireNetworkReady()
                    if (isSocksReady(session.port)) {
                        ProbeCrashLog.mark(appContext, "CORE_READY engine=sing-box port=${session.port}")
                        return session
                    }
                    Thread.sleep(100L)
                }
                throw IllegalStateException("sing-box did not open a working SOCKS5 listener on port ${session.port}")
            } catch (error: Exception) {
                if (session != null && !stopCore(session)) {
                    PROCESS_CORE_POISONED.set(true)
                    throw IllegalStateException("sing-box startup failed and native shutdown is unconfirmed; Xray fallback is unsafe", error)
                }
                singBoxCapabilityFailure = "LIBBOX_RUNTIME_START_FAILED:" +
                    error.javaClass.simpleName + ":" + (error.message ?: "no SOCKS listener").take(180)
                ProbeCrashLog.mark(
                    appContext,
                    "ENGINE_RUNTIME_FALLBACK engine=sing-box status=FAILED cleanupVerified=${session == null || !isSocksReady(session.port)} " +
                        "reason=${singBoxCapabilityFailure?.take(240)}"
                )
            }
        }

        ProbeCrashLog.mark(
            appContext,
            "ENGINE_FALLBACK_REQUEST from=sing-box to=xray reason=${singBoxCapabilityFailure ?: "descriptor-not-renderable"}"
        )
        requireNetworkReady()
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val boundNetwork = connectivity.boundNetworkForProcess
            ?: throw IllegalStateException("Probe has no process-bound direct Network for Xray fallback")
        val xraySession = if (legacyVmessOutbound != null) {
            // The local decoder carries two Probe-only adapter hints which
            // are not fields in native Xray JSON. Strip them before handing
            // the outbound to libXray; preserve all protocol settings.
            val nativeXrayOutbound = JSONObject(legacyVmessOutbound.toString()).apply {
                remove("transportAlpnOverride")
                remove("transportHttpMethod")
            }
            val rawXrayConfig = JSONObject()
                .put("log", JSONObject().put("loglevel", "warning"))
                .put("outbounds", org.json.JSONArray().put(nativeXrayOutbound))
                .toString()
            ProbeCrashLog.mark(appContext, "XRAY_FALLBACK_SOURCE local-legacy-vmess-json outboundCount=1")
            xrayProbeCore.startRawConfig(rawXrayConfig, boundNetwork)
        } else {
            xrayProbeCore.start(normalizedShareText, boundNetwork)
        }
        val session = CoreSession(xraySession.port, "xray")
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                requireNetworkReady()
                if (isSocksReady(session.port)) {
                    ProbeCrashLog.mark(appContext, "CORE_READY engine=xray port=${session.port}")
                    return session
                }
                Thread.sleep(100L)
            }
            throw IllegalStateException("Xray did not open a working SOCKS5 listener on port ${session.port}")
        } catch (error: Exception) {
            if (!stopCore(session)) {
                PROCESS_CORE_POISONED.set(true)
                throw IllegalStateException("Xray startup failed and native shutdown is unconfirmed", error)
            }
            throw error
        }
    }

    private fun stopCore(session: CoreSession): Boolean {
        val interruptedBeforeStop = Thread.interrupted()
        ProbeCrashLog.mark(
            appContext,
            "CORE_STOP_REQUEST engine=${session.engine} port=${session.port} interruptedBeforeStop=$interruptedBeforeStop"
        )
        return try {
            val closeRequested = when (session.engine) {
                "sing-box" -> session.singBoxRuntime?.let { singBoxCore.stop(it) } ?: false
                "xray" -> xrayProbeCore.stop()
                else -> false
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline && isSocksReady(session.port)) {
                Thread.sleep(100L)
            }
            val stopped = closeRequested && !isSocksReady(session.port)
            ProbeCrashLog.mark(appContext, "CORE_STOP_VERIFICATION engine=${session.engine} port=${session.port} stopped=$stopped")
            if (!stopped) Log.e(TAG, "CORE_STOP_UNVERIFIED engine=${session.engine} port=${session.port}")
            stopped
        } catch (error: Exception) {
            ProbeCrashLog.recordException(appContext, "CORE_STOP_FAILED engine=${session.engine} port=${session.port}", error)
            false
        }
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
     * a later response/body timeout; native sing-box dial errors remain in the
     * redacted SINGBOX_NATIVE diagnostic stream.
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
