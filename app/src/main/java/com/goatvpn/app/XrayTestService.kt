package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge
import com.goatvpn.app.engine.NativeXrayProtectCallback
import com.gmvpn.engine.NativeOutboundRoutingPolicy

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.Message
import android.os.ParcelFileDescriptor
import android.os.Messenger
import android.util.Log
import com.goatvpn.app.data.DatabaseProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class XrayTestService : VpnService() {

    private lateinit var messenger: Messenger

    private val testIdCounter = AtomicLong(1)
    private val bridgeLeaseAcquired = AtomicBoolean(false)

    private val testRunning = AtomicBoolean(false)
    private val testCancelled = AtomicBoolean(false)
    private val testFinishing = AtomicBoolean(false)
    // If native Core shutdown cannot be confirmed, keep the test slot poisoned.
    // This prevents another test from starting in the same process over a possibly live Core.
    private val testCoreShutdownUnconfirmed = AtomicBoolean(false)
    // This service runs in its isolated :xray_test process. A poisoned native
    // Core can only be safely cleared by terminating that process.
    private val poisonedProcessRestartScheduled = AtomicBoolean(false)

    private val testStateLock = Any()
    private var activeTestType: String? = null

    private val activeWorker = AtomicReference<Thread?>(null)

    private val activeDownloadConnection =
        AtomicReference<java.net.HttpURLConnection?>(null)

    private val activeDownloadOperationId =
        AtomicReference<String?>(null)

    // سوکت مستقل تست IPv6 برای امکان لغو فوری توسط Active Health
    private val activeIpv6Socket =
        AtomicReference<Socket?>(null)

    // Bounded, asynchronous transport tracing runs only after a failed download
    // or a failed direct-control measurement. It never changes test verdicts.
    private val transportTraceBudget = AtomicInteger(24)
    private val directNetworkRotation = AtomicInteger(0)
    private val selectedOutboundNetwork = AtomicReference<Network?>(null)

    companion object {

        private const val TAG = "XrayTestService"

        const val MSG_PING = 1
        const val MSG_PONG = 2
        const val MSG_TEST_CONFIG = 3
        const val MSG_TEST_RESULT = 4
        const val MSG_TEST_ACTIVE_HEALTH = 5
        const val MSG_CANCEL_TEST = 6
        const val MSG_TEST_ACTIVE_SPEED = 7

        // درخواست مستقل تست قابلیت IPv6
        const val MSG_TEST_IPV6 = 8
        const val EXTRA_DIAGNOSTIC_RUN_ID = "diagnostic_run_id"

        const val EXTRA_CONFIG = "config"
        const val EXTRA_CONFIG_ID = "config_id"
        const val EXTRA_TRAFFIC_LOCK_KEY = "traffic_lock_key"
        const val EXTRA_SUCCESS = "success"
        const val EXTRA_RESULT = "result"
        const val EXTRA_ERROR = "error"
        const val EXTRA_STATUS = "status"
        const val EXTRA_TEST_TYPE = "test_type"
        const val EXTRA_IS_RETRY = "is_retry"
        const val EXTRA_CANCELLED = "cancelled"
        const val EXTRA_FORCE_CANCEL_ACTIVE = "force_cancel_active"

        const val EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS =
            "minimum_acceptable_speed_kbps"

        private const val DOWNLOAD_URL_CACHEFLY =
            "https://cachefly.cachefly.net/50mb.test"

        private const val DOWNLOAD_URL_CLOUDFLARE =
            "https://speed.cloudflare.com/__down?bytes=524288"

        // Target 1 = Cloudflare
        // Target 2 = CacheFly
        private const val DOWNLOAD_URL_TARGET_1 =
            DOWNLOAD_URL_CLOUDFLARE

        private const val DOWNLOAD_URL_TARGET_2 =
            DOWNLOAD_URL_CACHEFLY

        private const val PROXY_DOWNLOAD_SIZE_BYTES = 512L * 1024L
        private const val DIRECT_DOWNLOAD_SIZE_BYTES = 128L * 1024L
        private const val MINIMUM_DIRECT_SPEED_FOR_CONFIG_FAILURE_KBPS = 300.0

        private const val DEFAULT_SLOW_THRESHOLD_KBPS = 0.0

        private const val DOWNLOAD_CONNECT_TIMEOUT = 10_000
        private const val DOWNLOAD_READ_TIMEOUT = 15_000

        // Hard cap for TCP/TLS establishment and receipt of proxy HTTP headers.
        private const val PROXY_RESPONSE_TIMEOUT_MS = 8_000L

        // مهلت انتقال بدنه برای دانلودهای 512KB
        private const val PROXY_TRANSFER_TIMEOUT_MS = 20_000L

        // -----------------------------------------------------
        // IPv6 capability probe
        // -----------------------------------------------------

        // این مقصدها IPv6-only هستند؛ پاسخ موفق آن‌ها
        // نشان می‌دهد اتصال واقعاً با IPv6 برقرار شده است.
        private const val IPV6_PROBE_TARGET_1 =
            "ipv6.icanhazip.com"

        private const val IPV6_PROBE_TARGET_2 =
            "api6.ipify.org"

        // مقصد کنترل IPv4-only
        private const val IPV4_CONTROL_TARGET =
            "ipv4.icanhazip.com"

        private const val IPV6_PROBE_CONNECT_TIMEOUT_MS = 8_000
        private const val IPV6_PROBE_READ_TIMEOUT_MS = 8_000

        private const val IPV6_TEST_DEFAULT_THRESHOLD = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
    }

    private val dialerController = object : NativeXrayProtectCallback {
        override fun protectFd(fd: Long): Boolean {
            val startedAt = System.nanoTime()
            var boundToSelectedNetwork: Boolean? = null
            val selectedNetwork = selectedOutboundNetwork.get()
            val protected = try {
                val protectionResult = protectThroughBridge(fd)
                if (protectionResult && selectedNetwork != null) {
                    ParcelFileDescriptor.fromFd(fd.toInt()).use { descriptor ->
                        selectedNetwork.bindSocket(descriptor.fileDescriptor)
                    }
                    boundToSelectedNetwork = true
                }
                protectionResult && (selectedNetwork == null || boundToSelectedNetwork == true)
            } catch (error: Exception) {
                DiagnosticLogger.error(
                    category = "XRAY_SOCKET",
                    event = "DIALER_PROTECT_OR_NETWORK_BIND_EXCEPTION",
                    module = "XrayTestService",
                    error = error,
                    fields = mapOf(
                        "bridgeLeaseAcquired" to bridgeLeaseAcquired.get(),
                        "networkHandle" to selectedNetwork?.networkHandle,
                        "bindAttempted" to (selectedNetwork != null)
                    )
                )
                false
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            DiagnosticLogger.record(
                category = "XRAY_SOCKET",
                event = "DIALER_PROTECT_CALLBACK_RESULT",
                level = if (protected) "INFO" else "ERROR",
                module = "XrayTestService",
                fields = mapOf(
                    "protected" to protected,
                    "boundToSelectedNetwork" to boundToSelectedNetwork,
                    "networkHandle" to selectedNetwork?.networkHandle,
                    "interfaceName" to selectedNetwork?.let { network ->
                        runCatching {
                            (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                                .getLinkProperties(network)?.interfaceName
                        }.getOrNull()
                    },
                    "elapsedMs" to elapsedMs,
                    "bridgeLeaseAcquired" to bridgeLeaseAcquired.get(),
                    "testRunning" to testRunning.get()
                )
            )
            return protected
        }
    }

    private class TestCancelledException :
        InterruptedException("Test cancelled by a higher-priority task")

    private fun ensureTestNotCancelled() {
        if (
            testCancelled.get() ||
            Thread.currentThread().isInterrupted
        ) {
            throw TestCancelledException()
        }
    }

    private fun markTestFinishing() {
        synchronized(testStateLock) {
            testFinishing.set(true)
        }
    }

    private fun createCancelledOutcome(
        slowThresholdKbps: Double
    ): TestOutcome {
        return TestOutcome(
            status = "CANCELLED",
            reason = "Preempted by priority Active Health",
            slowThresholdKbps = slowThresholdKbps
        )
    }

    private fun finalizeTestOutcome(
        outcome: TestOutcome,
        slowThresholdKbps: Double
    ): TestOutcome {
        val testType = synchronized(testStateLock) { activeTestType ?: "UNKNOWN" }
        val finalOutcome = synchronized(testStateLock) {
            testFinishing.set(true)

            if (
                testCancelled.get() ||
                Thread.currentThread().isInterrupted
            ) {
                createCancelledOutcome(slowThresholdKbps)
            } else {
                outcome
            }
        }
        DiagnosticLogger.record(
            category = when {
                testType.contains("IPV6") -> "IPV6"
                testType.contains("BOOTSTRAP") -> "BOOTSTRAP"
                testType.contains("ACTIVE") -> "ACTIVE"
                testType.contains("RESERVE") -> "RESERVE"
                testType.contains("GENERAL") -> "GENERAL"
                testType.contains("OPTIMIZATION") -> "OPTIMIZATION"
                else -> "TEST"
            },
            event = "XRAY_TEST_FINALIZED",
            level = when (finalOutcome.status) {
                "FAIL" -> "ERROR"
                "SLOW", "INCONCLUSIVE", "CANCELLED", "UNSUPPORTED" -> "WARN"
                else -> "INFO"
            },
            module = "XrayTestService",
            message = finalOutcome.reason.orEmpty(),
            fields = mapOf(
                "testType" to testType,
                "status" to finalOutcome.status,
                "downloadSpeedKbps" to finalOutcome.downloadSpeedKbps,
                "directSpeedKbps" to finalOutcome.directSpeedKbps,
                "directHealthy" to finalOutcome.directHealthy,
                "target1SpeedKbps" to finalOutcome.target1SpeedKbps,
                "target2SpeedKbps" to finalOutcome.target2SpeedKbps,
                "successfulTarget" to finalOutcome.successfulDownloadTarget,
                "bestMeasuredTarget" to finalOutcome.bestMeasuredTarget,
                "proxyBytesRead" to finalOutcome.proxyBytesRead,
                "thresholdKbps" to finalOutcome.slowThresholdKbps,
                "pingMs" to finalOutcome.pingMs,
                "target1TtfbMs" to finalOutcome.target1TtfbMs,
                "target2TtfbMs" to finalOutcome.target2TtfbMs,
                "directTtfbMs" to finalOutcome.directTtfbMs,
                "target1TransferMs" to finalOutcome.target1TransferElapsedMs,
                "target2TransferMs" to finalOutcome.target2TransferElapsedMs,
                "directTransferMs" to finalOutcome.directTransferElapsedMs
            )
        )
        return finalOutcome
    }

    private fun releaseTestSlot(worker: Thread) {
        activeDownloadConnection.getAndSet(null)?.let {
            try {
                it.disconnect()
            } catch (e: Exception) {
                Log.w(TAG, "Final download disconnect failed", e)
            }
        }

        activeIpv6Socket.getAndSet(null)?.let {
            try {
                it.close()
            } catch (e: Exception) {
                Log.w(TAG, "Final IPv6 socket close failed", e)
            }
        }

        if (testCoreShutdownUnconfirmed.get()) {
            Log.e(TAG, "TEST_SLOT_RELEASE_BLOCKED reason=CORE_SHUTDOWN_UNCONFIRMED")
            return
        }

        synchronized(testStateLock) {
            activeWorker.compareAndSet(worker, null)
            activeTestType = null
            testRunning.set(false)
            testFinishing.set(false)
            testCancelled.set(false)
        }

        selectedOutboundNetwork.set(null)
        Log.d(TAG, "TEST_WORKER_FINISHED_SLOT_RELEASED")
    }

    private data class DirectNetworkInfo(
        val network: Network?,
        val dnsServer: String?,
        val reason: String? = null
    )

    private data class DirectTestResult(
        val speedKbps: Double?,
        val dnsServer: String?,
        val bytesRead: Long = 0L,
        val reason: String? = null,
        val ttfbMs: Long? = null,
        val transferElapsedMs: Long? = null
    )

    private data class DownloadMeasurement(
        val speedKbps: Double?,
        val bytesRead: Long,
        val elapsedMs: Long,
        val completed: Boolean,
        val reason: String? = null,
        val ttfbMs: Long? = null,
        val transferElapsedMs: Long? = null,
        val transferTimedOut: Boolean = false,
        val warmupBytes: Long = 0L,
        val warmupElapsedMs: Long? = null
    )

    private data class TestOutcome(
        val status: String,
        val pingMs: Long? = null,
        val directSpeedKbps: Double? = null,
        val downloadSpeedKbps: Double? = null,
        val reason: String? = null,
        val directHealthy: Boolean? = null,
        val target1SpeedKbps: Double? = null,
        val target2SpeedKbps: Double? = null,
        val successfulDownloadTarget: String? = null,
        val bestMeasuredTarget: String? = null,
        val proxyBytesRead: Long = 0L,
        val slowThresholdKbps: Double? = null,
        val target1TtfbMs: Long? = null,
        val target2TtfbMs: Long? = null,
        val directTtfbMs: Long? = null,
        val target1TransferElapsedMs: Long? = null,
        val target2TransferElapsedMs: Long? = null,
        val directTransferElapsedMs: Long? = null
    ) {

        fun toJson(): String {
            return JSONObject().apply {
                put("status", status)
                put("pingMs", pingMs ?: JSONObject.NULL)
                put("directSpeedKbps", directSpeedKbps ?: JSONObject.NULL)
                put("downloadSpeedKbps", downloadSpeedKbps ?: JSONObject.NULL)
                put("reason", reason ?: JSONObject.NULL)
                put("directHealthy", directHealthy ?: JSONObject.NULL)
                put("target1SpeedKbps", target1SpeedKbps ?: JSONObject.NULL)
                put("target2SpeedKbps", target2SpeedKbps ?: JSONObject.NULL)
                put(
                    "successfulDownloadTarget",
                    successfulDownloadTarget ?: JSONObject.NULL
                )
                put("bestMeasuredTarget", bestMeasuredTarget ?: JSONObject.NULL)
                put("proxyBytesRead", proxyBytesRead)
                put(
                    "slowThresholdKbps",
                    slowThresholdKbps ?: JSONObject.NULL
                )
                put("target1TtfbMs", target1TtfbMs ?: JSONObject.NULL)
                put("target2TtfbMs", target2TtfbMs ?: JSONObject.NULL)
                put("directTtfbMs", directTtfbMs ?: JSONObject.NULL)
                put(
                    "target1TransferElapsedMs",
                    target1TransferElapsedMs ?: JSONObject.NULL
                )
                put(
                    "target2TransferElapsedMs",
                    target2TransferElapsedMs ?: JSONObject.NULL
                )
                put(
                    "directTransferElapsedMs",
                    directTransferElapsedMs ?: JSONObject.NULL
                )
            }.toString()
        }
    }

    // ---------------------------------------------------------
    // IPv6 probe result
    // ---------------------------------------------------------

    private data class AddressFamilyProbeResult(
        val success: Boolean,
        val latencyMs: Long? = null,
        val failureKind: String? = null,
        val reason: String? = null
    )

    // ---------------------------------------------------------
    // Bridge protection
    // ---------------------------------------------------------

    private fun protectThroughBridge(fd: Long): Boolean {
        // Do not gate native callbacks on this Service instance's lease flag.
        // LibXray may invoke the registered controller asynchronously after
        // the worker finishes or this Service is destroyed. The process-scoped
        // BridgeConnectionManager keeps the socket-protection channel alive.
        val startedAt = android.os.SystemClock.elapsedRealtime()
        return try {
            val result = BridgeConnectionManager.protect(fd)
            DiagnosticLogger.record("NETWORK", "XRAY_TEST_SOCKET_PROTECT_RESULT",
                level = if (result) "INFO" else "ERROR", module = "XrayTestService",
                fields = mapOf("protected" to result, "fdAvailable" to (fd >= 0L),
                    "bridgeLeaseAcquired" to bridgeLeaseAcquired.get(),
                    "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            result
        } catch (error: Throwable) {
            DiagnosticLogger.error("NETWORK", "XRAY_TEST_SOCKET_PROTECT_FAILED", "XrayTestService", error,
                mapOf("fdAvailable" to (fd >= 0L), "bridgeLeaseAcquired" to bridgeLeaseAcquired.get(),
                    "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt)))
            throw error
        }
    }

    // ---------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, "$packageName:xray_test")
        DiagnosticLogger.record(
            category = "TEST", event = "XRAY_TEST_SERVICE_CREATED",
            module = "XrayTestService", fields = mapOf("pid" to android.os.Process.myPid())
        )

        Log.d(
            TAG,
            "PROCESS_CHECK pid=${android.os.Process.myPid()}"
        )

        val bound = BridgeConnectionManager.acquire(applicationContext)
        bridgeLeaseAcquired.set(bound)
        NativeXrayBridge.registerProtectCallback(dialerController)
        Log.d(TAG, "Bridge lease requested: $bound")
        messenger = Messenger(IncomingHandler())

        Log.i(
            TAG,
            "TEST_DOWNLOAD_LIMITS proxy=${PROXY_DOWNLOAD_SIZE_BYTES}B " +
                "direct=${DIRECT_DOWNLOAD_SIZE_BYTES}B " +
                "transferTimeout=${PROXY_TRANSFER_TIMEOUT_MS}ms " +
                "target1=CLOUDFLARE target2=CACHEFLY"
        )

        Log.i(
            TAG,
            "IPV6_PROBE_CONFIG " +
                "target1=$IPV6_PROBE_TARGET_1 " +
                "target2=$IPV6_PROBE_TARGET_2 " +
                "ipv4Control=$IPV4_CONTROL_TARGET " +
                "connectTimeout=${IPV6_PROBE_CONNECT_TIMEOUT_MS}ms " +
                "readTimeout=${IPV6_PROBE_READ_TIMEOUT_MS}ms"
        )

        Log.d(TAG, "Test service created")
    }

    override fun onBind(intent: Intent?): IBinder? {
        return if (intent?.action == SERVICE_INTERFACE) {
            super.onBind(intent)
        } else {
            messenger.binder
        }
    }

    // ---------------------------------------------------------
    // Direct network information
    // ---------------------------------------------------------

    private fun getDirectNetworkInfo(): DirectNetworkInfo {

        val connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager

        val candidates = connectivityManager.allNetworks
            .mapNotNull { network ->

                val capabilities =
                    connectivityManager.getNetworkCapabilities(network)
                        ?: return@mapNotNull null

                if (
                    !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET
                    ) ||
                    !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    ) ||
                    !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_NOT_VPN
                    )
                ) {
                    return@mapNotNull null
                }

                val priority = when {
                    capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI
                    ) -> 0

                    capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR
                    ) -> 1

                    else -> 2
                }

                Triple(network, priority, capabilities)
            }
            .sortedBy { it.second }

        if (candidates.isEmpty()) {
            DiagnosticLogger.record("NETWORK", "XRAY_TEST_DIRECT_NETWORK_UNAVAILABLE", level = "WARN",
                module = "XrayTestService", fields = mapOf("availableNetworkCount" to connectivityManager.allNetworks.size))
            return DirectNetworkInfo(
                network = null,
                dnsServer = null,
                reason = "No validated direct network available"
            )
        }

        val rejectedDnsServers = mutableListOf<String>()
        val rotationStart = Math.floorMod(directNetworkRotation.getAndIncrement(), candidates.size)
        val orderedCandidates = candidates.drop(rotationStart) + candidates.take(rotationStart)
        DiagnosticLogger.record(
            category = "NETWORK", event = "XRAY_TEST_NETWORK_ROTATION",
            module = "XrayTestService",
            fields = mapOf("candidateCount" to candidates.size, "rotationStartIndex" to rotationStart,
                "orderedNetworkHandles" to orderedCandidates.map { it.first.networkHandle },
                "selectionPolicy" to "ROUND_ROBIN_VALIDATED_PHYSICAL_NETWORKS")
        )
        selectedOutboundNetwork.set(null)
        for ((network, _, capabilities) in orderedCandidates) {
            ensureTestNotCancelled()

            val linkProperties = connectivityManager.getLinkProperties(network)
            val dnsServers = linkProperties?.dnsServers.orEmpty()
            val selection = DirectDnsResolver.select(dnsServers)
            if (selection == null) {
                rejectedDnsServers += dnsServers.map { it.hostAddress ?: it.toString() }
                continue
            }

            val allRejected = rejectedDnsServers + selection.rejectedServers
            Log.i(
                TAG,
                "DIRECT_NETWORK_SELECTED network=$network dns=${selection.endpoint} " +
                    "dnsSource=${selection.source}"
            )
            DiagnosticLogger.record(
                category = "TEST",
                event = "DIRECT_NETWORK_DNS_SELECTED",
                module = TAG,
                fields = mapOf(
                    "network" to network.toString(),
                    "networkHandle" to network.networkHandle,
                    "transport" to when {
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                        else -> "OTHER"
                    },
                    "internet" to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    "validated" to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    "notVpn" to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                    "notMetered" to capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    "downstreamKbps" to capabilities.linkDownstreamBandwidthKbps,
                    "upstreamKbps" to capabilities.linkUpstreamBandwidthKbps,
                    "interfaceName" to linkProperties?.interfaceName,
                    "dnsServers" to dnsServers.mapNotNull { it.hostAddress },
                    "linkAddressCount" to linkProperties?.linkAddresses?.size,
                    "routeCount" to linkProperties?.routes?.size,
                    "proxyConfigured" to (linkProperties?.httpProxy != null),
                    "dnsEndpoint" to selection.endpoint,
                    "dnsSource" to selection.source,
                    "rejectedDnsServers" to allRejected,
                    "privateDnsActive" to (linkProperties?.isPrivateDnsActive == true),
                    "privateDnsServerName" to linkProperties?.privateDnsServerName
                )
            )

            selectedOutboundNetwork.set(network)
            return DirectNetworkInfo(
                network = network,
                dnsServer = selection.endpoint
            )
        }

        // A validated physical network exists, but Android exposed no usable
        // unicast resolver. Use the same protected public fallback as the
        // selector rather than passing ::1/127.0.0.1 into libXray.
        val fallbackNetwork = orderedCandidates.firstOrNull()?.first
        if (fallbackNetwork != null) {
            val fallback = DirectDnsResolver.fallback(rejectedDnsServers)
            Log.w(
                TAG,
                "DIRECT_NETWORK_DNS_FALLBACK network=$fallbackNetwork " +
                    "dns=${fallback.endpoint} rejected=$rejectedDnsServers"
            )
            DiagnosticLogger.record(
                category = "TEST",
                event = "DIRECT_NETWORK_DNS_FALLBACK",
                level = "WARN",
                module = TAG,
                fields = mapOf(
                    "network" to fallbackNetwork.toString(),
                    "networkHandle" to fallbackNetwork.networkHandle,
                    "transport" to candidates.firstOrNull()?.third?.let { caps ->
                        when {
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                            else -> "OTHER"
                        }
                    },
                    "dnsServersRejected" to rejectedDnsServers,
                    "dnsEndpoint" to fallback.endpoint,
                    "dnsSource" to fallback.source,
                    "rejectedDnsServers" to fallback.rejectedServers
                )
            )
            selectedOutboundNetwork.set(fallbackNetwork)
            return DirectNetworkInfo(
                network = fallbackNetwork,
                dnsServer = fallback.endpoint
            )
        }

        return DirectNetworkInfo(
            network = null,
            dnsServer = null,
            reason = "No validated direct network available"
        )
    }

    /**
     * Returns the Android Network that represents the app's active VPN.
     * Active Health must bind to this Network, not to an implicit process
     * default route that could bypass the VPN after a Core switch.
     */
    private fun getActiveVpnNetwork(): Network? {
        val connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        val vpnNetworks = connectivityManager.allNetworks.filter { network ->
            val capabilities = connectivityManager.getNetworkCapabilities(network)
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        val selected = connectivityManager.activeNetwork
            ?.takeIf { active -> vpnNetworks.any { it == active } }
            ?: vpnNetworks.firstOrNull()

        DiagnosticLogger.record(
            category = "ACTIVE",
            event = "ACTIVE_HEALTH_VPN_NETWORK_LOOKUP",
            level = if (selected != null) "INFO" else "WARN",
            module = "XrayTestService",
            fields = mapOf(
                "selected" to (selected != null),
                "networkHandle" to selected?.networkHandle,
                "vpnNetworkCount" to vpnNetworks.size
            )
        )
        return selected
    }

    // ---------------------------------------------------------
    // Direct internet speed test
    // ---------------------------------------------------------

    private fun testDirectInternetSpeed(
        preferredNetwork: Network? = null
    ): DirectTestResult {

        val connectivityManager =
            getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager

        val candidates = connectivityManager.allNetworks
            .mapNotNull { network ->

                val capabilities =
                    connectivityManager.getNetworkCapabilities(network)
                        ?: return@mapNotNull null

                if (
                    !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET
                    ) ||
                    !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED
                    ) ||
                    !capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_NOT_VPN
                    )
                ) {
                    return@mapNotNull null
                }

                val priority = when {
                    network == preferredNetwork -> -1

                    capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_WIFI
                    ) -> 0

                    capabilities.hasTransport(
                        NetworkCapabilities.TRANSPORT_CELLULAR
                    ) -> 1

                    else -> 2
                }

                Triple(network, priority, capabilities)
            }
            .sortedBy { it.second }

        if (candidates.isEmpty()) {
            return DirectTestResult(
                speedKbps = null,
                dnsServer = null,
                bytesRead = 0L,
                reason = "No validated direct network available"
            )
        }

        var lastReason = "Direct internet test failed"
        var totalBytesRead = 0L
        var lastTtfbMs: Long? = null
        var lastTransferElapsedMs: Long? = null

        for ((network, _, _) in candidates) {
            ensureTestNotCancelled()

            val linkProperties =
                connectivityManager.getLinkProperties(network)

            val dnsAddress =
                linkProperties?.dnsServers?.firstOrNull()

            if (dnsAddress == null) {
                lastReason = "Direct network DNS is unavailable"
                continue
            }

            val dnsHost = dnsAddress.hostAddress
                ?.substringBefore("%")
                ?: continue

            val dnsServer = if (dnsHost.contains(":")) {
                "[$dnsHost]:53"
            } else {
                "$dnsHost:53"
            }

            // Direct Fallback عمداً مانند قبل باقی مانده است.
            val measurement = downloadSpeed(
                urlString = DOWNLOAD_URL_CACHEFLY,
                network = network
            )
            scheduleTransportPhaseTrace(
                urlString = DOWNLOAD_URL_CACHEFLY,
                testId = -1L,
                path = "DIRECT_CONTROL",
                network = network
            )

            totalBytesRead += measurement.bytesRead
            lastTtfbMs = measurement.ttfbMs
            lastTransferElapsedMs = measurement.transferElapsedMs

            Log.i(
                TAG,
                "DIRECT_DOWNLOAD bytes=${measurement.bytesRead} " +
                    "totalBytes=$totalBytesRead " +
                    "elapsed=${measurement.elapsedMs}ms " +
                    "ttfb=${measurement.ttfbMs}ms " +
                    "transferElapsed=${measurement.transferElapsedMs}ms " +
                    "speed=${measurement.speedKbps}KB/s " +
                    "completed=${measurement.completed} " +
                    "reason=${measurement.reason}"
            )

            if (
                measurement.completed &&
                measurement.speedKbps != null &&
                measurement.speedKbps.isFinite()
            ) {

                Log.i(
                    TAG,
                    "DIRECT_SPEED=${measurement.speedKbps} KB/s"
                )

                return DirectTestResult(
                    speedKbps = measurement.speedKbps,
                    dnsServer = dnsServer,
                    bytesRead = totalBytesRead,
                    ttfbMs = measurement.ttfbMs,
                    transferElapsedMs = measurement.transferElapsedMs
                )
            }

            lastReason = measurement.reason
                ?: "Direct download incomplete: ${measurement.bytesRead} bytes"

            Log.w(
                TAG,
                "DIRECT_DOWNLOAD_INCOMPLETE network=$network reason=$lastReason"
            )
            scheduleTransportPhaseTrace(
                urlString = DOWNLOAD_URL_CACHEFLY,
                testId = -1L,
                path = "DIRECT_CONTROL",
                network = network
            )
        }

        return DirectTestResult(
            speedKbps = null,
            dnsServer = null,
            bytesRead = totalBytesRead,
            reason = lastReason,
            ttfbMs = lastTtfbMs,
            transferElapsedMs = lastTransferElapsedMs
        )
    }

    /**
     * A direct path below 300 KB/s is considered inconclusive only when the
     * proxy measurement is itself below the configured acceptance floor.
     * If proxy throughput already meets the floor, preserve the normal
     * positive-direct-connectivity check.
     */
    private fun isDirectHealthyForProxyResult(
        directSpeedKbps: Double?,
        proxySpeedKbps: Double?,
        minimumProxySpeedKbps: Double
    ): Boolean {
        val directSpeed = directSpeedKbps ?: return false
        if (!directSpeed.isFinite()) return false

        val proxyBelowFloor = proxySpeedKbps?.let {
            !it.isFinite() || it < minimumProxySpeedKbps
        } ?: true

        return if (proxyBelowFloor) {
            directSpeed >= MINIMUM_DIRECT_SPEED_FOR_CONFIG_FAILURE_KBPS
        } else {
            directSpeed > 0.0
        }
    }

    // ---------------------------------------------------------
    // Download measurement
    // ---------------------------------------------------------

    private fun scheduleTransportPhaseTrace(
        urlString: String,
        testId: Long,
        path: String,
        network: Network? = null,
        proxy: Proxy? = null
    ) {
        if (network == null && proxy == null) return
        if (transportTraceBudget.getAndDecrement() <= 0) return
        Thread(
            {
                recordTransportPhaseTrace(
                    urlString = urlString,
                    testId = testId,
                    path = path,
                    network = network,
                    proxy = proxy
                )
            },
            "GoatVPN-TransportTrace"
        ).apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Diagnostic-only connection that measures transport setup separately.
     * Direct Network traces expose DNS/TCP/TLS individually. SOCKS traces
     * cannot observe remote DNS inside Xray, so SOCKS connect is reported as
     * remote-DNS-plus-TCP rather than mislabelled as a local DNS measurement.
     */
    private fun recordTransportPhaseTrace(
        urlString: String,
        testId: Long,
        path: String,
        network: Network?,
        proxy: Proxy?
    ) {
        val url = runCatching { java.net.URL(urlString) }.getOrNull() ?: return
        val host = url.host
        val port = if (url.port > 0) url.port else 443
        val startedNs = System.nanoTime()
        var dnsMs: Long? = null
        var connectMs: Long? = null
        var tlsMs: Long? = null
        var firstByteMs: Long? = null
        var httpStatus: Int? = null
        var failureStage = if (proxy != null) "SOCKS_REMOTE_DNS_OR_TCP" else "DNS"
        var failure: Throwable? = null
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        try {
            ensureTestNotCancelled()
            val addresses = if (proxy == null && network != null) {
                val dnsStart = System.nanoTime()
                val resolved = network.getAllByName(host)
                dnsMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dnsStart)
                if (resolved.isEmpty()) throw UnknownHostException("No addresses returned for $host")
                resolved
            } else {
                emptyArray()
            }

            failureStage = if (proxy != null) "SOCKS_REMOTE_DNS_OR_TCP" else "TCP"
            val connectStart = System.nanoTime()
            rawSocket = if (proxy != null) {
                if (proxy.type() != Proxy.Type.SOCKS) {
                    throw IllegalArgumentException("Transport trace only supports SOCKS proxies")
                }
                Socket(proxy).apply {
                    connect(InetSocketAddress.createUnresolved(host, port), 2_500)
                }
            } else {
                val target = addresses.firstOrNull()
                    ?: throw UnknownHostException("No resolved address for $host")
                (network?.socketFactory?.createSocket() ?: Socket()).apply {
                    connect(InetSocketAddress(target, port), 2_500)
                }
            }
            rawSocket.soTimeout = 2_500
            connectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connectStart)

            failureStage = "TLS_HANDSHAKE"
            val tlsStart = System.nanoTime()
            sslSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(rawSocket, host, port, true) as SSLSocket
            sslSocket.soTimeout = 2_500
            sslSocket.startHandshake()
            val hostnameVerified = HttpsURLConnection.getDefaultHostnameVerifier()
                .verify(host, sslSocket.session)
            if (!hostnameVerified) throw SSLPeerUnverifiedException("TLS hostname verification failed for $host")
            tlsMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - tlsStart)

            failureStage = "HTTP_FIRST_BYTE"
            val requestPath = (url.file?.takeIf { it.isNotBlank() } ?: "/")
            val requestStart = System.nanoTime()
            val writer = BufferedWriter(OutputStreamWriter(sslSocket.outputStream, StandardCharsets.ISO_8859_1))
            writer.write("GET $requestPath HTTP/1.1\r\n")
            writer.write("Host: $host\r\n")
            writer.write("User-Agent: GoatVPN-Transport-Diagnostic/1.0\r\n")
            writer.write("Accept: */*\r\n")
            writer.write("Connection: close\r\n\r\n")
            writer.flush()
            val statusLine = BufferedReader(InputStreamReader(sslSocket.inputStream, StandardCharsets.ISO_8859_1)).readLine()
                ?: throw java.io.EOFException("No HTTP status line returned")
            firstByteMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - requestStart)
            httpStatus = statusLine.trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
            if (httpStatus == null) throw java.io.IOException("Invalid HTTP status line: $statusLine")
            failureStage = "COMPLETE"
        } catch (error: Throwable) {
            failure = error
        } finally {
            runCatching { sslSocket?.close() }
            if (sslSocket == null) runCatching { rawSocket?.close() }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
        DiagnosticLogger.record(
            category = "TRANSPORT",
            event = "TRANSPORT_PHASE_TRACE",
            level = if (failure == null) "INFO" else "WARN",
            module = "XrayTestService",
            message = failure?.let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.orEmpty(),
            fields = mapOf(
                "testId" to testId,
                "testType" to activeTestType,
                "path" to path,
                "host" to host,
                "port" to port,
                "dnsMs" to dnsMs,
                "connectMs" to connectMs,
                "connectMeaning" to if (proxy != null) "SOCKS_REMOTE_DNS_PLUS_TCP" else "TCP_CONNECT",
                "tlsHandshakeMs" to tlsMs,
                "firstByteMs" to firstByteMs,
                "httpStatus" to httpStatus,
                "failureStage" to failureStage,
                "success" to (failure == null),
                "elapsedMs" to elapsedMs,
                "networkHandle" to network?.networkHandle,
                "proxyType" to proxy?.type()?.name,
                "remoteDnsDelegatedToProxy" to (proxy != null),
                "diagnosticOnly" to true
            )
        )
    }

    private fun downloadSpeed(
        urlString: String,
        network: Network? = null,
        vpnNetwork: Network? = null,
        proxy: Proxy? = null
    ): DownloadMeasurement {

        // Shared Go/libXray engine for ordinary Active Speed and
        // temporary-Xray Reserve/General throughput tests. Keep explicit
        // Android Network-bound controls on their existing bound path.
        val selectedEngine = if (network == null && vpnNetwork == null) {
            "LIBXRAY_RPC"
        } else {
            "KOTLIN_HTTP_NETWORK_BOUND"
        }
        DiagnosticLogger.record(
            category = "TEST",
            event = "SPEEDTEST_ENGINE_SELECTED",
            module = "XrayTestService",
            fields = mapOf(
                "testType" to activeTestType,
                "engine" to selectedEngine,
                "networkBound" to (network != null || vpnNetwork != null),
                "proxyConfigured" to (proxy != null),
                "targetUrl" to urlString
            )
        )
        if (network == null && vpnNetwork == null) {
            return downloadSpeedViaLibXray(urlString, proxy)
        }

        var connection: java.net.HttpURLConnection? = null
        var targetHost = "unknown"
        val downloadPath = when {
            vpnNetwork != null -> "VPN_NETWORK"
            network != null -> "DIRECT"
            proxy != null -> "PROXY"
            else -> "DEFAULT"
        }

        // A VPN-bound Active health download is still a proxy-path test.
        // Only an explicitly selected physical network uses the smaller
        // direct-control payload.
        val targetBytes = if (network != null && vpnNetwork == null) {
            DIRECT_DOWNLOAD_SIZE_BYTES
        } else {
            PROXY_DOWNLOAD_SIZE_BYTES
        }

        val hasProxyTransferLimit =
            targetBytes == PROXY_DOWNLOAD_SIZE_BYTES

        var totalBytes = 0L
        var requestStartTimeNs = 0L
        var responseHeadersTimeNs = 0L
        var transferStartTimeNs = 0L
        var transferDeadlineTimeNs = 0L
        var transferFinishedAtNs = 0L
        var warmupEndedAtNs = 0L
        var warmupBytes = 0L
        var measuredBytes = 0L

        val transferTimeoutReached = AtomicBoolean(false)
        val responseTimeoutReached = AtomicBoolean(false)
        val responseHeadersSignal = CountDownLatch(1)
        val transferFinishedSignal = CountDownLatch(1)

        fun elapsedMs(): Long {
            if (requestStartTimeNs == 0L) return 0L

            return (
                (System.nanoTime() - requestStartTimeNs) / 1_000_000L
            ).coerceAtLeast(1L)
        }

        fun ttfbMs(): Long? {
            if (
                requestStartTimeNs == 0L ||
                responseHeadersTimeNs == 0L
            ) {
                return null
            }

            return (
                (responseHeadersTimeNs - requestStartTimeNs) / 1_000_000L
            ).coerceAtLeast(1L)
        }

        fun transferElapsedMs(): Long? {
            if (transferStartTimeNs == 0L) return null

            val endTimeNs = when {
                transferTimeoutReached.get() &&
                    transferDeadlineTimeNs > 0L -> {
                    transferDeadlineTimeNs
                }

                transferFinishedAtNs > 0L -> {
                    transferFinishedAtNs
                }

                else -> {
                    System.nanoTime()
                }
            }

            return (
                (endTimeNs - transferStartTimeNs) / 1_000_000L
            ).coerceAtLeast(1L)
        }

        fun currentSpeed(): Double? {
            val endTimeNs = when {
                transferTimeoutReached.get() && transferDeadlineTimeNs > 0L ->
                    transferDeadlineTimeNs
                transferFinishedAtNs > 0L -> transferFinishedAtNs
                else -> System.nanoTime()
            }
            val hasSteadyStateSample = warmupEndedAtNs > 0L && measuredBytes > 0L
            val measuredElapsedMs = if (hasSteadyStateSample) {
                ((endTimeNs - warmupEndedAtNs) / 1_000_000L).coerceAtLeast(1L)
            } else {
                transferElapsedMs() ?: return null
            }
            val bytesForSpeed = if (hasSteadyStateSample) measuredBytes else totalBytes
            if (bytesForSpeed <= 0L || measuredElapsedMs <= 0L) return null
            return bytesForSpeed / 1024.0 / (measuredElapsedMs / 1000.0)
        }

        try {

            val url = java.net.URL(urlString)
            targetHost = url.host

            val rawConnection = when {
                vpnNetwork != null -> vpnNetwork.openConnection(url)
                network != null -> network.openConnection(url)
                proxy != null -> url.openConnection(proxy)
                else -> url.openConnection()
            }

            connection = rawConnection as java.net.HttpURLConnection

            activeDownloadConnection.set(connection)
            ensureTestNotCancelled()

            connection.connectTimeout = DOWNLOAD_CONNECT_TIMEOUT
            connection.readTimeout = if (hasProxyTransferLimit) {
                PROXY_TRANSFER_TIMEOUT_MS.toInt() + 5_000
            } else {
                DOWNLOAD_READ_TIMEOUT
            }
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.instanceFollowRedirects = true

            connection.setRequestProperty(
                "User-Agent",
                "GoatVPN-Test/1.0"
            )

            connection.setRequestProperty("Accept", "*/*")

            connection.setRequestProperty(
                "Range",
                "bytes=0-${targetBytes - 1L}"
            )

            requestStartTimeNs = System.nanoTime()

            Log.d(
                TAG,
                "DOWNLOAD_START url=$urlString targetBytes=$targetBytes " +
                    "path=$downloadPath " +
                    "responseTimeout=${if (hasProxyTransferLimit) PROXY_RESPONSE_TIMEOUT_MS else "NONE"}ms " +
                    "transferTimeout=${if (hasProxyTransferLimit) PROXY_TRANSFER_TIMEOUT_MS else "NONE"}ms"
            )

            if (hasProxyTransferLimit) {
                val timeoutConnection = connection
                    ?: throw IllegalStateException("Download connection is unavailable")
                Thread(
                    {
                        try {
                            val headersReceived = responseHeadersSignal.await(
                                PROXY_RESPONSE_TIMEOUT_MS,
                                TimeUnit.MILLISECONDS
                            )
                            if (
                                !headersReceived &&
                                responseTimeoutReached.compareAndSet(false, true)
                            ) {
                                Log.w(
                                    TAG,
                                    "DOWNLOAD_RESPONSE_TIMEOUT " +
                                        "url=$urlString limit=${PROXY_RESPONSE_TIMEOUT_MS}ms " +
                                        "stage=CONNECT_TLS_OR_HEADERS"
                                )
                                try {
                                    timeoutConnection.disconnect()
                                } catch (e: Exception) {
                                    Log.w(TAG, "Response timeout disconnect failed", e)
                                }
                            }
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    },
                    "GoatVPN-Download-ResponseTimeout"
                ).apply {
                    isDaemon = true
                    start()
                }
            }

            connection.connect()

            ensureTestNotCancelled()

            val responseCode = connection.responseCode
            responseHeadersTimeNs = System.nanoTime()
            responseHeadersSignal.countDown()
            if (responseTimeoutReached.get()) {
                throw java.net.SocketTimeoutException(
                    "Proxy response timeout before HTTP headers"
                )
            }

            val measuredTtfbMs = ttfbMs()

            Log.d(
                TAG,
                "DOWNLOAD_HTTP_CODE url=$urlString code=$responseCode " +
                    "ttfb=${measuredTtfbMs}ms"
            )

            if (
                responseCode != java.net.HttpURLConnection.HTTP_OK &&
                responseCode != java.net.HttpURLConnection.HTTP_PARTIAL
            ) {

                DiagnosticLogger.record(
                    category = "TEST", event = "XRAY_DOWNLOAD_HTTP_REJECTED",
                    level = "WARN", module = "XrayTestService",
                    fields = mapOf(
                        "testType" to activeTestType,
                        "host" to targetHost,
                        "path" to downloadPath,
                        "httpStatus" to responseCode,
                        "targetBytes" to targetBytes,
                        "ttfbMs" to measuredTtfbMs
                    )
                )
                return DownloadMeasurement(
                    speedKbps = null,
                    bytesRead = 0L,
                    elapsedMs = elapsedMs(),
                    completed = false,
                    reason = "Download HTTP status: $responseCode",
                    ttfbMs = measuredTtfbMs,
                    transferElapsedMs = null
                )
            }

            transferStartTimeNs = System.nanoTime()

            if (hasProxyTransferLimit) {

                transferDeadlineTimeNs =
                    transferStartTimeNs +
                        TimeUnit.MILLISECONDS.toNanos(
                            PROXY_TRANSFER_TIMEOUT_MS
                        )

                val timeoutConnection = connection
                    ?: throw IllegalStateException(
                        "Download connection is unavailable"
                    )

                val deadlineNs = transferDeadlineTimeNs

                Thread(
                    {
                        try {
                            val remainingNs =
                                (deadlineNs - System.nanoTime())
                                    .coerceAtLeast(0L)

                            val finishedBeforeDeadline =
                                transferFinishedSignal.await(
                                    remainingNs,
                                    TimeUnit.NANOSECONDS
                                )

                            if (
                                !finishedBeforeDeadline &&
                                transferTimeoutReached.compareAndSet(
                                    false,
                                    true
                                )
                            ) {

                                Log.w(
                                    TAG,
                                    "DOWNLOAD_TRANSFER_TIMEOUT " +
                                        "url=$urlString " +
                                        "limit=${PROXY_TRANSFER_TIMEOUT_MS}ms " +
                                        "bytes=$totalBytes"
                                )

                                try {
                                    timeoutConnection.disconnect()
                                } catch (e: Exception) {
                                    Log.w(
                                        TAG,
                                        "Transfer timeout disconnect failed",
                                        e
                                    )
                                }
                            }

                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    },
                    "GoatVPN-Download-TransferTimeout"
                ).apply {
                    isDaemon = true
                    start()
                }
            }

            connection.inputStream.use { input ->

                val buffer = ByteArray(8192)

                while (totalBytes < targetBytes) {
                    ensureTestNotCancelled()

                    if (transferTimeoutReached.get()) {
                        break
                    }

                    if (
                        transferDeadlineTimeNs > 0L &&
                        System.nanoTime() >= transferDeadlineTimeNs
                    ) {
                        transferTimeoutReached.set(true)
                        break
                    }

                    val remaining = targetBytes - totalBytes

                    val requestedBytes = minOf(
                        buffer.size.toLong(),
                        remaining
                    ).toInt()

                    val count = input.read(
                        buffer,
                        0,
                        requestedBytes
                    )

                    ensureTestNotCancelled()

                    if (
                        transferTimeoutReached.get() ||
                        (
                            transferDeadlineTimeNs > 0L &&
                                System.nanoTime() >= transferDeadlineTimeNs
                            )
                    ) {
                        transferTimeoutReached.set(true)
                        break
                    }

                    if (count == -1) {
                        break
                    }

                    if (count == 0) {
                        continue
                    }

                    totalBytes += count
                    if (warmupEndedAtNs == 0L) {
                        val warmupByteLimit = minOf(targetBytes / 4L, 64L * 1024L)
                            .coerceAtLeast(1L)
                        if (totalBytes >= warmupByteLimit) {
                            // Discard the whole read crossing the warm-up boundary;
                            // it has no reliable sub-read timing information.
                            warmupBytes = totalBytes
                            measuredBytes = 0L
                            warmupEndedAtNs = System.nanoTime()
                        } else if (
                            System.nanoTime() - transferStartTimeNs >=
                                TimeUnit.SECONDS.toNanos(1)
                        ) {
                            warmupBytes = totalBytes
                            warmupEndedAtNs = System.nanoTime()
                        }
                    } else {
                        measuredBytes += count
                    }

                    if (totalBytes >= targetBytes) {
                        transferFinishedAtNs = System.nanoTime()
                        transferFinishedSignal.countDown()
                        break
                    }
                }
            }

            if (transferFinishedAtNs == 0L) {
                transferFinishedAtNs = System.nanoTime()
            }

            val elapsed = elapsedMs()
            val transferElapsed = transferElapsedMs()
            val speed = currentSpeed()

            ensureTestNotCancelled()

            val completed =
                totalBytes == targetBytes &&
                    !transferTimeoutReached.get()

            val timeoutReason = if (transferTimeoutReached.get()) {
                "Transfer timeout after ${PROXY_TRANSFER_TIMEOUT_MS}ms; " +
                    "received $totalBytes/$targetBytes bytes"
            } else {
                null
            }

            val reason = when {
                completed -> null
                timeoutReason != null -> timeoutReason
                else -> "Download ended before receiving $targetBytes bytes"
            }

            Log.i(
                TAG,
                "DOWNLOAD_FINISHED url=$urlString " +
                    "bytes=$totalBytes " +
                    "target=$targetBytes " +
                    "elapsed=${elapsed}ms " +
                    "ttfb=${measuredTtfbMs}ms " +
                    "transferElapsed=${transferElapsed}ms " +
                    "speed=${speed}KB/s " +
                    "completed=$completed " +
                    "transferTimedOut=${transferTimeoutReached.get()} " +
                    "reason=$reason"
            )

            DiagnosticLogger.record(
                category = "TEST", event = "XRAY_DOWNLOAD_MEASUREMENT",
                level = if (completed) "INFO" else "WARN",
                module = "XrayTestService", message = reason.orEmpty(),
                fields = mapOf(
                    "testType" to activeTestType,
                    "host" to targetHost,
                    "path" to downloadPath,
                    "bytesRead" to totalBytes,
                    "targetBytes" to targetBytes,
                    "elapsedMs" to elapsed,
                    "ttfbMs" to measuredTtfbMs,
                    "transferElapsedMs" to transferElapsed,
                    "warmupBytes" to warmupBytes,
                    "warmupElapsedMs" to if (warmupEndedAtNs > 0L) {
                        ((warmupEndedAtNs - transferStartTimeNs) / 1_000_000L).coerceAtLeast(1L)
                    } else {
                        null
                    },
                    "speedKbps" to speed,
                    "completed" to completed,
                    "transferTimedOut" to transferTimeoutReached.get()
                )
            )
            return DownloadMeasurement(
                speedKbps = speed,
                bytesRead = totalBytes,
                elapsedMs = elapsed,
                completed = completed,
                reason = reason,
                ttfbMs = measuredTtfbMs,
                transferElapsedMs = transferElapsed,
                transferTimedOut = transferTimeoutReached.get(),
                warmupBytes = warmupBytes,
                warmupElapsedMs = if (warmupEndedAtNs > 0L) {
                    ((warmupEndedAtNs - transferStartTimeNs) / 1_000_000L).coerceAtLeast(1L)
                } else {
                    null
                }
            )

        } catch (e: Exception) {

            if (
                testCancelled.get() ||
                Thread.currentThread().isInterrupted
            ) {
                throw TestCancelledException()
            }

            if (
                transferDeadlineTimeNs > 0L &&
                totalBytes < targetBytes &&
                System.nanoTime() >= transferDeadlineTimeNs
            ) {
                transferTimeoutReached.set(true)
            }

            val elapsed = elapsedMs()
            val speed = currentSpeed()
            val measuredTtfbMs = ttfbMs()
            val measuredTransferElapsedMs = transferElapsedMs()

            val failurePhase = when {
                responseTimeoutReached.get() -> "DNS_TCP_TLS_OR_HTTP_HEADERS_TIMEOUT"
                transferTimeoutReached.get() -> "HTTP_BODY_TRANSFER_TIMEOUT"
                e is UnknownHostException -> "DNS_RESOLUTION"
                e is ConnectException -> "TCP_CONNECT"
                e is javax.net.ssl.SSLHandshakeException -> "TLS_HANDSHAKE"
                e is SSLException -> "TLS_SESSION"
                e is SocketTimeoutException -> if (responseHeadersTimeNs == 0L) "CONNECT_OR_TLS_TIMEOUT" else "HTTP_READ_TIMEOUT"
                e is NoRouteToHostException -> "ROUTE_OR_NETWORK_BIND"
                e is SocketException -> "SOCKET"
                else -> "UNKNOWN"
            }
            val causeClass = e.cause?.javaClass?.simpleName
            val reason = when {
                responseTimeoutReached.get() ->
                    "Proxy response timeout before HTTP headers after " +
                        "${PROXY_RESPONSE_TIMEOUT_MS}ms (DNS/TCP/TLS/HTTP response)"

                transferTimeoutReached.get() ->
                    "Transfer timeout after ${PROXY_TRANSFER_TIMEOUT_MS}ms; " +
                        "received $totalBytes/$targetBytes bytes"

                else ->
                    "${e.javaClass.simpleName}: ${e.message ?: "Unknown download error"}"
            }

            Log.e(
                TAG,
                "DOWNLOAD_INCOMPLETE url=$urlString " +
                    "bytes=$totalBytes " +
                    "target=$targetBytes " +
                    "elapsed=${elapsed}ms " +
                    "ttfb=${measuredTtfbMs}ms " +
                    "transferElapsed=${measuredTransferElapsedMs}ms " +
                    "speed=${speed}KB/s " +
                    "transferTimedOut=${transferTimeoutReached.get()} " +
                    "responseTimedOut=${responseTimeoutReached.get()} " +
                    "reason=$reason",
                e
            )

            DiagnosticLogger.record(
                category = "TEST", event = "XRAY_DOWNLOAD_MEASUREMENT",
                level = "ERROR", module = "XrayTestService", message = reason,
                fields = mapOf(
                    "testType" to activeTestType,
                    "host" to targetHost,
                    "path" to downloadPath,
                    "bytesRead" to totalBytes,
                    "targetBytes" to targetBytes,
                    "elapsedMs" to elapsed,
                    "ttfbMs" to measuredTtfbMs,
                    "transferElapsedMs" to measuredTransferElapsedMs,
                    "warmupBytes" to warmupBytes,
                    "warmupElapsedMs" to if (warmupEndedAtNs > 0L) {
                        ((warmupEndedAtNs - transferStartTimeNs) / 1_000_000L).coerceAtLeast(1L)
                    } else {
                        null
                    },
                    "speedKbps" to speed,
                    "completed" to false,
                    "failurePhase" to failurePhase,
                    "errorClass" to e.javaClass.simpleName,
                    "causeClass" to causeClass,
                    "networkHandle" to network?.networkHandle,
                    "vpnNetworkHandle" to vpnNetwork?.networkHandle,
                    "transferTimedOut" to transferTimeoutReached.get(),
                    "responseTimedOut" to responseTimeoutReached.get()
                )
            )
            return DownloadMeasurement(
                speedKbps = speed,
                bytesRead = totalBytes,
                elapsedMs = elapsed,
                completed = false,
                reason = reason,
                ttfbMs = measuredTtfbMs,
                transferElapsedMs = measuredTransferElapsedMs,
                transferTimedOut = transferTimeoutReached.get()
            )

        } finally {

            responseHeadersSignal.countDown()
            transferFinishedSignal.countDown()

            connection?.disconnect()

            if (connection != null) {
                activeDownloadConnection.compareAndSet(
                    connection,
                    null
                )
            }
        }
    }

    private fun downloadSpeedViaLibXray(
        urlString: String,
        proxy: Proxy?
    ): DownloadMeasurement {
        val operationId =
            "goatvpn-${System.nanoTime()}-${Thread.currentThread().id}"
        activeDownloadOperationId.set(operationId)

        try {
            ensureTestNotCancelled()

            val payload = JSONObject()
                .put("url", urlString)
                .put("maxBytes", PROXY_DOWNLOAD_SIZE_BYTES)
                .put("responseTimeoutMs", PROXY_RESPONSE_TIMEOUT_MS)
                .put("transferTimeoutMs", PROXY_TRANSFER_TIMEOUT_MS)
                .put("operationId", operationId)

            if (proxy != null) {
                val address = proxy.address() as? InetSocketAddress
                    ?: throw IllegalArgumentException("Download proxy address is invalid")
                if (proxy.type() != Proxy.Type.SOCKS) {
                    throw IllegalArgumentException("Only the local SOCKS proxy is supported")
                }
                val host = address.hostString
                val proxyHost = if (host.contains(":") && !host.startsWith("[")) {
                    "[$host]"
                } else {
                    host
                }
                payload.put("proxy", "socks5://$proxyHost:${address.port}")
            }

            val response = invokeLibXray("downloadTest", payload)
            val data = response.optJSONObject("data")
                ?: throw IllegalStateException("downloadTest returned no measurement data")

            ensureTestNotCancelled()

            val bytesRead = data.optLong("bytesRead", 0L).coerceAtLeast(0L)
            val rawSpeed = if (data.has("speedKbps") && !data.isNull("speedKbps")) {
                data.optDouble("speedKbps", Double.NaN)
            } else {
                Double.NaN
            }
            val speed = rawSpeed.takeIf { it.isFinite() && it > 0.0 }
            val reason = data.optString("error").takeIf { it.isNotBlank() }
            val measurement = DownloadMeasurement(
                speedKbps = speed,
                bytesRead = bytesRead,
                elapsedMs = data.optLong("elapsedMs", 0L).coerceAtLeast(0L),
                completed = data.optBoolean("completed", false),
                reason = reason,
                ttfbMs = data.optLong("ttfbMs", 0L).takeIf { it > 0L },
                transferElapsedMs = data.optLong(
                    "transferElapsedMs",
                    0L
                ).takeIf { it > 0L },
                transferTimedOut = data.optBoolean("timedOut", false),
                warmupBytes = data.optLong("warmupBytes", 0L).coerceAtLeast(0L),
                warmupElapsedMs = data.optLong("warmupElapsedMs", 0L).takeIf { it > 0L }
            )

            Log.i(
                TAG,
                "LIBXRAY_DOWNLOAD_RESULT url=$urlString " +
                    "proxy=${proxy != null} " +
                    "bytes=${measurement.bytesRead}/$PROXY_DOWNLOAD_SIZE_BYTES " +
                    "speed=${measurement.speedKbps}KB/s " +
                    "ttfb=${measurement.ttfbMs}ms " +
                    "transferElapsed=${measurement.transferElapsedMs}ms " +
                    "warmupBytes=${measurement.warmupBytes} " +
                    "warmupElapsed=${measurement.warmupElapsedMs}ms " +
                    "completed=${measurement.completed} " +
                    "timedOut=${measurement.transferTimedOut} " +
                    "reason=${measurement.reason}"
            )
            DiagnosticLogger.record(
                category = "TEST",
                event = "XRAY_DOWNLOAD_MEASUREMENT",
                level = if (measurement.completed) "INFO" else "WARN",
                module = "XrayTestService",
                message = measurement.reason.orEmpty(),
                fields = mapOf(
                    "testType" to activeTestType,
                    "path" to if (proxy != null) "PROXY_RPC" else "DEFAULT_RPC",
                    "bytesRead" to measurement.bytesRead,
                    "targetBytes" to PROXY_DOWNLOAD_SIZE_BYTES,
                    "elapsedMs" to measurement.elapsedMs,
                    "ttfbMs" to measurement.ttfbMs,
                    "transferElapsedMs" to measurement.transferElapsedMs,
                    "warmupBytes" to measurement.warmupBytes,
                    "warmupElapsedMs" to measurement.warmupElapsedMs,
                    "speedKbps" to measurement.speedKbps,
                    "completed" to measurement.completed,
                    "transferTimedOut" to measurement.transferTimedOut,
                    "engine" to "libXray.downloadTest"
                )
            )
            return measurement
        } catch (error: Exception) {
            if (testCancelled.get() || Thread.currentThread().isInterrupted) {
                throw TestCancelledException()
            }
            Log.e(TAG, "LIBXRAY_DOWNLOAD_FAILED url=$urlString", error)
            return DownloadMeasurement(
                speedKbps = null,
                bytesRead = 0L,
                elapsedMs = 0L,
                completed = false,
                reason = "${error.javaClass.simpleName}: ${error.message ?: "Download RPC failed"}"
            )
        } finally {
            activeDownloadOperationId.compareAndSet(operationId, null)
        }
    }

    private fun cancelActiveDownloadRpc(reason: String) {
        val operationId = activeDownloadOperationId.get() ?: return
        try {
            val response = invokeLibXray(
                "cancelDownloadTest",
                JSONObject().put("operationId", operationId)
            )
            val cancelled = response.optJSONObject("data")
                ?.optBoolean("cancelled", false) == true
            Log.i(
                TAG,
                "LIBXRAY_DOWNLOAD_CANCEL reason=$reason " +
                    "operationId=$operationId cancelled=$cancelled"
            )
        } catch (error: Exception) {
            Log.w(
                TAG,
                "LIBXRAY_DOWNLOAD_CANCEL_FAILED operationId=$operationId",
                error
            )
        }
    }

    // ---------------------------------------------------------
    // Download result evaluation
    // ---------------------------------------------------------

    private data class ProxyDownloadEvaluation(
        val status: String,
        val selectedSpeedKbps: Double?,
        val target1SpeedKbps: Double?,
        val target2SpeedKbps: Double?,
        val successfulTarget: String?,
        val reason: String?,
        val totalBytesRead: Long,
        val target1TtfbMs: Long?,
        val target2TtfbMs: Long?,
        val target1TransferElapsedMs: Long?,
        val target2TransferElapsedMs: Long?,
        val bestMeasuredTarget: String? = successfulTarget
    )

    private fun testTwoProxyDownloadTargets(
        proxy: Proxy?,
        slowThresholdKbps: Double,
        testId: Long,
        vpnNetwork: Network? = null
    ): ProxyDownloadEvaluation {

        Log.i(
            TAG,
            "TEST[$testId] DOWNLOAD_TARGET_1_START " +
                "name=CLOUDFLARE threshold=$slowThresholdKbps"
        )

        ensureTestNotCancelled()

        val target1 = downloadSpeed(
            urlString = DOWNLOAD_URL_TARGET_1,
            vpnNetwork = vpnNetwork,
            proxy = proxy
        )

        val target1Measured =
            (target1.completed || target1.transferTimedOut) &&
                target1.speedKbps != null &&
                target1.speedKbps.isFinite()

        val target1Passed =
            target1.completed &&
                target1.speedKbps != null &&
                target1.speedKbps.isFinite() &&
                target1.speedKbps >= slowThresholdKbps

        val target1Speed = if (target1Measured) {
            target1.speedKbps
        } else {
            null
        }

        ensureTestNotCancelled()

        Log.i(
            TAG,
            "TEST[$testId] DOWNLOAD_TARGET_1_RESULT " +
                "name=CLOUDFLARE " +
                "status=${when {
                    target1Passed -> "PASS"
                    target1.transferTimedOut && target1Measured -> "TIME_LIMIT_MEASURED"
                    target1Measured -> "MEASURED_INCOMPLETE"
                    else -> "INCOMPLETE"
                }} " +
                "speed=$target1Speed " +
                "bytes=${target1.bytesRead} " +
                "ttfb=${target1.ttfbMs}ms " +
                "transferElapsed=${target1.transferElapsedMs}ms " +
                "transferTimedOut=${target1.transferTimedOut} " +
                "reason=${target1.reason}"
        )

        if (target1Passed) {

            Log.i(
                TAG,
                "TEST[$testId] DOWNLOAD_TARGET_2_SKIPPED " +
                    "reason=TARGET_1_PASS"
            )

            return ProxyDownloadEvaluation(
                status = "PASS",
                selectedSpeedKbps = target1Speed,
                target1SpeedKbps = target1Speed,
                target2SpeedKbps = null,
                successfulTarget = "CLOUDFLARE",
                reason = null,
                totalBytesRead = target1.bytesRead,
                target1TtfbMs = target1.ttfbMs,
                target2TtfbMs = null,
                target1TransferElapsedMs = target1.transferElapsedMs,
                target2TransferElapsedMs = null
            )
        }

        Log.i(
            TAG,
            "TEST[$testId] DOWNLOAD_TARGET_2_START name=CACHEFLY"
        )

        ensureTestNotCancelled()

        val target2 = downloadSpeed(
            urlString = DOWNLOAD_URL_TARGET_2,
            vpnNetwork = vpnNetwork,
            proxy = proxy
        )

        ensureTestNotCancelled()

        val target2Measured =
            (target2.completed || target2.transferTimedOut) &&
                target2.speedKbps != null &&
                target2.speedKbps.isFinite()

        val target2Passed =
            target2.completed &&
                target2.speedKbps != null &&
                target2.speedKbps.isFinite() &&
                target2.speedKbps >= slowThresholdKbps

        val target2Speed = if (target2Measured) {
            target2.speedKbps
        } else {
            null
        }

        Log.i(
            TAG,
            "TEST[$testId] DOWNLOAD_TARGET_2_RESULT " +
                "name=CACHEFLY " +
                "status=${when {
                    target2Passed -> "PASS"
                    target2.transferTimedOut && target2Measured -> "TIME_LIMIT_MEASURED"
                    target2Measured -> "MEASURED_INCOMPLETE"
                    else -> "INCOMPLETE"
                }} " +
                "speed=$target2Speed " +
                "bytes=${target2.bytesRead} " +
                "ttfb=${target2.ttfbMs}ms " +
                "transferElapsed=${target2.transferElapsedMs}ms " +
                "transferTimedOut=${target2.transferTimedOut} " +
                "reason=${target2.reason}"
        )

        if (target2Passed) {

            return ProxyDownloadEvaluation(
                status = "PASS",
                selectedSpeedKbps = target2Speed,
                target1SpeedKbps = target1Speed,
                target2SpeedKbps = target2Speed,
                successfulTarget = "CACHEFLY",
                reason = if (target1Measured) {
                    "CacheFly passed after Cloudflare transfer did not complete"
                } else {
                    "CacheFly passed after Cloudflare download failed"
                },
                totalBytesRead = target1.bytesRead + target2.bytesRead,
                target1TtfbMs = target1.ttfbMs,
                target2TtfbMs = target2.ttfbMs,
                target1TransferElapsedMs = target1.transferElapsedMs,
                target2TransferElapsedMs = target2.transferElapsedMs,
                bestMeasuredTarget = when {
                    target1Speed != null && target1Speed > (target2Speed ?: 0.0) -> "CLOUDFLARE"
                    else -> "CACHEFLY"
                }
            )
        }

        val validMeasurements = listOfNotNull(
            target1Speed,
            target2Speed
        )

        if (validMeasurements.isNotEmpty()) {

            val bestSpeed = validMeasurements.maxOrNull()

            val bestTarget = when {
                target1Speed != null &&
                    target1Speed == bestSpeed -> "CLOUDFLARE"

                target2Speed != null &&
                    target2Speed == bestSpeed -> "CACHEFLY"

                else -> null
            }
            val bestCompletedTarget = when {
                target1.completed && target2.completed -> when {
                    target1.speedKbps != null &&
                        target2.speedKbps != null &&
                        target1.speedKbps >= target2.speedKbps -> "CLOUDFLARE"
                    else -> "CACHEFLY"
                }
                target1.completed -> "CLOUDFLARE"
                target2.completed -> "CACHEFLY"
                else -> null
            }

            return ProxyDownloadEvaluation(
                status = "SLOW",
                selectedSpeedKbps = bestSpeed,
                target1SpeedKbps = target1Speed,
                target2SpeedKbps = target2Speed,
                successfulTarget = bestCompletedTarget,
                reason = "Proxy transfers did not complete; partial throughput was measured",
                totalBytesRead = target1.bytesRead + target2.bytesRead,
                target1TtfbMs = target1.ttfbMs,
                target2TtfbMs = target2.ttfbMs,
                target1TransferElapsedMs = target1.transferElapsedMs,
                target2TransferElapsedMs = target2.transferElapsedMs,
                bestMeasuredTarget = bestTarget
            )
        }

        scheduleTransportPhaseTrace(
            urlString = DOWNLOAD_URL_TARGET_1,
            testId = testId,
            path = if (proxy != null) "PROXY_SOCKS" else "VPN_NETWORK",
            network = vpnNetwork,
            proxy = proxy
        )
        scheduleTransportPhaseTrace(
            urlString = DOWNLOAD_URL_TARGET_2,
            testId = testId,
            path = if (proxy != null) "PROXY_SOCKS" else "VPN_NETWORK",
            network = vpnNetwork,
            proxy = proxy
        )
        return ProxyDownloadEvaluation(
            status = "INCONCLUSIVE",
            selectedSpeedKbps = null,
            target1SpeedKbps = null,
            target2SpeedKbps = null,
            successfulTarget = null,
            reason =
                "Both proxy download targets were incomplete. " +
                    "Cloudflare=${target1.reason}; CacheFly=${target2.reason}. " +
                    "Direct internet test is required.",
            totalBytesRead = target1.bytesRead + target2.bytesRead,
            target1TtfbMs = target1.ttfbMs,
            target2TtfbMs = target2.ttfbMs,
            target1TransferElapsedMs = target1.transferElapsedMs,
            target2TransferElapsedMs = target2.transferElapsedMs
        )
    }

    // ---------------------------------------------------------
    // Active Speed Test
    // ---------------------------------------------------------

    private fun testActiveSpeed(
        testId: Long,
        slowThresholdKbps: Double
    ): TestOutcome {

        var directBytes = 0L
        var proxyBytes = 0L

        var directSpeed: Double? = null
        var directTtfbMs: Long? = null
        var directTransferElapsedMs: Long? = null

        var target1Speed: Double? = null
        var target2Speed: Double? = null

        var target1TtfbMs: Long? = null
        var target2TtfbMs: Long? = null
        var target1TransferElapsedMs: Long? = null
        var target2TransferElapsedMs: Long? = null

        var selectedSpeed: Double? = null
        var selectedTarget: String? = null

        val testStartTime = System.nanoTime()

        Log.i(TAG, "========================================")
        Log.i(
            TAG,
            "ACTIVE_SPEED[$testId] START threshold=$slowThresholdKbps"
        )

        try {
            ensureTestNotCancelled()

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] TARGET_1_START name=CLOUDFLARE"
            )

            val target1 = downloadSpeed(
                urlString = DOWNLOAD_URL_TARGET_1
            )

            ensureTestNotCancelled()

            proxyBytes += target1.bytesRead
            target1TtfbMs = target1.ttfbMs
            target1TransferElapsedMs = target1.transferElapsedMs

            val target1Measured =
                (target1.completed || target1.transferTimedOut) &&
                    target1.speedKbps != null &&
                    target1.speedKbps.isFinite()

            val target1Passed =
                target1.completed &&
                    target1.speedKbps != null &&
                    target1.speedKbps.isFinite() &&
                    target1.speedKbps >= slowThresholdKbps

            if (target1Measured) {
                target1Speed = target1.speedKbps
            }

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] TARGET_1_RESULT " +
                    "name=CLOUDFLARE " +
                    "measured=$target1Measured " +
                    "passed=$target1Passed " +
                    "speed=${target1Speed}KB/s " +
                    "bytes=${target1.bytesRead} " +
                    "ttfb=${target1TtfbMs}ms " +
                    "transferElapsed=${target1TransferElapsedMs}ms " +
                    "transferTimedOut=${target1.transferTimedOut} " +
                    "elapsed=${target1.elapsedMs}ms " +
                    "reason=${target1.reason}"
            )

            if (target1Passed) {

                selectedSpeed = target1Speed
                selectedTarget = "CLOUDFLARE"

                Log.i(
                    TAG,
                    "ACTIVE_SPEED[$testId] RESULT=PASS " +
                        "target=CLOUDFLARE speed=$selectedSpeed"
                )

                return TestOutcome(
                    status = "PASS",
                    downloadSpeedKbps = selectedSpeed,
                    target1SpeedKbps = target1Speed,
                    successfulDownloadTarget = selectedTarget,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = target1TtfbMs,
                    target1TransferElapsedMs = target1TransferElapsedMs
                )
            }

            ensureTestNotCancelled()

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] TARGET_2_START name=CACHEFLY"
            )

            val target2 = downloadSpeed(
                urlString = DOWNLOAD_URL_TARGET_2
            )

            ensureTestNotCancelled()

            proxyBytes += target2.bytesRead
            target2TtfbMs = target2.ttfbMs
            target2TransferElapsedMs = target2.transferElapsedMs

            val target2Measured =
                (target2.completed || target2.transferTimedOut) &&
                    target2.speedKbps != null &&
                    target2.speedKbps.isFinite()

            val target2Passed =
                target2.completed &&
                    target2.speedKbps != null &&
                    target2.speedKbps.isFinite() &&
                    target2.speedKbps >= slowThresholdKbps

            if (target2Measured) {
                target2Speed = target2.speedKbps
            }

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] TARGET_2_RESULT " +
                    "name=CACHEFLY " +
                    "measured=$target2Measured " +
                    "passed=$target2Passed " +
                    "speed=${target2Speed}KB/s " +
                    "bytes=${target2.bytesRead} " +
                    "ttfb=${target2TtfbMs}ms " +
                    "transferElapsed=${target2TransferElapsedMs}ms " +
                    "transferTimedOut=${target2.transferTimedOut} " +
                    "elapsed=${target2.elapsedMs}ms " +
                    "reason=${target2.reason}"
            )

            val validProxyMeasurements = listOfNotNull(
                target1Speed,
                target2Speed
            )

            selectedSpeed = validProxyMeasurements.maxOrNull()

            selectedTarget = when {
                selectedSpeed == null -> null

                target1Speed != null &&
                    target1Speed == selectedSpeed -> "CLOUDFLARE"

                target2Speed != null &&
                    target2Speed == selectedSpeed -> "CACHEFLY"

                else -> null
            }

            if (target2Passed) {

                Log.i(
                    TAG,
                    "ACTIVE_SPEED[$testId] RESULT=PASS " +
                        "bestTarget=$selectedTarget " +
                        "bestSpeed=$selectedSpeed"
                )

                return TestOutcome(
                    status = "PASS",
                    downloadSpeedKbps = selectedSpeed,
                    target1SpeedKbps = target1Speed,
                    target2SpeedKbps = target2Speed,
                    successfulDownloadTarget = selectedTarget,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = target1TtfbMs,
                    target2TtfbMs = target2TtfbMs,
                    target1TransferElapsedMs = target1TransferElapsedMs,
                    target2TransferElapsedMs = target2TransferElapsedMs
                )
            }

            if (selectedSpeed?.let {
                    it.isFinite() && it >= slowThresholdKbps
                } == true
            ) {
                Log.i(
                    TAG,
                    "ACTIVE_SPEED[$testId] DIRECT_TEST_SKIPPED " +
                        "reason=PROXY_SPEED_MEETS_THRESHOLD speed=$selectedSpeed " +
                        "threshold=$slowThresholdKbps"
                )
                return TestOutcome(
                    status = "SLOW",
                    downloadSpeedKbps = selectedSpeed,
                    reason = "Partial proxy throughput meets the minimum speed threshold",
                    target1SpeedKbps = target1Speed,
                    target2SpeedKbps = target2Speed,
                    successfulDownloadTarget = selectedTarget,
                    bestMeasuredTarget = selectedTarget,
                    proxyBytesRead = proxyBytes,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = target1TtfbMs,
                    target2TtfbMs = target2TtfbMs,
                    target1TransferElapsedMs = target1TransferElapsedMs,
                    target2TransferElapsedMs = target2TransferElapsedMs
                )
            }

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] DIRECT_TEST_START " +
                    "reason=PROXY_SPEED_BELOW_THRESHOLD_OR_UNMEASURED"
            )

            ensureTestNotCancelled()

            val directResult = testDirectInternetSpeed()

            ensureTestNotCancelled()

            directBytes = directResult.bytesRead
            directSpeed = directResult.speedKbps
            directTtfbMs = directResult.ttfbMs
            directTransferElapsedMs = directResult.transferElapsedMs

            val directHealthy = isDirectHealthyForProxyResult(
                directSpeedKbps = directSpeed,
                proxySpeedKbps = selectedSpeed,
                minimumProxySpeedKbps = slowThresholdKbps
            )

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] DIRECT_RESULT " +
                    "speed=${directSpeed}KB/s " +
                    "healthy=$directHealthy " +
                    "bytes=$directBytes " +
                    "ttfb=${directTtfbMs}ms " +
                    "transferElapsed=${directTransferElapsedMs}ms " +
                    "reason=${directResult.reason}"
            )

            if (!directHealthy) {

                Log.w(
                    TAG,
                    "ACTIVE_SPEED[$testId] RESULT=INCONCLUSIVE " +
                        "reason=DIRECT_INTERNET_NOT_HEALTHY " +
                        "proxyMeasurementsIgnored=true"
                )

                return TestOutcome(
                    status = "INCONCLUSIVE",
                    directSpeedKbps = directSpeed,
                    downloadSpeedKbps = null,
                    reason = directResult.reason
                        ?: "Direct internet is not healthy; proxy result ignored",
                    directHealthy = false,
                    target1SpeedKbps = target1Speed,
                    target2SpeedKbps = target2Speed,
                    successfulDownloadTarget = null,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = target1TtfbMs,
                    target2TtfbMs = target2TtfbMs,
                    directTtfbMs = directTtfbMs,
                    target1TransferElapsedMs = target1TransferElapsedMs,
                    target2TransferElapsedMs = target2TransferElapsedMs,
                    directTransferElapsedMs = directTransferElapsedMs
                )
            }

            if (selectedSpeed != null) {

                Log.w(
                    TAG,
                    "ACTIVE_SPEED[$testId] RESULT=SLOW " +
                        "bestTarget=$selectedTarget " +
                        "bestSpeed=$selectedSpeed " +
                        "threshold=$slowThresholdKbps " +
                        "directHealthy=true"
                )

                return TestOutcome(
                    status = "SLOW",
                    directSpeedKbps = directSpeed,
                    downloadSpeedKbps = selectedSpeed,
                    reason =
                        "No proxy target completed; " +
                            "highest measured proxy speed selected",
                    directHealthy = true,
                    target1SpeedKbps = target1Speed,
                    target2SpeedKbps = target2Speed,
                    successfulDownloadTarget = selectedTarget,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = target1TtfbMs,
                    target2TtfbMs = target2TtfbMs,
                    directTtfbMs = directTtfbMs,
                    target1TransferElapsedMs = target1TransferElapsedMs,
                    target2TransferElapsedMs = target2TransferElapsedMs,
                    directTransferElapsedMs = directTransferElapsedMs
                )
            }

            val failureReason =
                "Both Active proxy download targets failed. " +
                    "Direct internet is healthy. " +
                    "Cloudflare=${target1.reason}; " +
                    "CacheFly=${target2.reason}"

            Log.e(
                TAG,
                "ACTIVE_SPEED[$testId] RESULT=FAIL " +
                    "directHealthy=true reason=$failureReason"
            )

            return TestOutcome(
                status = "FAIL",
                directSpeedKbps = directSpeed,
                downloadSpeedKbps = null,
                reason = failureReason,
                directHealthy = true,
                target1SpeedKbps = null,
                target2SpeedKbps = null,
                successfulDownloadTarget = null,
                slowThresholdKbps = slowThresholdKbps,
                target1TtfbMs = target1TtfbMs,
                target2TtfbMs = target2TtfbMs,
                directTtfbMs = directTtfbMs,
                target1TransferElapsedMs = target1TransferElapsedMs,
                target2TransferElapsedMs = target2TransferElapsedMs,
                directTransferElapsedMs = directTransferElapsedMs
            )

        } catch (e: TestCancelledException) {
            throw e

        } catch (e: Exception) {

            if (
                testCancelled.get() ||
                Thread.currentThread().isInterrupted
            ) {
                throw TestCancelledException()
            }

            val reason =
                "${e.javaClass.simpleName}: ${e.message ?: "Unknown active speed error"}"

            Log.e(
                TAG,
                "ACTIVE_SPEED[$testId] EXCEPTION",
                e
            )

            return TestOutcome(
                status = "INCONCLUSIVE",
                directSpeedKbps = directSpeed,
                downloadSpeedKbps = null,
                reason = reason,
                directHealthy = false,
                target1SpeedKbps = target1Speed,
                target2SpeedKbps = target2Speed,
                successfulDownloadTarget = null,
                slowThresholdKbps = slowThresholdKbps,
                target1TtfbMs = target1TtfbMs,
                target2TtfbMs = target2TtfbMs,
                directTtfbMs = directTtfbMs,
                target1TransferElapsedMs = target1TransferElapsedMs,
                target2TransferElapsedMs = target2TransferElapsedMs,
                directTransferElapsedMs = directTransferElapsedMs
            )

        } finally {

            markTestFinishing()

            val elapsed =
                (System.nanoTime() - testStartTime) / 1_000_000L

            Log.i(
                TAG,
                "ACTIVE_SPEED[$testId] FINISHED " +
                    "elapsed=${elapsed}ms " +
                    "directBytes=$directBytes " +
                    "proxyBytes=$proxyBytes"
            )

            if (!testCancelled.get()) {
                saveTestTrafficStats(
                    testType = "ACTIVE",
                    isRetry = false,
                    directBytes = directBytes,
                    proxyBytes = proxyBytes
                )
            } else {
                Log.w(
                    TAG,
                    "ACTIVE_SPEED[$testId] CANCELLED_TRAFFIC_NOT_SAVED"
                )
            }

            Log.i(TAG, "========================================")
        }
    }

    // ---------------------------------------------------------
    // Active Health Test
    // ---------------------------------------------------------

    /**
     * Runs two short VPN-bound probes after a failed Active Health download:
     *  1. DNS: resolve a hostname through the VPN network.
     *  2. Data plane: HTTPS request to an IP literal (no DNS involved).
     * The result distinguishes DNS-only failure from a dead VPN data plane.
     *   dns=FAIL, ip=OK   -> DNS inside the tunnel is broken (UDP/53 not carried)
     *   dns=FAIL, ip=FAIL -> the tunnel carries no data
     *   dns=OK            -> failure is in the download itself
     */
    private fun probeVpnDataPlane(testId: Long, vpnNetwork: Network): Pair<Boolean, Boolean> {
        var dnsOk = false
        var dnsError: String? = null
        val dnsStart = System.nanoTime()
        try {
            dnsOk = vpnNetwork.getAllByName("speed.cloudflare.com").isNotEmpty()
        } catch (e: Exception) {
            dnsError = "${e.javaClass.simpleName}: ${e.message}"
        }
        val dnsMs = (System.nanoTime() - dnsStart) / 1_000_000L

        var ipOk = false
        var ipStatus: Int? = null
        var ipError: String? = null
        val ipStart = System.nanoTime()
        var connection: java.net.HttpURLConnection? = null
        try {
            connection = vpnNetwork.openConnection(
                java.net.URL("https://1.1.1.1/")
            ) as java.net.HttpURLConnection
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            ipStatus = connection.responseCode
            ipOk = true
        } catch (e: Exception) {
            ipError = "${e.javaClass.simpleName}: ${e.message}"
        } finally {
            runCatching { connection?.disconnect() }
        }
        val ipMs = (System.nanoTime() - ipStart) / 1_000_000L

        Log.i(
            TAG,
            "ACTIVE_HEALTH[$testId] VPN_PROBE dns=$dnsOk(${dnsMs}ms,$dnsError) " +
                "ipLiteral=$ipOk(${ipMs}ms,status=$ipStatus,$ipError)"
        )
        DiagnosticLogger.record(
            category = "ACTIVE",
            event = "ACTIVE_HEALTH_VPN_PROBE",
            level = "WARN",
            module = "XrayTestService",
            fields = mapOf(
                "testId" to testId,
                "dnsOk" to dnsOk,
                "dnsElapsedMs" to dnsMs,
                "dnsError" to dnsError,
                "ipLiteralOk" to ipOk,
                "ipLiteralHttpStatus" to ipStatus,
                "ipLiteralElapsedMs" to ipMs,
                "ipLiteralError" to ipError
            )
        )
        return dnsOk to ipOk
    }

    private fun testActiveHealth(
        testId: Long,
        slowThresholdKbps: Double
    ): TestOutcome {
        var directBytes = 0L
        var activeBytes = 0L
        var measuredBestTarget: String? = null
        var directSpeed: Double? = null
        var measuredProxySpeed: Double? = null
        var directTtfbMs: Long? = null
        var directTransferElapsedMs: Long? = null
        val testStartTime = System.nanoTime()

        Log.i(TAG, "========================================")
        Log.i(TAG, "ACTIVE_HEALTH[$testId] START threshold=$slowThresholdKbps")

        try {
            ensureTestNotCancelled()

            // Bind this health request to the Android VPN Network itself.
            // An implicit default route can be affected by process/network
            // binding and must never silently test the physical connection.
            val vpnNetwork = getActiveVpnNetwork()
            if (vpnNetwork == null) {
                val reason = "Android did not expose an active VPN Network; Active Health was not sent over the default route"
                Log.w(TAG, "ACTIVE_HEALTH[$testId] VPN_NETWORK_UNAVAILABLE")
                DiagnosticLogger.record(
                    category = "ACTIVE",
                    event = "ACTIVE_HEALTH_VPN_NETWORK_UNAVAILABLE",
                    level = "WARN",
                    module = "XrayTestService",
                    fields = mapOf("testId" to testId)
                )
                return TestOutcome(status = "INCONCLUSIVE", reason = reason)
            }

            Log.i(
                TAG,
                "ACTIVE_HEALTH[$testId] VPN_NETWORK_SELECTED handle=${vpnNetwork.networkHandle}"
            )
            DiagnosticLogger.record(
                category = "ACTIVE",
                event = "ACTIVE_HEALTH_VPN_NETWORK_SELECTED",
                module = "XrayTestService",
                fields = mapOf(
                    "testId" to testId,
                    "networkHandle" to vpnNetwork.networkHandle
                )
            )

            val proxyEvaluation = testTwoProxyDownloadTargets(
                proxy = null,
                slowThresholdKbps = slowThresholdKbps,
                testId = testId,
                vpnNetwork = vpnNetwork
            )
            activeBytes = proxyEvaluation.totalBytesRead
            measuredBestTarget = proxyEvaluation.bestMeasuredTarget
            measuredProxySpeed = proxyEvaluation.selectedSpeedKbps

            Log.i(
                TAG,
                "ACTIVE_HEALTH[$testId] PROXY_EVALUATION " +
                    "status=${proxyEvaluation.status} " +
                    "speed=${proxyEvaluation.selectedSpeedKbps} " +
                    "bestMeasuredTarget=${proxyEvaluation.bestMeasuredTarget} " +
                    "completedTarget=${proxyEvaluation.successfulTarget} " +
                    "bytes=${proxyEvaluation.totalBytesRead} " +
                    "target1Ttfb=${proxyEvaluation.target1TtfbMs}ms " +
                    "target2Ttfb=${proxyEvaluation.target2TtfbMs}ms"
            )

            if (proxyEvaluation.status == "PASS") {
                return TestOutcome(
                    status = "PASS",
                    downloadSpeedKbps = proxyEvaluation.selectedSpeedKbps,
                    target1SpeedKbps = proxyEvaluation.target1SpeedKbps,
                    target2SpeedKbps = proxyEvaluation.target2SpeedKbps,
                    successfulDownloadTarget = proxyEvaluation.successfulTarget,
                    bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                    proxyBytesRead = proxyEvaluation.totalBytesRead,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = proxyEvaluation.target1TtfbMs,
                    target2TtfbMs = proxyEvaluation.target2TtfbMs,
                    target1TransferElapsedMs = proxyEvaluation.target1TransferElapsedMs,
                    target2TransferElapsedMs = proxyEvaluation.target2TransferElapsedMs
                )
            }

            if (
                proxyEvaluation.status == "SLOW" &&
                proxyEvaluation.selectedSpeedKbps?.let {
                    it.isFinite() && it >= slowThresholdKbps
                } == true
            ) {
                Log.i(
                    TAG,
                    "ACTIVE_HEALTH[$testId] DIRECT_TEST_SKIPPED " +
                        "reason=PROXY_SPEED_MEETS_THRESHOLD " +
                        "speed=${proxyEvaluation.selectedSpeedKbps} threshold=$slowThresholdKbps"
                )
                return TestOutcome(
                    status = "SLOW",
                    downloadSpeedKbps = proxyEvaluation.selectedSpeedKbps,
                    reason = "Partial VPN throughput meets the minimum speed threshold",
                    target1SpeedKbps = proxyEvaluation.target1SpeedKbps,
                    target2SpeedKbps = proxyEvaluation.target2SpeedKbps,
                    successfulDownloadTarget = proxyEvaluation.successfulTarget,
                    bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                    proxyBytesRead = proxyEvaluation.totalBytesRead,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = proxyEvaluation.target1TtfbMs,
                    target2TtfbMs = proxyEvaluation.target2TtfbMs,
                    target1TransferElapsedMs = proxyEvaluation.target1TransferElapsedMs,
                    target2TransferElapsedMs = proxyEvaluation.target2TransferElapsedMs
                )
            }

            // A successful IP-literal request with failed VPN DNS proves that
            // the tunnel data plane is alive but its DNS path is not. Do not
            // classify that infrastructure failure as a bad server config.
            val vpnDataPlane = if (proxyEvaluation.status != "PASS") {
                probeVpnDataPlane(testId, vpnNetwork)
            } else {
                null
            }

            Log.i(
                TAG,
                "ACTIVE_HEALTH[$testId] DIRECT_TEST_START " +
                    "reason=PROXY_SPEED_BELOW_THRESHOLD_OR_UNMEASURED"
            )
            ensureTestNotCancelled()

            val directResult = testDirectInternetSpeed()
            ensureTestNotCancelled()

            directBytes = directResult.bytesRead
            directSpeed = directResult.speedKbps
            directTtfbMs = directResult.ttfbMs
            directTransferElapsedMs = directResult.transferElapsedMs

            val directHealthy = isDirectHealthyForProxyResult(
                directSpeedKbps = directSpeed,
                proxySpeedKbps = proxyEvaluation.selectedSpeedKbps,
                minimumProxySpeedKbps = slowThresholdKbps
            )

            Log.i(
                TAG,
                "ACTIVE_HEALTH[$testId] DIRECT_RESULT " +
                    "speed=${directSpeed}KB/s healthy=$directHealthy " +
                    "bytes=$directBytes ttfb=$directTtfbMs " +
                    "transferElapsed=$directTransferElapsedMs reason=${directResult.reason}"
            )

            val vpnDnsOnlyFailure =
                vpnDataPlane?.let { (dnsOk, ipLiteralOk) -> !dnsOk && ipLiteralOk } == true
            val finalStatus = when {
                vpnDnsOnlyFailure -> "INCONCLUSIVE"
                !directHealthy -> "INCONCLUSIVE"
                proxyEvaluation.status == "SLOW" -> "SLOW"
                else -> "FAIL"
            }
            val finalReason = when {
                vpnDnsOnlyFailure ->
                    "VPN_DNS_ONLY_FAILURE: IP-literal HTTPS succeeded through the VPN, " +
                        "but hostname resolution failed; preserve the Active config and investigate DNS."
                finalStatus == "INCONCLUSIVE" -> directResult.reason
                    ?: "Direct internet health could not be confirmed"
                finalStatus == "SLOW" -> proxyEvaluation.reason
                    ?: "Proxy traffic was measured below the slow threshold"
                else -> "Both Active VPN download targets produced no usable measurement. " +
                    "Cloudflare=${proxyEvaluation.reason}"
            }

            Log.i(
                TAG,
                "ACTIVE_HEALTH[$testId] RESULT=$finalStatus " +
                    "directHealthy=$directHealthy proxyStatus=${proxyEvaluation.status} " +
                    "proxyBytes=${proxyEvaluation.totalBytesRead} reason=$finalReason"
            )

            return TestOutcome(
                status = finalStatus,
                directSpeedKbps = directSpeed,
                downloadSpeedKbps = proxyEvaluation.selectedSpeedKbps,
                reason = finalReason,
                directHealthy = directHealthy,
                target1SpeedKbps = proxyEvaluation.target1SpeedKbps,
                target2SpeedKbps = proxyEvaluation.target2SpeedKbps,
                successfulDownloadTarget = proxyEvaluation.successfulTarget,
                bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                proxyBytesRead = proxyEvaluation.totalBytesRead,
                slowThresholdKbps = slowThresholdKbps,
                target1TtfbMs = proxyEvaluation.target1TtfbMs,
                target2TtfbMs = proxyEvaluation.target2TtfbMs,
                directTtfbMs = directTtfbMs,
                target1TransferElapsedMs = proxyEvaluation.target1TransferElapsedMs,
                target2TransferElapsedMs = proxyEvaluation.target2TransferElapsedMs,
                directTransferElapsedMs = directTransferElapsedMs
            )
        } catch (e: TestCancelledException) {
            throw e
        } catch (e: Exception) {
            if (testCancelled.get() || Thread.currentThread().isInterrupted) {
                throw TestCancelledException()
            }

            val reason = "${e.javaClass.simpleName}: ${e.message ?: "Unknown active health error"}"
            Log.e(TAG, "ACTIVE_HEALTH[$testId] EXCEPTION", e)
            val directHealthy = isDirectHealthyForProxyResult(
                directSpeedKbps = directSpeed,
                proxySpeedKbps = measuredProxySpeed,
                minimumProxySpeedKbps = slowThresholdKbps
            )

            return TestOutcome(
                status = if (directHealthy) "FAIL" else "INCONCLUSIVE",
                directSpeedKbps = directSpeed,
                reason = reason,
                directHealthy = directHealthy,
                bestMeasuredTarget = measuredBestTarget,
                proxyBytesRead = activeBytes,
                slowThresholdKbps = slowThresholdKbps,
                directTtfbMs = directTtfbMs,
                directTransferElapsedMs = directTransferElapsedMs
            )
        } finally {
            markTestFinishing()
            val elapsed = (System.nanoTime() - testStartTime) / 1_000_000L
            Log.i(
                TAG,
                "ACTIVE_HEALTH[$testId] FINISHED elapsed=${elapsed}ms " +
                    "directBytes=$directBytes activeBytes=$activeBytes"
            )
            if (!testCancelled.get()) {
                saveTestTrafficStats(
                    testType = "ACTIVE",
                    isRetry = false,
                    directBytes = directBytes,
                    proxyBytes = activeBytes
                )
            } else {
                Log.w(TAG, "ACTIVE_HEALTH[$testId] CANCELLED_TRAFFIC_NOT_SAVED")
            }
            Log.i(TAG, "========================================")
        }
    }

    // ---------------------------------------------------------
    // IPv6 probe failure classification
    // ---------------------------------------------------------

    private fun classifyIpv6ProbeFailure(
        error: Throwable
    ): String {

        val causes = mutableListOf<Throwable>()
        var current: Throwable? = error

        // جلوگیری از پیمایش زنجیره علت بیش از حد طولانی
        while (current != null && causes.size < 16) {
            causes.add(current)
            current = current.cause
        }

        val messages = causes.joinToString(" ") {
            "${it.javaClass.simpleName}: ${it.message.orEmpty()}"
        }.lowercase()

        return when {

            // DNS failure
            causes.any { it is UnknownHostException } ||
                messages.contains("unknown host") ||
                messages.contains("no such host") ||
                messages.contains("no address associated with hostname") ||
                messages.contains("name or service not known") ||
                messages.contains("temporary failure in name resolution") ||
                messages.contains("dns failure") -> {
                "DNS_FAILURE"
            }

            // نبود مسیر شبکه IPv6
            causes.any { it is NoRouteToHostException } ||
                messages.contains("network is unreachable") ||
                messages.contains("network unreachable") ||
                messages.contains("enetunreach") ||
                messages.contains("no route to host") ||
                messages.contains("host is unreachable") ||
                messages.contains("host unreachable") ||
                messages.contains("ehostunreach") ||
                messages.contains("address family not supported") ||
                messages.contains("eafnosupport") ||
                messages.contains("cannot assign requested address") -> {
                "NETWORK_UNREACHABLE"
            }

            // Timeout
            causes.any { it is SocketTimeoutException } ||
                messages.contains("timed out") ||
                messages.contains("timeout") -> {
                "TIMEOUT"
            }

            // TLS / SSL
            causes.any { it is SSLException } ||
                messages.contains("ssl") ||
                messages.contains("tls") ||
                messages.contains("handshake") ||
                messages.contains("certificate") -> {
                "TLS_FAILURE"
            }

            // سایر خطاهای اتصال
            causes.any {
                it is ConnectException || it is SocketException
            } -> {
                "CONNECTION_FAILURE"
            }

            else -> {
                "OTHER"
            }
        }
    }

    // ---------------------------------------------------------
    // HTTPS request through unresolved SOCKS destination
    // ---------------------------------------------------------

    /*
     * مهم:
     *
     * از InetSocketAddress.createUnresolved استفاده می‌کنیم.
     * در نتیجه SOCKS5 نام میزبان را دریافت می‌کند و Resolve مقصد
     * در مسیر Xray انجام می‌شود؛ نه اینکه ابتدا گوشی مقصد را Resolve
     * کند و آدرس IPv4/IPv6 را به SOCKS تحویل دهد.
     *
     * مقصدهای IPv6 این تابع IPv6-only هستند.
     * موفقیت HTTP روی آن‌ها شاهد اتصال واقعی IPv6 است.
     */
    private fun probeHttpsAddressFamily(
        host: String,
        expectedFamily: String,
        proxyPort: Int
    ): AddressFamilyProbeResult {

        val startTimeNs = System.nanoTime()

        var proxySocket: Socket? = null
        var sslSocket: SSLSocket? = null

        try {

            ensureTestNotCancelled()

            val socksProxy = Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", proxyPort)
            )

            proxySocket = Socket(socksProxy)

            proxySocket.tcpNoDelay = true
            proxySocket.soTimeout = IPV6_PROBE_READ_TIMEOUT_MS

            activeIpv6Socket.set(proxySocket)

            // آدرس حل‌نشده؛ DNS مقصد به SOCKS/Xray واگذار می‌شود.
            val unresolvedAddress =
                InetSocketAddress.createUnresolved(host, 443)

            proxySocket.connect(
                unresolvedAddress,
                IPV6_PROBE_CONNECT_TIMEOUT_MS
            )

            ensureTestNotCancelled()

            val sslFactory =
                SSLSocketFactory.getDefault() as SSLSocketFactory

            sslSocket = sslFactory.createSocket(
                proxySocket,
                host,
                443,
                true
            ) as SSLSocket

            sslSocket.soTimeout = IPV6_PROBE_READ_TIMEOUT_MS

            activeIpv6Socket.compareAndSet(
                proxySocket,
                sslSocket
            )

            ensureTestNotCancelled()

            sslSocket.startHandshake()

            ensureTestNotCancelled()

            // SSLSocket به‌تنهایی hostname verification خودکار
            // HttpsURLConnection را تضمین نمی‌کند؛ صریحاً بررسی می‌کنیم.
            val hostnameVerified =
                HttpsURLConnection.getDefaultHostnameVerifier()
                    .verify(host, sslSocket.session)

            if (!hostnameVerified) {
                throw SSLPeerUnverifiedException(
                    "TLS hostname verification failed for $host"
                )
            }

            val writer = BufferedWriter(
                OutputStreamWriter(
                    sslSocket.outputStream,
                    StandardCharsets.ISO_8859_1
                )
            )

            val reader = BufferedReader(
                InputStreamReader(
                    sslSocket.inputStream,
                    StandardCharsets.ISO_8859_1
                )
            )

            writer.write("GET / HTTP/1.1\r\n")
            writer.write("Host: $host\r\n")
            writer.write("User-Agent: GoatVPN-IPv6-Test/1.0\r\n")
            writer.write("Accept: */*\r\n")
            writer.write("Connection: close\r\n")
            writer.write("\r\n")
            writer.flush()

            ensureTestNotCancelled()

            val statusLine = reader.readLine()
                ?: throw java.io.EOFException(
                    "No HTTP status line returned by $host"
                )

            val statusCode = statusLine
                .trim()
                .split(Regex("\\s+"))
                .getOrNull(1)
                ?.toIntOrNull()
                ?: throw java.io.IOException(
                    "Invalid HTTP status line from $host: $statusLine"
                )

            // Headerها را تا پایان می‌خوانیم.
            while (true) {
                ensureTestNotCancelled()

                val header = reader.readLine() ?: break

                if (header.isEmpty()) {
                    break
                }
            }

            val latencyMs = (
                (System.nanoTime() - startTimeNs) / 1_000_000L
            ).coerceAtLeast(1L)

            // دریافت پاسخ معتبر HTTP، مستقل از وضعیت محتوایی درخواست،
            // نشان می‌دهد اتصال TCP و TLS از مسیر مورد آزمایش برقرار شده است.
            //
            // بنابراین 3xx، 4xx و 5xx هم برای اثبات دسترسی IPv6
            // معتبر هستند و نباید باعث رد قابلیت IPv6 شوند.

            if (statusCode in 200..599) {

                Log.i(
                    TAG,
                    "ADDRESS_FAMILY_PROBE_SUCCESS " +
                        "family=$expectedFamily " +
                        "host=$host " +
                        "http=$statusCode " +
                        "latency=${latencyMs}ms " +
                        "transportVerified=true"
                )
                DiagnosticLogger.record(
                    category = "IPV6", event = "IPV6_ADDRESS_FAMILY_PROBE_SUCCEEDED",
                    module = "XrayTestService",
                    fields = mapOf(
                        "family" to expectedFamily, "host" to host,
                        "httpStatus" to statusCode, "latencyMs" to latencyMs,
                        "transportVerified" to true
                    )
                )

                return AddressFamilyProbeResult(
                    success = true,
                    latencyMs = latencyMs
                )
            }

            Log.w(
                TAG,
                "ADDRESS_FAMILY_PROBE_HTTP_FAILURE " +
                    "family=$expectedFamily " +
                    "host=$host " +
                    "http=$statusCode"
            )

            return AddressFamilyProbeResult(
                success = false,
                failureKind = "HTTP_FAILURE",
                reason = "Invalid HTTP status $statusCode from $host"
            )

        } catch (e: TestCancelledException) {
            throw e

        } catch (e: Exception) {

            if (
                testCancelled.get() ||
                Thread.currentThread().isInterrupted
            ) {
                throw TestCancelledException()
            }

            val failureKind = classifyIpv6ProbeFailure(e)

            val detail =
                "${e.javaClass.simpleName}: ${e.message ?: "Unknown probe error"}"

            Log.w(
                TAG,
                "ADDRESS_FAMILY_PROBE_FAILED " +
                    "family=$expectedFamily " +
                    "host=$host " +
                    "kind=$failureKind " +
                    "reason=$detail"
            )
            DiagnosticLogger.record(
                category = "IPV6", event = "IPV6_ADDRESS_FAMILY_PROBE_FAILED",
                level = "WARN", module = "XrayTestService", message = detail,
                fields = mapOf(
                    "family" to expectedFamily, "host" to host,
                    "failureKind" to failureKind
                )
            )

            return AddressFamilyProbeResult(
                success = false,
                failureKind = failureKind,
                reason = detail
            )

        } finally {

            activeIpv6Socket.compareAndSet(sslSocket, null)
            activeIpv6Socket.compareAndSet(proxySocket, null)

            try {
                sslSocket?.close()
            } catch (e: Exception) {
                Log.d(TAG, "IPv6 probe SSL socket close failed", e)
            }

            if (sslSocket == null) {
                try {
                    proxySocket?.close()
                } catch (e: Exception) {
                    Log.d(TAG, "IPv6 probe proxy socket close failed", e)
                }
            }
        }
    }

    // ---------------------------------------------------------
    // Independent IPv6 capability test
    // ---------------------------------------------------------

    private fun testIpv6Support(
        shareLink: String,
        testId: Long
    ): TestOutcome {

        var dnsConfigured = false
        var xrayStartAttempted = false
        var xrayShutdownConfirmed = true
        var xrayPort: Int? = null

        val testStartTime = System.nanoTime()

        Log.i(TAG, "========================================")
        Log.i(
            TAG,
            "IPV6_TEST[$testId] START " +
                "configLength=${shareLink.length}"
        )

        try {

            ensureTestNotCancelled()

            if (shareLink.isBlank()) {
                return TestOutcome(
                    status = "INCONCLUSIVE",
                    reason = "Config link is empty"
                )
            }

            // -------------------------------------------------
            // 1. دریافت DNS شبکه مستقیم برای پیکربندی Xray
            // -------------------------------------------------

            Log.i(
                TAG,
                "IPV6_TEST[$testId] STAGE=GET_DIRECT_NETWORK_INFO"
            )

            val directNetworkInfo = getDirectNetworkInfo()

            ensureTestNotCancelled()

            val dnsServer = directNetworkInfo.dnsServer

            if (dnsServer.isNullOrBlank()) {

                Log.w(
                    TAG,
                    "IPV6_TEST[$testId] INCONCLUSIVE " +
                        "reason=${directNetworkInfo.reason}"
                )

                return TestOutcome(
                    status = "INCONCLUSIVE",
                    reason = directNetworkInfo.reason
                        ?: "Direct network DNS unavailable"
                )
            }

            Log.i(
                TAG,
                "IPV6_TEST[$testId] DNS_SELECTED=$dnsServer"
            )

            // -------------------------------------------------
            // 2. تبدیل کانفیگ
            // -------------------------------------------------

            ensureTestNotCancelled()

            val outbounds = XrayConfigConverter.convertShareLinksToOutbounds(
                links = shareLink,
                logTag = TAG
            )

            ensureTestNotCancelled()

            Log.i(
                TAG,
                "IPV6_TEST[$testId] CONFIG_CONVERTED " +
                    "outboundCount=${outbounds.length()}"
            )

            // -------------------------------------------------
            // 3. تنظیم DNS و راه‌اندازی Xray موقت
            // -------------------------------------------------

            NativeXrayBridge.setDns(dnsServer)
            dnsConfigured = true

            ensureTestNotCancelled()

            val port = getFreePort()
            xrayPort = port

            ensureTestNotCancelled()

            xrayStartAttempted = true
            startXrayForDownload(
                outbounds = outbounds,
                port = port,
                nativeConfig = XrayConfigConverter.nativeXrayConfig(shareLink)
            )

            ensureTestNotCancelled()

            Log.i(
                TAG,
                "IPV6_TEST[$testId] XRAY_READY socksPort=$port"
            )

            // -------------------------------------------------
            // 4. تست IPv6 روی مقصد اول
            // -------------------------------------------------

            val ipv6Primary = probeHttpsAddressFamily(
                host = IPV6_PROBE_TARGET_1,
                expectedFamily = "IPV6",
                proxyPort = port
            )

            ensureTestNotCancelled()

            if (ipv6Primary.success) {

                Log.i(
                    TAG,
                    "IPV6_TEST[$testId] RESULT=SUPPORTED " +
                        "target=$IPV6_PROBE_TARGET_1 " +
                        "latency=${ipv6Primary.latencyMs}ms"
                )

                return TestOutcome(
                    status = "SUPPORTED",
                    pingMs = ipv6Primary.latencyMs,
                    reason =
                        "IPv6 connection succeeded through the config " +
                            "using $IPV6_PROBE_TARGET_1"
                )
            }

            // -------------------------------------------------
            // 5. مقصد مستقل دوم IPv6
            // -------------------------------------------------

            val ipv6Secondary = probeHttpsAddressFamily(
                host = IPV6_PROBE_TARGET_2,
                expectedFamily = "IPV6",
                proxyPort = port
            )

            ensureTestNotCancelled()

            if (ipv6Secondary.success) {

                Log.i(
                    TAG,
                    "IPV6_TEST[$testId] RESULT=SUPPORTED " +
                        "target=$IPV6_PROBE_TARGET_2 " +
                        "latency=${ipv6Secondary.latencyMs}ms"
                )

                return TestOutcome(
                    status = "SUPPORTED",
                    pingMs = ipv6Secondary.latencyMs,
                    reason =
                        "IPv6 connection succeeded through the config " +
                            "using $IPV6_PROBE_TARGET_2"
                )
            }

            // -------------------------------------------------
            // 6. کنترل IPv4 از همان کانفیگ
            // -------------------------------------------------

            Log.i(
                TAG,
                "IPV6_TEST[$testId] IPV6_TARGETS_FAILED " +
                    "primary=${ipv6Primary.failureKind} " +
                    "secondary=${ipv6Secondary.failureKind} " +
                    "startingIPv4Control=true"
            )

            val ipv4Control = probeHttpsAddressFamily(
                host = IPV4_CONTROL_TARGET,
                expectedFamily = "IPV4",
                proxyPort = port
            )

            ensureTestNotCancelled()

            if (!ipv4Control.success) {

                Log.w(
                    TAG,
                    "IPV6_TEST[$testId] RESULT=INCONCLUSIVE " +
                        "reason=IPV4_CONTROL_FAILED " +
                        "ipv4Reason=${ipv4Control.reason}"
                )

                return TestOutcome(
                    status = "INCONCLUSIVE",
                    reason =
                        "IPv6 probes failed and IPv4 control also failed. " +
                            "IPv6 capability cannot be determined. " +
                            "IPv4=${ipv4Control.reason}; " +
                            "IPv6-1=${ipv6Primary.reason}; " +
                            "IPv6-2=${ipv6Secondary.reason}"
                )
            }

            // فقط خطای صریح نبود مسیر IPv6 در هر دو مقصد،
            // همراه با موفقیت کنترل IPv4، UNSUPPORTED می‌شود.
            val bothIpv6RoutesUnavailable =
                ipv6Primary.failureKind == "NETWORK_UNREACHABLE" &&
                    ipv6Secondary.failureKind == "NETWORK_UNREACHABLE"

            if (bothIpv6RoutesUnavailable) {

                Log.w(
                    TAG,
                    "IPV6_TEST[$testId] RESULT=UNSUPPORTED " +
                        "reason=BOTH_IPV6_TARGETS_NETWORK_UNREACHABLE " +
                        "ipv4Control=SUCCESS"
                )

                return TestOutcome(
                    status = "UNSUPPORTED",
                    reason =
                        "Both independent IPv6-only targets failed " +
                            "with an explicit network-unreachable error, " +
                            "while the IPv4 control succeeded"
                )
            }

            // خطاهای DNS، TLS، Timeout، HTTP و موارد نامشخص
            // اثبات نبود پشتیبانی IPv6 نیستند.
            Log.w(
                TAG,
                "IPV6_TEST[$testId] RESULT=INCONCLUSIVE " +
                    "reason=NON_DEFINITIVE_IPV6_FAILURE " +
                    "primary=${ipv6Primary.failureKind} " +
                    "secondary=${ipv6Secondary.failureKind} " +
                    "ipv4Control=SUCCESS"
            )

            return TestOutcome(
                status = "INCONCLUSIVE",
                reason =
                    "IPv4 control succeeded, but IPv6 probes failed " +
                        "without definitive network-unreachable evidence. " +
                        "IPv6-1=${ipv6Primary.failureKind}: ${ipv6Primary.reason}; " +
                        "IPv6-2=${ipv6Secondary.failureKind}: ${ipv6Secondary.reason}"
            )

        } catch (e: TestCancelledException) {
            throw e

        } catch (e: Exception) {

            if (
                testCancelled.get() ||
                Thread.currentThread().isInterrupted
            ) {
                throw TestCancelledException()
            }

            val reason =
                "${e.javaClass.simpleName}: ${e.message ?: "Unknown IPv6 test error"}"

            Log.e(
                TAG,
                "IPV6_TEST[$testId] INCONCLUSIVE",
                e
            )

            return TestOutcome(
                status = "INCONCLUSIVE",
                reason = reason
            )

        } finally {

            markTestFinishing()

            val cleanupStartTime = System.nanoTime()

            Log.i(
                TAG,
                "IPV6_TEST[$testId] CLEANUP_START"
            )

            activeIpv6Socket.getAndSet(null)?.let {
                try {
                    it.close()
                } catch (e: Exception) {
                    Log.w(
                        TAG,
                        "IPV6_TEST[$testId] SOCKET_CLOSE_FAILED",
                        e
                    )
                }
            }

            if (xrayStartAttempted) {
                xrayShutdownConfirmed = stopTemporaryXray(xrayPort)
                if (!xrayShutdownConfirmed) {
                    testCoreShutdownUnconfirmed.set(true)
                    Log.e(TAG, "IPV6_TEST[$testId] TEST_SLOT_POISONED coreShutdownUnconfirmed=true")
                }
            }

            if (dnsConfigured && xrayShutdownConfirmed) {
                try {
                    NativeXrayBridge.resetDns()
                    Log.i(
                        TAG,
                        "IPV6_TEST[$testId] DNS_RESET_SUCCESS"
                    )
                } catch (e: Exception) {
                    Log.e(
                        TAG,
                        "IPV6_TEST[$testId] DNS_RESET_FAILED",
                        e
                    )
                }
            }

            val cleanupElapsed =
                (System.nanoTime() - cleanupStartTime) / 1_000_000L

            val totalElapsed =
                (System.nanoTime() - testStartTime) / 1_000_000L

            Log.i(
                TAG,
                "IPV6_TEST[$testId] FINISHED " +
                    "cleanup=${cleanupElapsed}ms " +
                    "total=${totalElapsed}ms"
            )

            // تست IPv6 وارد آمار دانلود Local/General/Active نمی‌شود.
        }
    }

    // ---------------------------------------------------------
    // Xray conversion
    // ---------------------------------------------------------

    // ---------------------------------------------------------
    // libXray helper
    // ---------------------------------------------------------

    private fun invokeLibXray(
        method: String,
        payload: JSONObject = JSONObject()
    ): JSONObject {

        val traceNativeCall = method in setOf("runXray", "stopXray", "setDNS", "resetDNS", "getFreePorts")
        val nativeCallStartedAt = android.os.SystemClock.elapsedRealtime()
        if (traceNativeCall) DiagnosticLogger.record("ENGINE", "XRAY_NATIVE_CALL_BEGIN", module = "XrayTestService",
            fields = mapOf("method" to method, "payloadBytes" to payload.toString().toByteArray(Charsets.UTF_8).size))
        val request = JSONObject()
            .put("apiVersion", 3)
            .put("method", method)
            .put("payload", payload)

        try {
            val response = JSONObject(NativeXrayBridge.invokeNative(request.toString()))
            if (!response.optBoolean("success")) {
                throw IllegalStateException(response.optString("error", "$method failed"))
            }
            if (traceNativeCall) DiagnosticLogger.record("ENGINE", "XRAY_NATIVE_CALL_SUCCEEDED", module = "XrayTestService",
                fields = mapOf("method" to method, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - nativeCallStartedAt)))
            return response
        } catch (error: Throwable) {
            if (traceNativeCall) DiagnosticLogger.error("ENGINE", "XRAY_NATIVE_CALL_FAILED", "XrayTestService", error,
                mapOf("method" to method, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - nativeCallStartedAt)))
            throw error
        }
    }

    // ---------------------------------------------------------
    // Start Xray with local SOCKS inbound
    // ---------------------------------------------------------

    private fun getFreePort(): Int {

        val response = invokeLibXray(
            "getFreePorts",
            JSONObject().put("count", 1)
        )

        val ports = response
            .optJSONObject("data")
            ?.optJSONArray("ports")
            ?: throw IllegalStateException("No free port returned")

        if (ports.length() == 0) {
            throw IllegalStateException("No available local port")
        }

        return ports.getInt(0)
    }

    private fun startXrayForDownload(
        outbounds: JSONArray,
        port: Int,
        nativeConfig: JSONObject? = null
    ) {

        ensureTestNotCancelled()

        val inbound = JSONObject()
            .put("tag", "socks-in")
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

        val errorLogFile = File(filesDir, "xray-test-error.log")
        val accessLogFile = File(filesDir, "xray-test-access.log")
        // Every temporary Core test gets a clean log boundary. Old DNS or
        // transport errors must not be appended to a later test's evidence.
        runCatching {
            errorLogFile.writeText("")
            accessLogFile.writeText("")
        }.onFailure { error ->
            Log.w(TAG, "TEST_CORE_LOG_RESET_FAILED", error)
        }
        val errorLogPath = errorLogFile.absolutePath
        val accessLogPath = accessLogFile.absolutePath

        val logConfig = JSONObject()
            .put("loglevel", "debug")
            .put("error", errorLogPath)
            .put("access", accessLogPath)
            .put("dnsLog", true)

        val xrayConfig = JSONObject()
            .put("log", logConfig)
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", outbounds)
        nativeConfig?.let { source ->
            val keys = source.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in setOf("inbounds", "outbounds", "log", "env", "metrics")) {
                    xrayConfig.put(key, source.get(key))
                }
            }
        }
        xrayConfig.optJSONObject("routing")?.let {
            NativeOutboundRoutingPolicy.remapXrayInboundRules(it, "socks-in")
        }

        val selectedOutbound = NativeOutboundRoutingPolicy.ensureXrayFallback(xrayConfig, "socks-in")
        DiagnosticLogger.record("ENGINE", "XRAY_TEST_CONFIG_READY", module = "XrayTestService",
            fields = mapOf(
                "socksPort" to port, "selectedOutboundTag" to selectedOutbound,
                "inboundCount" to (xrayConfig.optJSONArray("inbounds")?.length() ?: 0),
                "outboundCount" to (xrayConfig.optJSONArray("outbounds")?.length() ?: 0),
                "routingRuleCount" to (xrayConfig.optJSONObject("routing")?.optJSONArray("rules")?.length() ?: 0),
                "dnsConfigured" to xrayConfig.has("dns"),
                "nativeConfigPresent" to (nativeConfig != null),
                "errorLogReady" to errorLogFile.exists(), "accessLogReady" to accessLogFile.exists()
            ))
        Log.i(TAG, "TEST_PROXY_OUTBOUND_SELECTED tag=$selectedOutbound")

        val payload = JSONObject()
            .put("xrayJson", xrayConfig.toString())

        Log.d(TAG, "Xray error log: $errorLogPath")
        Log.d(TAG, "Xray access log: $accessLogPath")
        Log.d(TAG, "Starting temporary Xray on port $port")

        val startAt = android.os.SystemClock.elapsedRealtime()
        DiagnosticLogger.record("ENGINE", "XRAY_TEST_START_REQUESTED", module = "XrayTestService",
            fields = mapOf("socksPort" to port, "payloadBytes" to payload.toString().toByteArray(Charsets.UTF_8).size))
        try {
            invokeLibXray("runXray", payload)
            DiagnosticLogger.record("ENGINE", "XRAY_TEST_START_SUCCEEDED", module = "XrayTestService",
                fields = mapOf("socksPort" to port, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startAt)))
        } catch (error: Throwable) {
            DiagnosticLogger.error("ENGINE", "XRAY_TEST_START_FAILED", "XrayTestService", error,
                mapOf("socksPort" to port, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startAt)))
            throw error
        }

        Log.d(TAG, "Temporary Xray started")
    }

    private fun stopTemporaryXray(port: Int?): Boolean {
        if (port == null) {
            Log.e(TAG, "Temporary Xray stop cannot be verified: SOCKS port is unknown")
            return false
        }

        try {
            invokeLibXray("stopXray")
        } catch (error: Exception) {
            // A closed listener alone cannot prove the native Core stopped:
            // it may have failed before binding its inbound.
            Log.e(TAG, "TEMPORARY_XRAY_STOP_UNCONFIRMED reason=STOP_CALL_FAILED port=$port", error)
            return false
        }

        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (!isTemporarySocksListenerAlive(port)) {
                Log.d(TAG, "Temporary Xray stop confirmed port=$port")
                return true
            }
            try {
                Thread.sleep(100L)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                Log.e(TAG, "TEMPORARY_XRAY_STOP_UNCONFIRMED reason=INTERRUPTED port=$port")
                return false
            }
        }

        Log.e(TAG, "TEMPORARY_XRAY_STOP_UNCONFIRMED reason=SOCKS_LISTENER_STILL_ALIVE port=$port")
        return false
    }

    private fun isTemporarySocksListenerAlive(port: Int): Boolean {
        return try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 300)
                socket.soTimeout = 300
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

    // ---------------------------------------------------------
    // Full config test
    // ---------------------------------------------------------

    private fun testConfig(
        shareLink: String,
        testId: Long,
        testType: String,
        isRetry: Boolean,
        slowThresholdKbps: Double,
        diagnosticRunId: String? = null
    ): TestOutcome {

        var dnsConfigured = false
        var xrayStartAttempted = false
        var xrayShutdownConfirmed = true
        var xrayPort: Int? = null

        var currentStage = "INITIALIZATION"

        val testStartTime = System.nanoTime()

        var stageStartTime = testStartTime
        var stageFinished = false

        fun logStageTime(name: String, result: String) {
            val elapsed =
                (System.nanoTime() - stageStartTime) / 1_000_000L

            Log.i(
                TAG,
                "TEST[$testId] STAGE_TIME=$name " +
                    "result=$result elapsed=${elapsed}ms"
            )
            DiagnosticLogger.record(
                category = "TEST", event = "XRAY_TEST_STAGE_FINISHED",
                module = "XrayTestService",
                fields = mapOf(
                    "testId" to testId, "testType" to testType,
                    "stage" to name, "result" to result, "durationMs" to elapsed
                )
            )

            stageFinished = true
        }

        fun stage(name: String) {

            if (!stageFinished) {
                logStageTime(
                    currentStage,
                    "COMPLETED_OR_INTERRUPTED"
                )
            }

            currentStage = name
            stageStartTime = System.nanoTime()
            stageFinished = false

            Log.i(TAG, "TEST[$testId] >>> STAGE: $name")
            DiagnosticLogger.record(
                category = "TEST", event = "XRAY_TEST_STAGE_STARTED",
                module = "XrayTestService",
                fields = mapOf("testId" to testId, "testType" to testType, "stage" to name)
            )
        }

        fun stageSuccess(name: String, startTime: Long) {

            val elapsed =
                (System.nanoTime() - startTime) / 1_000_000L

            Log.i(
                TAG,
                "TEST[$testId] <<< SUCCESS: $name (${elapsed}ms)"
            )
            DiagnosticLogger.record(
                category = "TEST", event = "XRAY_TEST_STAGE_SUCCEEDED",
                module = "XrayTestService",
                fields = mapOf(
                    "testId" to testId, "testType" to testType,
                    "stage" to name, "durationMs" to elapsed
                )
            )

            stageFinished = true
        }

        var measuredDirectSpeed: Double? = null
        var measuredDirectBytes = 0L
        var measuredProxyBytes = 0L

        var measuredDirectTtfbMs: Long? = null
        var measuredDirectTransferElapsedMs: Long? = null

        try {
            ensureTestNotCancelled()

            Log.i(TAG, "========================================")
            Log.i(TAG, "TEST[$testId] START")
            Log.i(TAG, "TEST[$testId] TYPE=$testType RETRY=$isRetry")
            Log.i(TAG, "TEST[$testId] SCHEME=${shareLink.substringBefore(":")}")
            Log.i(TAG, "TEST[$testId] CONFIG_LENGTH=${shareLink.length}")

            Log.i(
                TAG,
                "TEST[$testId] SLOW_THRESHOLD=${slowThresholdKbps}KB/s"
            )

            // 1. Direct network information

            stage("GET_DIRECT_NETWORK_INFO")

            var stepStart = System.nanoTime()

            val directNetworkInfo = getDirectNetworkInfo()

            ensureTestNotCancelled()

            val dnsServer = directNetworkInfo.dnsServer

            if (dnsServer == null) {

                Log.w(
                    TAG,
                    "TEST[$testId] DIRECT_NETWORK_INFO_UNAVAILABLE " +
                        "reason=${directNetworkInfo.reason}"
                )

                return TestOutcome(
                    status = "INCONCLUSIVE",
                    reason = directNetworkInfo.reason
                        ?: "Direct network DNS unavailable",
                    slowThresholdKbps = slowThresholdKbps
                )
            }

            Log.i(
                TAG,
                "TEST[$testId] DIRECT_NETWORK_INFO_READY dns=$dnsServer"
            )

            stageSuccess("GET_DIRECT_NETWORK_INFO", stepStart)

            // 2. Convert config

            stage("CONFIG_CONVERSION")

            stepStart = System.nanoTime()

            ensureTestNotCancelled()

            val outbounds = XrayConfigConverter.convertShareLinksToOutbounds(
                links = shareLink,
                logTag = TAG
            )

            ensureTestNotCancelled()

            Log.i(
                TAG,
                "TEST[$testId] CONVERSION_SUCCESS " +
                    "outboundCount=${outbounds.length()}"
            )

            stageSuccess("CONFIG_CONVERSION", stepStart)

            // 3. Configure DNS

            stage("CONFIGURE_DNS")

            stepStart = System.nanoTime()

            NativeXrayBridge.setDns(dnsServer)

            dnsConfigured = true

            ensureTestNotCancelled()

            Log.i(TAG, "TEST[$testId] DNS_CONFIGURED=true")

            stageSuccess("CONFIGURE_DNS", stepStart)

            // 4. Get free port

            stage("GET_FREE_PORT")

            stepStart = System.nanoTime()

            val port = getFreePort()
            xrayPort = port

            ensureTestNotCancelled()

            Log.i(TAG, "TEST[$testId] SOCKS_PORT=$port")

            stageSuccess("GET_FREE_PORT", stepStart)

            // 5. Start temporary Xray

            stage("START_TEMPORARY_XRAY")

            stepStart = System.nanoTime()

            // Mark before entering native startup: runXray can partially start
            // and then throw, in which case cleanup must still stop it.
            xrayStartAttempted = true
            startXrayForDownload(
                outbounds = outbounds,
                port = port,
                nativeConfig = XrayConfigConverter.nativeXrayConfig(shareLink)
            )

            ensureTestNotCancelled()

            Log.i(TAG, "TEST[$testId] XRAY_STARTED=true")

            stageSuccess("START_TEMPORARY_XRAY", stepStart)

            // 6. Create SOCKS proxy. No preflight or ping stages.

            stage("CREATE_SOCKS_PROXY")

            stepStart = System.nanoTime()

            val proxy = Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", port)
            )

            if (testType.equals("NETWORK_PATH_DIAGNOSTICS_GENERAL", ignoreCase = true)) {
                val runId = diagnosticRunId?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("Diagnostic run ID is required")
                val readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (isTemporarySocksListenerAlive(port).not() && System.nanoTime() < readyDeadline) {
                    ensureTestNotCancelled()
                    Thread.sleep(100L)
                }
                if (!isTemporarySocksListenerAlive(port)) {
                    throw IllegalStateException("General Xray SOCKS listener did not become ready")
                }
                val report = NetworkPathDiagnosticRunner.run(
                    path = "GENERAL",
                    testRunId = runId,
                    proxy = proxy,
                    engine = "XRAY"
                )
                return TestOutcome(
                    status = "PASS",
                    reason = "NETWORK_PATH_DIAGNOSTICS_COMPLETED:$report",
                    slowThresholdKbps = slowThresholdKbps
                )
            }

            Log.i(
                TAG,
                "TEST[$testId] SOCKS_PROXY=127.0.0.1:$port"
            )

            stageSuccess("CREATE_SOCKS_PROXY", stepStart)

            // 7. Proxy download: Cloudflare first, then CacheFly.

            stage("PROXY_DOWNLOAD")

            stepStart = System.nanoTime()

            Log.i(
                TAG,
                "TEST[$testId] PROXY_DOWNLOAD_START " +
                    "targets=CLOUDFLARE,CACHEFLY " +
                    "transferTimeout=${PROXY_TRANSFER_TIMEOUT_MS}ms " +
                    "warmup=1s_or_64KiB"
            )

            ensureTestNotCancelled()

            val proxyEvaluation = testTwoProxyDownloadTargets(
                proxy = proxy,
                slowThresholdKbps = slowThresholdKbps,
                testId = testId
            )

            ensureTestNotCancelled()

            measuredProxyBytes = proxyEvaluation.totalBytesRead

            Log.i(
                TAG,
                "TEST[$testId] PROXY_DOWNLOAD_EVALUATION " +
                    "status=${proxyEvaluation.status} " +
                    "selectedSpeed=${proxyEvaluation.selectedSpeedKbps} " +
                    "target1=${proxyEvaluation.target1SpeedKbps} " +
                    "target2=${proxyEvaluation.target2SpeedKbps} " +
                    "target=${proxyEvaluation.successfulTarget} " +
                    "target1Ttfb=${proxyEvaluation.target1TtfbMs}ms " +
                    "target2Ttfb=${proxyEvaluation.target2TtfbMs}ms " +
                    "target1Transfer=${proxyEvaluation.target1TransferElapsedMs}ms " +
                    "target2Transfer=${proxyEvaluation.target2TransferElapsedMs}ms " +
                    "totalBytes=${proxyEvaluation.totalBytesRead}"
            )

            if (proxyEvaluation.status == "PASS") {

                stageSuccess("PROXY_DOWNLOAD", stepStart)

                // Three-way comparisons require independent direct-path
                // validation even when the proxy download succeeds.
                val requiresIndependentDirectHealth = testType.uppercase() in setOf(
                    "ACTIVE_COMPARISON",
                    "RESERVE_COMPARISON",
                    "OPTIMIZATION",
                    "ACTIVE_COMPARISON_OFFLINE",
                    "RESERVE_COMPARISON_OFFLINE",
                    "OPTIMIZATION_OFFLINE"
                )
                if (requiresIndependentDirectHealth) {
                    stage("DIRECT_COMPARISON_HEALTH_TEST")
                    stepStart = System.nanoTime()
                    val directComparison = testDirectInternetSpeed(
                        preferredNetwork = directNetworkInfo.network
                    )
                    ensureTestNotCancelled()
                    measuredDirectBytes = directComparison.bytesRead
                    measuredDirectSpeed = directComparison.speedKbps
                    measuredDirectTtfbMs = directComparison.ttfbMs
                    measuredDirectTransferElapsedMs = directComparison.transferElapsedMs
                    val directHealthy = measuredDirectSpeed != null &&
                        measuredDirectSpeed.isFinite() &&
                        measuredDirectSpeed > 0.0
                    stageSuccess("DIRECT_COMPARISON_HEALTH_TEST", stepStart)
                    Log.i(
                        TAG,
                        "TEST[$testId] DIRECT_COMPARISON_HEALTH " +
                            "healthy=$directHealthy speed=${measuredDirectSpeed}KB/s " +
                            "positiveMeasuredSpeedRequired=true reason=${directComparison.reason}"
                    )
                    if (!directHealthy) {
                        return TestOutcome(
                            status = "INCONCLUSIVE",
                            directSpeedKbps = measuredDirectSpeed,
                            reason = directComparison.reason
                                ?: "Direct internet health could not be independently confirmed",
                            directHealthy = false,
                            target1SpeedKbps = proxyEvaluation.target1SpeedKbps,
                            target2SpeedKbps = proxyEvaluation.target2SpeedKbps,
                            successfulDownloadTarget = proxyEvaluation.successfulTarget,
                            bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                            proxyBytesRead = proxyEvaluation.totalBytesRead,
                            slowThresholdKbps = slowThresholdKbps,
                            directTtfbMs = measuredDirectTtfbMs,
                            directTransferElapsedMs = measuredDirectTransferElapsedMs
                        )
                    }
                    return TestOutcome(
                        status = "PASS",
                        directSpeedKbps = measuredDirectSpeed,
                        downloadSpeedKbps = proxyEvaluation.selectedSpeedKbps,
                        reason = proxyEvaluation.reason,
                        directHealthy = true,
                        target1SpeedKbps = proxyEvaluation.target1SpeedKbps,
                        target2SpeedKbps = proxyEvaluation.target2SpeedKbps,
                        successfulDownloadTarget = proxyEvaluation.successfulTarget,
                        bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                        proxyBytesRead = proxyEvaluation.totalBytesRead,
                        slowThresholdKbps = slowThresholdKbps,
                        target1TtfbMs = proxyEvaluation.target1TtfbMs,
                        target2TtfbMs = proxyEvaluation.target2TtfbMs,
                        directTtfbMs = measuredDirectTtfbMs,
                        target1TransferElapsedMs = proxyEvaluation.target1TransferElapsedMs,
                        target2TransferElapsedMs = proxyEvaluation.target2TransferElapsedMs,
                        directTransferElapsedMs = measuredDirectTransferElapsedMs
                    )
                }

                val outcome = TestOutcome(
                    status = "PASS",
                    downloadSpeedKbps =
                        proxyEvaluation.selectedSpeedKbps,
                    reason = proxyEvaluation.reason,
                    directHealthy = null,
                    target1SpeedKbps =
                        proxyEvaluation.target1SpeedKbps,
                    target2SpeedKbps =
                        proxyEvaluation.target2SpeedKbps,
                    successfulDownloadTarget =
                        proxyEvaluation.successfulTarget,
                    bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                    proxyBytesRead = proxyEvaluation.totalBytesRead,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = proxyEvaluation.target1TtfbMs,
                    target2TtfbMs = proxyEvaluation.target2TtfbMs,
                    target1TransferElapsedMs =
                        proxyEvaluation.target1TransferElapsedMs,
                    target2TransferElapsedMs =
                        proxyEvaluation.target2TransferElapsedMs
                )

                Log.i(
                    TAG,
                    "TEST[$testId] FINAL_CLASSIFICATION=${outcome.toJson()}"
                )

                return outcome
            }

            if (
                proxyEvaluation.status == "SLOW" &&
                proxyEvaluation.selectedSpeedKbps?.let {
                    it.isFinite() && it >= slowThresholdKbps
                } == true
            ) {
                stageSuccess("PROXY_DOWNLOAD", stepStart)
                Log.i(
                    TAG,
                    "TEST[$testId] DIRECT_FALLBACK_SKIPPED " +
                        "reason=PROXY_SPEED_MEETS_THRESHOLD " +
                        "speed=${proxyEvaluation.selectedSpeedKbps} threshold=$slowThresholdKbps"
                )
                return TestOutcome(
                    status = "SLOW",
                    downloadSpeedKbps = proxyEvaluation.selectedSpeedKbps,
                    reason = "Partial proxy throughput meets the minimum speed threshold",
                    directHealthy = null,
                    target1SpeedKbps = proxyEvaluation.target1SpeedKbps,
                    target2SpeedKbps = proxyEvaluation.target2SpeedKbps,
                    successfulDownloadTarget = proxyEvaluation.successfulTarget,
                    bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                    proxyBytesRead = proxyEvaluation.totalBytesRead,
                    slowThresholdKbps = slowThresholdKbps,
                    target1TtfbMs = proxyEvaluation.target1TtfbMs,
                    target2TtfbMs = proxyEvaluation.target2TtfbMs,
                    target1TransferElapsedMs = proxyEvaluation.target1TransferElapsedMs,
                    target2TransferElapsedMs = proxyEvaluation.target2TransferElapsedMs
                )
            }

            // 8. Direct internet fallback

            stage("DIRECT_FALLBACK_TEST")

            stepStart = System.nanoTime()

            Log.i(
                TAG,
                "TEST[$testId] DIRECT_FALLBACK_START " +
                    "reason=NO_PROXY_TARGET_PASSED"
            )

            ensureTestNotCancelled()

            val directResult = testDirectInternetSpeed(
                preferredNetwork = directNetworkInfo.network
            )

            ensureTestNotCancelled()

            measuredDirectBytes = directResult.bytesRead
            measuredDirectSpeed = directResult.speedKbps
            measuredDirectTtfbMs = directResult.ttfbMs
            measuredDirectTransferElapsedMs =
                directResult.transferElapsedMs

            val directHealthy = isDirectHealthyForProxyResult(
                directSpeedKbps = measuredDirectSpeed,
                proxySpeedKbps = proxyEvaluation.selectedSpeedKbps,
                minimumProxySpeedKbps = slowThresholdKbps
            )

            Log.i(
                TAG,
                "TEST[$testId] DIRECT_FALLBACK_RESULT " +
                    "speed=${measuredDirectSpeed}KB/s " +
                    "healthy=$directHealthy " +
                    "bytes=${directResult.bytesRead} " +
                    "ttfb=${measuredDirectTtfbMs}ms " +
                    "transferElapsed=${measuredDirectTransferElapsedMs}ms " +
                    "reason=${directResult.reason}"
            )

            stageSuccess("DIRECT_FALLBACK_TEST", stepStart)

            // 9. Final classification. Existing classification is unchanged.

            stage("EVALUATE_RESULT")

            val outcome = when {

                proxyEvaluation.status == "SLOW" && directHealthy -> {

                    TestOutcome(
                        status = "SLOW",
                        directSpeedKbps = measuredDirectSpeed,
                        downloadSpeedKbps =
                            proxyEvaluation.selectedSpeedKbps,
                        reason = if (directHealthy) {
                            proxyEvaluation.reason
                        } else {
                            "Proxy download did not complete; partial throughput was measured; " +
                                "direct internet could not be confirmed healthy"
                        },
                        directHealthy = directHealthy,
                        target1SpeedKbps =
                            proxyEvaluation.target1SpeedKbps,
                        target2SpeedKbps =
                            proxyEvaluation.target2SpeedKbps,
                        successfulDownloadTarget =
                            proxyEvaluation.successfulTarget,
                        bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                        proxyBytesRead = proxyEvaluation.totalBytesRead,
                        slowThresholdKbps = slowThresholdKbps,
                        target1TtfbMs = proxyEvaluation.target1TtfbMs,
                        target2TtfbMs = proxyEvaluation.target2TtfbMs,
                        directTtfbMs = measuredDirectTtfbMs,
                        target1TransferElapsedMs =
                            proxyEvaluation.target1TransferElapsedMs,
                        target2TransferElapsedMs =
                            proxyEvaluation.target2TransferElapsedMs,
                        directTransferElapsedMs =
                            measuredDirectTransferElapsedMs
                    )
                }

                !directHealthy -> {

                    TestOutcome(
                        status = "INCONCLUSIVE",
                        directSpeedKbps = measuredDirectSpeed,
                        downloadSpeedKbps = null,
                        reason = directResult.reason
                            ?: "Proxy downloads incomplete and direct internet unavailable",
                        directHealthy = false,
                        target1SpeedKbps =
                            proxyEvaluation.target1SpeedKbps,
                        target2SpeedKbps =
                            proxyEvaluation.target2SpeedKbps,
                        successfulDownloadTarget = proxyEvaluation.successfulTarget,
                        bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                        proxyBytesRead = proxyEvaluation.totalBytesRead,
                        slowThresholdKbps = slowThresholdKbps,
                        target1TtfbMs = proxyEvaluation.target1TtfbMs,
                        target2TtfbMs = proxyEvaluation.target2TtfbMs,
                        directTtfbMs = measuredDirectTtfbMs,
                        target1TransferElapsedMs =
                            proxyEvaluation.target1TransferElapsedMs,
                        target2TransferElapsedMs =
                            proxyEvaluation.target2TransferElapsedMs,
                        directTransferElapsedMs =
                            measuredDirectTransferElapsedMs
                    )
                }

                else -> {

                    TestOutcome(
                        status = "FAIL",
                        directSpeedKbps = measuredDirectSpeed,
                        downloadSpeedKbps = null,
                        reason =
                            "Both proxy download targets failed while direct internet is healthy. " +
                                "Cloudflare/CacheFly=${proxyEvaluation.reason}",
                        directHealthy = true,
                        target1SpeedKbps =
                            proxyEvaluation.target1SpeedKbps,
                        target2SpeedKbps =
                            proxyEvaluation.target2SpeedKbps,
                        successfulDownloadTarget = proxyEvaluation.successfulTarget,
                        bestMeasuredTarget = proxyEvaluation.bestMeasuredTarget,
                        proxyBytesRead = proxyEvaluation.totalBytesRead,
                        slowThresholdKbps = slowThresholdKbps,
                        target1TtfbMs = proxyEvaluation.target1TtfbMs,
                        target2TtfbMs = proxyEvaluation.target2TtfbMs,
                        directTtfbMs = measuredDirectTtfbMs,
                        target1TransferElapsedMs =
                            proxyEvaluation.target1TransferElapsedMs,
                        target2TransferElapsedMs =
                            proxyEvaluation.target2TransferElapsedMs,
                        directTransferElapsedMs =
                            measuredDirectTransferElapsedMs
                    )
                }
            }

            Log.i(
                TAG,
                "TEST[$testId] FINAL_CLASSIFICATION=${outcome.toJson()}"
            )

            return outcome

        } catch (e: TestCancelledException) {
            throw e

        } catch (e: Exception) {

            if (
                testCancelled.get() ||
                Thread.currentThread().isInterrupted
            ) {
                throw TestCancelledException()
            }

            Log.e(
                TAG,
                "TEST[$testId] EXCEPTION_AT=$currentStage",
                e
            )

            val status = when (currentStage) {
                "CONFIG_CONVERSION" -> "FAIL"
                else -> "INCONCLUSIVE"
            }

            return TestOutcome(
                status = status,
                directSpeedKbps = measuredDirectSpeed,
                reason =
                    "$currentStage: ${e.message ?: "Unknown test error"}",
                directHealthy = null,
                proxyBytesRead = measuredProxyBytes,
                slowThresholdKbps = slowThresholdKbps,
                directTtfbMs = measuredDirectTtfbMs,
                directTransferElapsedMs =
                    measuredDirectTransferElapsedMs
            )

        } finally {

            markTestFinishing()

            if (!stageFinished) {
                logStageTime(currentStage, "EXIT")
            }

            val cleanupStartTime = System.nanoTime()

            Log.i(TAG, "TEST[$testId] CLEANUP_START")

            if (xrayStartAttempted) {
                Log.i(TAG, "TEST[$testId] STOPPING_TEMPORARY_XRAY")
                xrayShutdownConfirmed = stopTemporaryXray(xrayPort)
                if (!xrayShutdownConfirmed) {
                    testCoreShutdownUnconfirmed.set(true)
                    Log.e(TAG, "TEST[$testId] TEST_SLOT_POISONED coreShutdownUnconfirmed=true")
                }
            } else {
                Log.i(TAG, "TEST[$testId] XRAY_START_NOT_ATTEMPTED")
            }

            if (dnsConfigured && xrayShutdownConfirmed) {
                try {
                    NativeXrayBridge.resetDns()
                    Log.i(TAG, "TEST[$testId] DNS_RESET_SUCCESS")
                } catch (e: Exception) {
                    Log.e(TAG, "TEST[$testId] DNS_RESET_FAILED", e)
                }
            }

            val cleanupElapsed =
                (System.nanoTime() - cleanupStartTime) / 1_000_000L

            Log.i(
                TAG,
                "TEST[$testId] CLEANUP_TIME=${cleanupElapsed}ms"
            )

            val totalElapsed =
                (System.nanoTime() - testStartTime) / 1_000_000L

            Log.i(
                TAG,
                "TEST[$testId] FINISHED total=${totalElapsed}ms"
            )

            if (!testCancelled.get() &&
                !testType.equals("NETWORK_PATH_DIAGNOSTICS_GENERAL", ignoreCase = true)
            ) {
                saveTestTrafficStats(
                    testType = testType,
                    isRetry = isRetry,
                    directBytes = measuredDirectBytes,
                    proxyBytes = measuredProxyBytes
                )
            } else if (testCancelled.get()) {
                Log.w(
                    TAG,
                    "TEST[$testId] CANCELLED_TRAFFIC_NOT_SAVED"
                )
            }

            Log.i(TAG, "========================================")
        }
    }

    // ---------------------------------------------------------
    // Traffic statistics
    // ---------------------------------------------------------

    private fun saveTestTrafficStats(
        testType: String,
        isRetry: Boolean,
        directBytes: Long,
        proxyBytes: Long
    ) {
        try {
            runBlocking(Dispatchers.IO) {

                val dao = DatabaseProvider
                    .getDatabase(applicationContext)
                    .testTrafficStatsDao()

                dao.ensureRow()

                dao.addTraffic(
                    testType = testType,
                    isRetry = isRetry,
                    directBytes = directBytes,
                    proxyBytes = proxyBytes
                )

                val stats = dao.getStats()

                if (stats != null) {
                    Log.i(
                        TAG,
                        """
                        TEST_TRAFFIC_SAVED
                        current:
                        type=$testType
                        retry=$isRetry
                        directBytes=$directBytes
                        proxyBytes=$proxyBytes
                        totalBytes=${directBytes + proxyBytes}

                        DATABASE_TOTAL:
                        ACTIVE direct=${stats.activeDirectBytes} proxy=${stats.activeProxyBytes} tests=${stats.activeTestCount} retries=${stats.activeRetryCount}
                        RESERVE direct=${stats.standbyDirectBytes} proxy=${stats.standbyProxyBytes} tests=${stats.standbyTestCount} retries=${stats.standbyRetryCount}
                        GENERAL direct=${stats.generalDirectBytes} proxy=${stats.generalProxyBytes} tests=${stats.generalTestCount} retries=${stats.generalRetryCount}
                        """.trimIndent()
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save test traffic statistics", e)
        }
    }

    // ---------------------------------------------------------
    // Messenger handler
    // ---------------------------------------------------------

    private inner class IncomingHandler :
        Handler(Looper.getMainLooper()) {

        override fun handleMessage(msg: Message) {

            when (msg.what) {

                MSG_CANCEL_TEST -> {

                    val forceCancelActive = msg.data.getBoolean(
                        EXTRA_FORCE_CANCEL_ACTIVE,
                        false
                    )

                    val workerToCancel: Thread? =
                        synchronized(testStateLock) {

                            if (!testRunning.get()) {
                                Log.w(
                                    TAG,
                                    "CANCEL_TEST_IGNORED reason=NO_ACTIVE_TEST"
                                )
                                return
                            }

                            val currentType =
                                activeTestType?.uppercase()

                            if (
                                currentType == null ||
                                (
                                    !forceCancelActive &&
                                        (currentType == "ACTIVE" || currentType == "ACTIVE_HEALTH")
                                    )
                            ) {
                                Log.w(
                                    TAG,
                                    "CANCEL_TEST_IGNORED " +
                                        "reason=NON_PREEMPTIBLE_TEST " +
                                        "type=$currentType"
                                )
                                return
                            }

                            if (testFinishing.get()) {
                                Log.w(
                                    TAG,
                                    "CANCEL_TEST_IGNORED " +
                                        "reason=TEST_ALREADY_FINISHING"
                                )
                                return
                            }

                            if (testCancelled.get()) {
                                Log.w(
                                    TAG,
                                    "CANCEL_TEST_IGNORED " +
                                        "reason=ALREADY_CANCELLED"
                                )
                                return
                            }

                            testCancelled.set(true)

                            Log.w(
                                TAG,
                                "CANCEL_TEST_ACCEPTED " +
                                    "type=$currentType " +
                                    "worker=${activeWorker.get()?.name}"
                            )
                            DiagnosticLogger.record(
                                category = "SCHEDULER", event = "XRAY_TEST_CANCELLATION_ACCEPTED",
                                level = "WARN", module = "XrayTestService",
                                fields = mapOf("testType" to currentType, "worker" to activeWorker.get()?.name)
                            )

                            activeWorker.get()
                        }

                    cancelActiveDownloadRpc("TEST_CANCELLED")

                    activeDownloadConnection.getAndSet(null)?.let { connection ->

                        try {
                            connection.disconnect()

                            Log.i(
                                TAG,
                                "CANCEL_TEST_ACTIVE_DOWNLOAD_DISCONNECTED"
                            )
                        } catch (e: Exception) {
                            Log.w(
                                TAG,
                                "CANCEL_TEST_DISCONNECT_FAILED",
                                e
                            )
                        }
                    }

                    activeIpv6Socket.getAndSet(null)?.let { socket ->

                        try {
                            socket.close()

                            Log.i(
                                TAG,
                                "CANCEL_TEST_ACTIVE_IPV6_SOCKET_CLOSED"
                            )
                        } catch (e: Exception) {
                            Log.w(
                                TAG,
                                "CANCEL_TEST_IPV6_SOCKET_CLOSE_FAILED",
                                e
                            )
                        }
                    }

                    workerToCancel?.interrupt()

                    // If blocking network/native code ignores interruption,
                    // restart only the isolated :xray_test process after a grace period.
                    if (workerToCancel != null) {
                        Thread({
                            try {
                                workerToCancel.join(10_000L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                            if (workerToCancel.isAlive) {
                                Log.e(TAG, "CANCEL_WATCHDOG_PROCESS_RESTART worker=" + workerToCancel.name)
                                android.os.Process.killProcess(android.os.Process.myPid())
                            }
                        }, "GoatVPN-TestCancelWatchdog").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }

                MSG_PING -> {

                    val response = Message.obtain(null, MSG_PONG)

                    try {
                        msg.replyTo?.send(response)
                    } catch (e: Exception) {
                        Log.e(TAG, "Ping response failed", e)
                    }
                }

                MSG_TEST_CONFIG -> {

                    val shareLink = msg.data.getString(EXTRA_CONFIG)
                    val coordinationConfigId = msg.data.getString(EXTRA_CONFIG_ID).orEmpty()
                    val coordinationLockKey = msg.data.getString(EXTRA_TRAFFIC_LOCK_KEY)
                        ?.takeIf { it.isNotBlank() } ?: coordinationConfigId
                    val replyTo = msg.replyTo
                    val clientRequestId = msg.data.getLong("client_request_id", -1L)
                        .takeIf { it > 0L }

                    val testType =
                        msg.data.getString(EXTRA_TEST_TYPE) ?: "GENERAL"
                    val diagnosticRunId = msg.data.getString(EXTRA_DIAGNOSTIC_RUN_ID)

                    val isRetry =
                        msg.data.getBoolean(EXTRA_IS_RETRY, false)

                    val slowThresholdKbps =
                        msg.data.getDouble(
                            EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                            DEFAULT_SLOW_THRESHOLD_KBPS
                        )

                    if (testCoreShutdownUnconfirmed.get()) {
                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Previous test Core shutdown is unconfirmed; restart the test service before retrying",
                                slowThresholdKbps = slowThresholdKbps
                            )
                        )
                        return
                    }

                    if (!testRunning.compareAndSet(false, true)) {

                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Another test is running",
                                slowThresholdKbps = slowThresholdKbps
                            )
                        )

                        return
                    }

                    synchronized(testStateLock) {
                        testCancelled.set(false)
                        testFinishing.set(false)
                        activeTestType = testType.uppercase()
                    }

                    val worker = Thread {

                        val rawOutcome = try {

                            if (shareLink.isNullOrBlank()) {

                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = "Config link is empty",
                                    slowThresholdKbps = slowThresholdKbps
                                )

                            } else {

                                val testId =
                                    testIdCounter.getAndIncrement()

                                Log.i(
                                    TAG,
                                    "TEST[$testId] REQUEST_RECEIVED"
                                )
                                DiagnosticLogger.record(
                                    category = "ENGINE",
                                    event = "XRAY_RUNNER_ENTERED",
                                    level = "INFO",
                                    module = "XrayTestService",
                                    fields = mapOf(
                                        "clientRequestId" to clientRequestId,
                                        "testId" to testId,
                                        "testType" to testType,
                                        "isRetry" to isRetry,
                                        "configScheme" to shareLink.substringBefore("://"),
                                        "configLength" to shareLink.length
                                    )
                                )

                                Log.i(
                                    TAG,
                                    "TEST[$testId] TYPE=$testType " +
                                        "RETRY=$isRetry " +
                                        "THRESHOLD=$slowThresholdKbps"
                                )

                                Log.i(
                                    TAG,
                                    "TEST[$testId] CONFIG_SCHEME=" +
                                        "${shareLink.substringBefore(":")}"
                                )

                                Log.i(
                                    TAG,
                                    "TEST[$testId] CONFIG_LENGTH=${shareLink.length}"
                                )

                                val result = if (coordinationConfigId.isBlank()) {
                                    testConfig(
                                        shareLink = shareLink,
                                        testId = testId,
                                        testType = testType,
                                        isRetry = isRetry,
                                        slowThresholdKbps = slowThresholdKbps,
                                        diagnosticRunId = diagnosticRunId
                                    )
                                } else {
                                    ConfigTrafficGate.withRoleAndConfigLocks(
                                        context = this@XrayTestService,
                                        configId = coordinationConfigId,
                                        owner = "FULL_CONFIG:$testType",
                                        roleLockKey = coordinationLockKey
                                    ) {
                                        testConfig(
                                            shareLink = shareLink,
                                            testId = testId,
                                            testType = testType,
                                            isRetry = isRetry,
                                            slowThresholdKbps = slowThresholdKbps
                                        )
                                    }
                                }

                                Log.d(
                                    TAG,
                                    "FINAL_TEST_RESULT=${result.toJson()}"
                                )

                                result
                            }

                        } catch (e: TestCancelledException) {

                            Log.w(TAG, "CONFIG_TEST_CANCELLED")

                            createCancelledOutcome(slowThresholdKbps)

                        } catch (e: Exception) {

                            if (
                                testCancelled.get() ||
                                Thread.currentThread().isInterrupted
                            ) {

                                createCancelledOutcome(slowThresholdKbps)

                            } else {

                                Log.e(TAG, "Config test failed", e)

                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = e.message
                                        ?: "Unknown config test error",
                                    slowThresholdKbps = slowThresholdKbps
                                )
                            }
                        }

                        val finalOutcome = finalizeTestOutcome(
                            outcome = rawOutcome,
                            slowThresholdKbps = slowThresholdKbps
                        )

                        Log.i(
                            TAG,
                            "TEST_FINAL_RESULT=${finalOutcome.toJson()}"
                        )

                        if (testCoreShutdownUnconfirmed.get()) {
                            Log.e(TAG, "TEST_SLOT_RELEASE_BLOCKED reason=CORE_SHUTDOWN_UNCONFIRMED")
                        } else {
                            releaseTestSlot(Thread.currentThread())
                        }

                        sendTestResult(replyTo, finalOutcome)
                    }

                    worker.name = "GoatVPN-ConfigTest"

                    synchronized(testStateLock) {
                        activeWorker.set(worker)
                    }

                    worker.start()
                }

                MSG_TEST_ACTIVE_HEALTH -> {

                    val replyTo = msg.replyTo
                    val coordinationConfigId = msg.data.getString(EXTRA_CONFIG_ID).orEmpty()

                    val slowThresholdKbps =
                        msg.data.getDouble(
                            EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                            DEFAULT_SLOW_THRESHOLD_KBPS
                        )

                    if (testCoreShutdownUnconfirmed.get()) {
                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Previous test Core shutdown is unconfirmed; restart the test service before retrying",
                                slowThresholdKbps = slowThresholdKbps
                            )
                        )
                        return
                    }

                    if (!testRunning.compareAndSet(false, true)) {

                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Another test is running",
                                slowThresholdKbps = slowThresholdKbps
                            )
                        )

                        return
                    }

                    synchronized(testStateLock) {
                        testCancelled.set(false)
                        testFinishing.set(false)
                        activeTestType = "ACTIVE"
                    }

                    val worker = Thread {

                        val testId =
                            testIdCounter.getAndIncrement()

                        val rawOutcome = try {

                            Log.i(
                                TAG,
                                "ACTIVE_HEALTH[$testId] REQUEST_RECEIVED " +
                                    "threshold=$slowThresholdKbps"
                            )

                            if (coordinationConfigId.isBlank()) {
                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = "Missing Active config ID; cross-process traffic guard was not acquired",
                                    slowThresholdKbps = slowThresholdKbps
                                )
                            } else {
                                ConfigTrafficGate.withRoleAndConfigLocks(
                                    context = this@XrayTestService,
                                    configId = coordinationConfigId,
                                    owner = "FULL_ACTIVE_HEALTH",
                                    roleLockKey = ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
                                ) {
                                    testActiveHealth(
                                        testId = testId,
                                        slowThresholdKbps = slowThresholdKbps
                                    )
                                }
                            }

                        } catch (e: TestCancelledException) {

                            Log.w(
                                TAG,
                                "ACTIVE_HEALTH[$testId] CANCELLED"
                            )

                            createCancelledOutcome(slowThresholdKbps)

                        } catch (e: Exception) {

                            if (
                                testCancelled.get() ||
                                Thread.currentThread().isInterrupted
                            ) {

                                createCancelledOutcome(slowThresholdKbps)

                            } else {

                                Log.e(
                                    TAG,
                                    "ACTIVE_HEALTH[$testId] WORKER_EXCEPTION",
                                    e
                                )

                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = e.message
                                        ?: "Active health worker failed",
                                    slowThresholdKbps = slowThresholdKbps
                                )
                            }
                        }

                        val finalOutcome = finalizeTestOutcome(
                            outcome = rawOutcome,
                            slowThresholdKbps = slowThresholdKbps
                        )

                        Log.i(
                            TAG,
                            "ACTIVE_HEALTH[$testId] FINAL_RESULT=" +
                                finalOutcome.toJson()
                        )

                        releaseTestSlot(Thread.currentThread())

                        sendTestResult(replyTo, finalOutcome)
                    }

                    worker.name = "GoatVPN-ActiveHealth"

                    synchronized(testStateLock) {
                        activeWorker.set(worker)
                    }

                    worker.start()
                }

                MSG_TEST_ACTIVE_SPEED -> {

                    val replyTo = msg.replyTo
                    val coordinationConfigId = msg.data.getString(EXTRA_CONFIG_ID).orEmpty()

                    val slowThresholdKbps =
                        msg.data.getDouble(
                            EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                            DEFAULT_SLOW_THRESHOLD_KBPS
                        )

                    if (testCoreShutdownUnconfirmed.get()) {
                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Previous test Core shutdown is unconfirmed; restart the test service before retrying",
                                slowThresholdKbps = slowThresholdKbps
                            )
                        )
                        return
                    }

                    if (!testRunning.compareAndSet(false, true)) {

                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Another test is running",
                                slowThresholdKbps = slowThresholdKbps
                            )
                        )

                        return
                    }

                    synchronized(testStateLock) {
                        testCancelled.set(false)
                        testFinishing.set(false)
                        activeTestType = "ACTIVE_SPEED"
                    }

                    val worker = Thread {

                        val testId =
                            testIdCounter.getAndIncrement()

                        val rawOutcome = try {

                            Log.i(
                                TAG,
                                "ACTIVE_SPEED[$testId] REQUEST_RECEIVED " +
                                    "threshold=$slowThresholdKbps"
                            )

                            if (coordinationConfigId.isBlank()) {
                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = "Missing Active config ID; cross-process traffic guard was not acquired",
                                    slowThresholdKbps = slowThresholdKbps
                                )
                            } else {
                                ConfigTrafficGate.withRoleAndConfigLocks(
                                    context = this@XrayTestService,
                                    configId = coordinationConfigId,
                                    owner = "FULL_ACTIVE_SPEED",
                                    roleLockKey = ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
                                ) {
                                    testActiveSpeed(
                                        testId = testId,
                                        slowThresholdKbps = slowThresholdKbps
                                    )
                                }
                            }

                        } catch (e: TestCancelledException) {

                            Log.w(
                                TAG,
                                "ACTIVE_SPEED[$testId] CANCELLED"
                            )

                            createCancelledOutcome(slowThresholdKbps)

                        } catch (e: Exception) {

                            if (
                                testCancelled.get() ||
                                Thread.currentThread().isInterrupted
                            ) {

                                createCancelledOutcome(slowThresholdKbps)

                            } else {

                                Log.e(
                                    TAG,
                                    "ACTIVE_SPEED[$testId] WORKER_EXCEPTION",
                                    e
                                )

                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = e.message
                                        ?: "Active speed worker failed",
                                    directHealthy = false,
                                    slowThresholdKbps = slowThresholdKbps
                                )
                            }
                        }

                        val finalOutcome = finalizeTestOutcome(
                            outcome = rawOutcome,
                            slowThresholdKbps = slowThresholdKbps
                        )

                        Log.i(
                            TAG,
                            "ACTIVE_SPEED[$testId] FINAL_RESULT=" +
                                finalOutcome.toJson()
                        )

                        releaseTestSlot(Thread.currentThread())

                        sendTestResult(replyTo, finalOutcome)
                    }

                    worker.name = "GoatVPN-ActiveSpeed"

                    synchronized(testStateLock) {
                        activeWorker.set(worker)
                    }

                    worker.start()
                }

                // -------------------------------------------------
                // Independent IPv6 test request
                // -------------------------------------------------

                MSG_TEST_IPV6 -> {

                    val shareLink = msg.data.getString(EXTRA_CONFIG)
                    val replyTo = msg.replyTo

                    if (testCoreShutdownUnconfirmed.get()) {
                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Previous test Core shutdown is unconfirmed; restart the test service before retrying"
                            )
                        )
                        return
                    }

                    if (!testRunning.compareAndSet(false, true)) {

                        sendTestResult(
                            replyTo,
                            TestOutcome(
                                status = "INCONCLUSIVE",
                                reason = "Another test is running"
                            )
                        )

                        return
                    }

                    synchronized(testStateLock) {
                        testCancelled.set(false)
                        testFinishing.set(false)
                        activeTestType = "IPV6"
                    }

                    val worker = Thread {

                        val testId =
                            testIdCounter.getAndIncrement()

                        val rawOutcome = try {

                            if (shareLink.isNullOrBlank()) {

                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = "Config link is empty"
                                )

                            } else {

                                Log.i(
                                    TAG,
                                    "IPV6_TEST[$testId] REQUEST_RECEIVED"
                                )

                                testIpv6Support(
                                    shareLink = shareLink,
                                    testId = testId
                                )
                            }

                        } catch (e: TestCancelledException) {

                            Log.w(
                                TAG,
                                "IPV6_TEST[$testId] CANCELLED"
                            )

                            createCancelledOutcome(
                                IPV6_TEST_DEFAULT_THRESHOLD
                            )

                        } catch (e: Exception) {

                            if (
                                testCancelled.get() ||
                                Thread.currentThread().isInterrupted
                            ) {

                                createCancelledOutcome(
                                    IPV6_TEST_DEFAULT_THRESHOLD
                                )

                            } else {

                                Log.e(
                                    TAG,
                                    "IPV6_TEST[$testId] WORKER_EXCEPTION",
                                    e
                                )

                                TestOutcome(
                                    status = "INCONCLUSIVE",
                                    reason = e.message
                                        ?: "IPv6 test worker failed"
                                )
                            }
                        }

                        val finalOutcome = finalizeTestOutcome(
                            outcome = rawOutcome,
                            slowThresholdKbps = IPV6_TEST_DEFAULT_THRESHOLD
                        )

                        Log.i(
                            TAG,
                            "IPV6_TEST[$testId] FINAL_RESULT=" +
                                finalOutcome.toJson()
                        )

                        releaseTestSlot(Thread.currentThread())

                        sendTestResult(replyTo, finalOutcome)
                    }

                    worker.name = "GoatVPN-IPv6Test"

                    synchronized(testStateLock) {
                        activeWorker.set(worker)
                    }

                    worker.start()
                }

                else -> super.handleMessage(msg)
            }
        }
    }

    // ---------------------------------------------------------
    // Send test result
    // ---------------------------------------------------------

    private fun sendTestResult(
        replyTo: Messenger?,
        outcome: TestOutcome
    ) {

        val response = Message.obtain(null, MSG_TEST_RESULT)

        response.data = Bundle().apply {

            putBoolean(
                EXTRA_SUCCESS,
                outcome.status == "PASS" ||
                    outcome.status == "SUPPORTED"
            )

            putString(EXTRA_STATUS, outcome.status)
            putString(EXTRA_RESULT, outcome.toJson())

            putBoolean(
                EXTRA_CANCELLED,
                outcome.status == "CANCELLED"
            )

            if (
                outcome.status != "PASS" &&
                outcome.status != "SUPPORTED"
            ) {
                putString(
                    EXTRA_ERROR,
                    outcome.reason ?: outcome.status
                )
            }
        }

        DiagnosticLogger.record(
            category = "TEST", event = "XRAY_TEST_RESULT_DELIVERY",
            level = if (outcome.status == "FAIL") "ERROR" else if (outcome.status == "INCONCLUSIVE" || outcome.status == "CANCELLED") "WARN" else "INFO",
            module = "XrayTestService",
            fields = mapOf("status" to outcome.status, "cancelled" to (outcome.status == "CANCELLED"))
        )
        try {
            replyTo?.send(response)
        } catch (e: Exception) {
            Log.e(TAG, "Test result delivery failed", e)
            DiagnosticLogger.error(
                category = "TEST", event = "XRAY_TEST_RESULT_DELIVERY_FAILED",
                module = "XrayTestService", error = e,
                fields = mapOf("status" to outcome.status)
            )
        } finally {
            restartPoisonedProcessIfNeeded()
        }
    }

    /**
     * Never reuse a process after native Core shutdown became unconfirmed.
     * Queue the reply first, then terminate only the isolated test process.
     */
    private fun restartPoisonedProcessIfNeeded() {
        if (!testCoreShutdownUnconfirmed.get() ||
            !poisonedProcessRestartScheduled.compareAndSet(false, true)
        ) return

        Log.e(TAG, "POISONED_TEST_PROCESS_RESTART_SCHEDULED")
        Thread({
            try { Thread.sleep(300L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            android.os.Process.killProcess(android.os.Process.myPid())
        }, "GoatVPN-TestProcessRecovery").apply {
            isDaemon = true
            start()
        }
    }

    // ---------------------------------------------------------
    // Destroy
    // ---------------------------------------------------------

    private fun releaseBridgeLeaseIfSafe() {
        if (bridgeLeaseAcquired.compareAndSet(true, false)) {
            BridgeConnectionManager.release()
        }
    }

    override fun onDestroy() {

        synchronized(testStateLock) {
            testCancelled.set(true)
        }

        cancelActiveDownloadRpc("SERVICE_DESTROYED")
        activeDownloadConnection.getAndSet(null)?.disconnect()

        activeIpv6Socket.getAndSet(null)?.let {
            try {
                it.close()
            } catch (e: Exception) {
                Log.w(TAG, "IPv6 socket close during destroy failed", e)
            }
        }

        val workerToJoin = activeWorker.get()
        workerToJoin?.interrupt()

        // The process-scoped manager owns the binding, not this Service.
        // Keep its lease until the worker/Core has actually stopped.
        if (testCoreShutdownUnconfirmed.get()) {
            Log.e(TAG, "TEST_DESTROY_CORE_SHUTDOWN_UNCONFIRMED; bridgeLeaseRetained=true")
        } else if (workerToJoin == null || !workerToJoin.isAlive) {
            releaseBridgeLeaseIfSafe()
        } else {
            Thread({
                var interrupted = false
                while (workerToJoin.isAlive) {
                    try {
                        workerToJoin.join()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
                if (testCoreShutdownUnconfirmed.get()) {
                    Log.e(TAG, "TEST_DESTROY_CORE_SHUTDOWN_UNCONFIRMED; bridgeLeaseRetained=true")
                } else {
                    releaseBridgeLeaseIfSafe()
                }
                if (interrupted) Thread.currentThread().interrupt()
            }, "GoatVPN-TestDestroyCleanup").apply {
                isDaemon = true
                start()
            }
        }

        super.onDestroy()
    }
}
