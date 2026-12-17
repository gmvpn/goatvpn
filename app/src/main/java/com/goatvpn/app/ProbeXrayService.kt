package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge
import com.goatvpn.app.engine.NativeXrayProtectCallback

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Xray auxiliary engine endpoint for the separate GMVPN Probe APK.
 *
 * It lives in GoatVPN's APK because libXray and libbox ship overlapping
 * gomobile Java runtime classes. Probe itself packages only libbox. This
 * service is in its own process and accepts requests only from apps signed
 * with the same certificate as GoatVPN.
 */
class ProbeXrayService : Service() {
    companion object {
        const val MSG_START = 1
        const val MSG_STOP = 2
        const val MSG_START_JSON = 3
        private const val TAG = "ProbeXrayService"
    }

    private val initialized = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "Probe-Xray-Worker").apply { isDaemon = true } }
    private lateinit var handlerThread: HandlerThread
    private lateinit var messenger: Messenger
    @Volatile private var activePort: Int? = null
    @Volatile private var startAttempted = false

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread("Probe-Xray-IPC").apply { start() }
        messenger = Messenger(Handler(handlerThread.looper) { message ->
            val what = message.what
            val data = Bundle(message.data ?: Bundle())
            val replyTo = message.replyTo
            if (replyTo != null) worker.execute { handle(what, data, replyTo) }
            true
        })
        try {
            NativeXrayBridge.registerProtectCallback(object : NativeXrayProtectCallback {
                override fun protectFd(fd: Long): Boolean {
                    // This is a plain Service, not a VpnService. The isolated
                    // process is bound to the Probe-selected cellular Network.
                    return true
                }
            })
            initialized.set(true)
            record("XRAY_HELPER_INITIALIZED", mapOf("pid" to android.os.Process.myPid()))
        } catch (error: Throwable) {
            record("XRAY_HELPER_INIT_FAILED", mapOf("error" to error.toString()))
            Log.e(TAG, "libXray initialization failed", error)
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(what: Int, data: Bundle, reply: Messenger) {
        val result = Bundle()
        try {
            check(initialized.get()) { "libXray helper process initialization failed" }
            when (what) {
                MSG_START -> {
                    val link = data.getString("shareLink").orEmpty()
                    val network = data.getParcelable<Network>("cellularNetwork")
                        ?: throw IllegalStateException("Probe did not supply a cellular Network")
                    result.putInt("port", startXray(link, network))
                    result.putBoolean("success", true)
                }
                MSG_START_JSON -> {
                    val rawConfig = data.getString("xrayJson").orEmpty()
                    val network = data.getParcelable<Network>("cellularNetwork")
                        ?: throw IllegalStateException("Probe did not supply a cellular Network")
                    result.putInt("port", startXrayJson(rawConfig, network))
                    result.putBoolean("success", true)
                }
                MSG_STOP -> {
                    val stopped = stopXray()
                    result.putBoolean("stopped", stopped)
                    result.putBoolean("success", stopped)
                    if (!stopped) result.putString("error", "Xray stop could not be confirmed")
                }
                else -> throw IllegalArgumentException("Unknown Xray IPC operation")
            }
        } catch (error: Throwable) {
            record("XRAY_IPC_OPERATION_FAILED", mapOf("what" to what, "error" to error.toString()))
            result.putBoolean("success", false)
            result.putString("error", (error.message ?: error.javaClass.simpleName).take(300))
        }
        runCatching { reply.send(Message.obtain(null, what).apply { setData(result) }) }
            .onFailure { Log.e(TAG, "Unable to return Xray IPC response", it) }
    }

    private fun invoke(method: String, payload: JSONObject? = null): JSONObject {
        val request = JSONObject().put("apiVersion", 3).put("method", method)
        if (payload != null) request.put("payload", payload)
        val response = JSONObject(NativeXrayBridge.invokeNative(request.toString()))
        if (!response.optBoolean("success", false)) {
            throw IllegalStateException(response.optString("error").ifBlank { "libXray method failed: $method" })
        }
        return response
    }

    private fun convert(link: String): JSONArray {
        require(link.isNotBlank()) { "Share link is empty" }
        val response = invoke("convertShareLinksToXrayJson", JSONObject().put("text", link))
        val outbounds = response.optJSONObject("data")?.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray did not produce outbound configurations")
        require(outbounds.length() > 0) { "Xray did not recognize a supported share link" }
        val protocols = mutableListOf<String>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Xray returned an invalid outbound")
            val protocol = outbound.optString("protocol")
            require(protocol.isNotBlank()) { "Xray outbound has no protocol" }
            protocols += protocol
        }
        record("XRAY_LINK_CONVERSION_OK", mapOf("count" to outbounds.length(), "protocols" to protocols.distinct()))
        return outbounds
    }

    private fun startXray(link: String, network: Network): Int {
        require(link.isNotBlank()) { "Share link is empty" }
        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("outbounds", convert(link))
        return launchXrayConfig(config, network, "share-link")
    }

    private fun startXrayJson(rawConfig: String, network: Network): Int {
        require(rawConfig.isNotBlank()) { "Xray JSON config is empty" }
        val config = JSONObject(rawConfig)
        val outbounds = config.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray JSON has no outbounds array")
        require(outbounds.length() > 0) { "Xray JSON has no outbounds" }

        var selectedTag: String? = null
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Invalid Xray outbound at index $index")
            val protocol = outbound.optString("protocol").lowercase()
            require(protocol.isNotBlank()) { "Xray outbound[$index] has no protocol" }
            val tag = outbound.optString("tag").ifBlank { "probe-xray-out-$index" }
            outbound.put("tag", tag)
            if (selectedTag == null && protocol !in setOf("freedom", "blackhole", "dns", "loopback")) {
                selectedTag = tag
            }
        }
        val routeTag = selectedTag ?: throw IllegalArgumentException("Xray JSON has no proxy outbound")
        val routing = config.optJSONObject("routing") ?: JSONObject()
        val rules = routing.optJSONArray("rules") ?: JSONArray()
        rules.put(0, JSONObject()
            .put("type", "field")
            .put("inboundTag", JSONArray().put("probe-socks-in"))
            .put("outboundTag", routeTag))
        routing.put("rules", rules)
        config.put("routing", routing)
        return launchXrayConfig(config, network, "raw-json route=$routeTag")
    }

    private fun launchXrayConfig(config: JSONObject, network: Network, source: String): Int {
        check(activePort == null && !startAttempted) {
            "An Xray test is already active or its previous shutdown is unconfirmed"
        }
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        check(connectivity.bindProcessToNetwork(network)) {
            "Unable to bind Xray helper process to Probe cellular Network"
        }

        val port = ServerSocket(0).use { it.localPort }
        config.put("inbounds", JSONArray().put(
            JSONObject()
                .put("tag", "probe-socks-in")
                .put("listen", "127.0.0.1")
                .put("port", port)
                .put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "noauth").put("udp", false).put("ip", "127.0.0.1"))
        ))
        val logDir = File(filesDir, "probe-xray").apply { mkdirs() }
        val log = config.optJSONObject("log") ?: JSONObject()
        log.put("loglevel", log.optString("loglevel").ifBlank { "warning" })
        log.put("error", File(logDir, "error.log").absolutePath)
        log.put("access", File(logDir, "access.log").absolutePath)
        config.put("log", log)

        val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
        record("XRAY_START_BEGIN", mapOf("source" to source, "port" to port, "outboundCount" to outbounds.length()))
        startAttempted = true
        try {
            invoke("runXray", JSONObject().put("xrayJson", config.toString()))
            activePort = port
            record("XRAY_START_OK", mapOf("source" to source, "port" to port))
            return port
        } catch (error: Throwable) {
            record("XRAY_START_FAILED", mapOf("source" to source, "port" to port, "error" to error.toString()))
            throw error
        }
    }

    private fun stopXray(): Boolean {
        return try {
            invoke("stopXray")
            activePort = null
            startAttempted = false
            val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivity.bindProcessToNetwork(null)
            record("XRAY_STOP_OK", emptyMap())
            true
        } catch (error: Throwable) {
            record("XRAY_STOP_FAILED", mapOf("error" to error.toString()))
            false
        }
    }

    private fun record(event: String, fields: Map<String, Any?>) {
        val entry = JSONObject().put("timestamp", System.currentTimeMillis()).put("event", event)
        fields.forEach { (key, value) -> entry.put(key, value ?: JSONObject.NULL) }
        runCatching {
            File(filesDir, "probe-xray-engine.jsonl").appendText(entry.toString() + "\n")
        }
        Log.i(TAG, entry.toString())
    }

    override fun onDestroy() {
        if (startAttempted || activePort != null) runCatching { stopXray() }
        worker.shutdownNow()
        handlerThread.quitSafely()
        super.onDestroy()
    }
}
