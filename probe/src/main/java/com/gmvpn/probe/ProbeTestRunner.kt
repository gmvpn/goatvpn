package com.gmvpn.probe

import android.content.Context
import android.util.Log
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * Runs real Xray-backed Health and Speed checks.
 *
 * The Probe process must already be bound to the verified IranCell network.
 * No request is allowed to use Android's default route unless the cellular
 * binding is still verified immediately before the request.
 */
class ProbeTestRunner(
    context: Context,
    private val isCellularReady: () -> Boolean,
    private val isCellularBindingReady: () -> Boolean = isCellularReady
) {
    private val appContext = context.applicationContext
    private val coreExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "GMVPN-Probe-Xray-Core").apply { isDaemon = true } }
    private val corePoisoned: Boolean get() = PROCESS_CORE_POISONED.get()
    @Volatile private var healthFailureDetails: String = ""
    private val activeDownloadOperationId = AtomicReference<String?>(null)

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
        val reason: String?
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

    private data class CoreSession(val port: Int)

    companion object {
        private const val TAG = "GMVPNProbeRunner"
        private val PROCESS_CORE_POISONED = java.util.concurrent.atomic.AtomicBoolean(false)
        private val PROCESS_CORE_LOCK = ReentrantLock()
        private const val API_VERSION = 3
        private const val HEALTH_BYTES = 8L * 1024L
        private const val PROXY_SPEED_BYTES = 256L * 1024L
        private const val DIRECT_SPEED_BYTES = 128L * 1024L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val HEALTH_CONNECT_TIMEOUT_MS = 3_000
        private const val RESPONSE_TIMEOUT_MS = 5_000
        private const val TRANSFER_TIMEOUT_MS = 12_000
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
            ProbeCrashLog.mark(appContext, "RUNNER_TIMEOUT type=$normalizedType; cancelling active RPC and requesting orderly Xray stop")
            cancelActiveDownloadRpc("per-config timeout")
            task.cancel(true)
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Per-config Health+Speed hard timeout reached; Xray shutdown requested"
            )
        } catch (_: InterruptedException) {
            ProbeCrashLog.mark(appContext, "RUNNER_INTERRUPTED type=$normalizedType; shutdown verification delegated to core worker")
            cancelActiveDownloadRpc("caller interrupted")
            task.cancel(true)
            Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Probe stage was interrupted; Xray shutdown requested"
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
     * Runs Health and (only after Health PASS) Speed through one Xray session.
     * The same SOCKS listener is reused; Xray is shut down once at the end.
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
            ProbeCrashLog.mark(appContext, "RUNNER_COMBINED_TIMEOUT; cancelling active RPC and requesting orderly Xray stop")
            cancelActiveDownloadRpc("combined test timeout")
            task.cancel(true)
            CombinedResult(
                inconclusive("HEALTH", "Per-config Health+Speed hard timeout reached; Xray shutdown requested"),
                null, null, null
            )
        } catch (_: InterruptedException) {
            ProbeCrashLog.mark(appContext, "RUNNER_COMBINED_INTERRUPTED; shutdown verification delegated to core worker")
            cancelActiveDownloadRpc("combined caller interrupted")
            task.cancel(true)
            CombinedResult(
                inconclusive("HEALTH", "Probe stage was interrupted; Xray shutdown requested"),
                null, null, null
            )
        } catch (error: Exception) {
            CombinedResult(
                inconclusive("HEALTH", "Probe stage worker failed: " +
                    error.javaClass.simpleName + ": " + error.message.orEmpty()),
                null, null, null
            )
        }
    }

    private fun runHealthAndSpeedInternal(
        shareLink: String,
        timeoutMillis: Long
    ): CombinedResult {
        require(shareLink.isNotBlank()) { "Paste a proxy share link first" }
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        requireCellularReady()
        if (corePoisoned) {
            return CombinedResult(
                inconclusive("HEALTH", "Previous Xray shutdown could not be verified; refusing to start another core"),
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
            ProbeCrashLog.mark(appContext, "CORE_TEST_START combined=true")
            core = startXray(shareLink)
            requireCellularReady()
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_STARTED port=${core.port}")
            val healthResult = runHealth(core.port)
            health = healthResult
            healthDurationMs = elapsedSinceMs(healthStartedNs)
            ProbeCrashLog.mark(appContext, "HEALTH_STAGE_FINISHED status=${healthResult.status} ttfbMs=${healthResult.ttfbMs} bytes=${healthResult.bytesRead} speedKbps=${healthResult.speedKbps} reason=${healthResult.reason?.take(400)}")

            if (healthResult.status == "PASS") {
                requireCellularReady()
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs > 0L) {
                    val speedStartedNs = System.nanoTime()
                    try {
                        ProbeCrashLog.mark(appContext, "SPEED_STAGE_STARTED port=${core.port}")
                        speed = runSpeed(core.port)
                        ProbeCrashLog.mark(appContext, "SPEED_STAGE_FINISHED status=${speed?.status} target=${speed?.selectedTarget} bytes=${speed?.bytesRead} speedKbps=${speed?.speedKbps} ttfbMs=${speed?.ttfbMs} reason=${speed?.reason?.take(400)}")
                    } finally {
                        speedDurationMs = elapsedSinceMs(speedStartedNs)
                    }
                } else {
                    speed = inconclusive("SPEED", "Per-config 120-second timeout; Speed stage not started")
                    speedDurationMs = 0L
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "PROBE_COMBINED_TEST_ERROR", error)
            ProbeCrashLog.mark(appContext, "PROBE_COMBINED_TEST_ERROR type=${error.javaClass.simpleName} message=${error.message.orEmpty().replace(shareLink, "[redacted]").take(400)}")
            if (health == null) {
                health = inconclusive(
                    "HEALTH",
                    error.javaClass.simpleName + ": " + error.message.orEmpty()
                )
                if (healthDurationMs == null) healthDurationMs = elapsedSinceMs(healthStartedNs)
            } else if (health?.status == "PASS" && speed == null) {
                speed = inconclusive(
                    "SPEED",
                    error.javaClass.simpleName + ": " + error.message.orEmpty()
                )
                if (speedDurationMs == null) speedDurationMs = 0L
            }
        }

        if (core != null && !stopXray(core)) {
            PROCESS_CORE_POISONED.set(true)
            ProbeCrashLog.mark(appContext, "CORE_SHUTDOWN_UNVERIFIED port=${core.port}; runner poisoned")
            val shutdownReason = "Xray shutdown could not be verified; further tests are blocked"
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
        ProbeCrashLog.mark(appContext, "COMBINED_RESULT health=${finalHealth.status} speed=${speed?.status ?: "SKIPPED"} healthMs=${healthDurationMs ?: -1L} speedMs=${speedDurationMs ?: -1L} healthReason=${finalHealth.reason?.take(400)} speedReason=${speed?.reason?.take(400)}")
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
        cancelActiveDownloadRpc("runner shutdown")
        // Let the active core task finish its stopXray() verification without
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
        require(normalizedType == "HEALTH" || normalizedType == "SPEED") {
            "Unsupported Probe test type: $type"
        }
        require(shareLink.isNotBlank()) { "Paste a proxy share link first" }
        requireCellularReady()
        if (corePoisoned) {
            return Result(
                normalizedType, "INCONCLUSIVE", null, null, null, null,
                null, null, 0, null,
                "Previous Xray shutdown could not be verified; refusing to start another core"
            )
        }

        var core: CoreSession? = null
        var result: Result
        try {
            Log.i(TAG, "PROBE_TEST_START type=$normalizedType")
            ProbeCrashLog.mark(appContext, "CORE_TEST_START type=$normalizedType combined=false")
            core = startXray(shareLink)
            requireCellularReady()
            result = if (normalizedType == "HEALTH") {
                runHealth(core.port)
            } else {
                runSpeed(core.port)
            }
        } catch (error: Exception) {
            Log.e(TAG, "PROBE_TEST_ERROR type=$normalizedType", error)
            ProbeCrashLog.mark(appContext, "PROBE_TEST_ERROR type=$normalizedType error=${error.javaClass.simpleName} message=${error.message.orEmpty().replace(shareLink, "[redacted]").take(400)}")
            result = Result(
                type = normalizedType,
                // Local parser/converter/startup failures do not prove that the
                // remote proxy is dead. FAIL is emitted only by runHealth/
                // runSpeed after a successful direct-cellular control.
                status = "INCONCLUSIVE",
                directHealthy = null,
                selectedTarget = null,
                speedKbps = null,
                directSpeedKbps = null,
                target1SpeedKbps = null,
                target2SpeedKbps = null,
                bytesRead = 0,
                ttfbMs = null,
                reason = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            )
        }

        if (core != null && !stopXray(core)) {
            PROCESS_CORE_POISONED.set(true)
            result = result.copy(
                status = "INCONCLUSIVE",
                reason = listOfNotNull(
                    result.reason,
                    "Xray shutdown could not be verified; further tests are blocked"
                ).joinToString("; ")
            )
        }
        Log.i(TAG, "PROBE_TEST_RESULT type=$normalizedType status=${result.status} " +
            "target=${result.selectedTarget} bytes=${result.bytesRead} " +
            "speedKbps=${result.speedKbps} reason=${result.reason}")
        ProbeCrashLog.mark(appContext, "TEST_RESULT type=$normalizedType status=${result.status} target=${result.selectedTarget} bytes=${result.bytesRead} speedKbps=${result.speedKbps} ttfbMs=${result.ttfbMs} directHealthy=${result.directHealthy} directSpeedKbps=${result.directSpeedKbps} reason=${result.reason?.replace(shareLink, "[redacted]")?.take(500)}")
        return result
    }

    private fun runHealth(port: Int): Result {
        healthFailureDetails = ""
        val proxy204TtfbMs = health204Latency(HEALTH_URL_PRIMARY, port)
            ?: health204Latency(HEALTH_URL_SECONDARY, port)
        val proxyFailureDetails = healthFailureDetails.ifBlank { "no HTTP 204 failure detail captured" }
        val proxy204 = proxy204TtfbMs != null
        ProbeCrashLog.mark(appContext, "HEALTH_204_RESULT proxyPassed=$proxy204 ttfbMs=$proxy204TtfbMs failures=${proxyFailureDetails.take(400)}")
        requireCellularReady()
        if (!proxy204) {
            val directHealthy = health204(HEALTH_URL_PRIMARY, null) ||
                health204(HEALTH_URL_SECONDARY, null)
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
                    "Both proxied HTTP 204 health endpoints failed ($proxyFailureDetails) while direct IranCell HTTP 204 succeeded"
                } else {
                    "Proxy HTTP 204 failed ($proxyFailureDetails) and direct IranCell HTTP 204 control could not be verified"
                }
            )
        }

        val primary = download(HEALTH_DOWNLOAD_CLOUDFLARE, HEALTH_BYTES, port)
        if (primary.complete) {
            return Result(
                "HEALTH", "PASS", null, "CLOUDFLARE", null, null,
                null, null, primary.bytes, proxy204TtfbMs,
                "Proxied HTTP 204 and complete 8 KiB health transfer succeeded"
            )
        }

        requireCellularReady()
        val secondary = download(DOWNLOAD_CACHEFLY, HEALTH_BYTES, port, useRange = true)
        if (secondary.complete) {
            return Result(
                "HEALTH", "PASS", null, "CACHEFLY", null, null,
                null, null, primary.bytes + secondary.bytes, proxy204TtfbMs,
                "Proxied HTTP 204 and CacheFly completed the 8 KiB health transfer"
            )
        }

        val directHealthy = health204(HEALTH_URL_PRIMARY, null) ||
            health204(HEALTH_URL_SECONDARY, null)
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
                "Proxied HTTP 204 succeeded but neither proxy completed the 8 KiB health transfer (Cloudflare=${primary.reason}; CacheFly=${secondary.reason}); direct IranCell control succeeded"
            } else {
                "Proxy health transfer failed (Cloudflare=${primary.reason}; CacheFly=${secondary.reason}) and direct IranCell HTTP 204 control could not be verified"
            }
        )
    }

    private fun runSpeed(port: Int): Result {
        val primary = download(DOWNLOAD_CLOUDFLARE, PROXY_SPEED_BYTES, port)
        Log.i(TAG, "PROBE_SPEED_TARGET_RESULT target=CLOUDFLARE complete=${primary.complete} bytes=${primary.bytes} speedKbps=${primary.speedKbps} ttfbMs=${primary.ttfbMs} reason=${primary.reason}")
        ProbeCrashLog.mark(appContext, "SPEED_TARGET_RESULT target=CLOUDFLARE complete=${primary.complete} bytes=${primary.bytes}/$PROXY_SPEED_BYTES speedKbps=${primary.speedKbps} ttfbMs=${primary.ttfbMs} transferMs=${primary.transferMs} reason=${primary.reason?.take(350)}")
        if (primary.complete) {
            return Result(
                "SPEED", "PASS", null, "CLOUDFLARE", primary.speedKbps, null,
                primary.speedKbps, null, primary.bytes, primary.ttfbMs, null
            )
        }

        requireCellularReady()
        val secondary = download(DOWNLOAD_CACHEFLY, PROXY_SPEED_BYTES, port, useRange = true)
        Log.i(TAG, "PROBE_SPEED_TARGET_RESULT target=CACHEFLY complete=${secondary.complete} bytes=${secondary.bytes} speedKbps=${secondary.speedKbps} ttfbMs=${secondary.ttfbMs} reason=${secondary.reason}")
        ProbeCrashLog.mark(appContext, "SPEED_TARGET_RESULT target=CACHEFLY complete=${secondary.complete} bytes=${secondary.bytes}/$PROXY_SPEED_BYTES speedKbps=${secondary.speedKbps} ttfbMs=${secondary.ttfbMs} transferMs=${secondary.transferMs} reason=${secondary.reason?.take(350)}")
        if (secondary.complete) {
            return Result(
                "SPEED", "PASS", null, "CACHEFLY", secondary.speedKbps, null,
                primary.speedKbps, secondary.speedKbps,
                primary.bytes + secondary.bytes, secondary.ttfbMs,
                "Cloudflare did not complete; CacheFly completed the 256 KiB speed test"
            )
        }

        // Both proxy speed targets failed, so always attempt an independent
        // direct-cellular speed measurement. The direct result is diagnostic
        // only and must never turn a failed proxy speed test into PASS.
        val directHealthy = health204(HEALTH_URL_PRIMARY, null) ||
            health204(HEALTH_URL_SECONDARY, null)
        ProbeCrashLog.mark(appContext, "DIRECT_CONTROL_START healthy204=$directHealthy bytes=$DIRECT_SPEED_BYTES")
        val directPrimary = download(DOWNLOAD_CACHEFLY, DIRECT_SPEED_BYTES, null, useRange = true)
        val direct = if (directPrimary.speedKbps?.let { it.isFinite() && it > 0.0 } == true) {
            directPrimary
        } else {
            download(DOWNLOAD_CLOUDFLARE, DIRECT_SPEED_BYTES, null)
        }
        ProbeCrashLog.mark(appContext, "DIRECT_CONTROL_RESULT speedKbps=${direct.speedKbps} bytes=${direct.bytes} ttfbMs=${direct.ttfbMs} reason=${direct.reason?.take(350)}")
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
            bytesRead = primary.bytes + secondary.bytes + direct.bytes,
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
                            "direct cellular control could not be verified"
                        } else {
                            "direct cellular internet was healthy"
                        }
                selected == "INCONCLUSIVE" ->
                    "Proxy targets did not complete and direct cellular control could not be verified: ${direct.reason}"
                else ->
                    "Neither proxy target completed 256 KiB while direct cellular internet was healthy; " +
                        "Cloudflare=${primary.bytes}/${PROXY_SPEED_BYTES} bytes, ${primary.speedKbps} KB/s (${primary.reason}); " +
                        "CacheFly=${secondary.bytes}/${PROXY_SPEED_BYTES} bytes, ${secondary.speedKbps} KB/s (${secondary.reason})"
            }
        )
    }

    private fun startXray(shareLink: String): CoreSession {
        requireCellularReady()
        // Match the backend's VMess path: decode the legacy QR JSON and build
        // a native Xray outbound rather than feeding it to libXray's URI parser.
        // It is still executed by the same pinned libXray/Xray core.
        val legacyVmessOutbound = LegacyVmessDecoder.buildLegacyVmessOutbound(shareLink)
        val outbounds = if (legacyVmessOutbound != null) {
            Log.i(TAG, "LEGACY_VMESS_NATIVE_OUTBOUND_READY")
            JSONArray().put(legacyVmessOutbound)
        } else {
            // Modern URI links and non-VMess protocols keep the standard
            // libXray share conversion path used by the main application.
            val normalizedShareLink = LegacyVmessDecoder.normalizeShareText(shareLink)
            val convertRequest = JSONObject()
                .put("apiVersion", API_VERSION)
                .put("method", "convertShareLinksToXrayJson")
                .put("payload", JSONObject().put("text", normalizedShareLink))
            val converted = JSONObject(LibXray.invoke(convertRequest.toString()))
            if (!converted.optBoolean("success")) {
                throw IllegalArgumentException(converted.optString("error", "Xray rejected share link"))
            }
            val convertedOutbounds = converted.optJSONObject("data")?.optJSONArray("outbounds")
                ?: throw IllegalStateException("Xray converter returned no outbounds")
            if (convertedOutbounds.length() == 0) {
                throw IllegalArgumentException("No Xray outbound was produced")
            }
            convertedOutbounds
        }

        // Shadow-only renderer validation for each supported proxy outbound.
        // This is conversion only: no second core, sockets, or verdict changes.
        val shadowProtocols = setOf("vless", "vmess", "trojan", "shadowsocks")
        for (index in 0 until outbounds.length()) {
            val candidate = outbounds.optJSONObject(index) ?: continue
            val candidateProtocol = candidate.optString("protocol").lowercase()
            if (candidateProtocol !in shadowProtocols) continue
            val shadow = ProbeEngineShadow.auditXrayOutbound(candidate)
            val line = "GM_ENGINE_SHADOW index=$index status=${shadow.status} " +
                "protocol=${shadow.protocol ?: "unknown"} engine=${shadow.engineVersion} " +
                "errorCode=${shadow.errorCode ?: "none"} errorField=${shadow.errorField ?: "none"} " +
                "errorStage=${shadow.errorStage ?: "none"} errorType=${shadow.errorType ?: "none"} " +
                "structure=${shadow.structure ?: "none"}"
            Log.i(TAG, line)
            ProbeCrashLog.mark(appContext, line)
        }

        val portResponse = invokeLibXray("getFreePorts", JSONObject().put("count", 1))
        val ports = portResponse.optJSONObject("data")?.optJSONArray("ports")
            ?: throw IllegalStateException("Xray did not return a free local port")
        if (ports.length() == 0) throw IllegalStateException("No free local SOCKS port")
        val port = ports.getInt(0)

        val inbound = JSONObject()
            .put("tag", "probe-socks-in")
            .put("listen", "127.0.0.1")
            .put("port", port)
            .put("protocol", "socks")
            .put("settings", JSONObject()
                .put("auth", "noauth")
                .put("udp", true)
                .put("userLevel", 0))

        val logFile = File(appContext.filesDir, "probe-xray-error.log").absolutePath
        val xrayConfig = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning").put("error", logFile))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", outbounds)

        // runXray may partially initialize before returning an error, so
        // every failed startup attempts an explicit native shutdown.
        val session = CoreSession(port)
        try {
            ProbeCrashLog.mark(appContext, "XRAY_START_REQUEST port=$port outboundCount=${outbounds.length()}")
            invokeLibXray("runXray", JSONObject().put("xrayJson", xrayConfig.toString()))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (System.nanoTime() < deadline) {
                requireCellularReady()
                if (isSocksReady(port)) {
                    ProbeCrashLog.mark(appContext, "XRAY_READY port=$port")
                    return session
                }
                Thread.sleep(100L)
            }
            throw IllegalStateException("Xray did not open a working SOCKS5 listener on port $port")
        } catch (error: Exception) {
            if (!stopXray(session)) {
                PROCESS_CORE_POISONED.set(true)
                throw IllegalStateException(
                    "Xray startup failed and native shutdown is unconfirmed; refusing further starts",
                    error
                )
            }
            throw error
        }
    }

    private fun stopXray(session: CoreSession): Boolean {
        val interruptedBeforeStop = Thread.interrupted()
        ProbeCrashLog.mark(appContext, "XRAY_STOP_REQUEST port=${session.port} interruptedBeforeStop=$interruptedBeforeStop")
        return try {
            invokeLibXray("stopXray")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline && isSocksReady(session.port)) {
                Thread.sleep(100L)
            }
            val stopped = !isSocksReady(session.port)
            ProbeCrashLog.mark(appContext, "XRAY_STOP_VERIFICATION port=${session.port} stopped=$stopped")
            if (!stopped) Log.e(TAG, "XRAY_STOP_UNVERIFIED port=${session.port}")
            stopped
        } catch (error: Exception) {
            ProbeCrashLog.recordException(appContext, "XRAY_STOP_FAILED port=${session.port}", error)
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

    private fun invokeLibXray(method: String, payload: JSONObject = JSONObject()): JSONObject {
        val request = JSONObject()
            .put("apiVersion", API_VERSION)
            .put("method", method)
            .put("payload", payload)
        val response = JSONObject(LibXray.invoke(request.toString()))
        if (!response.optBoolean("success")) {
            throw IllegalStateException(response.optString("error", "$method failed"))
        }
        return response
    }

    private fun health204(urlString: String, socksPort: Int?): Boolean =
        health204Latency(urlString, socksPort) != null

    /**
     * Returns response-header latency for an HTTP 204, matching the backend's
     * probe_latency_ms metric. Null means the endpoint did not pass.
     */
    private fun health204Latency(urlString: String, socksPort: Int?): Long? {
        requireCellularReady()
        var connection: HttpURLConnection? = null
        val started = System.nanoTime()
        val route = if (socksPort == null) "DIRECT_CELLULAR" else "LOCAL_SOCKS"
        ProbeCrashLog.mark(appContext, "HEALTH_HTTP_START route=$route host=${runCatching { URL(urlString).host }.getOrDefault("unknown")} proxyPort=${socksPort ?: 0}")
        return try {
            val url = URL(urlString)
            val raw = if (socksPort != null) {
                url.openConnection(
                    Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                )
            } else {
                url.openConnection()
            }
            connection = raw as HttpURLConnection
            connection.connectTimeout = HEALTH_CONNECT_TIMEOUT_MS
            connection.readTimeout = RESPONSE_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Cache-Control", "no-cache")
            val responseCode = connection.responseCode
            val elapsed = elapsedMs(started)
            val passed = responseCode == HttpURLConnection.HTTP_NO_CONTENT
            requireCellularReady()
            ProbeCrashLog.mark(appContext, "HEALTH_HTTP_RESULT route=$route code=$responseCode passed=$passed elapsedMs=$elapsed")
            if (passed) elapsed else {
                recordHealthFailure("$route HTTP_$responseCode elapsedMs=$elapsed")
                null
            }
        } catch (error: Exception) {
            requireCellularReady()
            val failureStage = classifyHealthFailure(error)
            val elapsed = elapsedMs(started)
            recordHealthFailure("$route $failureStage ${error.javaClass.simpleName} elapsedMs=$elapsed")
            ProbeCrashLog.mark(appContext, "HEALTH_HTTP_FAILURE route=$route stage=$failureStage errorType=${error.javaClass.simpleName} elapsedMs=$elapsed")
            ProbeCrashLog.recordException(appContext, "HEALTH_204_FAILED route=$route stage=$failureStage", error)
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /** Classifies only what the exception type proves; it does not guess the failing hop. */
    private fun classifyHealthFailure(error: Throwable): String {
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        return when {
            chain.any { it is java.net.UnknownHostException } -> "DNS_RESOLUTION"
            chain.any { it is javax.net.ssl.SSLException } -> "TLS_HANDSHAKE_OR_SESSION"
            chain.any { it is java.net.SocketTimeoutException } -> "SOCKET_OR_RESPONSE_TIMEOUT"
            chain.any { it is java.net.ConnectException } -> "TCP_CONNECT"
            chain.any { it is java.net.NoRouteToHostException } -> "NO_ROUTE"
            else -> "HTTP_CLIENT_OR_PROXY"
        }
    }


    /**
     * Proxy downloads use the exact libXray RPC measurement engine used by
     * GoatVPN. Direct cellular control downloads deliberately stay on the
     * existing HttpURLConnection path below.
     */
    private fun downloadViaLibXray(
        urlString: String,
        targetBytes: Long,
        socksPort: Int
    ): Measurement {
        requireCellularReady()
        requireCellularBindingReady()
        val operationId = "probe-${System.nanoTime()}-${Thread.currentThread().id}"
        check(activeDownloadOperationId.compareAndSet(null, operationId)) {
            "Another libXray download operation is already active"
        }
        try {
            val payload = JSONObject()
                .put("url", urlString)
                .put("maxBytes", targetBytes)
                .put("responseTimeoutMs", RESPONSE_TIMEOUT_MS)
                .put("transferTimeoutMs", TRANSFER_TIMEOUT_MS)
                .put("operationId", operationId)
                .put("proxy", "socks5://127.0.0.1:$socksPort")

            val rpcStartedNs = System.nanoTime()
            Log.i(TAG, "LIBXRAY_DOWNLOAD_START host=${runCatching { URL(urlString).host }.getOrDefault("unknown")} bytes=$targetBytes responseTimeoutMs=$RESPONSE_TIMEOUT_MS transferTimeoutMs=$TRANSFER_TIMEOUT_MS proxyPort=$socksPort operationId=$operationId")
            ProbeCrashLog.mark(appContext, "RPC_DOWNLOAD_START url=$urlString targetBytes=$targetBytes port=$socksPort operationId=$operationId")
            val response = invokeLibXray("downloadTest", payload)
            requireCellularReady()
            requireCellularBindingReady()
            val data = response.optJSONObject("data")
                ?: throw IllegalStateException("downloadTest returned no measurement data")
            val rpcElapsedMs = ((System.nanoTime() - rpcStartedNs) / 1_000_000L).coerceAtLeast(1L)
            val bytesRead = data.optLong("bytesRead", 0L).coerceAtLeast(0L)
            val httpStatus = data.optInt("statusCode", -1)
            val contentLength = data.optLong("contentLength", -1L)
            val rawSpeed = if (data.has("speedKbps") && !data.isNull("speedKbps")) {
                data.optDouble("speedKbps", Double.NaN)
            } else Double.NaN
            val speed = rawSpeed.takeIf { it.isFinite() && it > 0.0 }
            val timedOut = data.optBoolean("timedOut", false)
            val reason = data.optString("error").takeIf { it.isNotBlank() }
                ?: if (timedOut) "libXray download transfer timed out" else null
            val measurement = Measurement(
                complete = data.optBoolean("completed", false) &&
                    ProbeSpeedPolicy.isPass(bytesRead, targetBytes),
                bytes = bytesRead,
                speedKbps = speed,
                ttfbMs = data.optLong("ttfbMs", 0L).takeIf { it > 0L },
                transferMs = data.optLong("transferElapsedMs", 0L).takeIf { it > 0L },
                reason = reason
            )
            Log.i(
                TAG,
                "LIBXRAY_DOWNLOAD_RESULT host=${runCatching { URL(urlString).host }.getOrDefault("unknown")} statusCode=$httpStatus contentLength=$contentLength rpcElapsedMs=$rpcElapsedMs bytes=${measurement.bytes}/$targetBytes " +
                    "speedKbps=${measurement.speedKbps} ttfbMs=${measurement.ttfbMs} " +
                    "transferMs=${measurement.transferMs} complete=${measurement.complete} " +
                    "timedOut=$timedOut operationId=$operationId reason=${measurement.reason}"
            )
            ProbeCrashLog.mark(appContext, "RPC_DOWNLOAD_RESULT host=${runCatching { URL(urlString).host }.getOrDefault("unknown")} statusCode=$httpStatus contentLength=$contentLength rpcElapsedMs=$rpcElapsedMs bytes=${measurement.bytes}/$targetBytes speedKbps=${measurement.speedKbps} ttfbMs=${measurement.ttfbMs} transferMs=${measurement.transferMs} complete=${measurement.complete} timedOut=$timedOut operationId=$operationId reason=${measurement.reason?.take(400)}")
            return measurement
        } catch (error: Exception) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("libXray download interrupted").apply { initCause(error) }
            }
            ProbeCrashLog.recordException(appContext, "LIBXRAY_DOWNLOAD_FAILED url=$urlString operationId=$operationId", error)
            return Measurement(
                complete = false,
                bytes = 0L,
                speedKbps = null,
                ttfbMs = null,
                transferMs = null,
                reason = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            )
        } finally {
            activeDownloadOperationId.compareAndSet(operationId, null)
        }
    }

    private fun cancelActiveDownloadRpc(reason: String) {
        val operationId = activeDownloadOperationId.get() ?: return
        try {
            val response = invokeLibXray(
                "cancelDownloadTest",
                JSONObject().put("operationId", operationId)
            )
            val cancelled = response.optJSONObject("data")
                ?.optBoolean("cancelled", false) == true
            Log.i(TAG, "LIBXRAY_DOWNLOAD_CANCEL reason=$reason operationId=$operationId cancelled=$cancelled")
            ProbeCrashLog.mark(appContext, "RPC_DOWNLOAD_CANCEL reason=$reason operationId=$operationId cancelled=$cancelled")
        } catch (error: Exception) {
            ProbeCrashLog.recordException(appContext, "LIBXRAY_DOWNLOAD_CANCEL_FAILED reason=$reason operationId=$operationId", error)
        }
    }

    private fun download(
        urlString: String,
        targetBytes: Long,
        socksPort: Int?,
        useRange: Boolean = false
    ): Measurement {
        requireCellularReady()
        if (socksPort != null) {
            return downloadViaLibXray(urlString, targetBytes, socksPort)
        }
        var connection: HttpURLConnection? = null
        var bytes = 0L
        var ttfb: Long? = null
        var transferMs: Long? = null
        var transferStartedNs = 0L
        val started = System.nanoTime()
        try {
            val url = URL(urlString)
            val raw = if (socksPort != null) {
                url.openConnection(
                    Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
                )
            } else {
                url.openConnection()
            }
            connection = raw as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = RESPONSE_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "GMVPN-Probe/1.0")
            connection.setRequestProperty("Cache-Control", "no-cache")
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Accept-Encoding", "identity")
            // Match backend behavior: Cloudflare uses the exact-size query;
            // CacheFly uses a bounded Range request.
            if (useRange) {
                connection.setRequestProperty("Range", "bytes=0-${targetBytes - 1}")
            }

            requireCellularReady()
            val response = connection.responseCode
            ttfb = elapsedMs(started)
            if (response !in 200..299) {
                return Measurement(false, 0, null, ttfb, null, "HTTP $response")
            }

            val transferStarted = System.nanoTime()
            transferStartedNs = transferStarted
            // Five seconds is a per-read inactivity timeout, matching backend semantics;
            // it is not a total body-transfer deadline. Slow steady transfers may PASS.
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (bytes < targetBytes) {
                    requireCellularBindingReady()
                    connection.readTimeout = TRANSFER_TIMEOUT_MS
                    val count = try {
                        input.read(buffer, 0, minOf(buffer.size.toLong(), targetBytes - bytes).toInt())
                    } catch (timeout: java.net.SocketTimeoutException) {
                        throw timeout
                    }
                    if (count < 0) break
                    if (count > 0) bytes += count
                }
            }
            val measuredTransferMs =
                ((System.nanoTime() - transferStarted) / 1_000_000L).coerceAtLeast(1L)
            transferMs = measuredTransferMs
            // Backend reports decimal KB/s (bytes / 1000 / seconds).
            val speed = ProbeSpeedPolicy.throughputKbps(bytes, measuredTransferMs)
            val complete = ProbeSpeedPolicy.isPass(bytes, targetBytes)
            val reason = if (complete) null else "Incomplete body: $bytes/$targetBytes bytes"
            return Measurement(complete, bytes, speed, ttfb, transferMs, reason)
        } catch (error: Exception) {
            val elapsedTransfer = if (transferStartedNs > 0L) {
                ((System.nanoTime() - transferStartedNs) / 1_000_000L).coerceAtLeast(1L)
            } else null
            // TRANSFER_TIMEOUT_MS is an inactivity threshold, not the elapsed
            // duration of the body transfer. Keep the actual elapsed time so a
            // late timeout cannot inflate the reported partial throughput.
            val speed = elapsedTransfer?.let { ProbeSpeedPolicy.throughputKbps(bytes, it) }
            return Measurement(
                false, bytes, speed, ttfb, elapsedTransfer,
                "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            )
        } finally {
            runCatching { connection?.disconnect() }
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

    private fun requireCellularReady() {
        check(isCellularReady()) {
            "IranCell network is no longer bound and verified; test aborted fail-closed"
        }
    }

    private fun requireCellularBindingReady() {
        check(isCellularBindingReady()) {
            "IranCell cellular binding changed or was lost; download aborted fail-closed"
        }
    }
}
