package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcommon.Empty
import com.hiddify.core.api.v2.hcommon.Response
import com.hiddify.core.api.v2.hcore.CoreInfoResponse
import com.hiddify.core.api.v2.hcore.GrpcCoreClient
import com.hiddify.core.api.v2.hcore.StartRequest
import com.hiddify.core.api.v2.hcore.SpeedTestRequest
import com.hiddify.core.api.v2.hcore.SystemInfo
import com.hiddify.core.api.v2.hcore.OutboundGroupList
import com.hiddify.core.api.v2.hcore.LogLevel
import com.hiddify.core.api.v2.hcore.LogMessage
import com.hiddify.core.api.v2.hcore.LogRequest
import com.squareup.wire.GrpcClient
import com.squareup.wire.GrpcStreamingCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.SendChannel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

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

    /** Official Core throughput APIs; completed measurements are published through OutboundsInfo. */
    fun downloadTestBlocking(tag: String = "", size: Long = 0L, parallel: Int = 0): Response =
        core.DownloadTest().executeBlocking(SpeedTestRequest(tag, size, parallel))

    fun uploadTestBlocking(tag: String = "", size: Long = 0L, parallel: Int = 0): Response =
        core.UploadTest().executeBlocking(SpeedTestRequest(tag, size, parallel))

    fun clearSpeedTestsBlocking(): Response =
        core.ClearSpeedTests().executeBlocking(Empty())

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
