package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcommon.Empty
import com.hiddify.core.api.v2.hcommon.Response
import com.hiddify.core.api.v2.hcommon.ResponseCode
import com.hiddify.core.api.v2.hcore.CoreInfoResponse
import com.hiddify.core.api.v2.hcore.GrpcCoreClient
import com.hiddify.core.api.v2.hcore.StartRequest
import com.hiddify.core.api.v2.hcore.OutboundGroupList
import com.hiddify.core.api.v2.hcore.UrlTestRequest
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
    private val core = GrpcCoreClient(
        GrpcClient.Builder()
            .client(
                OkHttpClient.Builder()
                    .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .writeTimeout(10, TimeUnit.SECONDS)
                    .build()
            )
            .baseUrl(HiddifyGrpcEndpoint.baseUrl(listenAddress))
            .build()
    )

    fun startBlocking(
        configPath: String,
        configName: String,
        disableMemoryLimit: Boolean = false,
        delayStart: Boolean = false,
    ): CoreInfoResponse =
        core.Start().executeBlocking(
            StartRequest(
                configPath = configPath,
                configName = configName,
                disableMemoryLimit = disableMemoryLimit,
                delayStart = delayStart,
            )
        )

    fun stopBlocking(): CoreInfoResponse =
        core.Stop().executeBlocking(Empty())

    fun restartBlocking(
        configPath: String,
        configName: String,
        disableMemoryLimit: Boolean = false,
        delayStart: Boolean = true,
    ): CoreInfoResponse =
        core.Restart().executeBlocking(
            StartRequest(
                configPath = configPath,
                configName = configName,
                disableMemoryLimit = disableMemoryLimit,
                delayStart = delayStart,
            )
        )

    /** Ask the pinned Core to test the currently selected outbound. An empty
     * UrlTestRequest follows the Core's UrlTestActive path. */
    fun urlTestActiveBlocking(): Response =
        core.UrlTest().executeBlocking(UrlTestRequest())

    fun openOutboundInfoStream(scope: CoroutineScope): HiddifyOutboundInfoStream {
        val call: GrpcStreamingCall<Empty, OutboundGroupList> = core.OutboundsInfo()
        val (requests, responses) = call.executeIn(scope)
        return HiddifyOutboundInfoStream(call, requests, responses)
    }

    fun openStatusStream(scope: CoroutineScope): HiddifyCoreStatusStream {
        val call: GrpcStreamingCall<Empty, CoreInfoResponse> = core.CoreInfoListener()
        val (requests, responses) = call.executeIn(scope)
        return HiddifyCoreStatusStream(call, requests, responses)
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
