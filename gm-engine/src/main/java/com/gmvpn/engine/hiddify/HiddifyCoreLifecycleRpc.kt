package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcommon.Empty
import com.hiddify.core.api.v2.hcommon.Response
import com.hiddify.core.api.v2.hcommon.ResponseCode
import com.hiddify.core.api.v2.hcore.CoreInfoResponse
import com.hiddify.core.api.v2.hcore.GrpcCoreClient
import com.hiddify.core.api.v2.hcore.StartRequest
import com.hiddify.core.api.v2.hcore.SpeedTestRequest
import com.hiddify.core.api.v2.hcore.SystemInfo
import com.hiddify.core.api.v2.hcore.OutboundGroupList
import com.hiddify.core.api.v2.hcore.LogLevel
import com.hiddify.core.api.v2.hcore.LogMessage
import com.hiddify.core.api.v2.hcore.LogRequest
import com.hiddify.core.api.v2.hcore.FetchUrlRequest
import com.hiddify.core.api.v2.hcore.FetchUrlError
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcStreamingCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

data class HiddifyCoreDownloadTestResult(
    val status: String,
    val requestedBytes: Long,
    val speedBytesPerSecond: Long? = null,
    val outboundTag: String? = null,
    val requestAccepted: Boolean = false,
    val updatedAfterRequest: Boolean = false,
    val responseCode: String = "NOT_REQUESTED",
    val error: String? = null,
) {
    companion object {
        fun inconclusive(sizeBytes: Long, reason: String, responseCode: String = "NOT_REQUESTED") =
            HiddifyCoreDownloadTestResult(
                status = "INCONCLUSIVE",
                requestedBytes = sizeBytes,
                responseCode = responseCode,
                error = reason,
            )
    }
}

/**
 * Official lifecycle RPC client for the pinned Hiddify Core background server.
 * The endpoint is restricted to IPv4 loopback by HiddifyGrpcEndpoint.
 */
class HiddifyCoreLifecycleRpc(listenAddress: String) {
    private val baseUrl = HiddifyGrpcEndpoint.baseUrl(listenAddress)

    private fun createClient(readTimeoutMillis: Long): GrpcCoreClient =
        GrpcCoreClient(
            GrpcClient.Builder()
                .client(
                    OkHttpClient.Builder()
                        .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
                        .connectTimeout(10, TimeUnit.SECONDS)
                        // Server-streaming RPCs must not inherit the unary 20s read timeout.
                        // An idle LogListener/OutboundsInfo stream is expected and must stay open.
                        .readTimeout(readTimeoutMillis, TimeUnit.MILLISECONDS)
                        .writeTimeout(10, TimeUnit.SECONDS)
                        .build()
                )
                .baseUrl(baseUrl)
                .build()
        )

    private val core = createClient(readTimeoutMillis = 20_000L)
    private val streamingCore = createClient(readTimeoutMillis = 0L)

    fun startBlocking(
        configPath: String,
        configName: String,
        disableMemoryLimit: Boolean = false,
        delayStart: Boolean = false,
    ): CoreInfoResponse =
        core.Start().executeBlocking(
            StartRequest(
                config_path = configPath,
                config_name = configName,
                disable_memory_limit = disableMemoryLimit,
                delay_start = delayStart,
            )
        )

    fun stopBlocking(): CoreInfoResponse =
        core.Stop().executeBlocking(Empty())

    /** Apply a parsed profile using the pinned Core's official in-place reload RPC. */
    fun hotReloadBlocking(
        configPath: String,
        configName: String,
        disableMemoryLimit: Boolean = false,
        delayStart: Boolean = false,
    ): CoreInfoResponse =
        core.HotReload().executeBlocking(
            StartRequest(
                config_path = configPath,
                config_name = configName,
                disable_memory_limit = disableMemoryLimit,
                delay_start = delayStart,
            )
        )

    fun restartBlocking(
        configPath: String,
        configName: String,
        disableMemoryLimit: Boolean = false,
        delayStart: Boolean = true,
    ): CoreInfoResponse =
        core.Restart().executeBlocking(
            StartRequest(
                config_path = configPath,
                config_name = configName,
                disable_memory_limit = disableMemoryLimit,
                delay_start = delayStart,
            )
        )

    /** Test the currently selected outbound through the pinned Core's dedicated RPC. */
    fun urlTestActiveBlocking(): Response =
        core.UrlTestActive().executeBlocking(Empty())

    /** Fetch a small public resource using the same Core routing and GitHub/jsDelivr fallback as Hiddify Next. */
    fun fetchUrlBlocking(
        url: String,
        timeoutMs: Int = 15_000,
        throughVpn: Boolean = true,
        githubProxy: String = "",
    ): String {
        require(url.startsWith("https://"))
        val response = core.FetchUrl().executeBlocking(
            FetchUrlRequest(
                url = url,
                user_agent = "GoatVPN/Android",
                timeout_ms = timeoutMs,
                github_proxy = githubProxy,
                vpn = throughVpn,
            )
        )
        if (response.error != FetchUrlError.FETCH_URL_ERROR_NONE || response.status_code !in 200..299) {
            throw IllegalStateException(
                "HIDDIFY_CORE_FETCH_URL_FAILED status=${response.status_code} error=${response.error} detail=${response.error_detail}"
            )
        }
        return response.body.utf8()
    }

    /** Official Core throughput APIs; completed measurements are published through OutboundsInfo. */
    fun downloadTestBlocking(tag: String = "", size: Long = 0L, parallel: Int = 0): Response =
        core.DownloadTest().executeBlocking(SpeedTestRequest(tag, size, parallel))

    fun uploadTestBlocking(tag: String = "", size: Long = 0L, parallel: Int = 0): Response =
        core.UploadTest().executeBlocking(SpeedTestRequest(tag, size, parallel))

    fun clearSpeedTestsBlocking(): Response =
        core.ClearSpeedTests().executeBlocking(Empty())

    /**
     * Mirrors Hiddify Next Android speedTest(): empty tag tests the currently
     * selected outbound, and the request is sent to Core DownloadTest.
     */
    suspend fun downloadTestAndAwait(
        sizeBytes: Long,
        tag: String = "",
        parallel: Int = HiddifyCoreDownloadPolicy.PARALLEL,
    ): HiddifyCoreDownloadTestResult {
        require(sizeBytes > 0L) { "Download test size must be positive" }
        require(parallel > 0) { "Download test parallelism must be positive" }
        val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stream = openOutboundInfoStream(streamScope)
        try {
            stream.begin()
            val initialSnapshot = withTimeout(5_000L) { stream.responses.receive() }
            val initial = HiddifyOutboundSelection.selected(initialSnapshot)
            // Match Hiddify Next: submit DownloadTest even if the current snapshot
            // has not published a selected outbound yet; Core owns that verdict.
            val response = withContext(Dispatchers.IO) {
                downloadTestBlocking(tag = tag, size = sizeBytes, parallel = parallel)
            }
            if (response.code != ResponseCode.OK) {
                val responseError = "HIDDIFY_CORE_DOWNLOAD_TEST_REJECTED: ${response.code} ${response.message}"
                val normalizedError = responseError.lowercase()
                val noAvailableOutbound = listOf(
                    "no available proxies", "no available outbound", "no available proxy", "no proxies"
                ).any { normalizedError.contains(it) }
                return if (noAvailableOutbound) {
                    HiddifyCoreDownloadTestResult(
                        status = "FAIL",
                        requestedBytes = sizeBytes,
                        responseCode = response.code.name,
                        error = responseError
                    )
                } else {
                    HiddifyCoreDownloadTestResult.inconclusive(
                        sizeBytes, responseError, response.code.name
                    )
                }
            }
            if (initial == null) {
                return HiddifyCoreDownloadTestResult.inconclusive(
                    sizeBytes, "HIDDIFY_CORE_SELECTED_OUTBOUND_UNAVAILABLE_AFTER_DOWNLOAD_REQUEST",
                    response.code.name
                )
            }
            var sawTesting = false
            val updated = withTimeoutOrNull(HiddifyCoreDownloadPolicy.RESULT_TIMEOUT_MS) {
                while (true) {
                    val candidate = HiddifyOutboundSelection.selected(stream.responses.receive()) ?: continue
                    if (candidate.tag != initial.tag) continue
                    if (candidate.download_testing) sawTesting = true
                    val speedChanged = candidate.download_speed != initial.download_speed
                    val cacheRefreshed = initial.download_speed_cached && !candidate.download_speed_cached
                    val completed = !candidate.download_testing && candidate.download_speed != 0L
                    if (completed && (sawTesting || speedChanged || cacheRefreshed)) {
                        return@withTimeoutOrNull candidate
                    }
                }
                null
            }
            if (updated == null) {
                return HiddifyCoreDownloadTestResult(
                    status = "INCONCLUSIVE",
                    requestedBytes = sizeBytes,
                    outboundTag = initial.tag,
                    requestAccepted = true,
                    updatedAfterRequest = false,
                    responseCode = response.code.name,
                    error = "HIDDIFY_CORE_DOWNLOAD_RESULT_NOT_UPDATED"
                )
            }
            val speed = updated.download_speed
            val status = when {
                speed > 0L -> "PASS"
                speed < 0L -> "FAIL"
                else -> "INCONCLUSIVE"
            }
            return HiddifyCoreDownloadTestResult(
                status = status,
                requestedBytes = sizeBytes,
                speedBytesPerSecond = speed,
                outboundTag = updated.tag,
                requestAccepted = true,
                updatedAfterRequest = true,
                responseCode = response.code.name,
                error = if (status == "FAIL") "HIDDIFY_CORE_DOWNLOAD_FAILED" else null
            )
        } catch (error: TimeoutCancellationException) {
            return HiddifyCoreDownloadTestResult.inconclusive(
                sizeBytes, "HIDDIFY_CORE_DOWNLOAD_TEST_TIMEOUT: ${error.message}"
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return HiddifyCoreDownloadTestResult.inconclusive(
                sizeBytes,
                "HIDDIFY_CORE_DOWNLOAD_RPC_ERROR: ${error::class.java.simpleName}: ${error.message}"
            )
        } finally {
            stream.cancel()
            streamScope.cancel()
        }
    }

    fun openOutboundInfoStream(scope: CoroutineScope): HiddifyOutboundInfoStream {
        val call: GrpcStreamingCall<Empty, OutboundGroupList> = streamingCore.OutboundsInfo()
        val (requests, responses) = call.executeIn(scope)
        return HiddifyOutboundInfoStream(call, requests, responses)
    }

    fun openLogStream(scope: CoroutineScope, level: LogLevel = LogLevel.INFO): HiddifyCoreLogStream {
        val call: GrpcStreamingCall<LogRequest, LogMessage> = streamingCore.LogListener()
        val (requests, responses) = call.executeIn(scope)
        return HiddifyCoreLogStream(call, requests, responses, level)
    }

    /** Official Hiddify system counters and rates, streamed by the connected Core. */
    fun openSystemInfoStream(scope: CoroutineScope): HiddifySystemInfoStream {
        val call: GrpcStreamingCall<Empty, SystemInfo> = streamingCore.GetSystemInfoStream()
        val (requests, responses) = call.executeIn(scope)
        return HiddifySystemInfoStream(call, requests, responses)
    }

    fun openStatusStream(scope: CoroutineScope): HiddifyCoreStatusStream {
        // This is a long-lived stream; use the client with no read timeout.
        val call: GrpcStreamingCall<Empty, CoreInfoResponse> = streamingCore.CoreInfoListener()
        val (requests, responses) = call.executeIn(scope)
        return HiddifyCoreStatusStream(call, requests, responses)
    }
}

class HiddifyCoreLogStream internal constructor(
    private val call: GrpcStreamingCall<LogRequest, LogMessage>,
    private val requests: SendChannel<LogRequest>,
    val responses: ReceiveChannel<LogMessage>,
    private val level: LogLevel,
) {
    suspend fun begin() {
        requests.send(LogRequest(level))
        requests.close()
    }

    fun cancel() { call.cancel() }
}

class HiddifySystemInfoStream internal constructor(
    private val call: GrpcStreamingCall<Empty, SystemInfo>,
    private val requests: SendChannel<Empty>,
    val responses: ReceiveChannel<SystemInfo>,
) {
    suspend fun begin() {
        requests.send(Empty())
        requests.close()
    }

    fun cancel() {
        call.cancel()
    }
}

class HiddifyCoreStatusStream internal constructor(
    private val call: GrpcStreamingCall<Empty, CoreInfoResponse>,
    private val requests: SendChannel<Empty>,
    val responses: ReceiveChannel<CoreInfoResponse>,
) {
    suspend fun begin() {
        requests.send(Empty())
        requests.close()
    }

    fun cancel() {
        call.cancel()
    }
}


class HiddifyOutboundInfoStream internal constructor(
    private val call: GrpcStreamingCall<Empty, OutboundGroupList>,
    private val requests: SendChannel<Empty>,
    val responses: ReceiveChannel<OutboundGroupList>,
) {
    suspend fun begin() {
        requests.send(Empty())
        requests.close()
    }

    fun cancel() {
        call.cancel()
    }
}
