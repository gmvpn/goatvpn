package com.goatvpn.app

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Log
import libXray.LibXray
import libXray.DialerController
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
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent periodic IPv4/IPv6 speed selector for the currently active config.
 * It never reads or writes config queues, never selects configs, and never
 * acquires TestCoordinator/ConfigTrafficGate locks.
 */
class IpFamilySelectorService : Service() {
    companion object {
        private const val TAG = "IpFamilySelector"
        const val MSG_SET_ACTIVE = 1
        const val MSG_CLEAR_ACTIVE = 2
        const val KEY_CONFIG_ID = "config_id"
        const val KEY_CONFIG = "config"
        const val KEY_GENERATION = "generation"

        private const val DOWNLOAD_BYTES = 16 * 1024
        private const val DOWNLOAD_URL = "https://speed.cloudflare.com/__down?bytes=" + DOWNLOAD_BYTES
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 5_000
        private const val SOCKS_READY_TIMEOUT_MS = 5_000L
        private const val FAMILY_GAP_MS = 5_000L
        private const val CYCLE_GAP_MS = 5_000L
    }

    private data class ActiveSession(
        val configId: String,
        val shareLink: String,
        val generation: Long
    )

    private data class SpeedResult(
        val family: String,
        val speedKbps: Double?,
        val bytes: Int,
        val elapsedMs: Long?,
        val status: String,
        val reason: String? = null
    )

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "GoatVPN-IpFamilySelector").apply { isDaemon = true }
    }
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    @Volatile private var currentTestStage: String = "IDLE"
    private val lock = Any()
    @Volatile private var activeSession: ActiveSession? = null
    @Volatile private var latestGeneration = Long.MIN_VALUE
    @Volatile private var coreRunning = false
    @Volatile private var socksPort: Int? = null
    @Volatile private var dnsConfigured = false
    @Volatile private var configuredDnsEndpoint: String? = null
    @Volatile private var libXrayInitialized = false
    @Volatile private var bridgeAcquired = false
    private var sessionFuture: Future<*>? = null
    private var consecutiveWinner: String? = null
    private var consecutiveWinnerCount = 0
    private var lastRequestedFamily: String? = null

    private val dialerController = object : DialerController {
        override fun protectFd(fd: Long): Boolean = BridgeConnectionManager.protect(fd)
    }

    private val messenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                MSG_SET_ACTIVE -> {
                    val id = message.data.getString(KEY_CONFIG_ID).orEmpty()
                    val link = message.data.getString(KEY_CONFIG).orEmpty()
                    val generation = message.data.getLong(KEY_GENERATION, Long.MIN_VALUE)
                    if (id.isNotBlank() && link.isNotBlank() && generation != Long.MIN_VALUE) {
                        acceptActive(ActiveSession(id, link, generation))
                    }
                    true
                }
                MSG_CLEAR_ACTIVE -> {
                    val generation = message.data.getLong(KEY_GENERATION, latestGeneration + 1L)
                    clearActive(generation)
                    true
                }
                else -> false
            }
        })
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        val acquired = BridgeConnectionManager.acquire(applicationContext)
        bridgeAcquired = acquired
        Log.i(TAG, "SELECTOR_SERVICE_CREATED pid=" + android.os.Process.myPid() +
            " bridgeAcquired=" + acquired + " probeBytes=" + DOWNLOAD_BYTES)
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SELECTOR_SERVICE_CREATED",
            module = TAG,
            fields = mapOf("pid" to android.os.Process.myPid(), "bridgeAcquired" to acquired)
        )
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun acceptActive(session: ActiveSession) {
        synchronized(lock) {
            if (session.generation < latestGeneration) return
            val old = activeSession
            if (old?.generation == session.generation && old.configId == session.configId) return

            latestGeneration = session.generation
            activeSession = session
            activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
            sessionFuture?.cancel(true)
            sessionFuture = worker.submit { runSession(session) }
        }
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SELECTOR_ACTIVE_UPDATED",
            module = TAG,
            fields = mapOf("configId" to session.configId, "generation" to session.generation)
        )
    }

    private fun clearActive(generation: Long) {
        synchronized(lock) {
            if (generation < latestGeneration) return
            latestGeneration = generation
            activeSession = null
            activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
            sessionFuture?.cancel(true)
            sessionFuture = worker.submit {
                stopCore()
                Log.i(TAG, "SELECTOR_PAUSED_NO_ACTIVE generation=" + generation)
            }
        }
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SELECTOR_PAUSED",
            module = TAG,
            fields = mapOf("generation" to generation, "reason" to "NO_ACTIVE")
        )
    }

    private fun isCurrent(session: ActiveSession): Boolean {
        return !Thread.currentThread().isInterrupted &&
            activeSession?.generation == session.generation &&
            activeSession?.configId == session.configId
    }

    private fun runSession(session: ActiveSession) {
        Log.i(TAG, "SELECTOR_SESSION_STARTED configId=" + session.configId +
            " generation=" + session.generation)
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SELECTOR_SESSION_STARTED",
            module = TAG,
            fields = mapOf("configId" to session.configId, "generation" to session.generation)
        )
        consecutiveWinner = null
        consecutiveWinnerCount = 0
        lastRequestedFamily = null
        try {
            while (isCurrent(session)) {
                val ipv4 = measureFamily(session, XrayIpFamilyPolicy.IPV4)
                if (!isCurrent(session)) break

                sleepGap(FAMILY_GAP_MS)
                if (!isCurrent(session)) break

                val ipv6 = measureFamily(session, XrayIpFamilyPolicy.IPV6)
                if (!isCurrent(session)) break

                val winner = chooseWinner(ipv4, ipv6)
                DiagnosticLogger.record(
                    category = "IP_FAMILY",
                    event = "IP_FAMILY_COMPARISON",
                    level = if (winner == null) "WARN" else "INFO",
                    module = TAG,
                    message = if (winner == null) "No valid family winner" else "Family advantage exceeded 10 percent",
                    fields = mapOf(
                        "configId" to session.configId,
                        "generation" to session.generation,
                        "ipv4Kbps" to ipv4.speedKbps,
                        "ipv4Status" to ipv4.status,
                        "ipv6Kbps" to ipv6.speedKbps,
                        "ipv6Status" to ipv6.status,
                        "winner" to winner,
                        "thresholdPercent" to 10
                    )
                )
                if (winner == null) {
                    consecutiveWinner = null
                    consecutiveWinnerCount = 0
                } else {
                    if (consecutiveWinner == winner) {
                        consecutiveWinnerCount++
                    } else {
                        consecutiveWinner = winner
                        consecutiveWinnerCount = 1
                    }
                    DiagnosticLogger.record(
                        category = "IP_FAMILY",
                        event = "IP_FAMILY_WINNER_CONFIRMATION",
                        module = TAG,
                        fields = mapOf(
                            "candidate" to winner,
                            "consecutiveComparisons" to consecutiveWinnerCount,
                            "requiredComparisons" to 2,
                            "lastRequestedFamily" to lastRequestedFamily
                        )
                    )
                    if (consecutiveWinnerCount >= 2 && lastRequestedFamily != winner) {
                        if (requestMainFamilySwitch(session, winner)) {
                            lastRequestedFamily = winner
                        }
                    }
                }
                sleepGap(CYCLE_GAP_MS)
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            Log.e(TAG, "SELECTOR_SESSION_FAILED configId=" + session.configId, error)
            DiagnosticLogger.error(
                category = "IP_FAMILY",
                event = "IP_FAMILY_SELECTOR_SESSION_FAILED",
                module = TAG,
                error = error,
                fields = mapOf("configId" to session.configId, "generation" to session.generation)
            )
        } finally {
            activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
            // Cancellation interrupts the worker; clear the flag while native
            // shutdown is verified so cleanup itself is not aborted.
            val interrupted = Thread.interrupted()
            stopCore()
            if (interrupted) Thread.currentThread().interrupt()
            Log.i(TAG, "SELECTOR_SESSION_FINISHED configId=" + session.configId +
                " current=" + isCurrent(session))
        }
    }

    private fun sleepGap(durationMs: Long) {
        Thread.sleep(durationMs)
    }

    private fun chooseWinner(ipv4: SpeedResult, ipv6: SpeedResult): String? {
        val v4 = ipv4.speedKbps
        val v6 = ipv6.speedKbps
        if (v4 != null && v6 != null) {
            return when {
                v4 > v6 * 1.10 -> XrayIpFamilyPolicy.IPV4
                v6 > v4 * 1.10 -> XrayIpFamilyPolicy.IPV6
                else -> null
            }
        }
        if (v4 != null && v6 == null) return XrayIpFamilyPolicy.IPV4
        if (v6 != null && v4 == null) return XrayIpFamilyPolicy.IPV6
        return null
    }

    private fun recordTestStage(
        session: ActiveSession,
        family: String,
        stage: String,
        extraFields: Map<String, Any?> = emptyMap()
    ) {
        currentTestStage = stage
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_TEST_STAGE",
            module = TAG,
            fields = mapOf(
                "family" to family,
                "configId" to session.configId,
                "generation" to session.generation,
                "stage" to stage
            ) + extraFields
        )
    }

    private fun measureFamily(session: ActiveSession, family: String): SpeedResult {
        val startedAt = SystemClock.elapsedRealtime()
        recordTestStage(session, family, "TEST_STARTED")
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_TEST_STARTED",
            module = TAG,
            fields = mapOf(
                "family" to family,
                "configId" to session.configId,
                "generation" to session.generation,
                "targetBytes" to DOWNLOAD_BYTES
            )
        )
        var result = if (!isCurrent(session)) {
            SpeedResult(family, null, 0, null, "CANCELLED", "Active changed before test")
        } else {
            try {
                startCore(session, family)
                if (!isCurrent(session)) {
                    SpeedResult(family, null, 0, null, "CANCELLED", "Active changed during Core startup")
                } else {
                    downloadThroughSocks(session, family)
                }
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                SpeedResult(family, null, 0, null, "CANCELLED", "Selector session interrupted")
            } catch (error: Exception) {
                val failedAtStage = currentTestStage
                Log.w(TAG, "FAMILY_TEST_FAILED family=" + family +
                    " configId=" + session.configId + " stage=" + failedAtStage +
                    " error=" + error.javaClass.simpleName, error)
                DiagnosticLogger.error(
                    category = "IP_FAMILY",
                    event = "IP_FAMILY_TEST_FAILED",
                    module = TAG,
                    error = error,
                    fields = mapOf(
                        "family" to family,
                        "configId" to session.configId,
                        "generation" to session.generation,
                        "stage" to failedAtStage,
                        "socksPort" to socksPort
                    )
                )
                SpeedResult(
                    family, null, 0, null, "FAIL",
                    error.javaClass.simpleName + ": " + error.message.orEmpty()
                )
            }
        }
        activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
        val measurementStage = currentTestStage
        recordTestStage(session, family, "CORE_STOPPING")
        val wasInterrupted = Thread.interrupted()
        val coreStopped = stopCore()
        recordTestStage(
            session,
            family,
            if (coreStopped) "SOCKS_LISTENER_CLOSED" else "CORE_STOP_UNCONFIRMED",
            mapOf("socksListenerClosed" to coreStopped)
        )
        if (wasInterrupted) Thread.currentThread().interrupt()
        val totalElapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_TEST_COMPLETED",
            level = if (result.status == "SUCCESS" && coreStopped) "INFO" else "WARN",
            module = TAG,
            message = result.reason.orEmpty(),
            fields = mapOf(
                "family" to family,
                "status" to result.status,
                "bytes" to result.bytes,
                "speedKbps" to result.speedKbps,
                "transferElapsedMs" to result.elapsedMs,
                "totalElapsedMs" to totalElapsedMs,
                "coreStopped" to coreStopped,
                "socksListenerClosed" to coreStopped,
                "measurementStage" to measurementStage,
                "finalStage" to currentTestStage,
                "reason" to result.reason
            )
        )
        if (!coreStopped && result.status == "SUCCESS") {
            result = result.copy(status = "FAIL", speedKbps = null, reason = "Selector Core shutdown unconfirmed")
        }
        currentTestStage = "IDLE"
        return result
    }

    private fun startCore(session: ActiveSession, family: String) {
        recordTestStage(session, family, "BRIDGE_INITIALIZATION")
        ensureBridgeReady()
        recordTestStage(session, family, "BRIDGE_READY")
        if (coreRunning && !stopCore()) {
            throw IllegalStateException("Previous selector Core shutdown is unconfirmed")
        }
        recordTestStage(session, family, "LIBXRAY_INITIALIZATION")
        ensureLibXrayInitialized()
        recordTestStage(session, family, "LIBXRAY_INITIALIZED")

        recordTestStage(session, family, "OUTBOUND_CONVERSION")
        val outbounds = XrayConfigConverter.convertShareLinksToOutbounds(
            links = session.shareLink,
            logTag = TAG
        )
        XrayIpFamilyPolicy.apply(outbounds, family)
        recordTestStage(session, family, "OUTBOUND_READY")

        recordTestStage(session, family, "SOCKS_PORT_ALLOCATION")
        val port = getFreePort()
        recordTestStage(session, family, "SOCKS_PORT_ALLOCATED", mapOf("socksPort" to port))
        val inbound = JSONObject()
            .put("tag", "ip-family-socks-in")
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

        val config = JSONObject()
            .put(
                "log",
                JSONObject()
                    .put("loglevel", "warning")
                    .put("error", File(filesDir, "xray-ip-selector-error.log").absolutePath)
            )
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", outbounds)

        // Record cleanup state before native invocation: runXray can partially start.
        coreRunning = true
        socksPort = port
        recordTestStage(session, family, "CORE_START_REQUESTED", mapOf("socksPort" to port))
        invokeLibXray("runXray", JSONObject().put("xrayJson", config.toString()))

        recordTestStage(session, family, "SOCKS_READY_WAIT", mapOf("socksPort" to port))
        val deadline = SystemClock.elapsedRealtime() + SOCKS_READY_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (isSocksListenerAlive(port)) {
                Log.d(TAG, "SELECTOR_CORE_READY family=" + family + " socksPort=" + port)
                recordTestStage(session, family, "SOCKS_READY", mapOf("socksPort" to port))
                return
            }
            Thread.sleep(100L)
        }
        throw IllegalStateException("Selector SOCKS listener did not become ready")
    }

    private fun downloadThroughSocks(session: ActiveSession, family: String): SpeedResult {
        val port = socksPort ?: throw IllegalStateException("Selector SOCKS port is missing")
        recordTestStage(session, family, "SOCKS_CONNECT_AND_HTTP_RESPONSE", mapOf("socksPort" to port))
        var connection: HttpURLConnection? = null
        try {
            val proxy = Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", port)
            )
            connection = URL(DOWNLOAD_URL).openConnection(proxy) as HttpURLConnection
            activeConnection.set(connection)
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "GoatVPN-IP-Family-Selector/1.0")
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Accept-Encoding", "identity")
            connection.setRequestProperty("Range", "bytes=0-" + (DOWNLOAD_BYTES - 1))

            val statusCode = connection.responseCode
            recordTestStage(
                session,
                family,
                "HTTP_HEADERS_RECEIVED",
                mapOf("httpStatus" to statusCode, "socksPort" to port)
            )
            if (statusCode !in 200..299) {
                throw IllegalStateException("Download HTTP " + statusCode)
            }

            recordTestStage(session, family, "HTTP_BODY_READ", mapOf("httpStatus" to statusCode))
            val input = connection.inputStream
            val first = input.read()
            if (first < 0) throw IllegalStateException("Download returned an empty body")

            // Measure body throughput after first byte; DNS, TCP and TLS setup are
            // reported implicitly as connection latency and do not skew transfer rate.
            val startedAt = SystemClock.elapsedRealtime()
            var total = 1
            val buffer = ByteArray(8192)
            while (total < DOWNLOAD_BYTES) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = input.read(buffer, 0, minOf(buffer.size, DOWNLOAD_BYTES - total))
                if (count < 0) break
                if (count > 0) total += count
            }
            val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
            if (total < DOWNLOAD_BYTES) {
                throw IllegalStateException("Short download: " + total + "/" + DOWNLOAD_BYTES)
            }

            val speed = total.toDouble() * 1000.0 / elapsedMs.toDouble() / 1024.0
            recordTestStage(
                session,
                family,
                "HTTP_BODY_COMPLETE",
                mapOf("bytes" to total, "elapsedMs" to elapsedMs, "speedKbps" to speed)
            )
            val result = SpeedResult(family, speed, total, elapsedMs, "SUCCESS")
            DiagnosticLogger.record(
                category = "IP_FAMILY",
                event = "IP_FAMILY_SPEED_RESULT",
                module = TAG,
                fields = mapOf(
                    "family" to family,
                    "speedKbps" to speed,
                    "bytes" to total,
                    "elapsedMs" to elapsedMs,
                    "status" to "SUCCESS"
                )
            )
            return result
        } finally {
            activeConnection.compareAndSet(connection, null)
            connection?.disconnect()
        }
    }

    private fun requestMainFamilySwitch(session: ActiveSession, family: String): Boolean {
        if (!isCurrent(session)) return false
        try {
            val request = Intent(applicationContext, GoatVpnService::class.java)
                .setAction(GoatVpnService.ACTION_SET_IP_FAMILY)
                .putExtra(GoatVpnService.EXTRA_IP_FAMILY, family)
                .putExtra(GoatVpnService.EXTRA_IP_CONFIG_ID, session.configId)
                .putExtra(GoatVpnService.EXTRA_IP_GENERATION, session.generation)
            startService(request)
            Log.i(TAG, "IP_FAMILY_SWITCH_REQUESTED family=" + family +
                " configId=" + session.configId + " generation=" + session.generation)
            DiagnosticLogger.record(
                category = "IP_FAMILY",
                event = "IP_FAMILY_SWITCH_REQUESTED",
                module = TAG,
                fields = mapOf(
                    "family" to family,
                    "configId" to session.configId,
                    "generation" to session.generation
                )
            )
            return true
        } catch (error: Exception) {
            Log.e(TAG, "IP_FAMILY_SWITCH_REQUEST_FAILED family=" + family, error)
            DiagnosticLogger.error(
                category = "IP_FAMILY",
                event = "IP_FAMILY_SWITCH_REQUEST_FAILED",
                module = TAG,
                error = error,
                fields = mapOf("family" to family, "configId" to session.configId)
            )
            return false
        }
    }

    private fun isSocksListenerAlive(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 750)
                socket.soTimeout = 750
                socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                socket.getOutputStream().flush()
                socket.getInputStream().read() == 0x05 &&
                    socket.getInputStream().read() == 0x00
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun stopCore(): Boolean {
        if (!coreRunning) return true
        val port = socksPort
        if (port == null) {
            Log.e(TAG, "SELECTOR_CORE_STOP_UNCONFIRMED reason=SOCKS_PORT_UNKNOWN")
            return false
        }
        return try {
            invokeLibXray("stopXray")
            val deadline = SystemClock.elapsedRealtime() + 3_000L
            while (SystemClock.elapsedRealtime() < deadline && isSocksListenerAlive(port)) {
                Thread.sleep(100L)
            }
            if (isSocksListenerAlive(port)) {
                Log.e(TAG, "SELECTOR_CORE_STOP_UNCONFIRMED socksPort=" + port)
                false
            } else {
                coreRunning = false
                socksPort = null
                true
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.e(TAG, "SELECTOR_CORE_STOP_INTERRUPTED; retainingRuntimeState=true")
            false
        } catch (error: Exception) {
            Log.e(TAG, "SELECTOR_CORE_STOP_FAILED; retainingRuntimeState=true", error)
            false
        }
    }

    private fun ensureLibXrayInitialized() {
        synchronized(this) {
            if (!libXrayInitialized) {
                LibXray.touch()
                LibXray.registerDialerController(dialerController)
                libXrayInitialized = true
            }
            ensureBridgeReady()

            // The selector runs in :xray_ip_selector and must configure its
            // own process-scoped resolver. Never install Android loopback DNS
            // (for example ::1) into libXray's raw UDP resolver.
            val selection = getDirectDnsSelection()
            val endpoint = selection.endpoint
            if (!dnsConfigured || configuredDnsEndpoint != endpoint) {
                if (dnsConfigured) {
                    LibXray.resetDNS()
                    dnsConfigured = false
                    configuredDnsEndpoint = null
                }
                LibXray.setDNS(dialerController, endpoint)
                configuredDnsEndpoint = endpoint
                dnsConfigured = true
                Log.i(TAG, "SELECTOR_DNS_CONFIGURED endpoint=" + endpoint +
                    " source=" + selection.source)
                DiagnosticLogger.record(
                    category = "IP_FAMILY",
                    event = "SELECTOR_DNS_CONFIGURED",
                    level = if (selection.source == "CLOUDFLARE_FALLBACK") "WARN" else "INFO",
                    module = TAG,
                    fields = mapOf(
                        "endpoint" to endpoint,
                        "source" to selection.source,
                        "rejectedServers" to selection.rejectedServers
                    )
                )
            }
        }
    }

    private fun ensureBridgeReady() {
        if (!bridgeAcquired) {
            bridgeAcquired = BridgeConnectionManager.acquire(applicationContext)
        }
        if (!bridgeAcquired || !BridgeConnectionManager.awaitReady()) {
            throw IllegalStateException("Socket-protection bridge is unavailable")
        }
    }

    private fun getDirectDnsSelection(): DirectDnsResolver.Selection {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val candidates = manager.allNetworks.mapNotNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                !capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) return@mapNotNull null
            val priority = when {
                capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> 0
                capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 2
            }
            network to priority
        }.sortedBy { it.second }

        val rejected = mutableListOf<String>()
        for ((network, _) in candidates) {
            val dnsServers = manager.getLinkProperties(network)?.dnsServers.orEmpty()
            val selection = DirectDnsResolver.select(dnsServers)
            if (selection != null) {
                val allRejected = rejected + selection.rejectedServers
                Log.i(TAG, "SELECTOR_DNS_CANDIDATE network=$network endpoint=" +
                    selection.endpoint + " source=" + selection.source)
                return selection.copy(rejectedServers = allRejected)
            }
            rejected += dnsServers.map { it.hostAddress ?: it.toString() }
        }

        // Do not fail the selector merely because Android supplied an unusable
        // local resolver. libXray's DialerController protects this direct DNS
        // socket so it can reach the physical network outside the VPN tunnel.
        Log.w(TAG, "SELECTOR_DNS_FALLBACK endpoint=" + DirectDnsResolver.FALLBACK_ENDPOINT +
            " rejected=" + rejected)
        return DirectDnsResolver.fallback(rejected)
    }

    private fun getFreePort(): Int {
        val response = invokeLibXray("getFreePorts", JSONObject().put("count", 1))
        val ports = response.optJSONObject("data")?.optJSONArray("ports")
            ?: throw IllegalStateException("No free port returned by libXray")
        if (ports.length() == 0) throw IllegalStateException("No free port available")
        return ports.getInt(0)
    }

    private fun invokeLibXray(method: String, payload: JSONObject = JSONObject()): JSONObject {
        val request = JSONObject()
            .put("apiVersion", 3)
            .put("method", method)
            .put("payload", payload)
        val response = JSONObject(LibXray.invoke(request.toString()))
        if (!response.optBoolean("success")) {
            throw IllegalStateException(response.optString("error", method + " failed"))
        }
        return response
    }

    override fun onDestroy() {
        activeSession = null
        activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
        sessionFuture?.cancel(true)
        worker.shutdownNow()
        Thread({
            var interrupted = false
            try {
                while (!worker.awaitTermination(1, TimeUnit.SECONDS)) {
                    // Wait until the serialized worker has left any native call.
                }
            } catch (_: InterruptedException) {
                interrupted = true
            }
            val stopped = stopCore()
            if (stopped && dnsConfigured) {
                runCatching { LibXray.resetDNS() }
                    .onFailure { Log.e(TAG, "SELECTOR_DNS_RESET_FAILED", it) }
                dnsConfigured = false
                configuredDnsEndpoint = null
            }
            if (stopped && bridgeAcquired) {
                BridgeConnectionManager.release()
                bridgeAcquired = false
            }
            if (interrupted) Thread.currentThread().interrupt()
        }, "GoatVPN-IpSelector-Cleanup").apply {
            isDaemon = true
            start()
        }
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SELECTOR_SERVICE_DESTROYED",
            module = TAG
        )
        super.onDestroy()
    }
}
