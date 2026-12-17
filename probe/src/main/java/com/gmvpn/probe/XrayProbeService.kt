package com.gmvpn.probe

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
import libXray.DialerController
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns libXray in a dedicated Android process. Do not move libXray imports
 * into the main Probe process: libbox and libXray each embed a Go runtime.
 */
class XrayProbeService : Service() {
    companion object {
        const val MSG_START = 1
        const val MSG_STOP = 2
        const val MSG_START_JSON = 3
        private const val TAG = "GMVPNProbeXrayService"
    }

    private val initialized = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "GMVPN-Xray-Worker").apply { isDaemon = true } }
    private lateinit var handlerThread: HandlerThread
    private lateinit var messenger: Messenger
    @Volatile private var activePort: Int? = null
    @Volatile private var startAttempted: Boolean = false
    private var boundNetwork: Network? = null

    override fun onCreate() {
        super.onCreate()
        handlerThread = HandlerThread("GMVPN-Xray-IPC").apply { start() }
        messenger = Messenger(Handler(handlerThread.looper) { message ->
            // Android recycles Message objects as soon as this callback returns.
            // Copy every field needed by the worker before enqueueing the task.
            val what = message.what
            val data = Bundle(message.data ?: Bundle())
            val replyTo = message.replyTo
            if (replyTo != null) worker.execute { handle(what, data, replyTo) }
            true
        })
        try {
            LibXray.touch()
            LibXray.registerDialerController(object : DialerController {
                override fun protectFd(fd: Long): Boolean {
                    // This process is not a VpnService; its process is explicitly
                    // bound to the Probe-selected cellular Network before startup.
                    return true
                }
            })
            initialized.set(true)
            ProbeCrashLog.mark(applicationContext, "XRAY_ISOLATED_PROCESS_INITIALIZED pid=${android.os.Process.myPid()}")
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(applicationContext, "XRAY_ISOLATED_PROCESS_INIT_FAILED", error)
        }
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(what: Int, data: Bundle, reply: Messenger) {
        val result = Bundle()
        try {
            if (!initialized.get()) throw IllegalStateException("libXray isolated process initialization failed")
            when (what) {
                MSG_START -> {
                    val link = data.getString("shareLink").orEmpty()
                    val network = data.getParcelable<Network>("cellularNetwork")
                        ?: throw IllegalStateException("Probe did not provide its bound cellular Network")
                    result.putInt("port", startXray(link, network))
                    result.putBoolean("success", true)
                }
                MSG_START_JSON -> {
                    val rawConfig = data.getString("xrayJson").orEmpty()
                    val network = data.getParcelable<Network>("cellularNetwork")
                        ?: throw IllegalStateException("Probe did not provide its bound cellular Network")
                    result.putInt("port", startXrayJson(rawConfig, network))
                    result.putBoolean("success", true)
                }
                MSG_STOP -> {
                    val stopped = stopXray()
                    result.putBoolean("stopped", stopped)
                    result.putBoolean("success", stopped)
                    if (!stopped) result.putString("error", "Xray stop could not be confirmed by native API")
                }
                else -> throw IllegalArgumentException("Unknown Xray IPC operation")
            }
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(applicationContext, "XRAY_ISOLATED_OPERATION_FAILED what=$what", error)
            result.putBoolean("success", false)
            result.putString("error", (error.message ?: error.javaClass.simpleName).take(300))
        }
        runCatching { reply.send(Message.obtain(null, what).apply { setData(result) }) }
            .onFailure { Log.e(TAG, "Unable to return Xray IPC result", it) }
    }

    private fun invoke(method: String, payload: JSONObject? = null): JSONObject {
        val request = JSONObject().put("apiVersion", 3).put("method", method)
        if (payload != null) request.put("payload", payload)
        val response = JSONObject(LibXray.invoke(request.toString()))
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
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Xray returned an invalid outbound")
            require(outbound.optString("protocol").isNotBlank()) { "Xray outbound has no protocol" }
        }
        ProbeCrashLog.mark(applicationContext, "XRAY_LINK_CONVERSION_OK count=${outbounds.length()} protocols=" +
            (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it)?.optString("protocol") }.distinct().joinToString(","))
        return outbounds
    }

    private fun bindCellularNetwork(network: Network) {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        check(connectivity.bindProcessToNetwork(network)) {
            "Unable to bind isolated Xray process to Probe cellular Network"
        }
        boundNetwork = network
    }

    private fun startXray(link: String, network: Network): Int {
        require(link.isNotBlank()) { "Share link is empty" }
        val outbounds = convert(link)
        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("outbounds", outbounds)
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
        val probeRule = JSONObject()
            .put("type", "field")
            .put("inboundTag", JSONArray().put("probe-socks-in"))
            .put("outboundTag", routeTag)
        rules.put(0, probeRule)
        routing.put("rules", rules)
        config.put("routing", routing)
        return launchXrayConfig(config, network, "raw-json route=$routeTag")
    }

    private fun launchXrayConfig(config: JSONObject, network: Network, source: String): Int {
        check(activePort == null && !startAttempted) {
            "An Xray test is already active or its previous shutdown is unconfirmed"
        }
        bindCellularNetwork(network)
        val port = ServerSocket(0).use { it.localPort }
        val inbound = JSONObject()
            .put("tag", "probe-socks-in").put("listen", "127.0.0.1")
            .put("port", port).put("protocol", "socks")
            .put("settings", JSONObject().put("auth", "noauth").put("udp", false).put("ip", "127.0.0.1"))
        config.put("inbounds", JSONArray().put(inbound))
        val logDir = File(filesDir, "xray-probe").apply { mkdirs() }
        val log = config.optJSONObject("log") ?: JSONObject()
        log.put("loglevel", log.optString("loglevel").ifBlank { "warning" })
        log.put("error", File(logDir, "error.log").absolutePath)
        log.put("access", File(logDir, "access.log").absolutePath)
        config.put("log", log)
        val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
        ProbeCrashLog.mark(applicationContext, "XRAY_START_BEGIN source=$source port=$port count=${outbounds.length()} cellularBound=true")
        startAttempted = true
        try {
            invoke("runXray", JSONObject().put("xrayJson", config.toString()))
            activePort = port
            ProbeCrashLog.mark(applicationContext, "XRAY_START_RETURNED source=$source port=$port")
            return port
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(applicationContext, "XRAY_START_FAILED source=$source port=$port", error)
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
            boundNetwork = null
            ProbeCrashLog.mark(applicationContext, "XRAY_STOP_API_OK")
            true
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(applicationContext, "XRAY_STOP_FAILED", error)
            false
        }
    }

    override fun onDestroy() {
        if (startAttempted || activePort != null) runCatching { stopXray() }
        worker.shutdownNow()
        handlerThread.quitSafely()
        super.onDestroy()
    }
}
