package com.gmvpn.engine.hiddify

import com.hiddify.core.api.v2.hcore.ChangeHiddifySettingsRequest
import com.hiddify.core.api.v2.hcore.GrpcCoreClient
import com.hiddify.core.api.v2.hcore.MessageType
import com.squareup.wire.GrpcClient
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/**
 * Sends app settings through the same Core RPC used by Hiddify Next Android.
 * The server is deliberately plaintext HTTP/2 on 127.0.0.1 only; no device
 * network interface can reach this control endpoint.
 */
object HiddifyCoreSettingsRpc {
    fun apply(listenAddress: String, settingsJson: String) =
        GrpcCoreClient(
            GrpcClient.Builder()
                .client(
                    OkHttpClient.Builder()
                        .protocols(listOf(Protocol.H2_PRIOR_KNOWLEDGE))
                        .connectTimeout(10, TimeUnit.SECONDS)
                        .readTimeout(10, TimeUnit.SECONDS)
                        .writeTimeout(10, TimeUnit.SECONDS)
                        .build()
                )
                .baseUrl(HiddifyGrpcEndpoint.baseUrl(listenAddress))
                .build()
        ).ChangeHiddifySettings()
            .executeBlocking(
                ChangeHiddifySettingsRequest(hiddifySettingsJson = settingsJson)
            )
            .also { response ->
                check(response.messageType == MessageType.EMPTY) {
                    "Hiddify ChangeHiddifySettings failed: ${response.messageType} ${response.message}"
                }
            }
}
