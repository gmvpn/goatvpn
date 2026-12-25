package com.goatvpn.app

import com.goatvpn.app.engine.hiddify.GoatHiddifyTestCore

import android.content.Context
import android.content.Intent
import android.app.Service
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.util.Log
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight Active/Reserve monitor, isolated from the full-test process.
 *
 * Active probes are explicitly bound to Android's live VPN Network.
 * Reserve probes use one persistent non-TUN Hiddify Core instance owned by
 * this process. Active probes bind directly to Android's live VPN Network.
 */
class XrayHealthService : Service() {

    companion object {
        private const val TAG = "XrayHealthService"

        const val MSG_PING = 1
        const val MSG_PONG = 2
        const val MSG_PROBE_ACTIVE = 3
        const val MSG_PROBE_RESERVE = 4
        const val MSG_PROBE_RESULT = 5
        const val MSG_CLEAR_RESERVE = 6
        const val MSG_DIAGNOSTIC_ACTIVE = 7
        const val MSG_DIAGNOSTIC_RESERVE = 8
        const val MSG_DIAGNOSTIC_RESULT = 9

        const val KEY_REQUEST_ID = "request_id"
        const val KEY_TEST_RUN_ID = "test_run_id"
        const val KEY_CONFIG_ID = "config_id"
        const val KEY_CONFIG = "config"
        const val KEY_ROLE = "role"
        const val KEY_RESULT = "result"

        private const val PROBE_BYTES = 16 * 1024
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 3_000
        private const val DOWNLOAD_URL_CLOUDFLARE =
            "https://speed.cloudflare.com/__down?bytes=524288"
        private const val DOWNLOAD_URL_CACHEFLY =
            "https://cachefly.cachefly.net/50mb.test"
    }

    private data class DirectNetwork(
        val network: Network?,
        val dnsServer: String?,
        val reason: String?
    )

    private data class DownloadResult(
        val complete: Boolean,
        val bytes: Int,
        val reason: String? = null
    )

    private data class ProbeResult(
        val role: String,
        val configId: String,
        val status: String,
        val directHealthy: Boolean?,
        val successfulTarget: String?,
        val reason: String?,
        val bytesRead: Int,
        val networkHandle: Long? = null
    ) {
        fun toJson(): String = JSONObject().apply {
            put("role", role)
            put("configId", configId)
            put("status", status)
            put("directHealthy", directHealthy ?: JSONObject.NULL)
            put("successfulTarget", successfulTarget ?: JSONObject.NULL)
            put("reason", reason ?: JSONObject.NULL)
            put("bytesRead", bytesRead)
            put("probeBytes", PROBE_BYTES)
            put("networkHandle", networkHandle ?: JSONObject.NULL)
        }.toString()
    }

    private val hiddifyTestCore by lazy { GoatHiddifyTestCore(this, "hiddify-health-test", 12335, 16758) }
    @Volatile private var reserveHiddifySession: GoatHiddifyTestCore.Session? = null

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GoatVPN-HealthProbe").apply { isDaemon = true }
    }
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)

    @Volatile private var reserveConfigId: String? = null
    @Volatile private var reserveSocksPort: Int? = null
    @Volatile private var reserveCoreRunning = false
    @Volatile private var reserveDnsConfigured = false
    @Volatile private var reserveDnsServer: String? = null
    @Volatile private var reserveNetworkHandle: Long? = null
    @Volatile private var reserveShareLinkHash: Int? = null
    @Volatile private var reserveEngine: String? = null
    private val messenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                MSG_PING -> {
                    runCatching { message.replyTo?.send(Message.obtain(null, MSG_PONG)) }
                    true
                }
                MSG_CLEAR_RESERVE -> {
                    worker.execute {
                        val stopped = stopReserveCore()
                        Log.i(TAG, "RESERVE_CORE_CLEAR_RESULT stopped=$stopped roleRemoved=$stopped")
                    }
                    true
                }
                MSG_DIAGNOSTIC_ACTIVE, MSG_DIAGNOSTIC_RESERVE -> {
                    val requestId = message.data.getLong(KEY_REQUEST_ID, -1L)
                    val runId = message.data.getString(KEY_TEST_RUN_ID).orEmpty()
                    val configId = message.data.getString(KEY_CONFIG_ID).orEmpty()
                    val shareLink = message.data.getString(KEY_CONFIG).orEmpty()
                    val role = if (message.what == MSG_DIAGNOSTIC_ACTIVE) "ACTIVE" else "RESERVE"
                    val replyTo = message.replyTo

                    if (requestId <= 0L || runId.isBlank() || configId.isBlank()) {
                        sendDiagnosticResult(replyTo, requestId, runId, role, "INCONCLUSIVE",
                            "Missing diagnostic request ID, run ID, or config ID")
                        return@Handler true
                    }

                    worker.execute {
                        val outcome = try {
                            val diagnosticResult = ConfigTrafficGate.tryWithRoleAndConfigLocks(
                                context = applicationContext,
                                configId = configId,
                                owner = "NETWORK_PATH_DIAGNOSTIC_$role",
                                roleLockKey = if (role == "ACTIVE") {
                                    ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
                                } else {
                                    configId
                                }
                            ) {
                                if (role == "ACTIVE") {
                                    val vpnNetwork = getActiveVpnNetwork()
                                        ?: throw IllegalStateException("Active VPN Network is unavailable; refusing default-route fallback")
                                    NetworkPathDiagnosticRunner.run(
                                        path = "ACTIVE",
                                        testRunId = runId,
                                        network = vpnNetwork,
                                        engine = "ACTIVE_TUNNEL"
                                    )
                                } else {
                                    require(shareLink.isNotBlank()) { "Reserve share link is empty" }
                                    ensureReserveCore(configId, shareLink)
                                    val port = reserveSocksPort
                                        ?: throw IllegalStateException("Reserve SOCKS listener is unavailable")
                                    NetworkPathDiagnosticRunner.run(
                                        path = "RESERVE",
                                        testRunId = runId,
                                        proxy = Proxy(
                                            Proxy.Type.SOCKS,
                                            InetSocketAddress("127.0.0.1", port)
                                        ),
                                        engine = reserveEngine ?: "UNKNOWN"
                                    )
                                }
                            } ?: throw IllegalStateException("Diagnostic skipped: config traffic lock is owned by another operation")
                            "SUCCESS" to diagnosticResult
                        } catch (error: Exception) {
                            DiagnosticLogger.error(
                                category = "NETWORK_PATH_DIAGNOSTICS",
                                event = "PATH_DIAGNOSTIC_FAILED",
                                module = "XrayHealthService",
                                error = error,
                                fields = mapOf("testRunId" to runId, "path" to role, "configId" to configId)
                            )
                            "INCONCLUSIVE" to (error.javaClass.simpleName + ": " + error.message.orEmpty())
                        }
                        sendDiagnosticResult(replyTo, requestId, runId, role, outcome.first, outcome.second)
                    }
                    true
                }
                MSG_PROBE_ACTIVE, MSG_PROBE_RESERVE -> {
                    val requestId = message.data.getLong(KEY_REQUEST_ID, -1L)
                    val configId = message.data.getString(KEY_CONFIG_ID).orEmpty()
                    val shareLink = message.data.getString(KEY_CONFIG).orEmpty()
                    val role = if (message.what == MSG_PROBE_ACTIVE) "ACTIVE" else "RESERVE"
                    val replyTo = message.replyTo

                    if (requestId <= 0L || configId.isBlank()) {
                        sendResult(replyTo, requestId, ProbeResult(
                            role, configId, "INCONCLUSIVE", null, null,
                            "Invalid health probe request", 0
                        ))
                        return@Handler true
                    }

                    worker.execute {
                        val result = try {
                            val gatedResult = ConfigTrafficGate.tryWithRoleAndConfigLocks(
                                context = applicationContext,
                                configId = configId,
                                owner = "LIGHTWEIGHT_$role",
                                roleLockKey = if (role == "ACTIVE") {
                                    ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
                                } else {
                                    configId
                                }
                            ) {
                                if (role == "ACTIVE") {
                                    val vpnNetwork = getActiveVpnNetwork()
                    if (vpnNetwork == null) {
                        ProbeResult(
                            role,
                            configId,
                            "INCONCLUSIVE",
                            null,
                            null,
                            "Android did not expose an active VPN Network; Active probe was not sent over the default route",
                            0
                        )
                    } else {
                        runProbe(
                            role,
                            configId,
                            network = vpnNetwork,
                            proxy = null
                        )
                    }
                                } else {
                                    ensureReserveCore(configId, shareLink)
                                    val port = reserveSocksPort
                                        ?: throw IllegalStateException("Reserve Xray SOCKS core is unavailable")
                                    runProbe(
                                        role,
                                        configId,
                                        proxy = Proxy(
                                            Proxy.Type.SOCKS,
                                            InetSocketAddress("127.0.0.1", port)
                                        )
                                    )
                                }
                            }
                            gatedResult ?: ProbeResult(
                                role,
                                configId,
                                "INCONCLUSIVE",
                                null,
                                null,
                                "Probe skipped because a full test owns this config traffic slot",
                                0
                            )
                        } catch (error: Exception) {
                            Log.e(TAG, "HEALTH_PROBE_FAILED role=$role configId=$configId", error)
                            val direct = testDirectConnectivity()
                            if (direct.first) {
                                ProbeResult(
                                    role, configId, "FAIL", true, null,
                                    "Probe path could not be established while direct internet is healthy: " +
                                        "${error.javaClass.simpleName}: ${error.message.orEmpty()}",
                                    direct.second
                                )
                            } else {
                                ProbeResult(
                                    role, configId, "INCONCLUSIVE", false, null,
                                    "Probe path and direct control are unavailable: " +
                                        "${error.javaClass.simpleName}: ${error.message.orEmpty()}; " +
                                        "Direct=${direct.third}",
                                    direct.second
                                )
                            }
                        }
                        sendResult(replyTo, requestId, result)
                    }
                    true
                }
                else -> false
            }
        })
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, "$packageName:hiddify_health")
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "HEALTH_SERVICE_CREATED",
            module = "XrayHealthService",
            fields = mapOf("pid" to android.os.Process.myPid())
        )

        Log.i(TAG, "HEALTH_SERVICE_READY process=:xray_health probeBytes=$PROBE_BYTES")
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun sendDiagnosticResult(
        replyTo: Messenger?,
        requestId: Long,
        runId: String,
        path: String,
        status: String,
        result: String
    ) {
        val payload = JSONObject()
            .put("requestId", requestId)
            .put("testRunId", runId)
            .put("path", path)
            .put("status", status)
            .put("result", result)
        val response = Message.obtain(null, MSG_DIAGNOSTIC_RESULT).apply {
            data = Bundle().apply {
                putLong(KEY_REQUEST_ID, requestId)
                putString(KEY_RESULT, payload.toString())
            }
        }
        runCatching { replyTo?.send(response) }
            .onFailure { Log.e(TAG, "PATH_DIAGNOSTIC_RESULT_DELIVERY_FAILED requestId=$requestId", it) }
    }

    private fun sendResult(replyTo: Messenger?, requestId: Long, result: ProbeResult) {
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "LIGHTWEIGHT_PROBE_RESULT",
            level = when (result.status) {
                "FAIL" -> "WARN"
                "INCONCLUSIVE" -> "WARN"
                else -> "INFO"
            },
            module = "XrayHealthService",
            message = result.reason.orEmpty(),
            fields = mapOf(
                "requestId" to requestId,
                "role" to result.role,
                "configId" to result.configId,
                "status" to result.status,
                "directHealthy" to result.directHealthy,
                "successfulTarget" to result.successfulTarget,
                "bytesRead" to result.bytesRead,
                "probeBytes" to PROBE_BYTES,
                "networkHandle" to result.networkHandle
            )
        )
        val response = Message.obtain(null, MSG_PROBE_RESULT).apply {
            data = Bundle().apply {
                putLong(KEY_REQUEST_ID, requestId)
                putString(KEY_RESULT, result.toJson())
            }
        }
        runCatching { replyTo?.send(response) }
            .onFailure { Log.e(TAG, "HEALTH_RESULT_DELIVERY_FAILED requestId=$requestId", it) }
    }

    private fun runProbe(
        role: String,
        configId: String,
        network: Network? = null,
        proxy: Proxy? = null
    ): ProbeResult {
        require(network != null || proxy != null) {
            "Active VPN Network or Reserve SOCKS proxy is required"
        }

        fun withRoute(result: ProbeResult): ProbeResult =
            result.copy(networkHandle = network?.networkHandle)

        val primary = download16KiB(
            DOWNLOAD_URL_CLOUDFLARE,
            network = network,
            proxy = proxy
        )
        if (primary.complete) {
            return withRoute(
                ProbeResult(role, configId, "PASS", null, "CLOUDFLARE", null, primary.bytes)
            )
        }

        val secondary = download16KiB(
            DOWNLOAD_URL_CACHEFLY,
            network = network,
            proxy = proxy
        )
        if (secondary.complete) {
            return withRoute(
                ProbeResult(
                    role, configId, "PASS", null, "CACHEFLY",
                    "Cloudflare failed; CacheFly completed the probe",
                    primary.bytes + secondary.bytes
                )
            )
        }

        val direct = testDirectConnectivity()
        return if (direct.first) {
            withRoute(
                ProbeResult(
                    role, configId, "FAIL", true, null,
                    "Both VPN probe targets failed; direct 16 KiB download succeeded. " +
                        "Cloudflare=${primary.reason}; CacheFly=${secondary.reason}",
                    primary.bytes + secondary.bytes + direct.second
                )
            )
        } else {
            withRoute(
                ProbeResult(
                    role, configId, "INCONCLUSIVE", false, null,
                    "Both VPN probe targets and the direct control failed. " +
                        "Cloudflare=${primary.reason}; CacheFly=${secondary.reason}; Direct=${direct.third}",
                    primary.bytes + secondary.bytes + direct.second
                )
            )
        }
    }

    private fun download16KiB(
        urlString: String,
        network: Network? = null,
        proxy: Proxy? = null
    ): DownloadResult {
        var connection: HttpURLConnection? = null
        var bytesRead = 0
        try {
            val url = URL(urlString)
            val raw = when {
                network != null -> network.openConnection(url)
                proxy != null -> url.openConnection(proxy)
                else -> url.openConnection()
            }
            connection = raw as HttpURLConnection
            activeConnection.set(connection)
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "GoatVPN-Health/1.0")
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")

            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK &&
                status != HttpURLConnection.HTTP_PARTIAL
            ) {
                return DownloadResult(false, 0, "HTTP $status")
            }

            val input = connection.inputStream
            val buffer = ByteArray(4 * 1024)
            while (bytesRead < PROBE_BYTES) {
                val count = input.read(
                    buffer,
                    0,
                    minOf(buffer.size, PROBE_BYTES - bytesRead)
                )
                if (count < 0) break
                if (count == 0) continue
                bytesRead += count
            }
            input.close()

            return if (bytesRead == PROBE_BYTES) {
                DownloadResult(true, bytesRead)
            } else {
                DownloadResult(
                    false,
                    bytesRead,
                    "Incomplete body: $bytesRead/$PROBE_BYTES bytes"
                )
            }
        } catch (error: Exception) {
            return DownloadResult(
                false,
                bytesRead,
                "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            )
        } finally {
            activeConnection.compareAndSet(connection, null)
            runCatching { connection?.disconnect() }
        }
    }

    /**
     * Direct control succeeds when either independent probe target completes
     * the full 16 KiB response on any validated non-VPN network.
     *
     * Per network, Cloudflare is tried first and CacheFly is the fallback.
     * A failure of one provider alone must not classify the device's direct
     * internet as unhealthy.
     */
    private fun testDirectConnectivity(): Triple<Boolean, Int, String?> {
        return try {
            val candidates = getDirectNetworks()
            if (candidates.isEmpty()) {
                return Triple(false, 0, "No validated direct network with DNS")
            }

            var totalBytes = 0
            val failures = mutableListOf<String>()
            for (candidate in candidates) {
                val network = candidate.network ?: continue
                val targets = listOf(
                    "CLOUDFLARE" to DOWNLOAD_URL_CLOUDFLARE,
                    "CACHEFLY" to DOWNLOAD_URL_CACHEFLY
                )

                for ((targetName, targetUrl) in targets) {
                    val attemptStartedNs = System.nanoTime()
                    val measurement = download16KiB(
                        targetUrl,
                        network = network
                    )
                    val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - attemptStartedNs)
                    totalBytes += measurement.bytes
                    DiagnosticLogger.record(
                        category = "HEALTH",
                        event = "RESERVE_DIRECT_CONTROL_ATTEMPT",
                        level = if (measurement.complete) "INFO" else "WARN",
                        module = "XrayHealthService",
                        message = measurement.reason.orEmpty(),
                        fields = mapOf(
                            "networkHandle" to network.networkHandle,
                            "target" to targetName,
                            "complete" to measurement.complete,
                            "bytesRead" to measurement.bytes,
                            "requiredBytes" to PROBE_BYTES,
                            "elapsedMs" to elapsedMs,
                            "reason" to measurement.reason
                        )
                    )
                    if (measurement.complete) {
                        Log.i(
                            TAG,
                            "DIRECT_CONTROL_HEALTHY network=$network target=$targetName bytes=${measurement.bytes} elapsedMs=$elapsedMs"
                        )
                        return Triple(true, totalBytes, null)
                    }
                    failures += "network=$network target=$targetName bytes=${measurement.bytes}/$PROBE_BYTES elapsedMs=$elapsedMs reason=${measurement.reason}"
                }
            }

            Triple(false, totalBytes, failures.joinToString("; "))
        } catch (error: Exception) {
            Triple(
                false,
                0,
                "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
            )
        }
    }

    private fun getDirectNetworks(): List<DirectNetwork> {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val candidates = manager.allNetworks.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) return@mapNotNull null
            val priority = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 2
            }
            network to priority
        }.sortedBy { it.second }

        return candidates.map { (network, _) ->
            val dnsServers = manager.getLinkProperties(network)?.dnsServers.orEmpty()
            val selection = DirectDnsResolver.select(dnsServers)
                ?: DirectDnsResolver.fallback(
                    rejectedServers = dnsServers.map { it.hostAddress ?: it.toString() }
                )
            if (selection.rejectedServers.isNotEmpty()) {
                DiagnosticLogger.record(
                    category = "HEALTH",
                    event = "RESERVE_DNS_LOOPBACK_OR_UNUSABLE_REJECTED",
                    level = "WARN",
                    module = "XrayHealthService",
                    fields = mapOf(
                        "network" to network.toString(),
                        "rejectedServers" to selection.rejectedServers,
                        "selectedEndpoint" to selection.endpoint,
                        "source" to selection.source
                    )
                )
            }
            DirectNetwork(network, selection.endpoint, null)
        }
    }

    /**
     * Resolve the Android Network representing the currently established VPN.
     * Active health traffic must never silently fall back to the device's
     * physical/default network, because that would test the wrong path.
     */
    private fun getActiveVpnNetwork(): Network? {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val vpnNetworks = manager.allNetworks.filter { network ->
            val capabilities = manager.getNetworkCapabilities(network)
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        val selected = manager.activeNetwork
            ?.takeIf { active -> vpnNetworks.any { it == active } }
            ?: vpnNetworks.firstOrNull()

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "ACTIVE_VPN_NETWORK_SELECTED",
            level = if (selected != null) "INFO" else "WARN",
            module = "XrayHealthService",
            fields = mapOf(
                "selected" to (selected != null),
                "networkHandle" to selected?.networkHandle,
                "vpnNetworkCount" to vpnNetworks.size
            )
        )
        Log.i(
            TAG,
            "ACTIVE_VPN_NETWORK_SELECTED selected=${selected != null} " +
                "handle=${selected?.networkHandle} candidates=${vpnNetworks.size}"
        )
        return selected
    }

    private fun getDirectNetwork(): DirectNetwork =
        getDirectNetworks().firstOrNull()
            ?: DirectNetwork(null, null, "No validated direct network with DNS")

    private fun ensureReserveCore(configId: String, shareLink: String) {
        require(shareLink.isNotBlank()) { "Reserve config link is empty" }
        val direct = getDirectNetwork()
        val network = direct.network
            ?: throw IllegalStateException(direct.reason ?: "Validated physical Network unavailable")
        val dns = direct.dnsServer
            ?: throw IllegalStateException(direct.reason ?: "Direct DNS unavailable")
        val networkHandle = network.networkHandle
        val shareLinkHash = shareLink.hashCode()
        val fingerprint = EngineCompatibilityStore.fingerprint(shareLink)

        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_RESERVE_ENGINE_SELECTED",
            module = "XrayHealthService",
            fields = mapOf(
                "configId" to configId,
                "configFingerprint" to fingerprint,
                "engine" to "HIDDIFY",
                "networkHandle" to networkHandle,
                "directDnsServer" to dns,
                "parserAuthority" to "PINNED_HIDDIFY_CORE"
            )
        )

        if (reserveCoreRunning &&
            reserveConfigId == configId &&
            reserveEngine == "HIDDIFY" &&
            reserveDnsServer == dns &&
            reserveNetworkHandle == networkHandle &&
            reserveShareLinkHash == shareLinkHash
        ) {
            val existingPort = reserveSocksPort
            if (existingPort != null && isReserveSocksListenerAlive(existingPort)) return
            Log.w(TAG, "HIDDIFY_RESERVE_CORE_STALE configId=$configId port=$existingPort; restarting=true")
        }

        if (!stopReserveCore()) {
            throw IllegalStateException(
                "Previous Hiddify Reserve Core shutdown is unconfirmed; refusing to start another Core"
            )
        }

        try {
            val session = hiddifyTestCore.start(shareLink, network)
            reserveHiddifySession = session
            reserveCoreRunning = true
            reserveEngine = "HIDDIFY"
            reserveConfigId = configId
            reserveSocksPort = session.port
            reserveDnsServer = dns
            reserveNetworkHandle = networkHandle
            reserveShareLinkHash = shareLinkHash
            DiagnosticLogger.record(
                category = "HEALTH",
                event = "HIDDIFY_RESERVE_CORE_STARTED",
                module = "XrayHealthService",
                fields = mapOf(
                    "configId" to configId,
                    "configFingerprint" to fingerprint,
                    "engine" to "HIDDIFY",
                    "socksPort" to session.port,
                    "networkHandle" to networkHandle,
                    "tunEnabled" to false
                )
            )
        } catch (error: Exception) {
            DiagnosticLogger.error(
                category = "HEALTH",
                event = "HIDDIFY_RESERVE_CORE_START_FAILED",
                module = "XrayHealthService",
                error = error,
                fields = mapOf(
                    "configId" to configId,
                    "configFingerprint" to fingerprint,
                    "networkHandle" to networkHandle
                )
            )
            if (!hiddifyTestCore.canRun()) {
                reserveCoreRunning = true
                reserveEngine = "HIDDIFY"
                reserveConfigId = configId
                reserveSocksPort = 12334
            }
            throw error
        }
    }

    private fun isReserveSocksListenerAlive(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 1_000)
                socket.soTimeout = 1_000
                socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                socket.getOutputStream().flush()
                val version = socket.getInputStream().read()
                val method = socket.getInputStream().read()
                version == 0x05 && method == 0x00
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun stopReserveCore(): Boolean {
        if (reserveCoreRunning || reserveHiddifySession != null) {
            val session = reserveHiddifySession
                ?: run {
                    Log.e(TAG, "HIDDIFY_RESERVE_STOP_UNCONFIRMED reason=SESSION_HANDLE_MISSING")
                    return false
                }
            hiddifyTestCore.cancelStart()
            if (!hiddifyTestCore.stop(session)) {
                Log.e(TAG, "HIDDIFY_RESERVE_STOP_UNCONFIRMED configId=$reserveConfigId port=${session.port}")
                return false
            }
            Log.i(TAG, "HIDDIFY_RESERVE_STOP_CONFIRMED configId=$reserveConfigId")
        }

        reserveCoreRunning = false
        reserveEngine = null
        reserveHiddifySession = null
        reserveConfigId = null
        reserveSocksPort = null
        reserveDnsServer = null
        reserveNetworkHandle = null
        reserveShareLinkHash = null
        reserveDnsConfigured = false
        return true
    }

    private fun finishDestroyCleanup() {
        // This method is called only after the single-thread worker has
        // terminated, so no probe can still be using the Reserve Core.
        val stopped = stopReserveCore()
        if (!stopped) {
            Log.e(TAG, "HEALTH_SERVICE_DESTROY_CORE_STOP_UNCONFIRMED")
        }
        // Keep the process-scoped bridge lease until native shutdown is confirmed.
    }

    override fun onDestroy() {
        activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }

        // Stop accepting work immediately. If an operation ignores
        // interruption, finish core cleanup off the main thread; it no longer
        // owns or retains a ServiceConnection.
        worker.shutdownNow()
        val workerStopped = worker.isTerminated
        if (workerStopped) {
            finishDestroyCleanup()
        } else {
            Log.e(TAG, "HEALTH_WORKER_STILL_RUNNING; deferredCoreCleanup=true bridgeUnbound=true")
            Thread({
                var interrupted = false
                while (!worker.isTerminated) {
                    try {
                        worker.awaitTermination(1, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                finishDestroyCleanup()
                if (interrupted) Thread.currentThread().interrupt()
            }, "GoatVPN-HealthDestroyCleanup").apply {
                isDaemon = true
                start()
            }
        }

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "HEALTH_SERVICE_DESTROYED",
            module = "XrayHealthService",
            fields = mapOf("workerTerminated" to workerStopped)
        )
        super.onDestroy()
    }
}
