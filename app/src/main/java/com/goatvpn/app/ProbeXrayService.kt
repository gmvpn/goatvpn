package com.goatvpn.app

import com.gmvpn.engine.PhysicalDnsResolver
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
        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, "$packageName:probe_xray_engine")
        record("XRAY_HELPER_ON_CREATE", mapOf("pid" to android.os.Process.myPid(),
            "sdk" to android.os.Build.VERSION.SDK_INT, "release" to android.os.Build.VERSION.RELEASE,
            "manufacturer" to android.os.Build.MANUFACTURER, "model" to android.os.Build.MODEL))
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
                    // process is bound to the Probe-selected direct Network.
                    record("XRAY_HELPER_SOCKET_PROTECT_CALLBACK", mapOf(
                        "fdAvailable" to (fd >= 0L), "result" to true,
                        "reason" to "NON_VPN_HELPER_PROCESS_BOUND_TO_SELECTED_NETWORK"
                    ))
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

    override fun onBind(intent: Intent?): IBinder {
        record("XRAY_HELPER_ON_BIND", mapOf("pid" to android.os.Process.myPid()))
        return messenger.binder
    }

    private fun handle(what: Int, data: Bundle, reply: Messenger) {
        val result = Bundle()
        try {
            check(initialized.get()) { "libXray helper process initialization failed" }
            record("XRAY_IPC_REQUEST_RECEIVED", mapOf("what" to what, "pid" to android.os.Process.myPid()))
            when (what) {
                MSG_START -> {
                    val link = data.getString("shareLink").orEmpty()
                    val network = data.getParcelable<Network>("probeNetwork")
                        ?: throw IllegalStateException("Probe did not supply a verified direct Network")
                    result.putInt("port", startXray(link, network))
                    result.putBoolean("success", true)
                }
                MSG_START_JSON -> {
                    val rawConfig = data.getString("xrayJson").orEmpty()
                    val network = data.getParcelable<Network>("probeNetwork")
                        ?: throw IllegalStateException("Probe did not supply a verified direct Network")
                    result.putInt("port", startXrayJson(rawConfig, network))
                    result.putBoolean("success", true)
                }
                MSG_STOP -> {
                    val stopped = stopXray()
                    result.putBoolean("stopped", stopped)
                    result.putBoolean("success", stopped)
                    result.putString("diagnostics", readProbeXrayDiagnostics())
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
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val trace = method in setOf("runXray", "stopXray", "getFreePorts", "convertShareLinksToXrayJson")
        if (trace) record("XRAY_NATIVE_CALL_BEGIN", mapOf("method" to method,
            "payloadBytes" to (payload?.toString()?.toByteArray(Charsets.UTF_8)?.size ?: 0)))
        try {
            val response = JSONObject(NativeXrayBridge.invokeNative(request.toString()))
            if (!response.optBoolean("success", false)) {
                throw IllegalStateException(response.optString("error").ifBlank { "libXray method failed: $method" })
            }
            if (trace) record("XRAY_NATIVE_CALL_SUCCEEDED", mapOf("method" to method,
                "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            return response
        } catch (error: Throwable) {
            if (trace) record("XRAY_NATIVE_CALL_FAILED", mapOf("method" to method,
                "errorType" to error.javaClass.name, "message" to (error.message ?: "").take(500),
                "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            throw error
        }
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
        val prepared = prepareProbeXrayConfig(config, network)
        return launchXrayConfig(config, network, "share-link route=${prepared.selectedOutboundTag}")
    }

    private fun startXrayJson(rawConfig: String, network: Network): Int {
        require(rawConfig.isNotBlank()) { "Xray JSON config is empty" }
        val config = JSONObject(rawConfig)
        val prepared = prepareProbeXrayConfig(config, network)
        return launchXrayConfig(config, network, "raw-json route=${prepared.selectedOutboundTag}")
    }

    private fun prepareProbeXrayConfig(
        config: JSONObject,
        network: Network
    ): ProbeXrayConfigNormalizer.Result {
        val prepared = ProbeXrayConfigNormalizer.prepare(config) { hostname, family ->
            PhysicalDnsResolver.resolve(hostname, family, network).addresses
        }
        record("XRAY_PROBE_CONFIG_PREPARED", mapOf(
            "outboundCount" to (config.optJSONArray("outbounds")?.length() ?: 0),
            "selectedOutbound" to prepared.selectedOutboundTag,
            "dnsServerCount" to prepared.dnsServerCount,
            "ipFamilyPolicy" to "IPV4", "ipv6Enabled" to false,
            "resolvedProxyHostCount" to prepared.resolvedProxyHostCount,
            "unresolvedProxyHostCount" to prepared.unresolvedProxyHostCount
        ))
        return prepared
    }

    private fun launchXrayConfig(config: JSONObject, network: Network, source: String): Int {
        check(activePort == null && !startAttempted) {
            "An Xray test is already active or its previous shutdown is unconfirmed"
        }
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val networkCaps = connectivity.getNetworkCapabilities(network)
        val linkProperties = connectivity.getLinkProperties(network)
        record("XRAY_HELPER_NETWORK_BIND_BEGIN", mapOf(
            "network" to network.toString(), "networkHandle" to network.networkHandle, "source" to source,
            "transports" to listOf(
                if (networkCaps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) == true) "CELLULAR" else null,
                if (networkCaps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true) "WIFI" else null,
                if (networkCaps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) == true) "ETHERNET" else null
            ).filterNotNull(),
            "internet" to (networkCaps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true),
            "validated" to (networkCaps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true),
            "notVpn" to (networkCaps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true),
            "interfaceName" to linkProperties?.interfaceName,
            "dnsServers" to linkProperties?.dnsServers?.mapNotNull { it.hostAddress },
            "routeCount" to linkProperties?.routes?.size,
            "linkAddressCount" to linkProperties?.linkAddresses?.size
        ))
        check(connectivity.bindProcessToNetwork(network)) {
            "Unable to bind Xray helper process to Probe-selected direct Network"
        }
        check(connectivity.boundNetworkForProcess == network) {
            "Xray helper process binding to Probe-selected direct Network could not be verified"
        }
        record("XRAY_HELPER_NETWORK_BIND_OK", mapOf("network" to network.toString(), "source" to source))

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
        log.put("loglevel", log.optString("loglevel").ifBlank { "info" })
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
            record("XRAY_START_FAILED", mapOf("source" to source, "port" to port, "errorType" to error.javaClass.simpleName, "message" to (error.message ?: "").take(240)))
            val cleanup = runCatching { invoke("stopXray") }.isSuccess
            if (cleanup) {
                activePort = null
                startAttempted = false
                record("XRAY_START_FAILURE_CLEANUP_OK", mapOf("source" to source))
            } else {
                record("XRAY_START_FAILURE_CLEANUP_UNCONFIRMED", mapOf("source" to source))
            }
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

    /** Return bounded, redacted diagnostics from both native Xray logs. */
    private fun readProbeXrayDiagnostics(): String {
        val directory = File(filesDir, "probe-xray")
        val files = listOf("error.log", "access.log").map { File(directory, it) }
        val sensitivePatterns = listOf(
            Regex("(?i)(password|passwd|uuid|user[_-]?id|private[_-]?key|public[_-]?key|short[_-]?id|obfs[_-]?password)\\s*[:=]\\s*[^,\\s]+"),
            Regex("(?i)([?&](?:auth|token|key|password|uuid)=)[^&\\s]+")
        )
        return runCatching {
            val output = mutableListOf<String>()
            files.forEach { file ->
                if (!file.isFile) {
                    output += "${file.name}=missing"
                } else {
                    val lines = file.useLines { sequence -> sequence.toList().takeLast(80) }
                    output += "${file.name}_bytes=${file.length()} lines=${lines.size}"
                    lines.takeLast(30).forEach { raw ->
                        var line = raw
                        sensitivePatterns.forEach { pattern ->
                            line = pattern.replace(line) { match ->
                                if (match.groupValues.size > 1 && match.groupValues[1].isNotBlank())
                                    match.groupValues[1] + "[redacted]"
                                else "[redacted]"
                            }
                        }
                        output += "${file.name}: ${line.take(700)}"
                    }
                    if (lines.isEmpty()) output += "${file.name}=empty"
                }
            }
            output.joinToString(" || ").take(10000)
        }.getOrElse { error -> "xray_log_read_failed=" + error.javaClass.simpleName }
    }
    private fun record(event: String, fields: Map<String, Any?>) {
        DiagnosticLogger.record("ENGINE", event, module = "ProbeXrayService", fields = fields)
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
