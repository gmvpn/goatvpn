package com.gmvpn.probe

import android.content.Context
import android.util.Log
import libXray.DialerController
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Auxiliary Xray runtime for links that the current sing-box share-link
 * adapter cannot represent. The Probe process is already bound to the
 * verified cellular Network and is not a VpnService, so socket protection
 * is not required to prevent a VPN routing loop.
 *
 * This adapter deliberately does not retry arbitrary sing-box connection or
 * startup failures: it is selected only after local capability conversion.
 */
internal class XrayProbeCore(private val context: Context) {
    data class Session(val port: Int)

    companion object {
        private const val TAG = "GMVPNProbeXray"
        private val initialized = AtomicBoolean(false)
    }

    private fun ensureInitialized() {
        if (initialized.compareAndSet(false, true)) {
            try {
                LibXray.touch()
                LibXray.registerDialerController(object : DialerController {
                    override fun protectFd(fd: Long): Boolean {
                        // Probe runs without a VPN TUN. Process network binding
                        // directs native sockets to the selected cellular net.
                        return true
                    }
                })
                ProbeCrashLog.mark(context, "XRAY_RUNTIME_INITIALIZED")
            } catch (error: Throwable) {
                initialized.set(false)
                ProbeCrashLog.recordException(context, "XRAY_RUNTIME_INITIALIZATION_FAILED", error)
                throw IllegalStateException("libXray initialization failed", error)
            }
        }
    }

    private fun invoke(method: String, payload: JSONObject? = null): JSONObject {
        val request = JSONObject()
            .put("apiVersion", 3)
            .put("method", method)
        if (payload != null) request.put("payload", payload)
        val raw = LibXray.invoke(request.toString())
        val response = try {
            JSONObject(raw)
        } catch (error: Exception) {
            throw IllegalStateException("libXray returned an invalid response", error)
        }
        if (!response.optBoolean("success", false)) {
            val reason = response.optString("error").ifBlank { "libXray method failed: $method" }
            throw IllegalStateException(reason.take(300))
        }
        return response
    }

    private fun convert(shareLink: String): JSONArray {
        val response = invoke(
            "convertShareLinksToXrayJson",
            JSONObject().put("text", shareLink)
        )
        val outbounds = response.optJSONObject("data")?.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray did not produce outbound configurations")
        require(outbounds.length() > 0) { "Xray did not recognize a supported share link" }
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i)
                ?: throw IllegalArgumentException("Xray returned an invalid outbound")
            require(outbound.optString("protocol").isNotBlank()) {
                "Xray outbound is missing protocol"
            }
        }
        ProbeCrashLog.mark(context, "XRAY_LINK_CONVERSION_OK outboundCount=${outbounds.length()} protocols=" +
            (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it)?.optString("protocol") }
                .distinct().joinToString(","))
        return outbounds
    }

    fun start(shareLink: String): Session {
        ensureInitialized()
        require(shareLink.isNotBlank()) { "Share link is empty" }
        val outbounds = convert(shareLink)
        val port = ServerSocket(0).use { it.localPort }
        val inbound = JSONObject()
            .put("tag", "probe-socks-in")
            .put("listen", "127.0.0.1")
            .put("port", port)
            .put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "noauth").put("udp", true).put("userLevel", 8))
        val logDirectory = java.io.File(context.filesDir, "xray-probe").apply { mkdirs() }
        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning")
                .put("error", java.io.File(logDirectory, "error.log").absolutePath)
                .put("access", java.io.File(logDirectory, "access.log").absolutePath))
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", outbounds)
        ProbeCrashLog.mark(context, "XRAY_START_BEGIN port=$port outboundCount=${outbounds.length()}")
        invoke("runXray", JSONObject().put("xrayJson", config.toString()))
        Log.i(TAG, "XRAY_START_RETURNED port=$port outboundCount=${outbounds.length()}")
        return Session(port)
    }

    fun stop(): Boolean {
        return try {
            invoke("stopXray")
            ProbeCrashLog.mark(context, "XRAY_STOP_REQUESTED")
            true
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(context, "XRAY_STOP_FAILED", error)
            false
        }
    }
}
