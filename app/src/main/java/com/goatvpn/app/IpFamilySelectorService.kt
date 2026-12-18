package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge
import com.goatvpn.app.engine.NativeXrayProtectCallback

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent periodic IPv4/IPv6 speed selector for the currently active config.
 * It never reads or writes config queues or selects configs. Its short RPC
 * measurement takes the shared Active-tunnel lock so it cannot overlap full tests.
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
        // Match the canonical libXray RPC speed-test engine's 8s
        // DNS/TCP/TLS/HTTP-header budget; retain its 5s body-transfer cap.
        private const val CONNECT_TIMEOUT_MS = 8_000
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
    private val activeDownloadOperationId = AtomicReference<String?>(null)
    @Volatile private var currentTestStage: String = "IDLE"
    private val lock = Any()
    @Volatile private var activeSession: ActiveSession? = null
    @Volatile private var latestGeneration = Long.MIN_VALUE
    @Volatile private var coreRunning = false
    @Volatile private var socksPort: Int? = null
    @Volatile private var dnsConfigured = false
    @Volatile private var configuredDnsEndpoint: String? = null
    @Volatile private var configuredDnsNetwork: android.net.Network? = null
    @Volatile private var selectedUnderlyingNetwork: android.net.Network? = null
    @Volatile private var libXrayInitialized = false
    @Volatile private var bridgeAcquired = false
    private var sessionFuture: Future<*>? = null
    @Volatile private var consecutiveWinner: String? = null
    @Volatile private var consecutiveWinnerCount = 0
    @Volatile private var lastRequestedFamily: String? = null
    @Volatile private var pendingSwitchFamily: String? = null
    @Volatile private var pendingSwitchConfigId: String? = null
    @Volatile private var pendingSwitchGeneration: Long = Long.MIN_VALUE
    @Volatile private var pendingSwitchAtMs: Long = 0L

    private val switchResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != GoatVpnService.ACTION_IP_FAMILY_SWITCH_RESULT) return
            val configId = intent.getStringExtra(GoatVpnService.EXTRA_IP_CONFIG_ID).orEmpty()
            val generation = intent.getLongExtra(GoatVpnService.EXTRA_IP_GENERATION, Long.MIN_VALUE)
            val family = intent.getStringExtra(GoatVpnService.EXTRA_IP_FAMILY).orEmpty()
            val success = intent.getBooleanExtra(GoatVpnService.EXTRA_IP_SWITCH_SUCCESS, false)
            val current = activeSession
            if (current?.configId != configId || current?.generation != generation ||
                pendingSwitchConfigId != configId || pendingSwitchGeneration != generation ||
                pendingSwitchFamily != family
            ) return

            pendingSwitchFamily = null
            pendingSwitchConfigId = null
            pendingSwitchGeneration = Long.MIN_VALUE
            pendingSwitchAtMs = 0L
            if (success) {
                lastRequestedFamily = family
            } else {
                lastRequestedFamily = null
                consecutiveWinner = null
                consecutiveWinnerCount = 0
            }
            DiagnosticLogger.record(
                category = "IP_FAMILY",
                event = if (success) "IP_FAMILY_SWITCH_ACK_SUCCESS" else "IP_FAMILY_SWITCH_ACK_FAILED",
                level = if (success) "INFO" else "WARN",
                module = TAG,
                fields = mapOf(
                    "configId" to configId,
                    "generation" to generation,
                    "family" to family,
                    "success" to success
                )
            )
        }
    }

    private val dialerController = object : NativeXrayProtectCallback {
        override fun protectFd(fd: Long): Boolean {
            val network = selectedUnderlyingNetwork
            if (network != null) {
                val descriptor = try {
                    // fromFd duplicates the descriptor; closing this wrapper
                    // never closes libXray's original socket.
                    ParcelFileDescriptor.fromFd(fd.toInt())
                } catch (error: Exception) {
                    DiagnosticLogger.error(
                        category = "IP_FAMILY",
                        event = "SELECTOR_SOCKET_DUPLICATE_FAILED",
                        module = TAG,
                        error = error,
                        fields = mapOf("network" to network.toString())
                    )
                    return false
                }
                try {
                    // Bind to the same physical network whose LinkProperties
                    // supplied the DNS endpoint, then exclude the VPN TUN.
                    network.bindSocket(descriptor.fileDescriptor)
                } catch (error: Exception) {
                    DiagnosticLogger.error(
                        category = "IP_FAMILY",
                        event = "SELECTOR_SOCKET_NETWORK_BIND_FAILED",
                        module = TAG,
                        error = error,
                        fields = mapOf("network" to network.toString())
                    )
                    return false
                } finally {
                    runCatching { descriptor.close() }
                }
            }
            return BridgeConnectionManager.protect(fd)
        }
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
        val resultFilter = IntentFilter(GoatVpnService.ACTION_IP_FAMILY_SWITCH_RESULT)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(switchResultReceiver, resultFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(switchResultReceiver, resultFilter)
        }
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
        cancelActiveDownloadRpc("ACTIVE_SESSION_CHANGED")
        synchronized(lock) {
            if (session.generation < latestGeneration) return
            val old = activeSession
            if (old?.generation == session.generation && old.configId == session.configId) return

            latestGeneration = session.generation
            activeSession = session
            pendingSwitchFamily = null
            pendingSwitchConfigId = null
            pendingSwitchGeneration = Long.MIN_VALUE
            pendingSwitchAtMs = 0L
            lastRequestedFamily = null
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
        cancelActiveDownloadRpc("ACTIVE_CLEARED")
        synchronized(lock) {
            if (generation < latestGeneration) return
            latestGeneration = generation
            activeSession = null
            pendingSwitchFamily = null
            pendingSwitchConfigId = null
            pendingSwitchGeneration = Long.MIN_VALUE
            pendingSwitchAtMs = 0L
            lastRequestedFamily = null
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
        // Without family forcing both measurements would use the same route,
        // and a noise "winner" would restart the Active Core for nothing.
        if (!XrayIpFamilyPolicy.FORCING_SUPPORTED) {
            DiagnosticLogger.record(
                category = "IP_FAMILY",
                event = "IP_FAMILY_SELECTOR_DISABLED",
                module = TAG,
                fields = mapOf("configId" to session.configId, "generation" to session.generation)
            )
            return
        }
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
                expirePendingSwitchIfNeeded(session)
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
                    if (consecutiveWinnerCount >= 2 &&
                        lastRequestedFamily != winner &&
                        pendingSwitchFamily == null
                    ) {
                        requestMainFamilySwitch(session, winner)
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
        // A family switch is a performance decision, not a failure fallback.
        // Require two complete, positive measurements from the same cycle.
        // A timeout, partial transfer, DNS error, skipped gate, or cancelled
        // sample is inconclusive and must never be interpreted as 0 KB/s.
        if (ipv4.status != "SUCCESS" || ipv6.status != "SUCCESS") return null

        val v4 = ipv4.speedKbps
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: return null
        val v6 = ipv6.speedKbps
            ?.takeIf { it.isFinite() && it > 0.0 }
            ?: return null

        return when {
            v4 > v6 * 1.10 -> XrayIpFamilyPolicy.IPV4
            v6 > v4 * 1.10 -> XrayIpFamilyPolicy.IPV6
            else -> null
        }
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
        return try {
            ConfigTrafficGate.withLock(
                context = applicationContext,
                configId = session.configId,
                owner = "IP_FAMILY_SELECTOR:$family",
                lockKey = ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
            ) {
                if (!isCurrent(session)) {
                    SpeedResult(family, null, 0, null, "CANCELLED",
                        "Active session changed while waiting for the tunnel traffic lock")
                } else {
                    DiagnosticLogger.record(
                        category = "IP_FAMILY",
                        event = "IP_FAMILY_TRAFFIC_GATE_ACQUIRED",
                        module = TAG,
                        fields = mapOf(
                            "configId" to session.configId,
                            "generation" to session.generation,
                            "family" to family,
                            "lockKey" to ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
                        )
                    )
                    measureFamilyWithRpcRetry(session, family)
                }
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        } catch (error: Exception) {
            DiagnosticLogger.error(
                category = "IP_FAMILY",
                event = "IP_FAMILY_TRAFFIC_GATE_FAILED",
                module = TAG,
                error = error,
                fields = mapOf(
                    "configId" to session.configId,
                    "generation" to session.generation,
                    "family" to family
                )
            )
            SpeedResult(family, null, 0, null, "FAIL",
                "Traffic gate failure: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        }
    }

    /**
     * A native RPC connection reset is transient in some Core lifecycle races.
     * Retry one time only after the previous selector Core has been confirmed
     * stopped; never start a second Core over an unconfirmed native instance.
     */
    private fun measureFamilyWithRpcRetry(
        session: ActiveSession,
        family: String
    ): SpeedResult {
        val first = measureFamilyUnlocked(session, family)
        val reason = first.reason?.lowercase().orEmpty()
        val retryableReset = first.status == "FAIL" &&
            (reason.contains("connection reset by peer") ||
                reason.contains("connection reset"))
        if (!retryableReset || !isCurrent(session) || coreRunning) return first

        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_RPC_RESET_RETRY",
            level = "WARN",
            module = TAG,
            message = first.reason.orEmpty(),
            fields = mapOf(
                "configId" to session.configId,
                "generation" to session.generation,
                "family" to family,
                "attempt" to 1,
                "maxAttempts" to 2,
                "previousCoreStopped" to true
            )
        )
        Thread.sleep(500L)
        if (!isCurrent(session)) {
            return first.copy(
                status = "CANCELLED",
                speedKbps = null,
                reason = "Active session changed before the bounded RPC-reset retry"
            )
        }

        val retry = measureFamilyUnlocked(session, family)
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_RPC_RESET_RETRY_RESULT",
            level = if (retry.status == "SUCCESS") "INFO" else "WARN",
            module = TAG,
            message = retry.reason.orEmpty(),
            fields = mapOf(
                "configId" to session.configId,
                "generation" to session.generation,
                "family" to family,
                "status" to retry.status,
                "speedKbps" to retry.speedKbps,
                "previousCoreStopped" to !coreRunning
            )
        )
        return retry
    }

    private fun measureFamilyUnlocked(session: ActiveSession, family: String): SpeedResult {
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

    private fun directDnsHost(endpoint: String): String {
        val value = endpoint.trim()
        if (value.startsWith("[")) {
            val close = value.indexOf(']')
            if (close > 1) return value.substring(1, close)
        }
        if (value.count { it == ':' } == 1 && value.substringAfterLast(':').toIntOrNull() != null) {
            return value.substringBeforeLast(':')
        }
        return value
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
        val network = selectedUnderlyingNetwork
            ?: throw IllegalStateException("No selected physical network for outbound DNS resolution")
        val familyResult = XrayIpFamilyPolicy.apply(outbounds, family, strict = false) { hostname, _ ->
            network.getAllByName(hostname).toList()
        }
        val selectorOutbounds = JSONArray(outbounds.toString())
        if ((0 until selectorOutbounds.length()).none {
                selectorOutbounds.optJSONObject(it)?.optString("tag") == "direct"
            }
        ) {
            selectorOutbounds.put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
        }
        recordTestStage(
            session, family, "OUTBOUND_READY",
            mapOf(
                "resolvedHostCount" to familyResult.resolvedHostCount,
                "selectedAddressCount" to familyResult.selectedAddressCount,
                "unresolvedHostCount" to familyResult.unresolvedHostCount,
                "resolvedHosts" to familyResult.dnsHosts.toString(),
                "network" to network.toString()
            )
        )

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

        val errorLogFile = File(filesDir, "xray-ip-selector-error.log")
        val accessLogFile = File(filesDir, "xray-ip-selector-access.log")
        // Keep Core logs scoped to this family run; the diagnostic exporter
        // must never attach a previous session's resolver errors to this one.
        runCatching {
            errorLogFile.writeText("")
            accessLogFile.writeText("")
        }.onFailure { error ->
            Log.w(TAG, "SELECTOR_CORE_LOG_RESET_FAILED", error)
        }

        val config = JSONObject()
            .put(
                "log",
                JSONObject()
                    .put("loglevel", "warning")
                    .put("error", errorLogFile.absolutePath)
                    .put("access", accessLogFile.absolutePath)
            )
            .put("inbounds", JSONArray().put(inbound))
            .put("outbounds", selectorOutbounds)
            .put(
                "dns",
                JSONObject()
                    .put("tag", XrayDnsPolicy.DEFAULT_DNS_TAG)
                    .put("hosts", familyResult.dnsHosts)
                    .put("servers", JSONArray().put(directDnsHost(configuredDnsEndpoint ?: DirectDnsResolver.FALLBACK_ENDPOINT)))
                    .put("queryStrategy", XrayIpFamilyPolicy.dnsQueryStrategy(family))
            )
            .put(
                "routing",
                JSONObject().put("rules", JSONArray().put(
                    JSONObject()
                        .put("type", "field")
                        .put("inboundTag", JSONArray().put(XrayDnsPolicy.DEFAULT_DNS_TAG))
                        .put("outboundTag", "direct")
                ))
            )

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
        val operationId = "selector-${session.generation}-${family.lowercase()}-${System.nanoTime()}"
        val proxyUrl = "socks5://127.0.0.1:$port"
        activeDownloadOperationId.set(operationId)
        recordTestStage(
            session,
            family,
            "LIBXRAY_RPC_DOWNLOAD_STARTED",
            mapOf("socksPort" to port, "engine" to "LIBXRAY_RPC", "targetBytes" to DOWNLOAD_BYTES)
        )
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "SPEEDTEST_ENGINE_SELECTED",
            module = TAG,
            fields = mapOf(
                "testType" to "IP_FAMILY",
                "family" to family,
                "engine" to "LIBXRAY_RPC",
                "proxy" to proxyUrl,
                "targetBytes" to DOWNLOAD_BYTES,
                "responseTimeoutMs" to CONNECT_TIMEOUT_MS,
                "transferTimeoutMs" to READ_TIMEOUT_MS,
                "operationId" to operationId
            )
        )
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val payload = JSONObject()
                .put("url", DOWNLOAD_URL)
                .put("proxy", proxyUrl)
                .put("maxBytes", DOWNLOAD_BYTES)
                .put("responseTimeoutMs", CONNECT_TIMEOUT_MS)
                .put("transferTimeoutMs", READ_TIMEOUT_MS)
                .put("operationId", operationId)
            val response = invokeLibXray("downloadTest", payload)
            val data = response.optJSONObject("data")
                ?: throw IllegalStateException("downloadTest returned no measurement data")
            val bytes = data.optLong("bytesRead", 0L).coerceAtLeast(0L)
            val elapsedMs = data.optLong("transferElapsedMs", 0L)
                .takeIf { it > 0L }
                ?: data.optLong("elapsedMs", 0L).coerceAtLeast(0L)
            val rawSpeed = if (data.has("speedKbps") && !data.isNull("speedKbps")) {
                data.optDouble("speedKbps", Double.NaN)
            } else {
                Double.NaN
            }
            val speed = rawSpeed.takeIf { it.isFinite() && it > 0.0 }
            val completed = data.optBoolean("completed", false)
            val httpStatus = data.optInt("httpStatus", 0)
            val reason = data.optString("error").takeIf { it.isNotBlank() }
            val result = if (data.optBoolean("success", false) && completed &&
                bytes == DOWNLOAD_BYTES.toLong() && speed != null
            ) {
                SpeedResult(family, speed, bytes.toInt(), elapsedMs, "SUCCESS")
            } else {
                SpeedResult(
                    family,
                    null,
                    bytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    elapsedMs,
                    "FAIL",
                    reason ?: "Incomplete libXray download: HTTP $httpStatus, $bytes/$DOWNLOAD_BYTES bytes"
                )
            }
            val totalElapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
            recordTestStage(
                session,
                family,
                if (result.status == "SUCCESS") "LIBXRAY_RPC_DOWNLOAD_COMPLETED" else "LIBXRAY_RPC_DOWNLOAD_FAILED",
                mapOf(
                    "engine" to "LIBXRAY_RPC",
                    "httpStatus" to httpStatus,
                    "bytes" to bytes,
                    "elapsedMs" to elapsedMs,
                    "totalElapsedMs" to totalElapsedMs,
                    "speedKbps" to speed,
                    "completed" to completed,
                    "timedOut" to data.optBoolean("timedOut", false),
                    "operationId" to operationId
                )
            )
            DiagnosticLogger.record(
                category = "IP_FAMILY",
                event = if (result.status == "SUCCESS") "IP_FAMILY_SPEED_RESULT" else "IP_FAMILY_RPC_DOWNLOAD_FAILED",
                level = if (result.status == "SUCCESS") "INFO" else "WARN",
                module = TAG,
                message = result.reason.orEmpty(),
                fields = mapOf(
                    "family" to family,
                    "engine" to "LIBXRAY_RPC",
                    "status" to result.status,
                    "httpStatus" to httpStatus,
                    "speedKbps" to result.speedKbps,
                    "bytes" to result.bytes,
                    "targetBytes" to DOWNLOAD_BYTES,
                    "transferElapsedMs" to elapsedMs,
                    "totalElapsedMs" to totalElapsedMs,
                    "completed" to completed,
                    "timedOut" to data.optBoolean("timedOut", false),
                    "operationId" to operationId
                )
            )
            return result
        } catch (error: Exception) {
            if (Thread.currentThread().isInterrupted || !isCurrent(session)) {
                throw InterruptedException("IP family RPC download cancelled")
            }
            Log.w(TAG, "LIBXRAY_RPC_DOWNLOAD_FAILED family=$family operationId=$operationId", error)
            DiagnosticLogger.error(
                category = "IP_FAMILY",
                event = "IP_FAMILY_RPC_DOWNLOAD_EXCEPTION",
                module = TAG,
                error = error,
                fields = mapOf(
                    "family" to family,
                    "engine" to "LIBXRAY_RPC",
                    "operationId" to operationId,
                    "socksPort" to port
                )
            )
            return SpeedResult(
                family, null, 0,
                (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L),
                "FAIL",
                error.javaClass.simpleName + ": " + error.message.orEmpty()
            )
        } finally {
            activeDownloadOperationId.compareAndSet(operationId, null)
        }
    }

    private fun cancelActiveDownloadRpc(reason: String) {
        val operationId = activeDownloadOperationId.get() ?: return
        if (!libXrayInitialized) return
        try {
            val response = invokeLibXray(
                "cancelDownloadTest",
                JSONObject().put("operationId", operationId)
            )
            val cancelled = response.optJSONObject("data")
                ?.optBoolean("cancelled", false) == true
            DiagnosticLogger.record(
                category = "IP_FAMILY",
                event = "IP_FAMILY_RPC_DOWNLOAD_CANCEL_REQUESTED",
                level = if (cancelled) "INFO" else "WARN",
                module = TAG,
                fields = mapOf(
                    "operationId" to operationId,
                    "reason" to reason,
                    "cancelled" to cancelled
                )
            )
        } catch (error: Exception) {
            DiagnosticLogger.error(
                category = "IP_FAMILY",
                event = "IP_FAMILY_RPC_DOWNLOAD_CANCEL_FAILED",
                module = TAG,
                error = error,
                fields = mapOf("operationId" to operationId, "reason" to reason)
            )
        }
    }

    private fun expirePendingSwitchIfNeeded(session: ActiveSession) {
        val pending = pendingSwitchFamily ?: return
        if (pendingSwitchConfigId != session.configId ||
            pendingSwitchGeneration != session.generation
        ) {
            pendingSwitchFamily = null
            pendingSwitchConfigId = null
            pendingSwitchGeneration = Long.MIN_VALUE
            pendingSwitchAtMs = 0L
            return
        }
        if (SystemClock.elapsedRealtime() - pendingSwitchAtMs < 15_000L) return

        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SWITCH_ACK_TIMEOUT",
            level = "WARN",
            module = TAG,
            fields = mapOf(
                "configId" to session.configId,
                "generation" to session.generation,
                "family" to pending
            )
        )
        pendingSwitchFamily = null
        pendingSwitchConfigId = null
        pendingSwitchGeneration = Long.MIN_VALUE
        pendingSwitchAtMs = 0L
        lastRequestedFamily = null
        consecutiveWinner = null
        consecutiveWinnerCount = 0
    }

    private fun requestMainFamilySwitch(session: ActiveSession, family: String): Boolean {
        if (!isCurrent(session) || pendingSwitchFamily != null) return false
        pendingSwitchFamily = family
        pendingSwitchConfigId = session.configId
        pendingSwitchGeneration = session.generation
        pendingSwitchAtMs = SystemClock.elapsedRealtime()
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
            pendingSwitchFamily = null
            pendingSwitchConfigId = null
            pendingSwitchGeneration = Long.MIN_VALUE
            pendingSwitchAtMs = 0L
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
                NativeXrayBridge.registerProtectCallback(dialerController)
                libXrayInitialized = true
            }
            ensureBridgeReady()

            // The selector runs in :xray_ip_selector and must configure its
            // own process-scoped resolver. Never install Android loopback DNS
            // (for example ::1) into libXray's raw UDP resolver.
            val selection = getDirectDnsSelection()
            val endpoint = selection.endpoint
            val network = selectedUnderlyingNetwork
            if (!dnsConfigured ||
                configuredDnsEndpoint != endpoint ||
                configuredDnsNetwork != network
            ) {
                if (dnsConfigured) {
                    NativeXrayBridge.resetDns()
                    dnsConfigured = false
                    configuredDnsEndpoint = null
                }
                NativeXrayBridge.setDns(endpoint)
                configuredDnsEndpoint = endpoint
                configuredDnsNetwork = network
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
                        "network" to network?.toString(),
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
            val linkProperties = manager.getLinkProperties(network)
            val hasDefaultRoute = linkProperties?.routes?.any { it.isDefaultRoute } == true
            val transportPriority = when {
                capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> 0
                capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 2
            }
            Triple(network, hasDefaultRoute, transportPriority)
        }.sortedWith(
            compareByDescending<Triple<android.net.Network, Boolean, Int>> { it.second }
                .thenBy { it.third }
        )

        val rejected = mutableListOf<String>()
        for ((network, hasDefaultRoute, transportPriority) in candidates) {
            val dnsServers = manager.getLinkProperties(network)?.dnsServers.orEmpty()
            val selection = DirectDnsResolver.select(dnsServers)
            if (selection != null) {
                val allRejected = rejected + selection.rejectedServers
                selectedUnderlyingNetwork = network
                Log.i(TAG, "SELECTOR_DNS_CANDIDATE network=$network defaultRoute=$hasDefaultRoute " +
                    "transportPriority=$transportPriority endpoint=" +
                    selection.endpoint + " source=" + selection.source)
                DiagnosticLogger.record(
                    category = "IP_FAMILY",
                    event = "SELECTOR_DNS_NETWORK_SELECTED",
                    module = TAG,
                    fields = mapOf(
                        "network" to network.toString(),
                        "defaultRoute" to hasDefaultRoute,
                        "transportPriority" to transportPriority,
                        "endpoint" to selection.endpoint,
                        "source" to selection.source
                    )
                )
                return selection.copy(rejectedServers = allRejected)
            }
            rejected += dnsServers.map { it.hostAddress ?: it.toString() }
        }

        // Do not fail the selector merely because Android supplied an unusable
        // local resolver. libXray's DialerController protects this direct DNS
        // socket so it can reach the physical network outside the VPN tunnel.
        selectedUnderlyingNetwork = null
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
        val response = JSONObject(NativeXrayBridge.invokeNative(request.toString()))
        if (!response.optBoolean("success")) {
            throw IllegalStateException(response.optString("error", method + " failed"))
        }
        return response
    }

    override fun onDestroy() {
        cancelActiveDownloadRpc("SERVICE_DESTROYED")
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
                runCatching { NativeXrayBridge.resetDns() }
                    .onFailure { Log.e(TAG, "SELECTOR_DNS_RESET_FAILED", it) }
                dnsConfigured = false
                configuredDnsEndpoint = null
                configuredDnsNetwork = null
            }
            if (stopped) selectedUnderlyingNetwork = null
            if (stopped && bridgeAcquired) {
                BridgeConnectionManager.release()
                bridgeAcquired = false
            }
            if (interrupted) Thread.currentThread().interrupt()
        }, "GoatVPN-IpSelector-Cleanup").apply {
            isDaemon = true
            start()
        }
        runCatching { unregisterReceiver(switchResultReceiver) }
        DiagnosticLogger.record(
            category = "IP_FAMILY",
            event = "IP_FAMILY_SELECTOR_SERVICE_DESTROYED",
            module = TAG
        )
        super.onDestroy()
    }
}
