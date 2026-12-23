package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge
import com.goatvpn.app.engine.NativeXrayProtectCallback
import com.goatvpn.app.engine.ISingBoxVpnHost
import com.goatvpn.app.engine.SingBoxReserveEngineClient
import com.gmvpn.engine.EngineRoutePlanner
import com.gmvpn.engine.SubscriptionTextNormalizer
import com.gmvpn.engine.ShareLinkParser
import com.gmvpn.engine.SingBoxRenderer
import com.gmvpn.engine.SingBoxDnsNormalizer
import com.gmvpn.engine.NativeOutboundRoutingPolicy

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
import android.os.ParcelFileDescriptor
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.ServerSocket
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
 * Reserve probes use one persistent Xray or isolated sing-box instance owned
 * by this process. Full tests remain outside this worker.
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

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GoatVPN-HealthProbe").apply { isDaemon = true }
    }
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    private val bridgeLeaseAcquired = AtomicBoolean(false)

    @Volatile private var reserveConfigId: String? = null
    @Volatile private var reserveSocksPort: Int? = null
    @Volatile private var reserveCoreRunning = false
    @Volatile private var reserveDnsConfigured = false
    @Volatile private var reserveDnsServer: String? = null
    @Volatile private var reserveNetworkHandle: Long? = null
    @Volatile private var reserveShareLinkHash: Int? = null
    @Volatile private var reserveEngine: String? = null
    @Volatile private var reserveSingBoxClient: SingBoxReserveEngineClient? = null
    @Volatile private var libXrayInitialized = false
    private val libXrayInitLock = Any()

    private val dialerController = object : NativeXrayProtectCallback {
        override fun protectFd(fd: Long): Boolean = protectThroughBridge(fd)
    }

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
        DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, "$packageName:xray_health")
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "HEALTH_SERVICE_CREATED",
            module = "XrayHealthService",
            fields = mapOf("pid" to android.os.Process.myPid())
        )

        val bound = BridgeConnectionManager.acquire(applicationContext)
        bridgeLeaseAcquired.set(bound)
        Log.i(TAG, "BRIDGE_LEASE_REQUESTED acquired=$bound")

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
        val dns = direct.dnsServer
            ?: throw IllegalStateException(direct.reason ?: "Direct DNS unavailable")
        val networkHandle = direct.network?.networkHandle
        val shareLinkHash = shareLink.hashCode()
        val fingerprint = EngineCompatibilityStore.fingerprint(shareLink)
        val savedEngine = EngineCompatibilityStore.get(applicationContext, fingerprint)?.engine
        val routePlan = runCatching { EngineRoutePlanner.plan(shareLink) }.getOrNull()
        val plannedEngine = routePlan?.engine?.name ?: "XRAY"
        var desiredEngine = savedEngine ?: plannedEngine
        when (routePlan?.format) {
            EngineRoutePlanner.InputFormat.XRAY_JSON -> desiredEngine = "XRAY"
            EngineRoutePlanner.InputFormat.SING_BOX_JSON -> desiredEngine = "SING_BOX"
            else -> Unit
        }
        if (desiredEngine !in setOf("XRAY", "SING_BOX")) desiredEngine = "XRAY"
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "ENGINE_ROUTE_DECISION",
            module = "XrayHealthService",
            message = routePlan?.reason.orEmpty(),
            fields = mapOf(
                "configId" to configId,
                "configFingerprint" to fingerprint,
                "inputFormat" to routePlan?.format?.name,
                "protocol" to routePlan?.protocol,
                "plannedEngine" to plannedEngine,
                "selectedEngine" to desiredEngine,
                "routeReason" to routePlan?.reason,
                "adapterRejections" to routePlan?.adapterRejections?.map { rejection ->
                    mapOf(
                        "protocol" to rejection.protocol,
                        "stage" to rejection.stage,
                        "exceptionType" to rejection.exceptionType,
                        "code" to rejection.code,
                        "field" to rejection.field
                    )
                }.orEmpty()
            )
        )
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "RESERVE_ENGINE_SELECTED",
            module = "XrayHealthService",
            message = routePlan?.reason.orEmpty(),
            fields = mapOf(
                "configId" to configId,
                "configFingerprint" to fingerprint,
                "savedEngine" to savedEngine,
                "plannedEngine" to plannedEngine,
                "selectedEngine" to desiredEngine,
                "inputFormat" to routePlan?.format?.name,
                "protocol" to routePlan?.protocol,
                "routeReason" to routePlan?.reason,
                "adapterRejectionCount" to routePlan?.adapterRejections?.size,
                "adapterRejections" to routePlan?.adapterRejections?.map { rejection ->
                    mapOf(
                        "protocol" to rejection.protocol,
                        "stage" to rejection.stage,
                        "exceptionType" to rejection.exceptionType,
                        "code" to rejection.code,
                        "field" to rejection.field
                    )
                }.orEmpty(),
                "selectionSource" to when (routePlan?.format) {
                    EngineRoutePlanner.InputFormat.XRAY_JSON,
                    EngineRoutePlanner.InputFormat.SING_BOX_JSON -> "INPUT_FORMAT_REQUIRED"
                    else -> if (savedEngine != null) "PERSISTED_VERIFIED_COMPATIBILITY" else "ROUTE_PLANNER"
                },
                "directNetworkHandle" to networkHandle,
                "directDnsServer" to dns
            )
        )
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "RESERVE_CORE_START_ATTEMPT",
            module = "XrayHealthService",
            fields = mapOf(
                "configId" to configId,
                "configFingerprint" to fingerprint,
                "engine" to desiredEngine,
                "networkHandle" to networkHandle,
                "dnsServer" to dns,
                "reusingExistingCore" to (reserveCoreRunning && reserveConfigId == configId)
            )
        )

        if (reserveCoreRunning &&
            reserveConfigId == configId &&
            reserveEngine == desiredEngine &&
            reserveDnsServer == dns &&
            reserveNetworkHandle == networkHandle &&
            reserveShareLinkHash == shareLinkHash
        ) {
            val existingPort = reserveSocksPort
            if (existingPort != null && isReserveSocksListenerAlive(existingPort)) {
                return
            }
            Log.w(TAG, "RESERVE_CORE_STALE configId=$configId port=$existingPort; restarting=true")
        } else if (reserveCoreRunning) {
            Log.i(
                TAG,
                "RESERVE_CORE_CONTEXT_CHANGED configId=$configId dnsChanged=${reserveDnsServer != dns} " +
                    "networkChanged=${reserveNetworkHandle != networkHandle} " +
                    "shareLinkChanged=${reserveShareLinkHash != shareLinkHash}"
            )
        }
        if (!stopReserveCore()) {
            throw IllegalStateException("Previous Reserve Xray Core shutdown is unconfirmed; refusing to start another Core")
        }

        ensureBridgeReady()

        if (desiredEngine == "SING_BOX") {
            try {
                startSingBoxReserveCore(
                    configId = configId,
                    shareLink = shareLink,
                    dnsEndpoint = dns,
                    networkHandle = networkHandle,
                    shareLinkHash = shareLinkHash
                )
                return
            } catch (error: Exception) {
                val classification = EngineFailureClassifier.classify(error)
                val routePlan = runCatching { EngineRoutePlanner.plan(shareLink) }.getOrNull()
                val fallbackProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "ss", "socks")
                val protocols = routePlan?.protocol.orEmpty().split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                val canFallback = classification.fallbackEligible &&
                    routePlan?.format == EngineRoutePlanner.InputFormat.SHARE_LINK &&
                    protocols.isNotEmpty() && protocols.all { it in fallbackProtocols }
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = if (canFallback) "RESERVE_SINGBOX_XRAY_FALLBACK_REQUESTED" else "RESERVE_SINGBOX_START_REJECTED",
                    level = if (canFallback) "WARN" else "ERROR",
                    module = "XrayHealthService",
                    message = classification.evidence,
                    fields = mapOf(
                        "configId" to configId,
                        "configFingerprint" to fingerprint,
                        "selectedEngine" to "SING_BOX",
                        "failureKind" to classification.kind.name,
                        "fallbackEligible" to classification.fallbackEligible,
                        "fallbackAllowedForProtocol" to (routePlan?.format == EngineRoutePlanner.InputFormat.SHARE_LINK &&
                            protocols.isNotEmpty() && protocols.all { it in fallbackProtocols }),
                        "protocol" to routePlan?.protocol
                    ),
                    error = error
                )
                if (!stopReserveCore()) {
                    throw IllegalStateException(
                        "Reserve sing-box shutdown is unconfirmed; refusing to start another engine",
                        error
                    )
                }
                if (!canFallback) throw error
                desiredEngine = "XRAY"
            }
        }

        ensureLibXrayInitialized()

        try {
            reserveDnsConfigured = true
            NativeXrayBridge.setDns(dns)

            val outbounds = convertShareLink(shareLink)
            val port = getFreePort()
            val inbound = JSONObject()
                .put("tag", "health-socks-in")
                .put("listen", "127.0.0.1")
                .put("port", port)
                .put("protocol", "socks")
                .put(
                    "settings",
                    JSONObject()
                        .put("auth", "noauth")
                        .put("udp", false)
                        .put("ip", "127.0.0.1")
                )

            val errorLogFile = File(filesDir, "xray-health-error.log")
            val accessLogFile = File(filesDir, "xray-health-access.log")
            runCatching {
                errorLogFile.writeText("")
                accessLogFile.writeText("")
            }.onFailure { error -> Log.w(TAG, "HEALTH_CORE_LOG_RESET_FAILED", error) }
            val errorLog = errorLogFile.absolutePath
            val accessLog = accessLogFile.absolutePath
            val xrayJson = JSONObject()
                .put(
                    "log",
                    JSONObject()
                        .put("loglevel", "warning")
                        .put("error", errorLog)
                        .put("access", accessLog)
                        .put("dnsLog", true)
                )
                .put("inbounds", JSONArray().put(inbound))
                .put("outbounds", outbounds)

            // Persist the shutdown-verification context before invoking native
            // code: runXray may partially start and then throw.
            reserveCoreRunning = true
            reserveEngine = "XRAY"
            reserveConfigId = configId
            reserveSocksPort = port
            reserveDnsServer = dns
            reserveNetworkHandle = networkHandle
            reserveShareLinkHash = shareLinkHash
            DiagnosticLogger.record("ENGINE", "XRAY_RESERVE_START_REQUESTED", module = "XrayHealthService",
                fields = mapOf("configId" to configId, "socksPort" to port,
                    "outboundCount" to (xrayJson.optJSONArray("outbounds")?.length() ?: 0),
                    "inboundCount" to (xrayJson.optJSONArray("inbounds")?.length() ?: 0),
                    "dnsConfigured" to xrayJson.has("dns"), "networkHandle" to networkHandle))
            val nativeStartAt = android.os.SystemClock.elapsedRealtime()
            invokeLibXray("runXray", JSONObject().put("xrayJson", xrayJson.toString()))
            DiagnosticLogger.record("ENGINE", "XRAY_RESERVE_START_NATIVE_RETURNED", module = "XrayHealthService",
                fields = mapOf("configId" to configId, "socksPort" to port,
                    "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - nativeStartAt)))

            val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var socksReady = false
            while (!socksReady && System.nanoTime() < readyDeadline) {
                socksReady = isReserveSocksListenerAlive(port)
                if (!socksReady) Thread.sleep(100L)
            }
            if (!socksReady) {
                throw IllegalStateException("Reserve Xray SOCKS listener did not become ready")
            }

            Log.i(TAG, "RESERVE_CORE_STARTED configId=$configId socksPort=$port persistent=true")
            DiagnosticLogger.record(
                category = "HEALTH",
                event = "RESERVE_HEALTH_CORE_STARTED",
                module = "XrayHealthService",
                fields = mapOf(
                    "configId" to configId,
                    "engine" to "XRAY",
                    "socksPort" to port,
                    "networkHandle" to networkHandle
                )
            )
        } catch (error: Exception) {
            DiagnosticLogger.error(
                category = "HEALTH",
                event = "RESERVE_CORE_START_FAILED",
                module = "XrayHealthService",
                error = error,
                fields = mapOf(
                    "configId" to configId,
                    "configFingerprint" to fingerprint,
                    "attemptedEngine" to desiredEngine,
                    "networkHandle" to networkHandle,
                    "dnsServer" to dns
                )
            )
            val stopped = stopReserveCore()
            if (!stopped) {
                Log.e(TAG, "RESERVE_CORE_START_FAILURE_CLEANUP_UNCONFIRMED; future starts must remain blocked")
            }
            throw error
        }
    }

    private fun startSingBoxReserveCore(
        configId: String,
        shareLink: String,
        dnsEndpoint: String,
        networkHandle: Long?,
        shareLinkHash: Int
    ) {
        val plan = EngineRoutePlanner.plan(shareLink)
        require(plan.engine == EngineRoutePlanner.Engine.SING_BOX) {
            "Reserve sing-box runtime cannot represent ${plan.engine}: ${plan.reason}"
        }
        // The planner may classify a raw share-link as SING_BOX_JSON after
        // adapting it. Never feed that original ss:// / vless:// text to
        // JSONObject; use the exact canonical adapter payload.
        val canonicalJson = EngineRoutePlanner.toSingBoxConfigJson(shareLink)
        val root = JSONObject(canonicalJson)
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "RESERVE_CANONICAL_SINGBOX_CONFIG_READY",
            module = "XrayHealthService",
            fields = mapOf(
                "configId" to configId,
                "inputFormat" to plan.format.name,
                "routeReason" to plan.reason,
                "outboundCount" to (root.optJSONArray("outbounds")?.length() ?: 0),
                "endpointCount" to (root.optJSONArray("endpoints")?.length() ?: 0),
                "sourceWasJson" to canonicalJson.trimStart().startsWith("{")
            )
        )
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Reserve sing-box config has no outbounds")
        NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds)
        val endpointTags = root.optJSONArray("endpoints")?.let { endpoints ->
            (0 until endpoints.length()).mapNotNull { endpoints.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }.toSet()
        }.orEmpty()
        val selectedTag = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTags)
        val port = ServerSocket(0).use { it.localPort }
        root.put(
            "inbounds",
            JSONArray().put(
                JSONObject()
                    .put("type", "socks")
                    .put("tag", "health-socks-in")
                    .put("listen", "127.0.0.1")
                    .put("listen_port", port)
            )
        )
        val route = root.optJSONObject("route") ?: JSONObject().also { root.put("route", it) }
        NativeOutboundRoutingPolicy.setSingBoxFinal(route, selectedTag, outbounds)
        route.put("auto_detect_interface", false)
        route.put("rules", JSONArray())
        SingBoxDnsNormalizer.normalize(
            root,
            remoteDnsDetour = selectedTag,
            addRemoteDnsWhenMissing = true,
            bootstrapDnsEndpoint = dnsEndpoint,
            ipFamily = "AUTO",
            ensureDnsHijack = false
        )

        val client = SingBoxReserveEngineClient(applicationContext)
        reserveSingBoxClient = client
        reserveCoreRunning = true
        reserveEngine = "SING_BOX"
        reserveConfigId = configId
        reserveSocksPort = port
        reserveDnsServer = dnsEndpoint
        reserveNetworkHandle = networkHandle
        reserveShareLinkHash = shareLinkHash

        val host = object : ISingBoxVpnHost.Stub() {
            override fun duplicateTunFd(): ParcelFileDescriptor {
                throw UnsupportedOperationException("Reserve sing-box runtime must not request a TUN")
            }

            override fun protectSocket(socket: ParcelFileDescriptor): Boolean {
                return try {
                    BridgeConnectionManager.protect(socket.fd.toLong())
                } finally {
                    runCatching { socket.close() }
                }
            }

            override fun recordEngineLog(level: String, message: String) {
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "RESERVE_SINGBOX_NATIVE_LOG",
                    level = level,
                    module = "XrayHealthService",
                    message = message.take(2000),
                    fields = mapOf("configId" to configId)
                )
            }
        }
        val version = client.start(root.toString(), host)
        check(client.isRunning()) { "Reserve sing-box runtime did not report running" }
        val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var socksReady = false
        while (!socksReady && System.nanoTime() < readyDeadline) {
            socksReady = isReserveSocksListenerAlive(port)
            if (!socksReady) Thread.sleep(100L)
        }
        if (!socksReady) throw IllegalStateException("Reserve sing-box SOCKS listener did not become ready")
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "RESERVE_HEALTH_CORE_STARTED",
            module = "XrayHealthService",
            fields = mapOf(
                "configId" to configId,
                "configFingerprint" to EngineCompatibilityStore.fingerprint(shareLink),
                "engine" to "SING_BOX",
                "version" to version,
                "socksPort" to port,
                "networkHandle" to networkHandle
            )
        )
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
        if (reserveCoreRunning && reserveEngine == "SING_BOX") {
            val port = reserveSocksPort
            val client = reserveSingBoxClient
            if (port == null || client == null) {
                Log.e(TAG, "RESERVE_SINGBOX_STOP_UNCONFIRMED reason=CLIENT_OR_SOCKS_PORT_UNKNOWN")
                return false
            }
            if (!client.stop()) {
                Log.e(TAG, "RESERVE_SINGBOX_STOP_UNCONFIRMED reason=REMOTE_STOP_FAILED port=$port")
                return false
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline && isReserveSocksListenerAlive(port)) {
                try {
                    Thread.sleep(100L)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    Log.e(TAG, "RESERVE_SINGBOX_STOP_UNCONFIRMED reason=INTERRUPTED")
                    return false
                }
            }
            if (isReserveSocksListenerAlive(port)) {
                Log.e(TAG, "RESERVE_SINGBOX_STOP_UNCONFIRMED reason=SOCKS_LISTENER_STILL_ALIVE port=$port")
                return false
            }
            client.shutdown()
            reserveSingBoxClient = null
            Log.i(TAG, "RESERVE_SINGBOX_STOP_CONFIRMED configId=$reserveConfigId")
        }
        if (reserveCoreRunning && reserveEngine != "SING_BOX") {
            val port = reserveSocksPort
            if (port == null) {
                Log.e(TAG, "RESERVE_CORE_STOP_UNCONFIRMED reason=SOCKS_PORT_UNKNOWN")
                return false
            }
            try {
                invokeLibXray("stopXray")
            } catch (error: Exception) {
                // An absent SOCKS listener does not prove that a partially
                // started native Core has stopped.
                Log.e(TAG, "RESERVE_CORE_STOP_UNCONFIRMED reason=STOP_CALL_FAILED; retainingRuntimeState=true", error)
                return false
            }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < deadline) {
                if (!isReserveSocksListenerAlive(port)) break
                try {
                    Thread.sleep(100L)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    Log.e(TAG, "RESERVE_CORE_STOP_UNCONFIRMED reason=INTERRUPTED; retainingRuntimeState=true")
                    return false
                }
            }
            if (isReserveSocksListenerAlive(port)) {
                Log.e(TAG, "RESERVE_CORE_STOP_UNCONFIRMED socksPort=$port; retainingRuntimeState=true")
                return false
            }
        }

        reserveCoreRunning = false
        reserveEngine = null
        reserveSingBoxClient = null
        reserveConfigId = null
        reserveSocksPort = null
        reserveDnsServer = null
        reserveNetworkHandle = null
        reserveShareLinkHash = null
        if (reserveDnsConfigured) {
            try {
                NativeXrayBridge.resetDns()
                reserveDnsConfigured = false
            } catch (error: Exception) {
                Log.e(TAG, "RESERVE_DNS_RESET_FAILED; keepingDnsConfiguredFlag=true", error)
                return false
            }
        }
        return true
    }

    private fun convertShareLink(shareLink: String): JSONArray {
        // Keep Reserve lightweight probes on the exact same conversion path
        // used by full tests and production Xray startup. This also applies
        // legacy VMess normalization and validates non-empty outbound objects.
        return XrayConfigConverter.convertShareLinksToOutbounds(
            links = shareLink,
            logTag = TAG
        )
    }

    private fun getFreePort(): Int {
        val response = invokeLibXray("getFreePorts", JSONObject().put("count", 1))
        val ports = response.optJSONObject("data")?.optJSONArray("ports")
            ?: throw IllegalStateException("No free port returned")
        if (ports.length() == 0) throw IllegalStateException("No free port available")
        return ports.getInt(0)
    }

    private fun invokeLibXray(method: String, payload: JSONObject = JSONObject()): JSONObject {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val trace = method in setOf("runXray", "stopXray", "setDNS", "resetDNS", "getFreePorts")
        if (trace) DiagnosticLogger.record("ENGINE", "XRAY_HEALTH_NATIVE_CALL_BEGIN", module = "XrayHealthService",
            fields = mapOf("method" to method, "payloadBytes" to payload.toString().toByteArray(Charsets.UTF_8).size))
        val request = JSONObject()
            .put("apiVersion", 3)
            .put("method", method)
            .put("payload", payload)
        try {
            val response = JSONObject(NativeXrayBridge.invokeNative(request.toString()))
            if (!response.optBoolean("success")) throw IllegalStateException(response.optString("error", "$method failed"))
            if (trace) DiagnosticLogger.record("ENGINE", "XRAY_HEALTH_NATIVE_CALL_SUCCEEDED", module = "XrayHealthService",
                fields = mapOf("method" to method, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            return response
        } catch (error: Throwable) {
            if (trace) DiagnosticLogger.error("ENGINE", "XRAY_HEALTH_NATIVE_CALL_FAILED", "XrayHealthService", error,
                mapOf("method" to method, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            throw error
        }
    }

    private fun ensureLibXrayInitialized() {
        if (libXrayInitialized) return
        synchronized(libXrayInitLock) {
            if (libXrayInitialized) return
            NativeXrayBridge.registerProtectCallback(dialerController)
            libXrayInitialized = true
            Log.i(TAG, "HEALTH_LIBXRAY_INITIALIZED")
        }
    }

    private fun ensureBridgeReady() {
        if (!bridgeLeaseAcquired.get() || !BridgeConnectionManager.awaitReady()) {
            throw IllegalStateException("Socket-protection bridge is disconnected")
        }
    }


    private fun protectThroughBridge(fd: Long): Boolean {
        // Native Core callbacks can arrive after this Service starts teardown.
        // Use the process-scoped bridge directly rather than this instance's
        // lease flag; the manager retains the binding for late callbacks.
        val startedAt = android.os.SystemClock.elapsedRealtime()
        return try {
            val result = BridgeConnectionManager.protect(fd)
            DiagnosticLogger.record("NETWORK", "XRAY_HEALTH_SOCKET_PROTECT_RESULT",
                level = if (result) "INFO" else "ERROR", module = "XrayHealthService",
                fields = mapOf("protected" to result, "fdAvailable" to (fd >= 0L),
                    "bridgeLeaseAcquired" to bridgeLeaseAcquired.get(),
                    "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            result
        } catch (error: Throwable) {
            DiagnosticLogger.error("NETWORK", "XRAY_HEALTH_SOCKET_PROTECT_FAILED", "XrayHealthService", error,
                mapOf("fdAvailable" to (fd >= 0L), "bridgeLeaseAcquired" to bridgeLeaseAcquired.get(),
                    "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            throw error
        }
    }


    private fun finishDestroyCleanup() {
        // This method is called only after the single-thread worker has
        // terminated, so no probe can still be using the Reserve Core.
        val stopped = stopReserveCore()
        if (!stopped) {
            Log.e(TAG, "HEALTH_SERVICE_DESTROY_CORE_STOP_UNCONFIRMED")
        }
        // Keep the process-scoped bridge lease until native shutdown is confirmed.
        if (stopped && bridgeLeaseAcquired.compareAndSet(true, false)) {
            BridgeConnectionManager.release()
        }
    }

    override fun onDestroy() {
        activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }

        // BridgeConnectionManager owns the binding independently of this Service.
        // Stop accepting work immediately. If a native operation ignores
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
