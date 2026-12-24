package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.app.ActivityManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.goatvpn.app.engine.ISingBoxVpnHost
import com.goatvpn.app.engine.SingBoxTestEngineClient
import com.gmvpn.engine.SingBoxDnsNormalizer
import com.gmvpn.engine.SingBoxSubscriptionAdapter
import com.gmvpn.engine.NativeOutboundRoutingPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger

/**
 * First production test path for sing-box-native share links.
 *
 * The Go runtime is isolated in :singbox_test. Measurements are made by the
 * app process through its test-only loopback SOCKS inbound. A failed proxy
 * transfer is INCONCLUSIVE (not FAIL) because this runner does not yet have
 * the independent direct-cellular control used by XrayTestService.
 */
internal class SingBoxAutomatedTestRunner(context: Context) {
    companion object {
        private const val TAG = "GoatVPN-SingBoxAutoTest"
        private const val HEALTH_URL = "https://www.gstatic.com/generate_204"
        private const val DOWNLOAD_PRIMARY = "https://speed.cloudflare.com/__down?bytes=524288"
        private const val DOWNLOAD_SECONDARY = "https://cachefly.cachefly.net/1mb.test"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 12_000
        private const val MAX_BYTES = 512L * 1024L
        private val PROCESS_POISONED = java.util.concurrent.atomic.AtomicBoolean(false)
        private val NETWORK_ROTATION = AtomicInteger(0)
    }

    private val app = context.applicationContext
    private val engine = SingBoxTestEngineClient(app)
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    private val engineStopLock = Any()
    @Volatile private var engineStopConfirmed = false
    @Volatile private var activeWorker: Thread? = null
    @Volatile private var cancelled = false
    private val cancellationReason = AtomicReference<String?>(null)
    @Volatile private var selectedTestNetwork: Network? = null
    @Volatile private var activeRunId: String? = null

    private fun stopEngineSafely(): Boolean = synchronized(engineStopLock) {
        if (engineStopConfirmed) return@synchronized true
        val stopped = runCatching { engine.stop() }.getOrDefault(false)
        if (stopped) engineStopConfirmed = true
        stopped
    }

    fun cancel(reason: String = "CANCELLED_BY_CALLER") {
        cancellationReason.compareAndSet(null, reason)
        cancelled = true
        activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
        activeWorker?.interrupt()
        // Native shutdown belongs exclusively to runWithConfig.finally.
        // Calling stop from a second thread while the worker is unwinding can
        // race libbox's active callbacks and make shutdown unverifiable.
        DiagnosticLogger.record(
            category = "ENGINE", event = "SINGBOX_AUTO_TEST_CANCEL_REQUESTED",
            level = "WARN", module = "SingBoxAutomatedTestRunner",
            fields = mapOf("workerPresent" to (activeWorker != null),
                "shutdownOwner" to "WORKER_FINALLY")
        )
    }

    private data class Measurement(
        val ok: Boolean,
        val bytes: Long,
        val speedKbps: Double?,
        val ttfbMs: Long?,
        val reason: String?
    )

    fun run(
        shareLink: String,
        thresholdKbps: Double,
        timeoutMs: Long = 120_000L,
        ipFamily: String = "AUTO"
    ): XrayTestResult {
        require(shareLink.isNotBlank()) { "empty sing-box share link" }
        require(ipFamily.uppercase() in setOf("AUTO", "IPV4", "IPV6")) { "invalid sing-box test IP family: $ipFamily" }
        // Use the exact production subscription adapter before adding test-only
        // SOCKS/DNS/network policy. This prevents a single-link test from taking
        // a shortcut through ShareLinkParser/Renderer while VPN startup uses
        // SingBoxSubscriptionAdapter (selector, endpoint and tag assembly).
        val productionProfile = SingBoxSubscriptionAdapter.parse(shareLink)
            ?: throw IllegalArgumentException(
                "Sing-box production subscription adapter rejected the share link"
            )
        return runNativeConfig(
            configJson = productionProfile,
            thresholdKbps = thresholdKbps,
            timeoutMs = timeoutMs,
            ipFamily = ipFamily
        )
    }

    fun runNativeConfig(
        configJson: String,
        thresholdKbps: Double,
        timeoutMs: Long = 120_000L,
        ipFamily: String = "IPV4"
    ): XrayTestResult {
        require(configJson.isNotBlank()) { "empty sing-box native config" }
        require(ipFamily.uppercase() in setOf("AUTO", "IPV4", "IPV6")) { "invalid sing-box test IP family: $ipFamily" }
        // Match Hiddify's core policy: test proxy/bootstrap resolution on both
        // families, preferring IPv4. Application DNS remains separately governed
        // by the app's IPv6 mode.
        val effectiveIpFamily = ipFamily.uppercase()
        DiagnosticLogger.record("ENGINE", "SINGBOX_TEST_IP_FAMILY_SELECTED", module = "SingBoxAutomatedTestRunner",
            fields = mapOf("requestedIpFamily" to effectiveIpFamily, "effectiveIpFamily" to effectiveIpFamily))
        return runWithConfig(thresholdKbps, timeoutMs, effectiveIpFamily) { port, network ->
            val root = JSONObject(configJson)
            val inbounds = org.json.JSONArray().put(
                JSONObject()
                    .put("type", "socks")
                    .put("tag", "gm-test-socks")
                    .put("listen", "127.0.0.1")
                    .put("listen_port", port)
            )
            root.put("inbounds", inbounds)
            val route = root.optJSONObject("route") ?: JSONObject().also { root.put("route", it) }
            val outbounds = root.optJSONArray("outbounds") ?: JSONArray()
            val outboundTags = mutableSetOf<String>()
            for (index in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(index)
                    ?: throw IllegalArgumentException("Invalid sing-box outbound at index $index")
                require(outbound.optString("type").isNotBlank()) {
                    "Sing-box outbound has no type at index $index"
                }
                if (outbound.optString("tag").isBlank()) outbound.put("tag", "gm-test-outbound-$index")
                val tag = outbound.optString("tag")
                require(outboundTags.add(tag)) { "Duplicate sing-box outbound tag: $tag" }
            }
            val endpointArray = root.optJSONArray("endpoints") ?: JSONArray()
            val endpointTags = mutableSetOf<String>()
            for (index in 0 until endpointArray.length()) {
                val endpoint = endpointArray.optJSONObject(index)
                    ?: throw IllegalArgumentException("Invalid sing-box endpoint at index $index")
                require(endpoint.optString("type").isNotBlank()) {
                    "Sing-box endpoint has no type at index $index"
                }
                val tag = endpoint.optString("tag").ifBlank { "gm-test-endpoint-$index" }
                endpoint.put("tag", tag)
                require(tag !in outboundTags) { "Endpoint tag collides with outbound tag: $tag" }
                require(endpointTags.add(tag)) { "Duplicate sing-box endpoint tag: $tag" }
            }
            NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds, endpointTags)
            var selectedTag = runCatching {
                NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTags)
            }.getOrNull()
            if (selectedTag == null && endpointTags.isNotEmpty()) {
                val hasDirect = (0 until outbounds.length()).any {
                    outbounds.optJSONObject(it)?.optString("type")?.equals("direct", true) == true
                }
                if (!hasDirect) {
                    var directTag = "gm-test-direct"
                    var directSuffix = 2
                    while (directTag in outboundTags || directTag in endpointTags) {
                        directTag = "gm-test-direct-$directSuffix"
                        directSuffix++
                    }
                    outbounds.put(JSONObject().put("type", "direct").put("tag", directTag))
                    outboundTags.add(directTag)
                }
                var selectorTag = "gm-test-endpoint-selector"
                var suffix = 2
                while ((0 until outbounds.length()).any {
                        outbounds.optJSONObject(it)?.optString("tag") == selectorTag
                    }
                ) {
                    selectorTag = "gm-test-endpoint-selector-$suffix"
                    suffix++
                }
                outbounds.put(JSONObject()
                    .put("type", "selector")
                    .put("tag", selectorTag)
                    .put("outbounds", JSONArray().also { tags -> endpointTags.forEach { tags.put(it) } })
                    .put("default", endpointTags.first()))
                NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds, endpointTags)
                selectedTag = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTags)
            }
            if (selectedTag.isNullOrBlank()) {
                throw IllegalArgumentException("sing-box config has no selectable proxy outbound or endpoint")
            }
            root.put("outbounds", outbounds)
            val currentFinal = route.optString("final")
            val currentFinalExists = (0 until outbounds.length()).any {
                outbounds.optJSONObject(it)?.optString("tag") == currentFinal
            }
            val effectiveSelectedTag = if (currentFinalExists &&
                NativeOutboundRoutingPolicy.isSingBoxProxyTag(outbounds, currentFinal, endpointTags)
            ) currentFinal else selectedTag

            // The app's VpnService TUN is active while this isolated test
            // process runs. Sing-box must ask the platform to protect every
            // outbound socket; otherwise proxy traffic can loop into the
            // app's own TUN and fail with SOCKS "general failure"/timeouts.
            // The test runtime has no TUN of its own, so the callback delegates
            // protection to GoatVpnService in the VPN-owning process.
            route.put("final", effectiveSelectedTag)
            route.put("auto_detect_interface", true)
            // A config's user routing rules can send the test URL to direct or
            // block. A node health test must measure the selected proxy itself.
            route.put("rules", JSONArray())

            // Apply the same 1.14.x DNS migration used by the production
            // runtime. The previous test-only HTTPS patch missed UDP/TLS/QUIC,
            // DHCP/FakeIP/RCode, object-form resolvers, and DoH query strings.
            val dnsServerCount = root.optJSONObject("dns")?.optJSONArray("servers")?.length() ?: 0
            val bootstrapDnsEndpoint = selectBootstrapDnsEndpoint(network)
            SingBoxDnsNormalizer.normalize(
                root,
                remoteDnsDetour = effectiveSelectedTag,
                addRemoteDnsWhenMissing = dnsServerCount == 0,
                bootstrapDnsEndpoint = bootstrapDnsEndpoint,
                ipFamily = effectiveIpFamily,
                ensureDnsHijack = false
            )
            Log.i(
                TAG,
                "SINGBOX_TEST_ROUTE final=$effectiveSelectedTag autoDetectInterface=true rules=cleared " +
                    "dnsServersBefore=$dnsServerCount bootstrap=${bootstrapDnsEndpoint ?: "local-fallback"}"
            )
            val dns = root.optJSONObject("dns")
            val dnsServers = dns?.optJSONArray("servers") ?: JSONArray()
            val outboundSummary = (0 until outbounds.length()).mapNotNull { index ->
                outbounds.optJSONObject(index)?.let { outbound ->
                    mapOf(
                        "tag" to outbound.optString("tag"),
                        "type" to outbound.optString("type"),
                        "server" to outbound.optString("server").takeIf(String::isNotBlank),
                        "serverPort" to outbound.opt("server_port"),
                        "members" to outbound.optJSONArray("outbounds")?.let { members ->
                            (0 until members.length()).map { members.optString(it) }
                        },
                        "defaultMember" to outbound.optString("default").takeIf(String::isNotBlank),
                        "url" to outbound.optString("url").takeIf(String::isNotBlank),
                        "detour" to outbound.optString("detour").takeIf(String::isNotBlank),
                        "domainResolver" to outbound.opt("domain_resolver")?.let { resolver ->
                            when (resolver) {
                                is JSONObject -> resolver.optString("server")
                                is String -> resolver
                                else -> null
                            }
                        }
                    )
                }
            }
            val dnsSummary = (0 until dnsServers.length()).mapNotNull { index ->
                dnsServers.optJSONObject(index)?.let { server ->
                    mapOf(
                        "tag" to server.optString("tag"),
                        "type" to server.optString("type"),
                        "server" to server.optString("server").takeIf(String::isNotBlank),
                        "serverPort" to server.opt("server_port"),
                        "detour" to server.optString("detour").takeIf(String::isNotBlank),
                        "domainResolver" to server.opt("domain_resolver")?.let { resolver ->
                            when (resolver) {
                                is JSONObject -> resolver.optString("server")
                                is String -> resolver
                                else -> null
                            }
                        }
                    )
                }
            }
            recordPinnedProxyHosts(root, effectiveSelectedTag, effectiveIpFamily, network)
            DiagnosticLogger.record(
                "NETWORK", "SINGBOX_TEST_NETWORK_POLICY", module = "SingBoxAutomatedTestRunner",
                fields = mapOf(
                    "selectedOutbound" to effectiveSelectedTag,
                    "autoDetectInterface" to true,
                    "rulesCleared" to true,
                    "bootstrapDnsEndpoint" to bootstrapDnsEndpoint,
                    "dnsServers" to dnsSummary,
                    "outbounds" to outboundSummary
                )
            )
            root.toString()
        }
    }

    private fun runWithConfig(
        thresholdKbps: Double,
        timeoutMs: Long,
        ipFamily: String,
        configFactory: (Int, Network) -> String
    ): XrayTestResult {
        var port = -1
        var started = false
        val began = System.nanoTime()
        activeRunId = java.util.UUID.randomUUID().toString()
        activeWorker = Thread.currentThread()
        DiagnosticLogger.record(category = "ENGINE", event = "SINGBOX_TEST_RUN_STARTED",
            module = "SingBoxAutomatedTestRunner",
            fields = mapOf("runId" to activeRunId, "alreadyCancelled" to cancelled))
        try {
            if (PROCESS_POISONED.get()) {
                val recovered = engine.recoverAfterUnconfirmedStop()
                if (!recovered) {
                    throw IllegalStateException(
                        "previous sing-box test shutdown remains unconfirmed; isolated runtime is still active or its state is unknown"
                    )
                }
                PROCESS_POISONED.set(false)
                DiagnosticLogger.record(
                    category = "ENGINE", event = "SINGBOX_TEST_PROCESS_POISON_CLEARED",
                    module = "SingBoxAutomatedTestRunner",
                    fields = mapOf("recoveryEvidence" to "BINDER_DEAD_OR_RUNTIME_STOPPED")
                )
            }
            require(thresholdKbps.isFinite() && thresholdKbps >= 0.0) { "invalid speed threshold" }
            val memory = memoryAdmissionSnapshot()
            DiagnosticLogger.record("ENGINE", "SINGBOX_TEST_MEMORY_ADMISSION",
                level = if (memory["admitted"] == true) "INFO" else "WARN",
                module = "SingBoxAutomatedTestRunner", fields = memory + mapOf(
                    "thresholdKbps" to thresholdKbps, "minimumPolicyKbps" to TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS))
            if (memory["admitted"] == false) {
                return inconclusive("device is under memory pressure; sing-box test deferred to avoid native runtime instability")
            }
            ensureNotInterrupted()
            val directNetwork = selectDirectNetwork()
                ?: return inconclusive("direct physical network control is unavailable; cannot attribute sing-box failure")
            selectedTestNetwork = directNetwork
            DiagnosticLogger.record(
                "NETWORK", "SINGBOX_TEST_PHYSICAL_NETWORK_BOUND_FOR_RUN",
                module = "SingBoxAutomatedTestRunner",
                fields = mapOf("network" to networkSnapshot(directNetwork))
            )
            val portSocket = ServerSocket(0)
            port = try { portSocket.localPort } finally { portSocket.close() }
            val config = configFactory(port, directNetwork)
            ensureNotInterrupted()
            DiagnosticLogger.record("ENGINE", "SINGBOX_AUTO_TEST_START_BEGIN", module = "SingBoxAutomatedTestRunner",
                fields = mapOf("socksPort" to port, "thresholdKbps" to thresholdKbps, "timeoutMs" to timeoutMs,
                    "ipFamily" to ipFamily.uppercase(), "configBytes" to config.toByteArray(Charsets.UTF_8).size))
            val startAt = SystemClock.elapsedRealtime()
            val version = synchronized(engineStopLock) {
                ensureNotInterrupted()
                engineStopConfirmed = false
                engine.start(config, hostBinder())
            }
            started = true
            DiagnosticLogger.record("ENGINE", "SINGBOX_AUTO_TEST_START_SUCCEEDED", module = "SingBoxAutomatedTestRunner",
                fields = mapOf("version" to version, "socksPort" to port,
                    "elapsedMs" to (SystemClock.elapsedRealtime() - startAt)))
            Log.i(TAG, "SINGBOX_AUTO_TEST_STARTED engine=sing-box version=$version socksPort=$port")

            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
            var ready = false
            while (System.nanoTime() < deadline) {
                ensureNotInterrupted()
                if (isSocksReady(port)) {
                    ready = true
                    break
                }
                Thread.sleep(100L)
            }
            if (!ready) return inconclusive("sing-box SOCKS inbound did not become ready within timeout")

            val directHealth = request(
                HEALTH_URL, Proxy.NO_PROXY, 8L * 1024L, deadline,
                expect204 = true, network = directNetwork
            )
            DiagnosticLogger.record("NETWORK", "SINGBOX_AUTO_TEST_DIRECT_HEALTH_RESULT",
                level = if (directHealth.ok) "INFO" else "WARN", module = "SingBoxAutomatedTestRunner",
                fields = mapOf("ok" to directHealth.ok, "ttfbMs" to directHealth.ttfbMs,
                    "reason" to directHealth.reason, "directNetwork" to networkSnapshot(directNetwork)))
            if (!directHealth.ok) {
                DiagnosticLogger.record("NETWORK", "SINGBOX_DIRECT_BASELINE_UNAVAILABLE",
                    level = "WARN", module = "SingBoxAutomatedTestRunner",
                    fields = mapOf("stage" to "HEALTH", "reason" to directHealth.reason,
                        "network" to networkSnapshot(directNetwork)))
                return inconclusive("direct health control failed: ${directHealth.reason}; proxy result cannot be attributed")
            }

            // Independent physical throughput control (same 128 KiB class as Xray).
            val directDownload = request(
                DOWNLOAD_PRIMARY, Proxy.NO_PROXY, 128L * 1024L, deadline,
                network = directNetwork
            )
            val directSpeedKbps = directDownload.speedKbps
            DiagnosticLogger.record("NETWORK", "SINGBOX_AUTO_TEST_DIRECT_THROUGHPUT_RESULT",
                level = if (directDownload.ok && directSpeedKbps != null) "INFO" else "WARN",
                module = "SingBoxAutomatedTestRunner",
                fields = mapOf("ok" to directDownload.ok, "bytes" to directDownload.bytes,
                    "speedKbps" to directSpeedKbps, "ttfbMs" to directDownload.ttfbMs,
                    "reason" to directDownload.reason, "network" to networkSnapshot(directNetwork)))
            if (directSpeedKbps == null || !directSpeedKbps.isFinite() || directSpeedKbps <= 0.0) {
                return inconclusive("direct throughput baseline unavailable: ${directDownload.reason ?: "no bytes received"}")
            }

            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))
            val health = request(HEALTH_URL, proxy, 8L * 1024L, deadline, expect204 = true)
            DiagnosticLogger.record("NETWORK", "SINGBOX_AUTO_TEST_PROXY_HEALTH_RESULT",
                level = if (health.ok) "INFO" else "WARN", module = "SingBoxAutomatedTestRunner",
                fields = mapOf("ok" to health.ok, "ttfbMs" to health.ttfbMs, "reason" to health.reason,
                    "proxyType" to "LOOPBACK_SOCKS", "socksPort" to port))
            if (!health.ok) {
                return XrayTestResult(
                    status = "FAIL",
                    directHealthy = true,
                    directSpeedKbps = directSpeedKbps,
                    directTtfbMs = directHealth.ttfbMs,
                    pingMs = health.ttfbMs,
                    reason = "engine=sing-box; directHealth=PASS; proxiedHealth=FAIL; ${health.reason}",
                    engine = "sing-box"
                )
            }

            val primary = request(DOWNLOAD_PRIMARY, proxy, MAX_BYTES, deadline)
            val secondary = if (System.nanoTime() < deadline) {
                request(DOWNLOAD_SECONDARY, proxy, MAX_BYTES, deadline)
            } else null
            DiagnosticLogger.record("NETWORK", "SINGBOX_AUTO_TEST_DOWNLOAD_RESULTS", module = "SingBoxAutomatedTestRunner",
                fields = mapOf(
                    "primaryOk" to primary.ok, "primaryBytes" to primary.bytes,
                    "primarySpeedKbps" to primary.speedKbps, "primaryTtfbMs" to primary.ttfbMs,
                    "primaryReason" to primary.reason,
                    "secondaryAttempted" to (secondary != null), "secondaryOk" to secondary?.ok,
                    "secondaryBytes" to secondary?.bytes, "secondarySpeedKbps" to secondary?.speedKbps,
                    "secondaryTtfbMs" to secondary?.ttfbMs, "secondaryReason" to secondary?.reason,
                    "directNetwork" to networkSnapshot(directNetwork)))
            val measurements = listOfNotNull(primary, secondary)
                .filter { it.bytes > 0L && it.speedKbps != null }
            val bestMeasured = measurements.maxByOrNull { it.speedKbps ?: 0.0 }
            // A fast partial response must not override a slower complete
            // download. Prefer a completed target whenever one exists.
            val selected = measurements.filter { it.ok }
                .maxByOrNull { it.speedKbps ?: 0.0 }
                ?: bestMeasured
            if (selected == null) {
                return XrayTestResult(
                    status = "FAIL",
                    directHealthy = true,
                    directSpeedKbps = directSpeedKbps,
                    directTtfbMs = directHealth.ttfbMs,
                    pingMs = health.ttfbMs,
                    target1SpeedKbps = primary.speedKbps,
                    target2SpeedKbps = secondary?.speedKbps,
                    proxyBytesRead = primary.bytes + (secondary?.bytes ?: 0L),
                    reason = "engine=sing-box; directHealth=PASS; both proxied download targets failed; " +
                        "Cloudflare=${primary.bytes}B (${primary.reason}), " +
                        "CacheFly=${secondary?.bytes ?: 0L}B (${secondary?.reason ?: "not attempted"})",
                    engine = "sing-box"
                )
            }
            val speed = selected.speedKbps ?: return inconclusive("sing-box produced no valid throughput measurement")
            val complete = selected.ok
            val status = when {
                !complete -> "FAIL"
                speed < thresholdKbps -> "SLOW"
                else -> "PASS"
            }
            return XrayTestResult(
                status = status,
                pingMs = health.ttfbMs,
                directHealthy = true,
                directSpeedKbps = directSpeedKbps,
                directTtfbMs = directHealth.ttfbMs,
                downloadSpeedKbps = speed,
                target1SpeedKbps = primary.speedKbps,
                target2SpeedKbps = secondary?.speedKbps,
                successfulDownloadTarget = if (selected.ok) {
                    if (selected === primary) "CLOUDFLARE" else "CACHEFLY"
                } else null,
                bestMeasuredTarget = if (bestMeasured === primary) "CLOUDFLARE" else "CACHEFLY",
                proxyBytesRead = primary.bytes + (secondary?.bytes ?: 0L),
                slowThresholdKbps = thresholdKbps,
                target1TtfbMs = primary.ttfbMs,
                target2TtfbMs = secondary?.ttfbMs,
                reason = "engine=sing-box version=$version; directHealth=PASS; proxiedHealth=PASS; " +
                    "selectedComplete=$complete; bestTarget=${if (selected === primary) "Cloudflare" else "CacheFly"}; " +
                    "elapsedMs=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)}",
                engine = "sing-box"
            )
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return XrayTestResult(status = "CANCELLED",
                reason = cancellationReason.get() ?: "sing-box test interrupted", engine = "sing-box")
        } catch (error: Exception) {
            DiagnosticLogger.error("ENGINE", "SINGBOX_AUTO_TEST_EXCEPTION", "SingBoxAutomatedTestRunner", error,
                mapOf("started" to started, "socksPort" to port, "engineStopConfirmed" to engineStopConfirmed,
                    "ipFamily" to ipFamily.uppercase(), "failurePropagatedToEngineClassifier" to true))
            Log.e(TAG, "SINGBOX_AUTO_TEST_ERROR", error)
            // Preserve the original failure so XrayTestClient can distinguish
            // structural incompatibility from network errors and timeouts.
            throw error
        } finally {
            activeWorker = null
            selectedTestNetwork = null
            DiagnosticLogger.record(category = "ENGINE", event = "SINGBOX_TEST_RUN_FINISHED",
                level = if (cancelled) "WARN" else "INFO", module = "SingBoxAutomatedTestRunner",
                fields = mapOf("runId" to activeRunId, "cancelled" to cancelled,
                    "cancelReason" to cancellationReason.get(), "engineStarted" to started))
            activeRunId = null
            activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
            if (started) {
                val stopped = stopEngineSafely()
                Log.i(TAG, "SINGBOX_AUTO_TEST_STOP_CONFIRMED=$stopped")
                if (!stopped) {
                    PROCESS_POISONED.set(true)
                    Log.e(TAG, "SINGBOX_AUTO_TEST_CORE_POISONED stopUnconfirmed=true; blocking further tests")
                    throw IllegalStateException("sing-box native shutdown could not be confirmed; test process poisoned")
                } else {
                    engine.shutdown()
                }
            } else {
                val stopped = stopEngineSafely()
                if (!stopped) {
                    PROCESS_POISONED.set(true)
                    Log.e(TAG, "SINGBOX_AUTO_TEST_CORE_POISONED stopUnconfirmed=true; blocking further tests")
                    throw IllegalStateException("sing-box native shutdown could not be confirmed; test process poisoned")
                }
                engine.shutdown()
            }
            activeWorker = null
        }
    }

    private fun request(
        target: String, proxy: Proxy, maxBytes: Long, deadlineNs: Long,
        expect204: Boolean = false, network: Network? = null
    ): Measurement {
        ensureNotInterrupted()
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
        if (remainingMs <= 0L) return Measurement(false, 0, null, null, "overall timeout")
        var connection: HttpURLConnection? = null
        var total = 0L
        var ttfb: Long? = null
        var transferStartedNs = 0L
        val startedNs = System.nanoTime()
        var stage = "OPEN_CONNECTION"
        var responseCode: Int? = null
        fun trace(phase: String, error: Throwable? = null) {
            DiagnosticLogger.record(category = "NETWORK", event = "SINGBOX_TEST_TRANSPORT_PHASE",
                level = if (error == null) "INFO" else "WARN", module = "SingBoxAutomatedTestRunner",
                message = error?.message.orEmpty(), fields = mapOf(
                    "runId" to activeRunId, "phase" to phase, "stage" to stage,
                    "targetHost" to runCatching { URL(target).host }.getOrNull(),
                    "targetPort" to runCatching { URL(target).port.takeIf { it > 0 } ?: 443 }.getOrNull(),
                    "route" to if (proxy == Proxy.NO_PROXY) "DIRECT_PHYSICAL_NETWORK" else "LOOPBACK_SOCKS_PROXY",
                    "proxyAddress" to if (proxy == Proxy.NO_PROXY) null else "127.0.0.1",
                    "networkHandle" to network?.networkHandle,
                    "elapsedMs" to TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs),
                    "responseCode" to responseCode, "bytesRead" to total, "ttfbMs" to ttfb,
                    "exceptionClass" to error?.javaClass?.name))
        }
        return try {
            connection = (if (network != null) network.openConnection(URL(target))
                else URL(target).openConnection(proxy)) as HttpURLConnection
            activeConnection.set(connection)
            connection.connectTimeout = minOf(CONNECT_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(1)
            connection.readTimeout = minOf(READ_TIMEOUT_MS.toLong(), remainingMs).toInt().coerceAtLeast(1)
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "GoatVPN-SingBox-Test/1.0")
            stage = "SOCKS_DNS_TCP_TLS_AND_HTTP_HEADERS"
            trace("REQUEST_CONNECT_BEGIN")
            val code = connection.responseCode
            responseCode = code
            ttfb = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            transferStartedNs = System.nanoTime()
            stage = "HTTP_RESPONSE_HEADERS_RECEIVED"
            trace("RESPONSE_HEADERS_RECEIVED")
            if (expect204) {
                val measurement = if (code == 204) Measurement(true, 0, null, ttfb, null)
                    else Measurement(false, 0, null, ttfb, "HTTP $code")
                trace(if (measurement.ok) "HEALTH_CHECK_SUCCEEDED" else "HEALTH_CHECK_HTTP_FAILED")
                return measurement
            }
            if (code !in 200..299) {
                trace("HTTP_STATUS_REJECTED")
                return Measurement(false, 0, null, ttfb, "HTTP $code")
            }
            stage = "BODY_FIRST_BYTE"
            val buffer = ByteArray(16 * 1024)
            var firstByteRecorded = false
            connection.inputStream.use { input ->
                while (total < maxBytes) {
                    ensureNotInterrupted()
                    if (System.nanoTime() >= deadlineNs) break
                    val read = input.read(buffer, 0, minOf(buffer.size.toLong(), maxBytes - total).toInt())
                    if (read < 0) break
                    if (read > 0) {
                        total += read
                        if (!firstByteRecorded) { firstByteRecorded = true; stage = "BODY_TRANSFER"; trace("FIRST_BODY_BYTE") }
                    }
                }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - transferStartedNs).coerceAtLeast(1L)
            val speed = if (total > 0) total.toDouble() / 1024.0 / (elapsedMs / 1000.0) else null
            val complete = total >= maxBytes
            stage = if (complete) "BODY_TRANSFER_COMPLETE" else "BODY_TRANSFER_INCOMPLETE"
            trace(if (complete) "TRANSFER_COMPLETE" else "TRANSFER_INCOMPLETE")
            Measurement(complete, total, speed, ttfb, if (complete) null else "partial transfer")
        } catch (interrupted: InterruptedException) {
            trace("REQUEST_CANCELLED", interrupted)
            throw interrupted
        } catch (error: Throwable) {
            if (cancelled || Thread.currentThread().isInterrupted) {
                val interrupted = InterruptedException(cancellationReason.get() ?: "sing-box request interrupted")
                trace("REQUEST_CANCELLED", interrupted)
                throw interrupted
            }
            trace("REQUEST_FAILED", error)
            val elapsedMs = if (transferStartedNs > 0L) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - transferStartedNs).coerceAtLeast(1L) else 0L
            val speed = if (total > 0L && elapsedMs > 0L) total.toDouble() / 1024.0 / (elapsedMs / 1000.0) else null
            Measurement(false, total, speed, ttfb, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
        } finally {
            if (connection != null) { activeConnection.compareAndSet(connection, null); runCatching { connection.disconnect() } }
        }
    }

    private fun recordPinnedProxyHosts(
        root: JSONObject,
        selectedTag: String,
        ipFamily: String,
        network: Network
    ) {
        val pinResult = SingBoxDnsNormalizer.pinProxyHostnames(
            config = root,
            selectedTag = selectedTag,
            ipFamily = ipFamily
        ) { hostname, _ ->
            network.getAllByName(hostname).toList()
        }
        val hosts = root.optJSONObject("dns")?.optJSONObject("hosts") ?: JSONObject()
        val pinned = JSONObject()
        for (host in hosts.keys()) {
            val value = hosts.opt(host)
            pinned.put(host, value)
        }
        DiagnosticLogger.record(
            "NETWORK", "SINGBOX_TEST_PROXY_HOSTS_PINNED",
            module = "SingBoxAutomatedTestRunner",
            fields = mapOf(
                "selectedOutbound" to selectedTag,
                "networkHandle" to network.networkHandle,
                "resolvedHostCount" to pinResult.resolvedHostCount,
                "pinnedAddressCount" to pinResult.pinnedAddressCount,
                "pinnedHosts" to pinned
            )
        )
    }

    private fun selectBootstrapDnsEndpoint(network: Network): String? = runCatching {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val linkProperties = connectivity.getLinkProperties(network) ?: return@runCatching null
        DirectDnsResolver.select(linkProperties.dnsServers)?.endpoint
    }.getOrNull()

    private fun memoryAdmissionSnapshot(): Map<String, Any?> = runCatching {
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val minimumAvailableBytes = 96L * 1024L * 1024L
        mapOf(
            "admitted" to (!info.lowMemory && info.availMem >= minimumAvailableBytes),
            "systemLowMemory" to info.lowMemory,
            "availableMemoryMb" to (info.availMem / (1024L * 1024L)),
            "thresholdMemoryMb" to (info.threshold / (1024L * 1024L)),
            "minimumAvailableMemoryMb" to 96,
            "runtimeHeapUsedMb" to ((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024L * 1024L)),
            "runtimeHeapMaxMb" to (Runtime.getRuntime().maxMemory() / (1024L * 1024L))
        )
    }.getOrElse { error ->
        mapOf("admitted" to true, "snapshotAvailable" to false,
            "snapshotError" to error.javaClass.simpleName)
    }

    private fun networkSnapshot(network: Network): Map<String, Any?> {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = connectivity.getNetworkCapabilities(network)
        val link = connectivity.getLinkProperties(network)
        val transports = mutableListOf<String>()
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) transports += "CELLULAR"
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) transports += "WIFI"
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) transports += "ETHERNET"
        return mapOf("networkHandle" to network.networkHandle, "networkSpecifier" to caps?.networkSpecifier?.toString(), "transports" to transports,
            "internet" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true),
            "validated" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true),
            "notVpn" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true),
            "notMetered" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true),
            "downstreamKbps" to caps?.linkDownstreamBandwidthKbps,
            "upstreamKbps" to caps?.linkUpstreamBandwidthKbps,
            "interfaceName" to link?.interfaceName,
            "dnsServers" to link?.dnsServers?.mapNotNull { it.hostAddress },
            "routeCount" to link?.routes?.size,
            "linkAddressCount" to link?.linkAddresses?.size)
    }

    private fun selectDirectNetwork(): Network? = runCatching {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val allNetworks = connectivity.allNetworks.toList()
        val candidates = allNetworks.mapNotNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return@mapNotNull null
            val priority = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 0
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
                else -> 2
            }
            network to priority
        }
        DiagnosticLogger.record("NETWORK", "SINGBOX_TEST_PHYSICAL_NETWORK_CANDIDATES",
            module = "SingBoxAutomatedTestRunner",
            fields = mapOf(
                "availableNetworkCount" to allNetworks.size,
                "eligibleDirectNetworkCount" to candidates.size,
                "activeNetwork" to connectivity.activeNetwork?.let(::networkSnapshot),
                "candidates" to candidates.map { networkSnapshot(it.first) }
            ))
        // Rotate across every currently eligible physical Network instead
        // of permanently pinning all tests to the first cellular path. This
        // covers both SIM-backed Network objects when Android exposes them,
        // and Wi-Fi whenever it is concurrently available.
        val ordered = candidates.sortedBy { it.second }
        val selectedIndex = if (ordered.isEmpty()) -1
            else Math.floorMod(NETWORK_ROTATION.getAndIncrement(), ordered.size)
        val selected = ordered.getOrNull(selectedIndex)?.first
        DiagnosticLogger.record("NETWORK", "SINGBOX_AUTO_TEST_DIRECT_NETWORK_SELECTED",
            level = if (selected != null) "INFO" else "WARN", module = "SingBoxAutomatedTestRunner",
            fields = mapOf("selected" to (selected != null),
                "selectionPolicy" to "ROUND_ROBIN_PHYSICAL_NETWORKS_CELLULAR_WIFI_ETHERNET",
                "selectedCandidateIndex" to selectedIndex,
                "candidateNetworkHandles" to ordered.map { it.first.networkHandle },
                "network" to selected?.let(::networkSnapshot),
                "availableNetworkCount" to allNetworks.size))
        selected
    }.getOrNull()

    private fun isSocksReady(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 250) }
    }.isSuccess

    private fun ensureNotInterrupted() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException("sing-box test interrupted")
    }

    private fun inconclusive(reason: String) = XrayTestResult(
        status = "INCONCLUSIVE",
        reason = "engine=sing-box; $reason",
        engine = "sing-box"
    )

    private fun hostBinder(): ISingBoxVpnHost = object : ISingBoxVpnHost.Stub() {
        override fun duplicateTunFd(): ParcelFileDescriptor {
            throw UnsupportedOperationException("sing-box test runtime must not request a TUN")
        }
        override fun protectSocket(socket: ParcelFileDescriptor): Boolean {
            val startedAt = SystemClock.elapsedRealtime()
            return try {
                val result = GoatVpnService.protectSocket(socket.fd)
                val network = selectedTestNetwork
                    ?: throw IllegalStateException("physical network was not selected before sing-box startup")
                if (result) {
                    network.bindSocket(socket.fileDescriptor)
                }
                DiagnosticLogger.record("NETWORK", "SINGBOX_TEST_SOCKET_BIND_NETWORK_RESULT",
                    level = if (result) "INFO" else "ERROR", module = "SingBoxAutomatedTestRunner",
                    fields = mapOf(
                        "bound" to result,
                        "networkHandle" to network.networkHandle,
                        "interfaceName" to (app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                            .getLinkProperties(network)?.interfaceName
                    ))
                DiagnosticLogger.record("NETWORK", "SINGBOX_TEST_SOCKET_PROTECT_RESULT",
                    level = if (result) "INFO" else "ERROR", module = "SingBoxAutomatedTestRunner",
                    fields = mapOf("protected" to result, "fdAvailable" to true,
                        "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
                result
            } catch (error: Throwable) {
                DiagnosticLogger.error("NETWORK", "SINGBOX_TEST_SOCKET_PROTECT_FAILED", "SingBoxAutomatedTestRunner", error,
                    mapOf("fdAvailable" to true, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
                throw error
            } finally {
                runCatching { socket.close() }
            }
        }
        override fun recordEngineLog(level: String, message: String) {
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "SINGBOX_TEST_NATIVE_LOG",
                level = level,
                module = "SingBoxAutomatedTestRunner",
                message = message.take(2000)
            )
        }
    }
}
