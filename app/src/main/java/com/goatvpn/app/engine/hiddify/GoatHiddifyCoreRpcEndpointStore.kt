package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/** Atomic, cross-process handoff of the main Core's loopback gRPC endpoint. */
internal object GoatHiddifyCoreRpcEndpointStore {
    private const val FILE_NAME = "active_hiddify_core_rpc.json"

    data class Endpoint(
        val listenAddress: String,
        val configId: String,
        val updatedAtMs: Long
    )

    fun write(context: Context, listenAddress: String, configId: String) {
        require(listenAddress.isNotBlank() && configId.isNotBlank())
        val atomic = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
        val output = atomic.startWrite()
        try {
            val payload = JSONObject()
                .put("listenAddress", listenAddress)
                .put("configId", configId)
                .put("updatedAtMs", System.currentTimeMillis())
                .toString()
                .toByteArray(StandardCharsets.UTF_8)
            output.write(payload)
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }

    fun read(context: Context): Endpoint? = runCatching {
        val atomic = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
        val json = atomic.openRead().use { input ->
            JSONObject(String(input.readBytes(), StandardCharsets.UTF_8))
        }
        val address = json.optString("listenAddress").takeIf { it.isNotBlank() } ?: return null
        val configId = json.optString("configId").takeIf { it.isNotBlank() } ?: return null
        Endpoint(address, configId, json.optLong("updatedAtMs", 0L))
    }.getOrNull()

    fun clear(context: Context) {
        runCatching {
            AtomicFile(File(context.applicationContext.filesDir, FILE_NAME)).delete()
        }
    }
}
