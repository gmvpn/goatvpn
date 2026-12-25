package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge
import com.goatvpn.app.engine.NativeXrayProtectCallback
import com.goatvpn.app.engine.ISingBoxVpnHost
import com.goatvpn.app.engine.SingBoxEngineClient
import com.goatvpn.app.engine.hiddify.GoatHiddifyPlatformInterface
import com.goatvpn.app.engine.hiddify.GoatHiddifyEngineSession
import com.goatvpn.app.engine.hiddify.GoatHiddifyTrafficMonitor
import com.gmvpn.engine.EngineRoutePlanner
import com.gmvpn.engine.NativeOutboundRoutingPolicy
import com.gmvpn.engine.ShareLinkParser
import com.gmvpn.engine.SingBoxRenderer
import com.gmvpn.engine.SingBoxDnsNormalizer
import com.gmvpn.engine.PhysicalDnsResolver
import com.gmvpn.engine.SubscriptionTextNormalizer
import com.gmvpn.engine.ClashYamlParser
import com.gmvpn.engine.WireGuardConfigParser
import com.gmvpn.engine.ExtendedSingBoxUriParser
import com.gmvpn.engine.ExtendedXrayUriParser
import com.gmvpn.engine.SingBoxSubscriptionAdapter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.goatvpn.app.data.ConfigDao
import com.goatvpn.app.data.ConfigEntity
import com.goatvpn.app.data.ConfigRepository
import com.goatvpn.app.data.DatabaseProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

class GoatVpnService : VpnService() {
    private enum class CoreEngine { XRAY, SING_BOX }

    @Volatile
    private var activeEngine: CoreEngine = CoreEngine.XRAY

    private data class PhysicalIpFamilyCapability(
        val ipv4Reachable: Boolean,
        val ipv6Reachable: Boolean
    ) {
        val preferredFamily: String
            get() = XrayIpFamilyPolicy.preferredFamily(ipv4Reachable, ipv6Reachable)
    }

    private val physicalIpFamilyCapabilityCache =
        ConcurrentHashMap<Long, Pair<Long, PhysicalIpFamilyCapability>>()

    companion object {
        const val MAIN_CORE_LOG_NAME = "xray-main-error.log"
        const val MAIN_CORE_ACCESS_LOG_NAME = "xray-main-access.log"

        const val CHANNEL_ID = "goatvpn_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_VPN_STATUS = "com.goatvpn.app.VPN_STATUS"
        const val EXTRA_STATUS = "status"
        const val ACTION_STOP_VPN = "com.goatvpn.app.ACTION_STOP_VPN"

        const val STATUS_STARTING = "STARTING"
        const val STATUS_CORE_RUNNING = "CORE_RUNNING"
        const val STATUS_STOPPING = "STOPPING"
        const val STATUS_STOP_FAILED = "STOP_FAILED"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_DISCONNECTED = "DISCONNECTED"

        const val ACTION_VPN_STATS = "com.goatvpn.app.VPN_STATS"
        const val EXTRA_DOWNLOAD_SPEED = "download_speed"
        const val EXTRA_UPLOAD_SPEED = "upload_speed"
        const val EXTRA_TOTAL_USAGE = "total_usage"
        const val EXTRA_DURATION = "duration"


        @Volatile
        private var currentStatus: String = STATUS_DISCONNECTED

        fun getCurrentStatus(): String = currentStatus

        /*
         * DNS endpoint used by the Android TUN configuration.
         *
         * LibXray.SetDNS requires an IP endpoint containing a port.
         * This resolver is used by Go/Xray itself and its DNS socket
         * is protected from the VPN tunnel.
         */
        private const val XRAY_DNS_ENDPOINT = "1.1.1.1:53"

        @Volatile
        private var activeInstance: GoatVpnService? = null

        fun isVpnServiceActive(): Boolean = activeInstance != null

        fun protectSocket(fd: Int): Boolean {
            val instance = activeInstance

            Log.d(
                "GoatVPN",
                "PROTECT_CHECK activeInstance=${instance != null}, fd=$fd"
            )

            // When no VPN service owns a TUN, sockets already use the
            // normal Android network and do not need VpnService.protect().
            val result = if (instance == null) true else instance.protect(fd)

            Log.d(
                "GoatVPN",
                "PROTECT_CHECK_RESULT=$result"
            )

            return result
        }
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var connectionStarted = false

    private val physicalNetworkLock = Any()
    @Volatile private var preferredPhysicalNetwork: Network? = null
    @Volatile private var hiddifyPlatformInterface: GoatHiddifyPlatformInterface? = null
    @Volatile private var hiddifyEngineSession: GoatHiddifyEngineSession? = null
    @Volatile private var hiddifyCoreStoppedByCallback: Boolean = false
    @Volatile private var physicalNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var physicalNetworkThread: HandlerThread? = null
    private var physicalNetworkHandler: Handler? = null

    // sing-box runs in :singbox_engine; this host binder keeps all VpnService
    // operations in the process that owns the Android VPN session.
    private val singBoxHost = object : ISingBoxVpnHost.Stub() {
        override fun duplicateTunFd(): ParcelFileDescriptor {
            val fd = tunInterface?.fd
                ?: throw IllegalStateException("GoatVpnService TUN is not established")
            return try {
                val duplicate = ParcelFileDescriptor.fromFd(fd)
                DiagnosticLogger.record("NETWORK", "SINGBOX_HOST_TUN_FD_DUPLICATED", module = "GoatVpnService",
                    fields = mapOf("fdAvailable" to duplicate.fileDescriptor.valid(),
                        "sourceFd" to fd, "duplicateFd" to duplicate.fd,
                        "tunEstablished" to true, "hostPid" to android.os.Process.myPid(),
                        "callerPid" to android.os.Binder.getCallingPid(),
                        "ownership" to "CALLER_RECEIVES_DUPLICATE_AND_MUST_DETACH_OR_CLOSE"))
                duplicate
            } catch (error: Throwable) {
                DiagnosticLogger.error("NETWORK", "SINGBOX_HOST_TUN_FD_DUPLICATION_FAILED", "GoatVpnService", error,
                    mapOf("tunEstablished" to (tunInterface != null), "callerPid" to android.os.Binder.getCallingPid()))
                throw error
            }
        }

        override fun protectSocket(socket: ParcelFileDescriptor): Boolean {
            val startedAt = SystemClock.elapsedRealtime()
            return try {
                val result = protect(socket.fd)
                DiagnosticLogger.record("NETWORK", "SINGBOX_HOST_SOCKET_PROTECT_RESULT",
                    level = if (result) "INFO" else "ERROR", module = "GoatVpnService",
                    fields = mapOf("protected" to result, "fdAvailable" to true,
                        "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                        "callerPid" to android.os.Binder.getCallingPid()))
                result
            } catch (error: Throwable) {
                DiagnosticLogger.error("NETWORK", "SINGBOX_HOST_SOCKET_PROTECT_FAILED", "GoatVpnService", error,
                    mapOf("fdAvailable" to true, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                        "callerPid" to android.os.Binder.getCallingPid()))
                throw error
            } finally {
                runCatching { socket.close() }
            }
        }

        override fun recordEngineLog(level: String, message: String) {
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "SINGBOX_NATIVE_LOG",
                level = level,
                module = "SingBoxRuntimeService",
                message = message.take(2500)
            )
        }
    }

    private val singBoxEngineClient by lazy {
        SingBoxEngineClient(applicationContext)
    }

    private fun startSingBoxCore(configJson: String): String {
        val startedAt = SystemClock.elapsedRealtime()
        DiagnosticLogger.record("ENGINE", "SINGBOX_MAIN_START_REQUESTED", module = "GoatVpnService",
            fields = mapOf("configBytes" to configJson.toByteArray(Charsets.UTF_8).size,
                "tunAvailable" to (tunInterface != null), "tunFdAvailable" to (tunInterface?.fd != null),
                "network" to physicalNetworkDiagnosticSnapshot()))
        val version = try {
            singBoxEngineClient.start(configJson, singBoxHost)
        } catch (error: Throwable) {
            DiagnosticLogger.error("ENGINE", "SINGBOX_MAIN_START_FAILED", "GoatVpnService", error,
                mapOf("elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                    "tunAvailable" to (tunInterface != null)))
            throw error
        }
        DiagnosticLogger.record("ENGINE", "SINGBOX_MAIN_START_SUCCEEDED", module = "GoatVpnService",
            fields = mapOf("version" to version, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "SINGBOX_CORE_STARTED",
            module = "GoatVpnService",
            fields = mapOf("version" to version, "engineProcess" to ":singbox_engine")
        )
        return version
    }

    private fun isSingBoxRunning(): Boolean = singBoxEngineClient.isRunning()

    private fun isCoreRunning(engine: CoreEngine): Boolean = when (engine) {
        CoreEngine.XRAY -> isXrayRunning()
        CoreEngine.SING_BOX -> isSingBoxRunning()
    }

    private fun startCore(engine: CoreEngine, configJson: String) {
        when (engine) {
            CoreEngine.XRAY -> startXray(configJson)
            CoreEngine.SING_BOX -> startSingBoxCore(configJson)
        }
    }

    private fun stopCoreStrict(engine: CoreEngine) {
        when (engine) {
            CoreEngine.XRAY -> stopXrayStrict()
            CoreEngine.SING_BOX -> check(stopSingBoxSafely()) {
                "sing-box shutdown could not be confirmed"
            }
        }
    }

    private fun stopCoreSafely(engine: CoreEngine): Boolean = when (engine) {
        CoreEngine.XRAY -> stopXraySafely()
        CoreEngine.SING_BOX -> stopSingBoxSafely()
    }

    private fun stopSingBoxSafely(): Boolean {
        val stopped = singBoxEngineClient.stop()
        DiagnosticLogger.record(
            category = "ENGINE",
            event = if (stopped) "SINGBOX_CORE_STOP_CONFIRMED" else "SINGBOX_CORE_STOP_UNCONFIRMED",
            level = if (stopped) "INFO" else "ERROR",
            module = "GoatVpnService"
        )
        return stopped
    }

    /*
     * SetDNS is process-wide in LibXray.
     *
     * Keep it configured while this VPN service is alive, including
     * during Active config switches and Bootstrap recovery.
     */
    @Volatile
    private var xrayDnsResolverConfigured = false

    @Volatile
    private var configuredXrayDnsEndpoint: String? = null

    @Volatile
    var activeConfigId: String? = null
        private set

    private var activeConfig: ConfigEntity? = null

    private var statsJob: Job? = null
    @Volatile private var hiddifyTrafficMonitor: GoatHiddifyTrafficMonitor? = null

    @Volatile
    private var xrayMetricsPort: Int? = null

    @Volatile
    private var xrayMetricsReadyLogged = false

    // Outbound counters describe traffic crossing Xray's proxy outbounds.
    private var lastRxBytes: Long? = null
    private var lastTxBytes: Long? = null

    // The tun-in inbound counters provide the second observation point:
    // traffic entering/leaving Xray at the Android TUN boundary.
    private var lastTunRxBytes: Long? = null
    private var lastTunTxBytes: Long? = null

    private var totalUsage = 0L
    private var connectionStartTime = 0L

    private val healthTrafficMutex = Mutex()

    private var healthDownloadBytes = 0L
    private var healthUploadBytes = 0L
    private var healthTunDownloadBytes = 0L
    private var healthTunUploadBytes = 0L
    private var healthTunDownloadCounterAvailable = false
    private var healthTunUploadCounterAvailable = false
    private var healthTrafficSampleCount = 0
    private var healthTrafficLastUpdatedAt = 0L

    data class HealthTrafficSnapshot(
        val downloadBytes: Long,
        val uploadBytes: Long,
        val tunDownloadBytes: Long,
        val tunUploadBytes: Long,
        val tunDownloadCounterAvailable: Boolean,
        val tunUploadCounterAvailable: Boolean,
        val sampledAt: Long
    )

    data class ActiveTunnelTrafficSnapshot(
        val tunDownloadBytes: Long,
        val tunUploadBytes: Long,
        val outboundDownloadBytes: Long,
        val outboundUploadBytes: Long,
        val tunDownloadCounterAvailable: Boolean,
        val tunUploadCounterAvailable: Boolean,
        val capturedAtElapsedMs: Long
    )

    private data class XrayTrafficSnapshot(
        val downloadBytes: Long,
        val uploadBytes: Long,
        val tunDownloadBytes: Long,
        val tunUploadBytes: Long,
        val tunDownloadCounterAvailable: Boolean,
        val tunUploadCounterAvailable: Boolean
    )

    private val serviceJob = SupervisorJob()

    private val serviceScope = CoroutineScope(
        serviceJob + Dispatchers.IO
    )

    // Independent scope: serviceJob is cancelled during shutdown.
    // Native Xray teardown must never block Android's main thread.
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var shutdownRequested = false

    @Volatile
    private var shutdownCompleted = false

    private val configDao: ConfigDao by lazy {
        DatabaseProvider.getDatabase(this).configDao()
    }

    private var configRepository: ConfigRepository? = null

    private var xrayTestClient: XrayTestClient? = null
    private var configTestScheduler: ConfigTestScheduler? = null

    private val configSwitchMutex = Mutex()
    private val xrayStatsMutex = Mutex()

    private val dialerController = object : NativeXrayProtectCallback {
        override fun protectFd(fd: Long): Boolean {
            val startedAt = SystemClock.elapsedRealtime()
            return try {
                val result = protect(fd.toInt())
                DiagnosticLogger.record(
                    category = "NETWORK", event = "XRAY_MAIN_SOCKET_PROTECT_RESULT",
                    level = if (result) "INFO" else "ERROR", module = "GoatVpnService",
                    fields = mapOf("protected" to result, "fdAvailable" to (fd >= 0L),
                        "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                        "vpnActive" to (activeInstance != null))
                )
                result
            } catch (error: Throwable) {
                DiagnosticLogger.error("NETWORK", "XRAY_MAIN_SOCKET_PROTECT_FAILED", "GoatVpnService", error,
                    mapOf("fdAvailable" to (fd >= 0L), "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
                throw error
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        listOf(
            packageName, "$packageName:singbox_engine", "$packageName:singbox_test",
            "$packageName:singbox_reserve", "$packageName:probe_xray_engine",
            "$packageName:xray_test", "$packageName:xray_health"
        ).forEach { DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, it) }
        DiagnosticLogger.record(
            category = "VPN", event = "VPN_SERVICE_CREATED",
            module = "GoatVpnService",
            fields = mapOf("pid" to android.os.Process.myPid())
        )

        Log.d(
            "GoatVpnService",
            "PROCESS_CHECK pid=${android.os.Process.myPid()}"
        )

        activeInstance = this
        startPhysicalNetworkMonitor()
        // Create the service-owned platform adapter now, but keep the legacy
        // engine selected until Hiddify setup/start and DNS transport are wired.
        // This makes physical-network state available as soon as Core is enabled.
        attachHiddifyPlatformInterface(
            GoatHiddifyPlatformInterface(this, { preferredPhysicalNetwork }) {
                updateVpnUnderlyingNetwork(preferredPhysicalNetwork)
            }
        )
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_PLATFORM_ADAPTER_ATTACHED",
            module = "GoatVpnService",
            fields = mapOf(
                "coreStarted" to false,
                "legacyEngineUnchanged" to true,
                "physicalNetworkAvailable" to (preferredPhysicalNetwork != null)
            )
        )
        NativeXrayBridge.registerProtectCallback(dialerController)

        // Foreground VPN startup has priority over every VPN-off maintenance test.
        ProcessTestGate.preemptAll("FOREGROUND_VPN_SERVICE_CREATED")
        createNotificationChannel()

        Log.i("GoatVPN", "VPN service created")
    }

    // ---------------------------------------------------------
    // Xray DNS resolver
    // ---------------------------------------------------------

    /**
     * Installs a VPN-aware Go DNS resolver before starting Xray.
     *
     * LibXray.SetDNS changes the process-wide Go resolver.
     * Its DNS sockets are protected through dialerController so
     * that resolving the proxy server does not depend on an
     * already-established VPN tunnel.
     *
     * This must remain configured across Xray restarts and
     * Active config switches.
     */
    /**
     * DNS endpoint for resolving proxy-server hostnames inside the main core.
     *
     * A hard-coded public resolver (1.1.1.1) can be intercepted on some
     * networks and answer with a bogus private address (observed: 10.10.34.36,
     * dial -> connection refused), while the carrier resolver answers
     * correctly. Prefer the validated physical network's resolver, the same
     * choice the test processes make, and fall back to the public one.
     */
    private fun logXrayDnsPolicy(
        config: JSONObject,
        ipFamily: String,
        stage: String,
        bootstrapIpFamily: String
    ) {
        val dns = config.optJSONObject("dns") ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        val serverSummary = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
            .joinToString("|") { server ->
                "${server.optString("tag")}:${server.optString("address")}:${server.optString("queryStrategy")}"
            }
        val dnsTag = dns.optString("tag").ifBlank { XrayDnsPolicy.DEFAULT_DNS_TAG }
        val rules = config.optJSONObject("routing")?.optJSONArray("rules") ?: JSONArray()
        val dnsRoute = (0 until rules.length()).mapNotNull { rules.optJSONObject(it) }.firstOrNull { rule ->
            val tags = rule.optJSONArray("inboundTag") ?: JSONArray()
            (0 until tags.length()).any { tags.optString(it) == dnsTag }
        }
        DiagnosticLogger.record(
            category = "DNS",
            event = "XRAY_DNS_POLICY_READY",
            module = "GoatVpnService",
            fields = mapOf(
                "stage" to stage,
                "dnsModuleTag" to dnsTag,
                "dnsServerCount" to servers.length(),
                "dnsServers" to serverSummary,
                "dnsHostsCount" to (dns.optJSONObject("hosts")?.length() ?: 0),
                "dnsModuleRoute" to (dnsRoute?.optString("outboundTag")?.takeIf { it.isNotBlank() }
                    ?: dnsRoute?.optString("balancerTag").orEmpty()),
                "queryStrategy" to dns.optString("queryStrategy"),
                "ipFamily" to ipFamily,
                "applicationDnsFamily" to ipFamily,
                "bootstrapIpFamily" to bootstrapIpFamily,
                "dnsMode" to "DUAL_STACK_ADAPTIVE"
            )
        )
    }

    private fun logSingBoxDnsSummary(config: JSONObject, stage: String) {
        val dns = config.optJSONObject("dns") ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        val serverSummary = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
            .joinToString("|") { server ->
                "${server.optString("tag")}:${server.optString("type")}:${server.optString("server")}:${server.optString("detour")}:${server.optJSONObject("domain_resolver")?.optString("server").orEmpty()}"
            }
        val dnsGroupSummary = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
            .filter { it.optString("type") == "group" }
            .joinToString("|") { group ->
                val members = group.optJSONArray("servers") ?: JSONArray()
                val memberTags = (0 until members.length()).joinToString(",") { members.optString(it) }
                val ignoredRanges = group.optJSONArray("ignore_ranges") ?: JSONArray()
                val ranges = (0 until ignoredRanges.length()).joinToString(",") { ignoredRanges.optString(it) }
                "${group.optString("tag")}:mode=${group.optString("mode")}:members=$memberTags:memberTimeout=${group.optString("member_timeout")}:errorTtl=${group.optString("error_ttl")}:winTtl=${group.optString("win_ttl")}:ignoreRanges=$ranges"
            }
        val route = config.optJSONObject("route") ?: JSONObject()
        val rules = route.optJSONArray("rules") ?: JSONArray()
        val firstRule = rules.optJSONObject(0)
        val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
        val resolverCount = (0 until outbounds.length()).count { index ->
            outbounds.optJSONObject(index)?.has("domain_resolver") == true
        }
        val finalTag = dns.optString("final")
        val finalServer = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == finalTag }
        val dnsRules = dns.optJSONArray("rules") ?: JSONArray()
        val actualTunInboundTags = (0 until (config.optJSONArray("inbounds")?.length() ?: 0))
            .mapNotNull { index -> config.optJSONArray("inbounds")?.optJSONObject(index) }
            .filter { it.optString("type").equals("tun", ignoreCase = true) }
            .mapNotNull { it.optString("tag").takeIf(String::isNotBlank) }
            .toSet()
        val dnsInboundTagsForSummary = actualTunInboundTags.ifEmpty { setOf("tun-in") }
        val tunDnsRuleCount = (0 until dnsRules.length()).count { index ->
            val inbound = dnsRules.optJSONObject(index)?.optJSONArray("inbound") ?: JSONArray()
            (0 until inbound.length()).any { inbound.optString(it) in dnsInboundTagsForSummary }
        }
        // Record the actual TUN catch-all destination, not only the presence of
        // DNS rules/groups. A configured group is not proof that app queries use it.
        // Include Hiddify parity group/cache fields so runtime behavior can be audited.
        val tunDnsCatchAll = (0 until dnsRules.length())
            .mapNotNull { dnsRules.optJSONObject(it) }
            .firstOrNull { rule ->
                val allowedKeys = setOf(
                    "inbound", "action", "server", "strategy", "tag",
                    "disable_cache", "rewrite_ttl", "client_subnet"
                )
                val inboundTags = when (val raw = rule.opt("inbound")) {
                    is String -> listOf(raw)
                    is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                    else -> emptyList()
                }
                val matchesInbound = !rule.has("inbound") || inboundTags.isEmpty() ||
                    inboundTags.any { it in dnsInboundTagsForSummary }
                matchesInbound && rule.optString("action") in setOf("route", "evaluate") &&
                    rule.keys().asSequence().all { it in allowedKeys }
            }
        val tunDnsCatchAllServer = tunDnsCatchAll?.optString("server").orEmpty()
        val routeHijackDnsCount = (0 until rules.length()).count { index ->
            val rule = rules.optJSONObject(index) ?: return@count false
            rule.optString("protocol") == "dns" && rule.optString("action") == "hijack-dns"
        }
        Log.i(
            "GoatVPN",
            "SINGBOX_DNS_NORMALIZED stage=$stage final=$finalTag finalType=${finalServer?.optString("type")} finalServer=${finalServer?.optString("server")} finalDetour=${finalServer?.optString("detour")} defaultResolver=${route.optString("default_domain_resolver")} serverCount=${servers.length()} servers=$serverSummary dnsGroups=$dnsGroupSummary firstRouteAction=${firstRule?.optString("action").orEmpty()} outboundResolverCount=$resolverCount tunDnsRules=$tunDnsRuleCount routeHijackDnsRules=$routeHijackDnsCount"
        )
        DiagnosticLogger.record(
            category = "DNS",
            event = "SINGBOX_DNS_POLICY_SUMMARY",
            module = "GoatVpnService",
            fields = mapOf(
                "stage" to stage,
                "tunInboundTags" to dnsInboundTagsForSummary.joinToString(","),
                "appDnsStrategy" to dns.optString("strategy"),
                "dnsDisableExpire" to dns.optBoolean("disable_expire", false),
                "dnsIndependentCache" to dns.optBoolean("independent_cache", false),
                "remoteDnsGroupTag" to (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
                    .firstOrNull { it.optString("type") == "group" && it.optString("tag").startsWith("gm-remote-dns-group") }
                    ?.optString("tag"),
                "directDnsGroupTag" to (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
                    .firstOrNull { it.optString("type") == "group" && it.optString("tag").startsWith("gm-direct-dns-group") }
                    ?.optString("tag"),
                "finalTag" to finalTag,
                "finalType" to finalServer?.optString("type"),
                "finalServer" to finalServer?.optString("server"),
                "finalDetour" to finalServer?.optString("detour"),
                "serverCount" to servers.length(),
                "serverSummary" to serverSummary,
                "dnsGroupSummary" to dnsGroupSummary,
                "dnsRuleCount" to dnsRules.length(),
                "tunDnsRuleCount" to tunDnsRuleCount,
                "tunDnsCatchAllAction" to tunDnsCatchAll?.optString("action"),
                "tunDnsCatchAllServerTag" to tunDnsCatchAllServer,
                "tunDnsCatchAllUsesFinal" to (tunDnsCatchAllServer.isNotBlank() && tunDnsCatchAllServer == finalTag),
                "routeHijackDnsRuleCount" to routeHijackDnsCount,
                "defaultDomainResolver" to route.optString("default_domain_resolver"),
                "outboundResolverCount" to resolverCount
            )
        )
    }

    private fun startPhysicalNetworkMonitor() {
        PhysicalNetworkInventoryMonitor.start(this)
        synchronized(physicalNetworkLock) {
            if (physicalNetworkCallback != null) return
            physicalNetworkThread = HandlerThread("GoatVPN-Physical-Network").apply { start() }
            physicalNetworkHandler = Handler(physicalNetworkThread!!.looper)
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updatePreferredPhysicalNetwork(network)
            }

            override fun onLost(network: Network) {
                if (preferredPhysicalNetwork == network) {
                    updatePreferredPhysicalNetwork(null)
                }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                updatePreferredPhysicalNetwork(network)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                updatePreferredPhysicalNetwork(network)
            }
        }
        val handler: Handler = synchronized(physicalNetworkLock) {
            physicalNetworkCallback = callback
            physicalNetworkHandler ?: Handler(
                requireNotNull(physicalNetworkThread) { "Physical network monitor thread is unavailable" }.looper
            ).also { physicalNetworkHandler = it }
        }
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    manager.registerBestMatchingNetworkCallback(request, callback, handler)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                    manager.requestNetwork(request, callback, handler)
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                    manager.registerDefaultNetworkCallback(callback, handler)
                else -> manager.registerDefaultNetworkCallback(callback)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                manager.activeNetwork?.let { updatePreferredPhysicalNetwork(it) }
            }
            Log.i("GoatVPN", "PHYSICAL_NETWORK_MONITOR_STARTED sdk=\${Build.VERSION.SDK_INT}")
        } catch (error: Throwable) {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            runCatching { manager.unregisterNetworkCallback(callback) }
            synchronized(physicalNetworkLock) {
                if (physicalNetworkCallback === callback) physicalNetworkCallback = null
                physicalNetworkThread?.quitSafely()
                physicalNetworkThread = null
                physicalNetworkHandler = null
            }
            Log.e("GoatVPN", "PHYSICAL_NETWORK_MONITOR_START_FAILED", error)
        }
    }

    private fun stopPhysicalNetworkMonitor() {
        PhysicalNetworkInventoryMonitor.stop()
        val cleanup = synchronized(physicalNetworkLock) {
            preferredPhysicalNetwork = null
            val callback = physicalNetworkCallback
            physicalNetworkCallback = null
            val thread = physicalNetworkThread
            physicalNetworkThread = null
            physicalNetworkHandler = null
            callback to thread
        }
        if (cleanup.first != null) {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            runCatching { manager.unregisterNetworkCallback(cleanup.first!!) }
                .onFailure { Log.w("GoatVPN", "PHYSICAL_NETWORK_MONITOR_CLOSE_FAILED", it) }
        }
        cleanup.second?.quitSafely()
        publishHiddifyPhysicalNetworkChanged(null)
    }

    private fun isUsablePhysicalNetwork(network: Network): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
            ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun updatePreferredPhysicalNetwork(network: Network?) {
        val selected = network?.takeIf(::isUsablePhysicalNetwork)
        val previous = preferredPhysicalNetwork
        if (selected == previous) return
        preferredPhysicalNetwork = selected
        updateVpnUnderlyingNetwork(selected)
        publishHiddifyPhysicalNetworkChanged(selected)
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = selected?.let { runCatching { manager.getNetworkCapabilities(it) }.getOrNull() }
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ETHERNET"
            selected == null -> "NONE"
            else -> "OTHER"
        }
        Log.i("GoatVPN", "PHYSICAL_NETWORK_SELECTED transport=$transport changed=\${previous != selected}")
        DiagnosticLogger.record(
            category = "DNS",
            event = "PHYSICAL_NETWORK_SELECTED",
            module = "GoatVpnService",
            fields = mapOf(
                "transport" to transport, "networkChanged" to (previous != selected),
                "selectedNetworkHandle" to selected?.networkHandle,
                "previousNetworkHandle" to previous?.networkHandle,
                "networkSnapshot" to physicalNetworkDiagnosticSnapshot()
            )
        )
        // Refresh libXray's physical bootstrap resolver immediately after a
        // Wi-Fi/cellular handover. Do not require Android's VALIDATED bit: a
        // captive or filtered network may still reach the selected proxy.
        runCatching { ensureXrayDnsResolverConfigured() }
            .onFailure { error ->
                DiagnosticLogger.record(
                    category = "DNS", event = "PHYSICAL_NETWORK_DNS_REFRESH_FAILED",
                    level = "WARN", module = "GoatVpnService",
                    message = error.message.orEmpty(), error = error
                )
            }
    }

    /**
     * Attach the service-owned Hiddify platform adapter. The caller must only
     * attach it after Core setup is serialized and must detach it after Core
     * shutdown; this method does not alter the currently active legacy engine.
     */
    private fun attachHiddifyPlatformInterface(adapter: GoatHiddifyPlatformInterface?) {
        if (hiddifyPlatformInterface !== adapter) hiddifyEngineSession = null
        hiddifyPlatformInterface = adapter
        adapter?.publishPhysicalNetworkChanged(preferredPhysicalNetwork)
        if (adapter != null && hiddifyEngineSession == null) {
            hiddifyEngineSession = GoatHiddifyEngineSession(
                context = this,
                platform = adapter,
                legacyTunIsOpen = { tunInterface?.fileDescriptor?.valid() == true },
                onCoreStopped = { messageType, message ->
                    DiagnosticLogger.record(
                        category = "ENGINE", event = "HIDDIFY_CORE_STOPPED_ASYNCHRONOUSLY",
                        level = "ERROR", module = "GoatVpnService",
                        message = message.take(1200),
                        fields = mapOf("messageType" to messageType, "activeId" to activeConfigId)
                    )
                    hiddifyCoreStoppedByCallback = true
                    if (hiddifyEngineSession?.currentProfileId() != null) broadcastStatus(STATUS_FAILED)
                }
            )
        }
    }

    /**
     * Forward physical-network handovers to Hiddify only when its adapter is
     * owned by this service. The legacy engines remain untouched.
     */
    private fun publishHiddifyPhysicalNetworkChanged(network: Network? = preferredPhysicalNetwork) {
        hiddifyPlatformInterface?.publishPhysicalNetworkChanged(network)
    }

    private fun updateVpnUnderlyingNetwork(network: Network?) {
        val legacyTunEstablished = tunInterface?.fileDescriptor?.valid() == true
        val hiddifyTunEstablished = hiddifyPlatformInterface?.isTunEstablished == true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            (!legacyTunEstablished && !hiddifyTunEstablished)
        ) return
        val success = runCatching {
            setUnderlyingNetworks(network?.let { arrayOf(it) })
        }.getOrDefault(false)
        DiagnosticLogger.record(
            category = "NETWORK", event = "VPN_UNDERLYING_NETWORK_UPDATED",
            level = if (success) "INFO" else "WARN", module = "GoatVpnService",
            fields = mapOf("networkHandle" to network?.networkHandle, "success" to success)
        )
    }

    private fun physicalNetworkCandidates(manager: ConnectivityManager): List<Network> {
        val preferred = preferredPhysicalNetwork
        val active = manager.activeNetwork
        return manager.allNetworks.mapNotNull { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return@mapNotNull null
            val validationPriority = if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 0 else 100
            val preferencePriority = when {
                network == preferred -> 0
                network == active -> 1
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 3
                else -> 4
            }
            network to (validationPriority + preferencePriority)
        }.sortedBy { it.second }.map { it.first }
    }

    private fun probePhysicalIpFamily(network: Network): PhysicalIpFamilyCapability {
        val now = SystemClock.elapsedRealtime()
        physicalIpFamilyCapabilityCache[network.networkHandle]?.let { cached ->
            if (now - cached.first < 30_000L) return cached.second
        }

        fun probe(address: String): Boolean = runCatching {
            val target = InetAddress.getByName(address)
            network.socketFactory.createSocket().use { socket ->
                socket.connect(InetSocketAddress(target, 443), 1_200)
            }
            true
        }.getOrDefault(false)

        // Do not let one resolver anycast address decide whether an entire
        // address family is usable. Carrier routes may block one provider while
        // another global endpoint remains reachable.
        val ipv4ProbeTargets = listOf("1.1.1.1", "8.8.8.8")
        val ipv6ProbeTargets = listOf("2606:4700:4700::1111", "2001:4860:4860::8888")
        val capability = PhysicalIpFamilyCapability(
            ipv4Reachable = ipv4ProbeTargets.any(::probe),
            ipv6Reachable = ipv6ProbeTargets.any(::probe)
        )
        physicalIpFamilyCapabilityCache[network.networkHandle] = now to capability
        DiagnosticLogger.record(
            category = "DNS",
            event = "PHYSICAL_IP_FAMILY_CAPABILITY_PROBED",
            module = "GoatVpnService",
            fields = mapOf(
                "networkHandle" to network.networkHandle,
                "ipv4Reachable" to capability.ipv4Reachable,
                "ipv6Reachable" to capability.ipv6Reachable,
                "preferredFamily" to capability.preferredFamily,
                "ipv4ProbeTargets" to ipv4ProbeTargets,
                "ipv6ProbeTargets" to ipv6ProbeTargets,
                "probePolicy" to "ANY_TARGET_TCP_443",
                "probeTargetPort" to 443,
                "cacheTtlMs" to 30_000
            )
        )
        return capability
    }

    private fun selectPhysicalIpFamily(): String {
        // Hiddify's default policy separates the core's bootstrap lookups from
        // client DNS: resolve proxy and DNS endpoint hostnames on both families
        // (IPv4 preferred), keep client DNS IPv4-only by default, and use a
        // dual-stack TUN to capture IPv6 literals without physical-network leakage.
        DiagnosticLogger.record(
            category = "DNS",
            event = "IP_FAMILY_POLICY_SELECTED",
            module = "GoatVpnService",
            fields = mapOf(
                "selectedPolicy" to XrayIpFamilyPolicy.AUTO,
                "bootstrapIpFamily" to XrayIpFamilyPolicy.AUTO,
                "applicationDnsFamily" to XrayIpFamilyPolicy.IPV4,
                "mode" to "HIDDIFY_DEFAULT_IPV4_CLIENTS_DUAL_STACK_CORE",
                "tunIpv4Enabled" to true,
                "tunIpv6Enabled" to supportsIpv6Tun(),
                "ipv6Blocked" to false,
                "ipv6CapturedByTun" to supportsIpv6Tun(),
                "clientDnsIpv6Disabled" to true,
                "coreHappyEyeballs" to true
            )
        )
        return XrayIpFamilyPolicy.AUTO
    }

    private fun resolveProxyHostOnPhysicalNetwork(hostname: String, family: String): List<InetAddress> {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val candidates = physicalNetworkCandidates(manager)

        for (network in candidates) {
            val capability = probePhysicalIpFamily(network)
            // AUTO is the Hiddify core policy: resolve both A and AAAA,
            // order IPv4 first, and let Happy Eyeballs use IPv6 when it works.
            // Do not collapse the answer set to the physical link's preferred
            // family; that would remove the alternate path before the proxy dial.
            val resolverFamily = family
            val result = PhysicalDnsResolver.resolve(hostname, resolverFamily, network)
            val addresses = result.addresses.filter { address ->
                XrayIpFamilyPolicy.isUsableResolvedAddress(address) && when (family) {
                    XrayIpFamilyPolicy.IPV4 -> address is Inet4Address
                    XrayIpFamilyPolicy.IPV6, XrayIpFamilyPolicy.AUTO -> true
                    else -> false
                }
            }
            if (addresses.isNotEmpty()) {
                Log.i(
                    "GoatVPN",
                    "PHYSICAL_DNS_RESOLVED host=$hostname family=$family network=$network source=\${result.source} count=\${addresses.size}"
                )
                DiagnosticLogger.record(
                    category = "DNS",
                    event = "PHYSICAL_DNS_RESOLVED",
                    module = "GoatVpnService",
                    fields = mapOf(
                        "hostname" to hostname,
                        "family" to family,
                        "resolverFamily" to resolverFamily,
                        "ipv4Reachable" to capability.ipv4Reachable,
                        "ipv6Reachable" to capability.ipv6Reachable,
                        "network" to network.toString(),
                        "source" to result.source,
                        "addressCount" to addresses.size
                    )
                )
                return addresses
            }
            Log.w(
                "GoatVPN",
                "PHYSICAL_DNS_EMPTY host=$hostname family=$family network=$network source=\${result.source}"
            )
        }

        throw IllegalStateException(
            "Unable to resolve proxy server hostname on any eligible physical network for $family: $hostname"
        )
    }

    private fun selectMainCoreDnsEndpoint(): Pair<String, String> {
        return runCatching {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            for (network in physicalNetworkCandidates(manager)) {
                // IPv4-only diagnostic mode: never hand an IPv6 resolver
                // endpoint to the native Xray/sing-box bootstrap path.
                val servers = manager.getLinkProperties(network)?.dnsServers.orEmpty()
                    .filter { it is Inet4Address || it is Inet6Address }
                    .sortedBy { if (it is Inet4Address) 0 else 1 }
                val selection = DirectDnsResolver.select(servers)
                if (selection != null) return@runCatching selection.endpoint to selection.source
            }
            XRAY_DNS_ENDPOINT to "FALLBACK_NO_PHYSICAL_DNS"
        }.getOrElse { XRAY_DNS_ENDPOINT to "FALLBACK_ERROR" }
    }

    private fun ensureXrayDnsResolverConfigured() {
        synchronized(this) {
            try {
                // Re-evaluate the physical resolver whenever Xray is started.
                // A Wi-Fi/cellular handover while the previous Core was stopped
                // can make the old private LinkProperties DNS endpoint unreachable.
                val (dnsEndpoint, dnsSource) = selectMainCoreDnsEndpoint()
                if (xrayDnsResolverConfigured && configuredXrayDnsEndpoint == dnsEndpoint) {
                    Log.i(
                        "GoatVPN",
                        "XRAY_DNS_RESOLVER_REUSED endpoint=$dnsEndpoint source=$dnsSource"
                    )
                    return
                }

                val endpointChanged = configuredXrayDnsEndpoint != dnsEndpoint
                Log.i(
                    "GoatVPN",
                    "XRAY_DNS_RESOLVER_CONFIGURING endpoint=$dnsEndpoint source=$dnsSource endpointChanged=$endpointChanged"
                )
                NativeXrayBridge.setDns(dnsEndpoint)
                configuredXrayDnsEndpoint = dnsEndpoint
                xrayDnsResolverConfigured = true

                Log.i(
                    "GoatVPN",
                    "XRAY_DNS_RESOLVER_CONFIGURED endpoint=$dnsEndpoint source=$dnsSource protected=true"
                )
                DiagnosticLogger.record(
                    category = "VPN",
                    event = "MAIN_CORE_DNS_CONFIGURED",
                    level = if (dnsSource.contains("FALLBACK")) "WARN" else "INFO",
                    module = "GoatVpnService",
                    fields = mapOf(
                        "endpoint" to dnsEndpoint,
                        "source" to dnsSource,
                        "endpointChanged" to endpointChanged
                    )
                )
            } catch (e: Exception) {
                Log.e(
                    "GoatVPN",
                    "XRAY_DNS_RESOLVER_CONFIGURATION_FAILED endpoint=$XRAY_DNS_ENDPOINT",
                    e
                )
                throw IllegalStateException("Failed to configure Xray DNS resolver", e)
            }
        }
    }

    /**
     * Restores the previous Go resolver.
     *
     * This must only be called after the main Xray Core has
     * been stopped. It is intentionally not called during
     * Active switches or Bootstrap recovery.
     */
    private fun resetXrayDnsResolverSafely() {

        if (!xrayDnsResolverConfigured) {
            return
        }

        synchronized(this) {

            if (!xrayDnsResolverConfigured) {
                return
            }

            try {

                NativeXrayBridge.resetDns()

                xrayDnsResolverConfigured = false
                configuredXrayDnsEndpoint = null

                Log.i(
                    "GoatVPN",
                    "XRAY_DNS_RESOLVER_RESET_SUCCESS"
                )

            } catch (e: Exception) {

                Log.e(
                    "GoatVPN",
                    "XRAY_DNS_RESOLVER_RESET_FAILED",
                    e
                )
            }
        }
    }

    private fun broadcastStatus(status: String) {
        val previousStatus = currentStatus
        currentStatus = status
        if (previousStatus != status) {
            DiagnosticLogger.record(
                category = "VPN", event = "VPN_STATUS_CHANGED",
                module = "GoatVpnService",
                fields = mapOf("previousStatus" to previousStatus, "status" to status, "activeId" to activeConfigId)
            )
        }
        val intent = Intent(ACTION_VPN_STATUS)
            .setPackage(packageName)
            .putExtra(EXTRA_STATUS, status)

        sendBroadcast(intent)
    }

    /**
     * Hiddify Core is the authoritative parser for every production profile
     * format. The legacy EngineRoutePlanner must not reject inputs before
     * Hiddify receives them; native parsing/validation happens at Core start.
     */
    private fun isSupportedConfig(config: String): Boolean =
        config.isNotBlank() && config.length <= 1_000_000

    private suspend fun logDatabaseConfigReport() {
        val configs = configDao.getAllConfigs()

        Log.i(
            "ConfigDatabaseReport",
            "========== DATABASE CONFIG REPORT START =========="
        )

        Log.i(
            "ConfigDatabaseReport",
            "TOTAL_CONFIGS=${configs.size}, ACTIVE_ID=$activeConfigId"
        )

        for ((index, config) in configs.withIndex()) {
            Log.i(
                "ConfigDatabaseReport",
                "CONFIG[${index + 1}] " +
                    "id=${config.id}, " +
                    "protocol=${config.protocol}, " +
                    "active=${config.id == activeConfigId}, " +
                    "overall=${config.lastOverallTestStatus}, " +
                    "general=${config.lastGeneralTestStatus}, " +
                    "lastTestedAt=${config.lastTestedAt}, " +
                    "lastGeneralTestAt=${config.lastGeneralTestAt}, " +
                    "ping=${config.probeLatencyMs}, " +
                    "download=${config.downloadSpeedKbps}, " +
                    "lastTestPassed=${config.lastTestPassed}, " +
                    "localFailures=${config.consecutiveFailures}, " +
                    "generalFailures=${config.consecutiveGeneralFailures}, " +
                    "generalInconclusive=${config.consecutiveGeneralInconclusive}"
            )
        }

        Log.i(
            "ConfigDatabaseReport",
            "========== DATABASE CONFIG REPORT END =========="
        )
    }

    // ---------------------------------------------------------
    // Xray API
    // ---------------------------------------------------------

    private fun invokeLibXray(
        method: String,
        payload: JSONObject = JSONObject()
    ): JSONObject {

        val startedAt = SystemClock.elapsedRealtime()
        val trace = method in setOf("runXray", "stopXray", "setDNS", "resetDNS", "getFreePorts")
        if (trace) DiagnosticLogger.record("ENGINE", "XRAY_MAIN_NATIVE_CALL_BEGIN", module = "GoatVpnService",
            fields = mapOf("method" to method, "payloadBytes" to payload.toString().toByteArray(Charsets.UTF_8).size))
        val request = JSONObject()
            .put("apiVersion", 3)
            .put("method", method)
            .put("payload", payload)

        try {
            val responseText = NativeXrayBridge.invokeNative(request.toString())
            val response = JSONObject(responseText)
            if (!response.optBoolean("success")) {
                throw IllegalStateException(response.optString("error", "Xray operation failed"))
            }
            if (trace) DiagnosticLogger.record("ENGINE", "XRAY_MAIN_NATIVE_CALL_SUCCEEDED", module = "GoatVpnService",
                fields = mapOf("method" to method, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
            return response
        } catch (error: Throwable) {
            if (trace) DiagnosticLogger.error("ENGINE", "XRAY_MAIN_NATIVE_CALL_FAILED", "GoatVpnService", error,
                mapOf("method" to method, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
            throw error
        }
    }

    /**
     * The public libXray v3 API does not expose a getXrayStats invoke method.
     * Xray's supported metrics listener exports the same cumulative counters
     * through /debug/vars, so reserve one loopback port and read that endpoint.
     *
     * Metrics are optional for VPN startup: if port allocation fails, the VPN
     * still connects, but traffic-based health monitoring remains unavailable.
     */
    private fun ensureXrayMetricsPort(): Int? {
        xrayMetricsPort?.let { return it }

        synchronized(this) {
            xrayMetricsPort?.let { return it }

            return try {
                val request = JSONObject()
                    .put("apiVersion", 3)
                    .put("method", "getFreePorts")
                    .put(
                        "payload",
                        JSONObject().put("count", 1)
                    )

                val response = JSONObject(NativeXrayBridge.invokeNative(request.toString()))
                if (!response.optBoolean("success")) {
                    throw IllegalStateException(
                        response.optString("error", "Unable to allocate Xray metrics port")
                    )
                }

                val ports = response.optJSONObject("data")
                    ?.optJSONArray("ports")
                    ?: throw IllegalStateException("Missing getFreePorts response")

                val port = ports.optInt(0, 0)
                if (port !in 1..65535) {
                    throw IllegalStateException("Invalid Xray metrics port: " + port)
                }

                xrayMetricsPort = port
                Log.i("GoatVPN", "XRAY_METRICS_PORT_ALLOCATED port=" + port)
                DiagnosticLogger.record(
                    category = "VPN",
                    event = "XRAY_METRICS_PORT_ALLOCATED",
                    module = "GoatVpnService",
                    fields = mapOf("port" to port, "listenAddress" to "127.0.0.1")
                )
                port
            } catch (error: Exception) {
                Log.e("GoatVPN", "XRAY_METRICS_PORT_ALLOCATION_FAILED", error)
                DiagnosticLogger.record(
                    category = "VPN",
                    event = "XRAY_METRICS_PORT_ALLOCATION_FAILED",
                    level = "ERROR",
                    module = "GoatVpnService",
                    message = error.message.orEmpty()
                )
                null
            }
        }
    }

    private fun getXrayTrafficSnapshot(): XrayTrafficSnapshot {
        val port = xrayMetricsPort
            ?: throw IllegalStateException("Xray metrics listener is not configured")

        val connection = URL(
            "http://127.0.0.1:" + port + "/debug/vars"
        ).openConnection() as HttpURLConnection

        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 1_000
            connection.readTimeout = 1_000
            connection.useCaches = false
            connection.doInput = true

            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                val errorBody = connection.errorStream?.use {
                    String(it.readBytes(), Charsets.UTF_8)
                }.orEmpty()
                throw IllegalStateException(
                    "Xray metrics HTTP " + responseCode + ": " + errorBody.take(256)
                )
            }

            val responseText = connection.inputStream.use {
                String(it.readBytes(), Charsets.UTF_8)
            }
            val root = JSONObject(responseText)
            val stats = root.optJSONObject("stats")
                ?: throw IllegalStateException("Missing Xray metrics stats object")

            val inboundStats = stats.optJSONObject("inbound")
            val tunStats = inboundStats?.optJSONObject("tun-in")

            val tunDownloadCounterAvailable =
                tunStats != null && tunStats.has("downlink") && !tunStats.isNull("downlink")
            val tunUploadCounterAvailable =
                tunStats != null && tunStats.has("uplink") && !tunStats.isNull("uplink")

            val tunDownloadBytes = if (tunDownloadCounterAvailable) {
                tunStats!!.optLong("downlink", 0L).coerceAtLeast(0L)
            } else {
                0L
            }
            val tunUploadBytes = if (tunUploadCounterAvailable) {
                tunStats!!.optLong("uplink", 0L).coerceAtLeast(0L)
            } else {
                0L
            }

            val outboundStats = stats.optJSONObject("outbound")
                ?: throw IllegalStateException("Missing Xray metrics outbound object")

            var downloadBytes = 0L
            var uploadBytes = 0L
            var downloadCounterAvailable = false
            var uploadCounterAvailable = false

            val outboundTags = outboundStats.keys()
            while (outboundTags.hasNext()) {
                val outbound = outboundStats.optJSONObject(outboundTags.next()) ?: continue

                if (outbound.has("downlink") && !outbound.isNull("downlink")) {
                    downloadCounterAvailable = true
                    downloadBytes += outbound.optLong("downlink", 0L).coerceAtLeast(0L)
                }

                if (outbound.has("uplink") && !outbound.isNull("uplink")) {
                    uploadCounterAvailable = true
                    uploadBytes += outbound.optLong("uplink", 0L).coerceAtLeast(0L)
                }
            }

            if (!downloadCounterAvailable || !uploadCounterAvailable) {
                throw IllegalStateException(
                    "Xray metrics outbound counters unavailable " +
                        "download=" + downloadCounterAvailable +
                        " upload=" + uploadCounterAvailable
                )
            }

            if (!xrayMetricsReadyLogged) {
                xrayMetricsReadyLogged = true
                Log.i(
                    "GoatVPN",
                    "XRAY_METRICS_SNAPSHOT_READY " +
                        "tunInboundPresent=" + (tunStats != null) +
                        " tunDownloadAvailable=" + tunDownloadCounterAvailable +
                        " tunUploadAvailable=" + tunUploadCounterAvailable +
                        " outboundTags=" + outboundStats.length()
                )
                DiagnosticLogger.record(
                    category = "VPN",
                    event = "XRAY_METRICS_SNAPSHOT_READY",
                    module = "GoatVpnService",
                    fields = mapOf(
                        "port" to port,
                        "tunInboundPresent" to (tunStats != null),
                        "tunDownloadCounterAvailable" to tunDownloadCounterAvailable,
                        "tunUploadCounterAvailable" to tunUploadCounterAvailable,
                        "outboundTagCount" to outboundStats.length()
                    )
                )
            }

            return XrayTrafficSnapshot(
                downloadBytes = downloadBytes,
                uploadBytes = uploadBytes,
                tunDownloadBytes = tunDownloadBytes,
                tunUploadBytes = tunUploadBytes,
                tunDownloadCounterAvailable = tunDownloadCounterAvailable,
                tunUploadCounterAvailable = tunUploadCounterAvailable
            )
        } finally {
            connection.disconnect()
        }
    }

    suspend fun consumeTrafficForHealth(): HealthTrafficSnapshot =
        healthTrafficMutex.withLock {

            val snapshot = HealthTrafficSnapshot(
                downloadBytes = healthDownloadBytes,
                uploadBytes = healthUploadBytes,
                tunDownloadBytes = healthTunDownloadBytes,
                tunUploadBytes = healthTunUploadBytes,
                tunDownloadCounterAvailable =
                    healthTrafficSampleCount > 0 && healthTunDownloadCounterAvailable,
                tunUploadCounterAvailable =
                    healthTrafficSampleCount > 0 && healthTunUploadCounterAvailable,
                sampledAt = healthTrafficLastUpdatedAt
            )

            healthDownloadBytes = 0L
            healthUploadBytes = 0L
            healthTunDownloadBytes = 0L
            healthTunUploadBytes = 0L
            healthTunDownloadCounterAvailable = false
            healthTunUploadCounterAvailable = false
            healthTrafficSampleCount = 0

            snapshot
        }

    private suspend fun resetHealthTrafficCounters() {
        healthTrafficMutex.withLock {
            healthDownloadBytes = 0L
            healthUploadBytes = 0L
            healthTunDownloadBytes = 0L
            healthTunUploadBytes = 0L
            healthTunDownloadCounterAvailable = false
            healthTunUploadCounterAvailable = false
            healthTrafficSampleCount = 0
            healthTrafficLastUpdatedAt = SystemClock.elapsedRealtime()
        }
    }

    private suspend fun addHealthTraffic(
        downloadBytes: Long,
        uploadBytes: Long,
        tunDownloadBytes: Long,
        tunUploadBytes: Long,
        tunDownloadCounterAvailable: Boolean,
        tunUploadCounterAvailable: Boolean
    ) {
        healthTrafficMutex.withLock {
            healthDownloadBytes += downloadBytes.coerceAtLeast(0L)
            healthUploadBytes += uploadBytes.coerceAtLeast(0L)
            healthTunDownloadBytes += tunDownloadBytes.coerceAtLeast(0L)
            healthTunUploadBytes += tunUploadBytes.coerceAtLeast(0L)
            if (healthTrafficSampleCount == 0) {
                healthTunDownloadCounterAvailable = tunDownloadCounterAvailable
                healthTunUploadCounterAvailable = tunUploadCounterAvailable
            } else {
                // A single failed/missing sample invalidates the entire window.
                // This is deliberately conservative: partial stats must never
                // be interpreted as a confirmed one-way traffic failure.
                healthTunDownloadCounterAvailable =
                    healthTunDownloadCounterAvailable && tunDownloadCounterAvailable
                healthTunUploadCounterAvailable =
                    healthTunUploadCounterAvailable && tunUploadCounterAvailable
            }
            healthTrafficSampleCount++
            healthTrafficLastUpdatedAt = SystemClock.elapsedRealtime()
        }
    }

    private fun xrayOutboundDiagnosticSummary(root: JSONObject): List<Map<String, Any?>> {
        val outbounds = root.optJSONArray("outbounds") ?: return emptyList()
        return (0 until outbounds.length()).mapNotNull { index ->
            val outbound = outbounds.optJSONObject(index) ?: return@mapNotNull null
            val settings = outbound.optJSONObject("settings") ?: JSONObject()
            val endpoints = mutableListOf<Map<String, Any?>>()
            val vnext = settings.optJSONArray("vnext") ?: JSONArray()
            for (i in 0 until vnext.length()) {
                val server = vnext.optJSONObject(i) ?: continue
                val users = server.optJSONArray("users") ?: JSONArray()
                endpoints += mapOf(
                    "address" to server.optString("address"),
                    "port" to server.optInt("port"),
                    "userCount" to users.length(),
                    "flows" to (0 until users.length()).mapNotNull { users.optJSONObject(it)?.optString("flow")?.takeIf(String::isNotBlank) }
                )
            }
            val servers = settings.optJSONArray("servers") ?: JSONArray()
            for (i in 0 until servers.length()) {
                val server = servers.optJSONObject(i) ?: continue
                endpoints += mapOf(
                    "address" to server.optString("address"),
                    "port" to server.optInt("port"),
                    "method" to server.optString("method")
                )
            }
            val stream = outbound.optJSONObject("streamSettings") ?: JSONObject()
            val tls = stream.optJSONObject("tlsSettings") ?: JSONObject()
            val reality = stream.optJSONObject("realitySettings") ?: JSONObject()
            val ws = stream.optJSONObject("wsSettings") ?: JSONObject()
            val wsHeaders = ws.optJSONObject("headers") ?: JSONObject()
            val grpc = stream.optJSONObject("grpcSettings") ?: JSONObject()
            val tcpHeader = stream.optJSONObject("tcpSettings")?.optJSONObject("header") ?: JSONObject()
            val sockopt = stream.optJSONObject("sockopt") ?: JSONObject()
            mapOf(
                "tag" to outbound.optString("tag"),
                "protocol" to outbound.optString("protocol"),
                "endpoints" to endpoints,
                "network" to stream.optString("network"),
                "security" to stream.optString("security"),
                "tlsServerName" to tls.optString("serverName"),
                "tlsAlpn" to (tls.optJSONArray("alpn")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } } ?: emptyList<String>()),
                "tlsAllowInsecure" to tls.optBoolean("allowInsecure"),
                "tlsFingerprint" to tls.optString("fingerprint"),
                "realityServerName" to reality.optString("serverName"),
                "realityFingerprint" to reality.optString("fingerprint"),
                "realityPublicKeyPresent" to reality.optString("publicKey").isNotBlank(),
                "realityShortIdLength" to reality.optString("shortId").length,
                "wsHost" to wsHeaders.optString("Host"),
                "wsPathLength" to ws.optString("path").length,
                "grpcServiceNameLength" to grpc.optString("serviceName").length,
                "tcpHeaderType" to tcpHeader.optString("type"),
                "socketMarkConfigured" to sockopt.has("mark"),
                "socketInterfaceConfigured" to sockopt.has("interface"),
                "udpEnabled" to settings.optBoolean("udp")
            )
        }
    }

    private fun startXray(xrayJson: String) {
        val startedAt = SystemClock.elapsedRealtime()
        val configSummary = runCatching {
            val root = JSONObject(xrayJson)
            val outbounds = root.optJSONArray("outbounds") ?: JSONArray()
            mapOf(
                "configBytes" to xrayJson.toByteArray(Charsets.UTF_8).size,
                "inboundCount" to (root.optJSONArray("inbounds")?.length() ?: 0),
                "outboundCount" to outbounds.length(),
                "outboundTypes" to (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it)?.optString("protocol") },
                "outbounds" to xrayOutboundDiagnosticSummary(root),
                "routingRuleCount" to (root.optJSONObject("routing")?.optJSONArray("rules")?.length() ?: 0),
                "dnsConfigured" to root.has("dns"),
                "tunFdConfigured" to root.optJSONObject("env")?.has("xray.tun.fd")
            )
        }.getOrElse { mapOf("configSummaryError" to it.javaClass.simpleName) }
        DiagnosticLogger.record("ENGINE", "XRAY_MAIN_START_REQUESTED", module = "GoatVpnService",
            fields = configSummary + mapOf("tunAvailable" to (tunInterface != null),
                "network" to physicalNetworkDiagnosticSnapshot()))
        xrayMetricsReadyLogged = false

        // Each Core instance starts with a clean log so exported diagnostics
        // cannot mistake messages from an earlier run for current evidence.
        runCatching {
            java.io.File(filesDir, "xray-main-error.log").apply {
                parentFile?.mkdirs()
                writeText("")
            }
        }.onFailure { error ->
            Log.w("GoatVPN", "MAIN_XRAY_LOG_RESET_FAILED", error)
        }

        /*
         * Must be configured before the first runXray call.
         * The resolver remains installed across subsequent Core restarts.
         */
        ensureXrayDnsResolverConfigured()

        val payload = JSONObject()
            .put("xrayJson", xrayJson)

        try {
            invokeLibXray(method = "runXray", payload = payload)
            DiagnosticLogger.record("ENGINE", "XRAY_MAIN_START_SUCCEEDED", module = "GoatVpnService",
                fields = mapOf("elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
        } catch (error: Throwable) {
            DiagnosticLogger.error("ENGINE", "XRAY_MAIN_START_FAILED", "GoatVpnService", error,
                mapOf("elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
            throw error
        }
    }

    private fun getSingBoxTrafficSnapshot(): XrayTrafficSnapshot {
        val counters = singBoxEngineClient.trafficStats()
        if (counters.size < 5 || counters[4] == 0L) {
            throw IllegalStateException("sing-box traffic status is not available yet")
        }
        val upload = counters[2].coerceAtLeast(0L)
        val download = counters[3].coerceAtLeast(0L)
        return XrayTrafficSnapshot(
            downloadBytes = download,
            uploadBytes = upload,
            // libbox exposes aggregate data-plane counters, not Xray-style
            // per-inbound TUN counters.
            tunDownloadBytes = download,
            tunUploadBytes = upload,
            tunDownloadCounterAvailable = true,
            tunUploadCounterAvailable = true
        )
    }

    private fun getActiveCoreTrafficSnapshot(): XrayTrafficSnapshot =
        when (activeEngine) {
            CoreEngine.XRAY -> getXrayTrafficSnapshot()
            CoreEngine.SING_BOX -> getSingBoxTrafficSnapshot()
        }

    /**
     * Verifies the actual Android VPN data path, not just native process state.
     * Requests are explicitly opened on the VPN Network, so a physical-network
     * success cannot accidentally make a broken Active config look healthy.
     */
    private suspend fun verifyActiveCoreDataPlane(configId: String): Boolean =
        withContext(Dispatchers.IO) {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val vpnNetworks = manager.allNetworks.filter { network ->
                manager.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
            val vpnNetwork = manager.activeNetwork
                ?.takeIf { active -> vpnNetworks.any { it == active } }
                ?: vpnNetworks.firstOrNull()

            if (vpnNetwork == null) {
                DiagnosticLogger.record(
                    category = "ACTIVE",
                    event = "ACTIVE_CORE_SMOKE_TEST_FAILED",
                    level = "ERROR",
                    module = "GoatVpnService",
                    message = "Android did not expose an active VPN Network",
                    fields = mapOf("configId" to configId, "reason" to "VPN_NETWORK_UNAVAILABLE")
                )
                return@withContext false
            }

            val vpnLinkProperties = manager.getLinkProperties(vpnNetwork)
            val vpnDnsServers = vpnLinkProperties?.dnsServers.orEmpty()
                .map { it.hostAddress.orEmpty() }
            val targets = listOf(
                "CLOUDFLARE" to "https://speed.cloudflare.com/__down?bytes=524288",
                "CACHEFLY" to "https://cachefly.cachefly.net/50mb.test"
            )
            val failures = mutableListOf<String>()
            val successfulTargets = mutableListOf<String>()
            for ((target, address) in targets) {
                var connection: HttpURLConnection? = null
                var bytesRead = 0
                var failure: String? = null
                var failureKind = "UNKNOWN"
                var httpStatus: Int? = null
                var ttfbMs: Long? = null
                val targetStartedAt = SystemClock.elapsedRealtime()
                try {
                    val activeConnection =
                        vpnNetwork.openConnection(URL(address)) as HttpURLConnection
                    connection = activeConnection
                    activeConnection.connectTimeout = 5_000
                    activeConnection.readTimeout = 5_000
                    activeConnection.requestMethod = "GET"
                    activeConnection.useCaches = false
                    activeConnection.instanceFollowRedirects = true
                    activeConnection.setRequestProperty("User-Agent", "GoatVPN-Active-Smoke/1.0")
                    activeConnection.setRequestProperty("Accept", "*/*")
                    activeConnection.setRequestProperty("Range", "bytes=0-16383")
                    activeConnection.setRequestProperty("Connection", "close")

                    val statusCode = activeConnection.responseCode
                    httpStatus = statusCode
                    ttfbMs = SystemClock.elapsedRealtime() - targetStartedAt
                    if (statusCode !in 200..299) {
                        failure = "HTTP_$statusCode"
                    } else {
                        activeConnection.inputStream.use { input ->
                            val buffer = ByteArray(4 * 1024)
                            while (bytesRead < 16 * 1024) {
                                val count = input.read(
                                    buffer,
                                    0,
                                    minOf(buffer.size, 16 * 1024 - bytesRead)
                                )
                                if (count < 0) break
                                if (count > 0) bytesRead += count
                            }
                        }
                        if (bytesRead == 16 * 1024) {
                            DiagnosticLogger.record(
                                category = "ACTIVE",
                                event = "ACTIVE_CORE_SMOKE_TEST_PASSED",
                                module = "GoatVpnService",
                                fields = mapOf(
                                    "configId" to configId,
                                    "engine" to if (isHiddifyEngineActive()) "HIDDIFY" else activeEngine.name,
                                    "target" to target,
                                    "bytesRead" to bytesRead,
                                    "httpStatus" to httpStatus,
                                    "ttfbMs" to ttfbMs,
                                    "elapsedMs" to (SystemClock.elapsedRealtime() - targetStartedAt),
                                    "networkHandle" to vpnNetwork.networkHandle
                                )
                            )
                            successfulTargets += target
                        } else {
                            failure = "INCOMPLETE_BODY_$bytesRead/16384"
                        }
                    }
                } catch (error: Exception) {
                    failureKind = when (error) {
                        is java.net.UnknownHostException -> "DNS_FAILURE"
                        is java.net.SocketTimeoutException -> "NETWORK_TIMEOUT"
                        is java.net.ConnectException -> "NETWORK_CONNECT_FAILURE"
                        is java.net.NoRouteToHostException -> "NETWORK_ROUTE_FAILURE"
                        is SecurityException -> "SOCKET_BINDING_PERMISSION"
                        else -> "HTTPS_SMOKE_EXCEPTION"
                    }
                    failure = error.javaClass.simpleName + ": " + error.message.orEmpty()
                } finally {
                    runCatching { connection?.disconnect() }
                }
                if (target in successfulTargets) continue
                failures += "$target=$failureKind:$failure"
                DiagnosticLogger.record(
                    category = "ACTIVE",
                    event = "ACTIVE_CORE_SMOKE_TARGET_FAILED",
                    level = "WARN",
                    module = "GoatVpnService",
                    fields = mapOf(
                        "configId" to configId,
                        "engine" to if (isHiddifyEngineActive()) "HIDDIFY" else activeEngine.name,
                        "target" to target,
                        "bytesRead" to bytesRead,
                        "httpStatus" to httpStatus,
                        "ttfbMs" to ttfbMs,
                        "elapsedMs" to (SystemClock.elapsedRealtime() - targetStartedAt),
                        "failureKind" to failureKind,
                        "reason" to failure,
                        "networkHandle" to vpnNetwork.networkHandle,
                        "vpnInterface" to vpnLinkProperties?.interfaceName,
                        "vpnDnsServers" to vpnDnsServers
                    )
                )
            }

            if (successfulTargets.isNotEmpty()) {
                val failedTargets = targets.map { it.first }.filterNot { it in successfulTargets }
                DiagnosticLogger.record(
                    category = "ACTIVE",
                    event = "ACTIVE_CORE_SMOKE_TEST_SUMMARY",
                    module = "GoatVpnService",
                    fields = mapOf(
                        "configId" to configId,
                        "engine" to if (isHiddifyEngineActive()) "HIDDIFY" else activeEngine.name,
                        "status" to if (failedTargets.isEmpty()) "PASS" else "PASS_PARTIAL",
                        "successfulTargets" to successfulTargets,
                        "failedTargets" to failedTargets,
                        "failureDetails" to failures,
                        "networkHandle" to vpnNetwork.networkHandle
                    )
                )
                return@withContext true
            }

            DiagnosticLogger.record(
                category = "ACTIVE",
                event = "ACTIVE_CORE_SMOKE_TEST_FAILED",
                level = "ERROR",
                module = "GoatVpnService",
                message = failures.joinToString("; "),
                fields = mapOf(
                    "configId" to configId,
                    "engine" to if (isHiddifyEngineActive()) "HIDDIFY" else activeEngine.name,
                    "networkHandle" to vpnNetwork.networkHandle,
                    "vpnInterface" to vpnLinkProperties?.interfaceName,
                    "vpnDnsServers" to vpnDnsServers
                )
            )
            false
        }

    private fun isXrayRunning(): Boolean {
        val response = invokeLibXray(
            method = "getXrayState"
        )

        val data = response.optJSONObject("data")
            ?: throw IllegalStateException(
                "Missing Xray state response"
            )

        return data.optBoolean("running", false)
    }

    /**
     * Returns true/false when the main Core state is known, or null when
     * LibXray cannot report it. Unknown must never be treated as a confirmed
     * Core stop because that could trigger an unnecessary switch.
     */
    suspend fun isMainCoreRunning(): Boolean? = xrayStatsMutex.withLock {
        if (!connectionStarted) return@withLock false
        if (hiddifyEngineSession?.currentProfileId() != null) {
            return@withLock !hiddifyCoreStoppedByCallback && hiddifyPlatformInterface?.isTunEstablished == true
        }
        if (tunInterface == null) return@withLock false

        runCatching {
            isCoreRunning(activeEngine)
        }.onFailure { error ->
            Log.w("GoatVPN", "MAIN_CORE_STATE_UNKNOWN engine=$activeEngine", error)
        }.getOrNull()
    }

    /**
     * Wait until the live Core is running and its TUN counters can be read.
     * A running native process alone is not proof that the VPN data plane is ready.
     */
    suspend fun awaitActiveTunnelReady(timeoutMs: Long = 8_000L): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
        var lastCoreState: Boolean? = null
        var lastTunCountersAvailable = false

        do {
            if (!activeConfigId.isNullOrBlank() && hiddifyEngineSession?.currentProfileId() != null) {
                lastCoreState = isHiddifyEngineActive()
                if (lastCoreState == true && verifyActiveCoreDataPlane(activeConfigId!!)) {
                    DiagnosticLogger.record(
                        category = "VPN", event = "HIDDIFY_ACTIVE_TUNNEL_READY",
                        module = "GoatVpnService",
                        fields = mapOf("activeId" to activeConfigId, "tunEstablished" to true, "httpsVerified" to true)
                    )
                    return true
                }
            } else if (!activeConfigId.isNullOrBlank() && tunInterface != null) {
                lastCoreState = isMainCoreRunning()
                val snapshot = captureActiveTunnelTrafficSnapshot()
                lastTunCountersAvailable =
                    snapshot?.tunDownloadCounterAvailable == true &&
                        snapshot.tunUploadCounterAvailable

                if (lastCoreState == true && lastTunCountersAvailable) {
                    Log.i(
                        "GoatVPN",
                        "ACTIVE_TUNNEL_READY active=$activeConfigId " +
                            "tunCountersAvailable=true"
                    )
                    DiagnosticLogger.record(
                        category = "VPN",
                        event = "ACTIVE_TUNNEL_READY",
                        module = "GoatVpnService",
                        fields = mapOf(
                            "activeId" to activeConfigId,
                            "coreRunning" to true,
                            "tunCountersAvailable" to true
                        )
                    )
                    return true
                }
            }

            if (SystemClock.elapsedRealtime() >= deadline) break
            delay(250L)
        } while (true)

        Log.w(
            "GoatVPN",
            "ACTIVE_TUNNEL_READY_TIMEOUT active=$activeConfigId " +
                "coreRunning=$lastCoreState tunCountersAvailable=$lastTunCountersAvailable " +
                "timeoutMs=$timeoutMs"
        )
        DiagnosticLogger.record(
            category = "VPN",
            event = "ACTIVE_TUNNEL_READY_TIMEOUT",
            level = "WARN",
            module = "GoatVpnService",
            fields = mapOf(
                "activeId" to activeConfigId,
                "coreRunning" to lastCoreState,
                "tunCountersAvailable" to lastTunCountersAvailable,
                "timeoutMs" to timeoutMs
            )
        )
        return false
    }

    /**
     * Takes an atomic snapshot of the main Core counters around an Active Health
     * request. The TUN inbound and Xray outbound counters are independent
     * observation points for confirming that the request crossed the VPN path.
     */
    suspend fun captureActiveTunnelTrafficSnapshot(): ActiveTunnelTrafficSnapshot? =
        xrayStatsMutex.withLock {
            if (!connectionStarted || tunInterface == null || activeConfigId.isNullOrBlank()) {
                return@withLock null
            }

            val snapshot = runCatching {
                getActiveCoreTrafficSnapshot()
            }.onFailure { error ->
                Log.w("GoatVPN", "ACTIVE_TUNNEL_METRICS_SNAPSHOT_FAILED engine=$activeEngine", error)
            }.getOrNull() ?: return@withLock null

            ActiveTunnelTrafficSnapshot(
                tunDownloadBytes = snapshot.tunDownloadBytes,
                tunUploadBytes = snapshot.tunUploadBytes,
                outboundDownloadBytes = snapshot.downloadBytes,
                outboundUploadBytes = snapshot.uploadBytes,
                tunDownloadCounterAvailable = snapshot.tunDownloadCounterAvailable,
                tunUploadCounterAvailable = snapshot.tunUploadCounterAvailable,
                capturedAtElapsedMs = SystemClock.elapsedRealtime()
            )
        }

    private fun stopXrayStrict() {
        invokeLibXray(method = "stopXray")
    }

    /**
     * Best-effort shutdown with an authoritative postcondition check.
     * A swallowed stop exception must never be treated as proof that the
     * previous Core is gone; starting a rollback Core on top of it is unsafe.
     */
    private fun stopXraySafely(): Boolean {
        val wasRunning = try {
            isXrayRunning()
        } catch (error: Exception) {
            Log.e("GoatVPN", "XRAY_STOP_STATE_UNKNOWN; attemptingStrictStop=true", error)
            null
        }

        if (wasRunning == false) return true

        try {
            stopXrayStrict()
        } catch (error: Exception) {
            Log.e("GoatVPN", "XRAY_STOP_CALL_FAILED; verifyingActualState=true", error)
        }

        val stopped = try {
            !isXrayRunning()
        } catch (error: Exception) {
            Log.e("GoatVPN", "XRAY_STOP_VERIFY_FAILED", error)
            false
        }

        if (!stopped) {
            Log.e("GoatVPN", "XRAY_STOP_NOT_CONFIRMED; refusingToStartAnotherCore=true")
        }
        return stopped
    }

    // ---------------------------------------------------------
    // VPN routes
    // ---------------------------------------------------------

    private fun addIpv4RoutesBypassingLan(builder: Builder) {
        val addressSpaceEnd = 1L shl 32

        val excludedRanges = listOf(
            // "This network", loopback, private LAN, link-local, multicast
            // and reserved address space must never be forwarded into Xray.
            0x00000000L..0x00FFFFFFL,
            0x0A000000L..0x0AFFFFFFL,
            0x7F000000L..0x7FFFFFFFL,
            0xA9FE0000L..0xA9FEFFFFL,
            0xAC100000L..0xAC1FFFFFL,
            0xC0A80000L..0xC0A8FFFFL,
            0xE0000000L..0xEFFFFFFFL,
            0xF0000000L..0xFFFFFFFFL
        ).sortedBy { it.first }

        var current = 0L
        var routeCount = 0

        for (excluded in excludedRanges) {
            val excludedStart = excluded.first
            val excludedEnd = excluded.last + 1L

            if (current < excludedStart) {
                routeCount += addIpv4Range(
                    builder,
                    current,
                    excludedStart
                )
            }

            current = excludedEnd
        }

        if (current < addressSpaceEnd) {
            routeCount += addIpv4Range(
                builder,
                current,
                addressSpaceEnd
            )
        }

        Log.i(
            "GoatVPN",
            "LAN_BYPASS_ROUTES_ADDED=$routeCount"
        )
    }

    private fun addIpv4Range(
        builder: Builder,
        start: Long,
        endExclusive: Long
    ): Int {

        var current = start
        var count = 0

        while (current < endExclusive) {
            val alignmentSize =
                if (current == 0L) {
                    1L shl 32
                } else {
                    java.lang.Long.lowestOneBit(current)
                }

            val remaining = endExclusive - current

            val maximumBlockSize =
                java.lang.Long.highestOneBit(remaining)

            val blockSize = minOf(
                alignmentSize,
                maximumBlockSize
            )

            val prefixLength =
                32 - java.lang.Long.numberOfTrailingZeros(blockSize)

            val ip = ipv4ToString(current)

            builder.addRoute(
                ip,
                prefixLength
            )

            Log.d(
                "GoatVPN",
                "LAN_BYPASS_ROUTE=$ip/$prefixLength"
            )

            current += blockSize
            count++
        }

        return count
    }

    private fun ipv4ToString(ip: Long): String {
        return "${(ip shr 24) and 0xFF}." +
            "${(ip shr 16) and 0xFF}." +
            "${(ip shr 8) and 0xFF}." +
            "${ip and 0xFF}"
    }

    // ---------------------------------------------------------
    // IPv6 routes
    // ---------------------------------------------------------

    private fun addIpv6RoutesBypassingLan(builder: Builder) {

        val zero = BigInteger.ZERO
        val one = BigInteger.ONE
        val addressSpaceEnd = one.shiftLeft(128)

        fun prefixStart(hexPrefix: String): BigInteger {
            return BigInteger(hexPrefix, 16).shiftLeft(112)
        }

        val excludedRanges = listOf(
            zero to one,
            one to BigInteger.valueOf(2L),

            // Unique Local Addresses: fc00::/7
            prefixStart("fc00") to prefixStart("fe00"),

            // Link-local: fe80::/10
            prefixStart("fe80") to prefixStart("fec0"),

            // Deprecated site-local: fec0::/10
            prefixStart("fec0") to prefixStart("ff00"),

            // Multicast: ff00::/8
            prefixStart("ff00") to addressSpaceEnd
        ).sortedBy { it.first }

        var current = zero
        var routeCount = 0

        for ((excludedStart, excludedEnd) in excludedRanges) {

            if (current < excludedStart) {
                routeCount += addIpv6Range(
                    builder,
                    current,
                    excludedStart
                )
            }

            if (current < excludedEnd) {
                current = excludedEnd
            }
        }

        if (current < addressSpaceEnd) {
            routeCount += addIpv6Range(
                builder,
                current,
                addressSpaceEnd
            )
        }

        Log.i(
            "GoatVPN",
            "IPV6_LAN_BYPASS_ROUTES_ADDED=$routeCount"
        )
    }

    private fun addIpv6Range(
        builder: Builder,
        start: BigInteger,
        endExclusive: BigInteger
    ): Int {

        var current = start
        var count = 0

        val one = BigInteger.ONE

        while (current < endExclusive) {

            val alignmentSize =
                if (current.signum() == 0) {
                    one.shiftLeft(128)
                } else {
                    one.shiftLeft(current.lowestSetBit)
                }

            val remaining = endExclusive.subtract(current)

            val maximumBlockSize = one.shiftLeft(
                remaining.bitLength() - 1
            )

            val blockSize =
                if (alignmentSize <= maximumBlockSize) {
                    alignmentSize
                } else {
                    maximumBlockSize
                }

            val prefixLength =
                128 - (blockSize.bitLength() - 1)

            val ip = ipv6ToString(current)

            builder.addRoute(
                ip,
                prefixLength
            )

            Log.d(
                "GoatVPN",
                "IPV6_ROUTE=$ip/$prefixLength"
            )

            current = current.add(blockSize)
            count++
        }

        return count
    }

    private fun ipv6ToString(ip: BigInteger): String {

        val bytes = ByteArray(16)
        val raw = ip.toByteArray()

        val sourceOffset =
            if (raw.size > bytes.size) {
                raw.size - bytes.size
            } else {
                0
            }

        val length = minOf(
            raw.size,
            bytes.size
        )

        val destinationOffset = bytes.size - length

        System.arraycopy(
            raw,
            sourceOffset,
            bytes,
            destinationOffset,
            length
        )

        return InetAddress.getByAddress(bytes).hostAddress
            ?: throw IllegalStateException("Unable to convert IPv6 address")
    }

    private fun physicalNetworkDiagnosticSnapshot(): Map<String, Any?> {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = manager.activeNetwork
        val preferred = preferredPhysicalNetwork
        fun describe(network: Network?): Map<String, Any?> {
            if (network == null) return mapOf("available" to false)
            val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
            val link = runCatching { manager.getLinkProperties(network) }.getOrNull()
            val transports = mutableListOf<String>()
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) transports += "CELLULAR"
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) transports += "WIFI"
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) transports += "ETHERNET"
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) transports += "VPN"
            return mapOf(
                "available" to true, "networkHandle" to network.networkHandle, "transports" to transports,
                "internet" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true),
                "validated" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true),
                "notVpn" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true),
                "notMetered" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true),
                "notRoaming" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) == true),
                "downstreamKbps" to caps?.linkDownstreamBandwidthKbps,
                "upstreamKbps" to caps?.linkUpstreamBandwidthKbps,
                "interfaceName" to link?.interfaceName,
                "dnsServers" to link?.dnsServers?.mapNotNull { it.hostAddress },
                "linkAddressCount" to link?.linkAddresses?.size,
                "routeCount" to link?.routes?.size,
                "proxyConfigured" to (link?.httpProxy != null)
            )
        }
        val physicalNetworks = manager.allNetworks.mapNotNull { network ->
            val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull() ?: return@mapNotNull null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            describe(network)
        }
        return mapOf(
            "activeNetwork" to describe(active),
            "preferredPhysicalNetwork" to describe(preferred),
            "physicalNetworkCount" to physicalNetworks.size,
            "physicalNetworks" to physicalNetworks
        )
    }

    // ---------------------------------------------------------
    // ساخت TUN
    // ---------------------------------------------------------

    private fun supportsIpv6Tun(): Boolean = runCatching {
        // Match Hiddify's kernel capability check: physical-network IPv6 may be
        // absent while the kernel still supports an IPv6 TUN and can capture it.
        java.net.DatagramSocket(null as java.net.SocketAddress?).use { socket ->
            socket.bind(java.net.InetSocketAddress(java.net.InetAddress.getByName("::1"), 0))
        }
        true
    }.getOrDefault(false)

    private fun createTunInterface(): Boolean {
        val ipv6TunEnabled = supportsIpv6Tun()
        DiagnosticLogger.record("NETWORK", "ANDROID_TUN_CREATE_BEGIN", module = "GoatVpnService",
            fields = mapOf("ipv4Address" to "10.0.0.1/30",
                "ipv6Address" to if (ipv6TunEnabled) "fdfe:dcba:9876::1/126" else null,
                "ipFamilyMode" to "HIDDIFY_DEFAULT_IPV4_CLIENTS_DUAL_STACK_CORE",
                "ipv6CapturedByTun" to ipv6TunEnabled, "clientDnsIpv6Disabled" to true,
                "mtu" to 9000, "dnsServers" to listOf("10.0.0.2"),
                "network" to physicalNetworkDiagnosticSnapshot()))
        val builder = Builder()

        builder.setSession("GoatVPN")
        builder.setMtu(9000)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

        // Both address families belong to the TUN, even when client DNS is
        // IPv4-only. This captures IPv6 literals and prevents physical leakage.
        builder.addAddress("10.0.0.1", 30)
        builder.addRoute("0.0.0.0", 0)
        if (ipv6TunEnabled) {
            builder.addAddress("fdfe:dcba:9876::1", 126)
            builder.addRoute("::", 0)
        }

        // Advertise the TUN's own resolver address. The core intercepts DNS
        // packets and applies its remote/direct groups; public resolvers are
        // never exposed as Android's VPN DNS endpoints.
        builder.addDnsServer("10.0.0.2")

        val preferences = getSharedPreferences(
            "goatvpn_settings",
            Context.MODE_PRIVATE
        )

        val storedSelectedApps = preferences.getStringSet(
            "selected_apps",
            emptySet()
        )?.toSet() ?: emptySet()

        // All processes declared by this package (including :xray_test and
        // :xray_health) share the app UID. Never allow a stale setting to
        // bypass the VPN for GoatVPN itself.
        val selectedApps = storedSelectedApps
            .filterNot { it == packageName }
            .toSet()

        if (selectedApps != storedSelectedApps) {
            preferences.edit()
                .putStringSet("selected_apps", selectedApps)
                .apply()
            Log.w(
                "GoatVPN",
                "SELF_PACKAGE_REMOVED_FROM_VPN_BYPASS package=$packageName"
            )
            DiagnosticLogger.record(
                category = "VPN",
                event = "SELF_PACKAGE_BYPASS_SANITIZED",
                level = "WARN",
                module = "GoatVpnService",
                fields = mapOf("packageName" to packageName)
            )
        }

        // برنامه‌های انتخاب‌شده از VPN خارج می‌شوند.
        // سایر برنامه‌ها از VPN استفاده خواهند کرد.
        if (selectedApps.isNotEmpty()) {
            for (packageName in selectedApps) {
                try {
                    builder.addDisallowedApplication(packageName)

                    Log.d(
                        "GoatVPN",
                        "Disallowed app (bypassed VPN): $packageName"
                    )
                } catch (e: Exception) {
                    Log.e(
                        "GoatVPN",
                        "Failed to exclude app from VPN: $packageName",
                        e
                    )
                }
            }
        }

        tunInterface = builder.establish()
        if (tunInterface != null) updateVpnUnderlyingNetwork(preferredPhysicalNetwork)

        Log.i(
            "GoatVPN",
            "TUN_ESTABLISHED=${tunInterface != null}, FD=${tunInterface?.fd}"
        )
        DiagnosticLogger.record(
            category = "VPN", event = "TUN_ESTABLISHED",
            level = if (tunInterface != null) "INFO" else "ERROR",
            module = "GoatVpnService",
            fields = mapOf(
                "established" to (tunInterface != null),
                "fdAvailable" to (tunInterface?.fd != null),
                "mtu" to 9000,
                "ipv4Enabled" to true,
                "ipv6Enabled" to ipv6TunEnabled,
                "ipv6Blocked" to false,
                "ipv6CapturedByTun" to ipv6TunEnabled,
                "clientDnsIpv6Disabled" to true,
                "ipFamilyMode" to "HIDDIFY_DEFAULT_IPV4_CLIENTS_DUAL_STACK_CORE",
                "excludedAppCount" to selectedApps.size,
                "ipv4Address" to "10.0.0.1/30",
                "ipv6Address" to if (ipv6TunEnabled) "fdfe:dcba:9876::1/126" else null,
                "dnsServers" to listOf("10.0.0.2"),
                "network" to physicalNetworkDiagnosticSnapshot()
            )
        )

        Log.i(
            "GoatVPN",
            "IPV4_TUN_ENABLED=true, IPV6_TUN_ENABLED=$ipv6TunEnabled, IPV6_CAPTURED_BY_TUN=$ipv6TunEnabled, CLIENT_DNS_IPV6_DISABLED=true"
        )

        Log.i(
            "GoatVPN",
            "PER_APP_MODE=SELECTED_APPS_BYPASS_VPN, " +
                "EXCLUDED_APPS=${selectedApps.size}"
        )

        return tunInterface != null
    }

    // ---------------------------------------------------------
    // ساخت کانفیگ Xray
    // ---------------------------------------------------------

    private fun mainCoreLogFile(): java.io.File {
        val file = java.io.File(filesDir, MAIN_CORE_LOG_NAME)
        // Append across core restarts so failed switches stay visible; cap size.
        runCatching { if (file.length() > 2_000_000L) file.delete() }
        return file
    }

    private fun mainCoreAccessLogFile(): java.io.File {
        val file = java.io.File(filesDir, MAIN_CORE_ACCESS_LOG_NAME)
        // Keep a bounded access trail across Core restarts for real app traffic.
        runCatching { if (file.length() > 2_000_000L) file.delete() }
        return file
    }

    private fun createXrayConfig(
        fd: Int,
        outbounds: JSONArray,
        ipFamily: String,
        outboundDnsHosts: JSONObject
    ): String {

        val tunInbound = JSONObject()
            .put("tag", "tun-in")
            .put("port", 0)
            .put("protocol", "tun")
            .put(
                "settings",
                JSONObject()
                    .put("name", "goatvpn")
                    .put("mtu", 9000)
            )
            .put(
                "sniffing",
                JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    .put("routeOnly", true)
            )

        val config = JSONObject()
            .put(
                "env",
                JSONObject().put(
                    "xray.tun.fd",
                    fd.toString()
                )
            )
            .put(
                "log",
                // "info" keeps dispatcher routing lines (e.g. UDP/53 DNS
                // routing) while avoiding the cost of "debug". The file is
                // appended across restarts (capped at 2 MB) and exported with diagnostics.
                JSONObject()
                    .put("loglevel", "info")
                    .put("error", mainCoreLogFile().absolutePath)
                    .put("access", mainCoreAccessLogFile().absolutePath)
                    .put("dnsLog", true)
            )
            .put(
                "inbounds",
                JSONArray().put(tunInbound)
            )
            .put("outbounds", outbounds)
            .put("stats", JSONObject())
            .put(
                "policy",
                JSONObject().put(
                    "system",
                    JSONObject()
                        .put("statsInboundUplink", true)
                        .put("statsInboundDownlink", true)
                        .put("statsOutboundUplink", true)
                        .put("statsOutboundDownlink", true)
                )
            )

        // Keep DNS handling inside the same Xray data plane as application
        // traffic. This prevents raw DNS/UDP packets from depending on remote
        // proxy UDP support and preserves both A and AAAA answers.
        val dns = config.optJSONObject("dns") ?: JSONObject()
        val dnsHosts = dns.optJSONObject("hosts") ?: JSONObject()
        val outboundHostKeys = outboundDnsHosts.keys()
        while (outboundHostKeys.hasNext()) {
            val hostname = outboundHostKeys.next()
            dnsHosts.put(hostname, outboundDnsHosts.get(hostname))
        }
        dns.put("hosts", dnsHosts)
        config.put("dns", dns)
        val preferredProxyTag = runCatching {
            NativeOutboundRoutingPolicy.selectXrayProxyOutbound(outbounds)
        }.getOrNull()
        val appDnsFamily = XrayIpFamilyPolicy.applicationDnsFamily(ipFamily)
        XrayDnsPolicy.apply(
            config, appDnsFamily,
            proxyOutboundTag = preferredProxyTag,
            // Do not resolve DNS-upstream hostnames through Android's physical
            // resolver here. Let Xray resolve them through its own proxy-routed
            // DNS chain (IP-literal Google/Cloudflare bootstrap is already pinned).
            resolveDnsHost = { _, _ -> emptyList() }
        )
        logXrayDnsPolicy(config, appDnsFamily, "generated", ipFamily)

        ensureXrayMetricsPort()?.let { port ->
            config.put(
                "metrics",
                JSONObject().put("listen", "127.0.0.1:" + port)
            )
        }

        return config.toString()
    }

    private fun buildXrayConfig(
        fd: Int,
        shareLink: String,
        ipFamily: String = XrayIpFamilyPolicy.AUTO
    ): String {

        val normalized = SubscriptionTextNormalizer.decode(shareLink)
        val lines = normalized.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        require(lines.isNotEmpty()) { "Xray subscription is empty" }
        val masqueLines = lines.filter { it.substringBefore("://").equals("masque", true) }
        val standardXrayLines = lines.filterNot { it.substringBefore("://").equals("masque", true) }
        val outbounds = if (standardXrayLines.isNotEmpty()) {
            XrayConfigConverter.convertShareLinksToOutbounds(
                links = standardXrayLines.joinToString("\n"),
                logTag = "GoatVPN"
            )
        } else {
            JSONArray()
        }
        masqueLines.forEachIndexed { masqueIndex, line ->
            val native = ExtendedXrayUriParser.parse(line)
                ?: throw IllegalArgumentException("MASQUE URI could not be converted")
            val nativeOutbounds = JSONObject(native).optJSONArray("outbounds")
                ?: throw IllegalArgumentException("MASQUE adapter returned no outbounds")
            for (index in 0 until nativeOutbounds.length()) {
                val outbound = JSONObject(nativeOutbounds.getJSONObject(index).toString())
                outbound.put("tag", "gm-masque-" + masqueIndex + "-" + index)
                outbounds.put(outbound)
            }
        }
        require(outbounds.length() > 0) { "Xray adapter produced no outbounds" }
        val familyResult = XrayIpFamilyPolicy.apply(
            outbounds,
            ipFamily,
            strict = false,
            resolveHost = ::resolveProxyHostOnPhysicalNetwork
        )
        DiagnosticLogger.record(
            category = "DNS",
            event = "XRAY_OUTBOUND_HOSTS_RESOLVED",
            module = "GoatVpnService",
            fields = mapOf(
                "ipFamily" to ipFamily,
                "resolvedHostCount" to familyResult.resolvedHostCount,
                "selectedAddressCount" to familyResult.selectedAddressCount,
                "ipv4AddressCount" to familyResult.ipv4AddressCount,
                "ipv6AddressCount" to familyResult.ipv6AddressCount,
                "ipFamilyPreference" to ipFamily,
                "unresolvedHostCount" to familyResult.unresolvedHostCount
            )
        )

        return createXrayConfig(
            fd = fd,
            outbounds = outbounds,
            ipFamily = ipFamily,
            outboundDnsHosts = familyResult.dnsHosts
        )
    }


    private data class PreparedCoreConfig(
        val engine: CoreEngine,
        val json: String,
        val protocol: String
    )

    private fun prepareCoreConfig(
        fd: Int,
        rawConfig: String,
        ipFamily: String,
        preferredEngine: CoreEngine? = null
    ): PreparedCoreConfig {
        val plan = EngineRoutePlanner.plan(rawConfig)
        val fingerprint = EngineCompatibilityStore.fingerprint(rawConfig)
        val savedCompatibility = EngineCompatibilityStore.getForSelection(this, fingerprint)
        val savedEngine = savedCompatibility?.engine?.let {
            runCatching { CoreEngine.valueOf(it) }.getOrNull()
        }
        val savedEngineCanHandleFormat = plan.format == EngineRoutePlanner.InputFormat.SHARE_LINK ||
            (plan.format == EngineRoutePlanner.InputFormat.XRAY_JSON && savedEngine == CoreEngine.XRAY) ||
            (plan.format == EngineRoutePlanner.InputFormat.SING_BOX_JSON && savedEngine == CoreEngine.SING_BOX) ||
            (plan.format == EngineRoutePlanner.InputFormat.OUTBOUND_ARRAY && savedEngine ==
                if (plan.engine == EngineRoutePlanner.Engine.SING_BOX) CoreEngine.SING_BOX else CoreEngine.XRAY)
        val plannedEngine = if (plan.engine == EngineRoutePlanner.Engine.SING_BOX) CoreEngine.SING_BOX else CoreEngine.XRAY
        val selectedEngine = preferredEngine ?: if (savedEngineCanHandleFormat) savedEngine!! else plannedEngine
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "VPN_ENGINE_SELECTION",
            module = "GoatVpnService",
            fields = mapOf(
                "configFingerprint" to fingerprint,
                "configId" to fingerprint,
                "engine" to selectedEngine.name,
                "plannerEngine" to plannedEngine.name,
                "savedEngine" to savedCompatibility?.engine,
                "compatibilityStatus" to savedCompatibility?.status,
                "selectionSource" to when {
                    preferredEngine != null -> "ROLLBACK_PREFERRED_ENGINE"
                    savedEngineCanHandleFormat -> "PERSISTED_VERIFIED_COMPATIBILITY"
                    else -> "ROUTE_PLANNER"
                },
                "routeReason" to plan.reason,
                "protocol" to plan.protocol,
                "inputFormat" to plan.format.name
            )
        )
        return when (selectedEngine) {
            CoreEngine.SING_BOX -> {
                val json = when (plan.format) {
                    EngineRoutePlanner.InputFormat.SHARE_LINK -> {
                        val subscriptionConfig = SingBoxSubscriptionAdapter.parse(rawConfig, enableIpv6Tun = supportsIpv6Tun())
                            ?: throw IllegalArgumentException("Sing-box adapter could not preserve every share-link entry")
                        val config = JSONObject(subscriptionConfig)
                        val selectedProxyTag = config.optJSONObject("route")?.optString("final")
                            ?.takeIf(String::isNotBlank)
                            ?: throw IllegalArgumentException("Sing-box subscription has no selected proxy route")
                        val pinResult = SingBoxDnsNormalizer.pinProxyHostnames(
                            config,
                            selectedTag = selectedProxyTag,
                            ipFamily = ipFamily,
                            resolveHost = ::resolveProxyHostOnPhysicalNetwork
                        )
                        DiagnosticLogger.record(
                            category = "DNS",
                            event = "SINGBOX_PROXY_HOSTS_PINNED",
                            module = "GoatVpnService",
                            fields = mapOf(
                                "resolvedHostCount" to pinResult.resolvedHostCount,
                                "pinnedAddressCount" to pinResult.pinnedAddressCount,
                                "ipv4AddressCount" to pinResult.ipv4AddressCount,
                                "ipv6AddressCount" to pinResult.ipv6AddressCount,
                                "ipFamilyPreference" to ipFamily,
                                "selectedTag" to selectedProxyTag
                            )
                        )
                        val (selectedDnsEndpoint, dnsSource) = selectMainCoreDnsEndpoint()
                        val bootstrapDnsEndpoint = selectedDnsEndpoint.takeUnless { dnsSource.contains("FALLBACK") }
                        SingBoxDnsNormalizer.normalize(
                            config,
                            remoteDnsDetour = "proxy",
                            bootstrapDnsEndpoint = bootstrapDnsEndpoint,
                            ipFamily = XrayIpFamilyPolicy.applicationDnsFamily(ipFamily),
                            ensureDnsHijack = true,
                            addRemoteDnsWhenMissing = true
                        )
                        Log.i("GoatVPN", "SINGBOX_DNS_BOOTSTRAP_SELECTED endpoint=${bootstrapDnsEndpoint ?: "local-fallback"} source=$dnsSource")
                        logSingBoxDnsSummary(config, "share-link")
                        config.toString()
                    }
                    EngineRoutePlanner.InputFormat.SING_BOX_JSON,
                    EngineRoutePlanner.InputFormat.OUTBOUND_ARRAY -> buildNativeSingBoxVpnConfig(rawConfig, ipFamily)
                    EngineRoutePlanner.InputFormat.XRAY_JSON ->
                        throw IllegalArgumentException("Xray JSON cannot be started by sing-box")
                }
                PreparedCoreConfig(CoreEngine.SING_BOX, json, plan.protocol)
            }
            CoreEngine.XRAY -> {
                val normalized = SubscriptionTextNormalizer.decode(rawConfig).trim()
                val json = when (plan.format) {
                    EngineRoutePlanner.InputFormat.SHARE_LINK -> buildXrayConfig(fd, normalized, ipFamily)
                    EngineRoutePlanner.InputFormat.XRAY_JSON,
                    EngineRoutePlanner.InputFormat.OUTBOUND_ARRAY -> buildNativeXrayVpnConfig(fd, normalized, ipFamily)
                    EngineRoutePlanner.InputFormat.SING_BOX_JSON -> {
                        // During rollback, preserve a previously running Xray
                        // share-link engine even if the new planner now prefers
                        // the sing-box URI adapter for the same link.
                        if (normalized.contains("://") && !normalized.startsWith("{") && !normalized.startsWith("[")) {
                            buildXrayConfig(fd, normalized, ipFamily)
                        } else {
                            buildXrayConfigFromSingBoxShadowsocks(fd, normalized, ipFamily)
                        }
                    }
                }
                PreparedCoreConfig(CoreEngine.XRAY, json, plan.protocol)
            }
        }
    }

    private fun buildNativeSingBoxVpnConfig(rawConfig: String, ipFamily: String): String {
        val normalized = SubscriptionTextNormalizer.decode(rawConfig)
        val adapted = runCatching { SingBoxSubscriptionAdapter.parse(normalized, enableIpv6Tun = supportsIpv6Tun()) }.getOrNull()
            ?: runCatching { ClashYamlParser.parse(normalized) }.getOrNull()
            ?: runCatching { WireGuardConfigParser.parse(normalized) }.getOrNull()
            ?: runCatching { ExtendedSingBoxUriParser.parse(normalized) }.getOrNull()
        val trimmed = (adapted ?: normalized).trim()
        val root = when {
            trimmed.startsWith("[") -> JSONObject().put("outbounds", JSONArray(trimmed))
            trimmed.startsWith("{") -> JSONObject(trimmed)
            else -> throw IllegalArgumentException("Invalid sing-box JSON or supported sing-box input")
        }
        if (root.optString("type").isNotBlank()) {
            val outbound = JSONObject(root.toString())
            root.put("outbounds", JSONArray().put(outbound))
            root.remove("type")
        }
        val outbounds = root.optJSONArray("outbounds") ?: JSONArray()
        val endpoints = root.optJSONArray("endpoints") ?: JSONArray()
        val endpointTagSet = mutableSetOf<String>()
        val outboundTagSet = mutableSetOf<String>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Invalid sing-box outbound at index " + index)
            val type = outbound.optString("type").lowercase()
            if (type.isBlank()) throw IllegalArgumentException("Sing-box outbound has no type at index " + index)
            if (outbound.optString("tag").isBlank()) outbound.put("tag", "gm-native-outbound-" + index)
            val tag = outbound.optString("tag")
            require(outboundTagSet.add(tag)) { "Duplicate sing-box outbound tag: $tag" }
        }
        for (index in 0 until endpoints.length()) {
            val endpoint = endpoints.optJSONObject(index)
                ?: throw IllegalArgumentException("Invalid sing-box endpoint at index " + index)
            if (endpoint.optString("type").isBlank()) {
                throw IllegalArgumentException("Sing-box endpoint has no type at index " + index)
            }
            val tag = endpoint.optString("tag").ifBlank { "gm-native-endpoint-" + index }
            endpoint.put("tag", tag)
            require(tag !in outboundTagSet) { "Sing-box endpoint tag collides with outbound tag: $tag" }
            require(endpointTagSet.add(tag)) { "Duplicate sing-box endpoint tag: $tag" }
        }

        NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds, endpointTagSet)
        var selectedTag = runCatching {
            NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTagSet)
        }.getOrNull()
        if (selectedTag == null && endpointTagSet.isNotEmpty()) {
            val hasDirect = (0 until outbounds.length()).any {
                outbounds.optJSONObject(it)?.optString("type")?.equals("direct", true) == true
            }
            if (!hasDirect) {
                var directTag = "gm-native-direct"
                var directSuffix = 2
                while (directTag in outboundTagSet || directTag in endpointTagSet) {
                    directTag = "gm-native-direct-$directSuffix"
                    directSuffix++
                }
                outbounds.put(JSONObject().put("type", "direct").put("tag", directTag))
                outboundTagSet.add(directTag)
            }
            var selectorTag = "gm-native-endpoint-selector"
            var suffix = 2
            while ((0 until outbounds.length()).any {
                    outbounds.optJSONObject(it)?.optString("tag") == selectorTag
                }
            ) {
                selectorTag = "gm-native-endpoint-selector-$suffix"
                suffix++
            }
            outbounds.put(JSONObject()
                .put("type", "selector")
                .put("tag", selectorTag)
                .put("outbounds", JSONArray().also { tags -> endpointTagSet.forEach { tags.put(it) } })
                .put("default", endpointTagSet.first()))
            NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds, endpointTagSet)
            selectedTag = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTagSet)
        }
        if (selectedTag.isNullOrBlank()) {
            throw IllegalArgumentException("sing-box config has no usable proxy outbound or endpoint")
        }
        root.put("outbounds", outbounds)
        if (endpoints.length() > 0) root.put("endpoints", endpoints)
        // Preserve an explicitly selected proxy selector/urltest when valid.
        // Otherwise use the first usable proxy/endpoint chosen above. A native
        // config must never silently inherit a leading direct outbound.
        val route = root.optJSONObject("route") ?: JSONObject()
        val declaredFinal = route.optString("final")
        val declaredFinalIsOutbound = (0 until outbounds.length()).any { index ->
            outbounds.optJSONObject(index)?.optString("tag") == declaredFinal
        }
        val declaredFinalIsProxy = declaredFinalIsOutbound &&
            NativeOutboundRoutingPolicy.isSingBoxProxyTag(outbounds, declaredFinal, endpointTagSet)
        val effectiveSelectedTag = if (declaredFinalIsProxy) declaredFinal else selectedTag
        NativeOutboundRoutingPolicy.setSingBoxFinal(route, effectiveSelectedTag, outbounds)
        root.put("route", route)

        val pinResult = SingBoxDnsNormalizer.pinProxyHostnames(
            root,
            selectedTag = effectiveSelectedTag,
            ipFamily = ipFamily,
            resolveHost = ::resolveProxyHostOnPhysicalNetwork
        )
        DiagnosticLogger.record(
            category = "DNS",
            event = "SINGBOX_PROXY_HOSTS_PINNED",
            module = "GoatVpnService",
            fields = mapOf(
                "resolvedHostCount" to pinResult.resolvedHostCount,
                "pinnedAddressCount" to pinResult.pinnedAddressCount,
                "ipv4AddressCount" to pinResult.ipv4AddressCount,
                "ipv6AddressCount" to pinResult.ipv6AddressCount,
                "ipFamilyPreference" to ipFamily,
                "selectedTag" to effectiveSelectedTag
            )
        )
        // Run the same 1.14.x DNS migration/bootstrap path for every native
        // sing-box config, not only endpoint-based configs. Previously ordinary
        // native outbounds skipped DNS normalization and TUN DNS hijacking.
        val (selectedDnsEndpoint, dnsSource) = selectMainCoreDnsEndpoint()
        val bootstrapDnsEndpoint = selectedDnsEndpoint.takeUnless { dnsSource.contains("FALLBACK") }
        SingBoxDnsNormalizer.normalize(
            root,
            remoteDnsDetour = effectiveSelectedTag,
            addRemoteDnsWhenMissing = true,
            bootstrapDnsEndpoint = bootstrapDnsEndpoint,
            ipFamily = XrayIpFamilyPolicy.applicationDnsFamily(ipFamily),
            ensureDnsHijack = true
        )
        Log.i("GoatVPN", "SINGBOX_DNS_BOOTSTRAP_SELECTED endpoint=${bootstrapDnsEndpoint ?: "local-fallback"} source=$dnsSource")
        Log.i("GoatVPN", "SINGBOX_NATIVE_DEFAULT_OUTBOUND=$effectiveSelectedTag originalFinal=${declaredFinal.ifBlank { "unset" }}")
        logSingBoxDnsSummary(root, "native")
        return root.toString()
    }

    /**
     * Lossless, deliberately narrow fallback for a single native sing-box
     * Shadowsocks outbound. Hysteria2 and other sing-box-only protocols must
     * never be routed through Xray merely because the sing-box process died.
     */
    private fun buildXrayConfigFromSingBoxShadowsocks(
        fd: Int,
        rawConfig: String,
        ipFamily: String
    ): String {
        val root = JSONObject(rawConfig)
        require((root.optJSONArray("endpoints")?.length() ?: 0) == 0) {
            "Sing-box endpoints cannot be represented by the Shadowsocks Xray fallback"
        }
        val sourceOutbounds = root.optJSONArray("outbounds")
            ?: if (root.optString("type").equals("shadowsocks", true)) {
                JSONArray().put(root)
            } else {
                throw IllegalArgumentException("Sing-box JSON has no outbounds")
            }
        val proxies = (0 until sourceOutbounds.length()).mapNotNull { index ->
            sourceOutbounds.optJSONObject(index)?.takeIf {
                it.optString("type").equals("shadowsocks", true)
            }
        }
        val unsupported = (0 until sourceOutbounds.length()).mapNotNull { index ->
            sourceOutbounds.optJSONObject(index)
        }.filter { outbound ->
            outbound.optString("type").lowercase() !in setOf(
                "shadowsocks", "selector", "urltest", "direct", "block", "dns"
            )
        }
        require(proxies.size == 1 && unsupported.isEmpty()) {
            "Xray fallback requires exactly one Shadowsocks proxy and no unsupported outbound"
        }
        val source = proxies.single()
        require(
            !source.has("plugin") &&
                !source.has("plugin_opts") &&
                !source.has("detour") &&
                !source.has("multiplex") &&
                !source.optBoolean("udp_over_tcp", false) &&
                !source.has("transport") &&
                !source.has("tls")
        ) {
            "This sing-box Shadowsocks outbound uses options that cannot be preserved by Xray"
        }
        val server = source.optString("server").trim()
        val port = source.optInt("server_port", -1)
        val method = source.optString("method").trim()
        val password = source.optString("password")
        require(server.isNotEmpty() && port in 1..65535 && method.isNotEmpty() && password.isNotEmpty()) {
            "Sing-box Shadowsocks outbound is missing server, port, method or password"
        }
        val xrayOutbound = JSONObject()
            .put("tag", source.optString("tag").ifBlank { "gm-fallback-shadowsocks" })
            .put("protocol", "shadowsocks")
            .put(
                "settings",
                JSONObject().put(
                    "servers",
                    JSONArray().put(
                        JSONObject()
                            .put("address", server)
                            .put("port", port)
                            .put("method", method)
                            .put("password", password)
                    )
                )
            )
        val xrayRoot = JSONObject().put("outbounds", JSONArray().put(xrayOutbound))
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "SINGBOX_JSON_SHADOWSOCKS_XRAY_ADAPTATION_READY",
            module = "GoatVpnService",
            fields = mapOf(
                "protocol" to "shadowsocks",
                "outboundCount" to 1,
                "optionsLosslesslyMapped" to true,
                "serverPort" to port
            )
        )
        return buildNativeXrayVpnConfig(fd, xrayRoot.toString(), ipFamily)
    }

    private fun buildNativeXrayVpnConfig(
        fd: Int,
        rawConfig: String,
        ipFamily: String
    ): String {
        val normalized = SubscriptionTextNormalizer.decode(rawConfig)
        val adapted = runCatching { ExtendedXrayUriParser.parse(normalized) }.getOrNull()
            ?: runCatching { ClashYamlParser.parse(normalized) }.getOrNull()
        val trimmed = (adapted ?: normalized).trim()
        val root = when {
            trimmed.startsWith("[") -> JSONObject().put("outbounds", JSONArray(trimmed))
            trimmed.startsWith("{") -> JSONObject(trimmed)
            else -> throw IllegalArgumentException("Invalid Xray JSON or supported Xray input")
        }
        if (root.optString("protocol").isNotBlank()) {
            val outbound = JSONObject(root.toString())
            root.put("outbounds", JSONArray().put(outbound))
            root.remove("protocol")
            root.remove("settings")
            root.remove("streamSettings")
        }
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray JSON has no outbounds")
        val env = root.optJSONObject("env") ?: JSONObject()
        env.put("xray.tun.fd", fd.toString())
        root.put("env", env)
        val originalInbounds = root.optJSONArray("inbounds") ?: JSONArray()
        val originalInboundTags = (0 until originalInbounds.length())
            .mapNotNull { originalInbounds.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .distinct()
        val tunTag = "tun-in"
        val dnsInboundTag = root.optJSONObject("dns")?.optString("tag").orEmpty()
            .ifBlank { XrayDnsPolicy.DEFAULT_DNS_TAG }
        require(dnsInboundTag !in originalInboundTags) {
            "Native Xray DNS inbound tag conflicts with imported inbound: " + dnsInboundTag
        }
        val routing = root.optJSONObject("routing")
        val routingRules = routing?.optJSONArray("rules")
        if (routingRules != null) {
            for (index in 0 until routingRules.length()) {
                val rule = routingRules.optJSONObject(index) ?: continue
                val inboundTags = rule.opt("inboundTag") ?: continue
                val values = when (inboundTags) {
                    is JSONArray -> inboundTags
                    is String -> JSONArray().put(inboundTags)
                    else -> throw IllegalArgumentException("Invalid Xray inboundTag routing rule")
                }
                val mapped = JSONArray()
                for (tagIndex in 0 until values.length()) {
                    val oldTag = values.getString(tagIndex)
                    if (oldTag == dnsInboundTag) {
                        if ((0 until mapped.length()).none { mapped.getString(it) == oldTag }) mapped.put(oldTag)
                        continue
                    }
                    if (oldTag in originalInboundTags) {
                        if ((0 until mapped.length()).none { mapped.getString(it) == tunTag }) mapped.put(tunTag)
                        continue
                    }
                    if (oldTag == "dns" || oldTag == "dns-module") {
                        if ((0 until mapped.length()).none { mapped.getString(it) == dnsInboundTag }) mapped.put(dnsInboundTag)
                        continue
                    }
                    throw IllegalArgumentException("Native Xray route references unknown inbound tag: " + oldTag)
                }
                rule.put("inboundTag", mapped)
            }
        }
        val selectedXrayOutboundTag = NativeOutboundRoutingPolicy.ensureXrayFallback(root, tunTag)
        val nativeOutbounds = root.optJSONArray("outbounds")
            ?: throw IllegalStateException("Native Xray config has no outbounds")
        val familyResult = XrayIpFamilyPolicy.apply(
            nativeOutbounds,
            ipFamily,
            strict = false,
            resolveHost = ::resolveProxyHostOnPhysicalNetwork
        )
        val nativeDns = root.optJSONObject("dns") ?: JSONObject()
        val nativeDnsHosts = nativeDns.optJSONObject("hosts") ?: JSONObject()
        val resolvedHosts = familyResult.dnsHosts
        val resolvedKeys = resolvedHosts.keys()
        while (resolvedKeys.hasNext()) {
            val hostname = resolvedKeys.next()
            if (!nativeDnsHosts.has(hostname)) nativeDnsHosts.put(hostname, resolvedHosts.get(hostname))
        }
        nativeDns.put("hosts", nativeDnsHosts)
        root.put("dns", nativeDns)
        DiagnosticLogger.record(
            category = "DNS",
            event = "XRAY_NATIVE_OUTBOUND_HOSTS_RESOLVED",
            module = "GoatVpnService",
            fields = mapOf(
                "selectedOutbound" to selectedXrayOutboundTag,
                "ipFamily" to ipFamily,
                "resolvedHostCount" to familyResult.resolvedHostCount,
                "selectedAddressCount" to familyResult.selectedAddressCount,
                "ipv4AddressCount" to familyResult.ipv4AddressCount,
                "ipv6AddressCount" to familyResult.ipv6AddressCount,
                "ipFamilyPreference" to ipFamily,
                "unresolvedHostCount" to familyResult.unresolvedHostCount
            )
        )
        val tunInbound = JSONObject()
            .put("tag", tunTag)
            .put("port", 0)
            .put("protocol", "tun")
            .put("settings", JSONObject().put("name", "goatvpn").put("mtu", 1300))
            .put(
                "sniffing",
                JSONObject()
                    .put("enabled", true)
                    .put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                    .put("routeOnly", true)
            )
        root.put("inbounds", JSONArray().put(tunInbound))
        if (!root.has("log")) {
            root.put("log", JSONObject()
                .put("loglevel", "info")
                .put("error", mainCoreLogFile().absolutePath)
                .put("access", mainCoreAccessLogFile().absolutePath)
                .put("dnsLog", true))
        }
        if (!root.has("stats")) root.put("stats", JSONObject())
        if (!root.has("policy")) {
            root.put("policy", JSONObject().put("system", JSONObject()
                .put("statsInboundUplink", true)
                .put("statsInboundDownlink", true)
                .put("statsOutboundUplink", true)
                .put("statsOutboundDownlink", true)))
        }
        val appDnsFamily = XrayIpFamilyPolicy.applicationDnsFamily(ipFamily)
        XrayDnsPolicy.apply(
            root, appDnsFamily,
            proxyOutboundTag = selectedXrayOutboundTag,
            mainInboundTag = tunTag,
            // Do not resolve DNS-upstream hostnames through Android's physical
            // resolver here. Let Xray resolve them through its own proxy-routed
            // DNS chain (IP-literal Google/Cloudflare bootstrap is already pinned).
            resolveDnsHost = { _, _ -> emptyList() }
        )
        logXrayDnsPolicy(root, appDnsFamily, "native", ipFamily)
        ensureXrayMetricsPort()?.let { port ->
            root.put("metrics", JSONObject().put("listen", "127.0.0.1:" + port))
        }
        return root.toString()
    }

    // ---------------------------------------------------------
    // آماده‌سازی TUN برای شروع مستقیم Bootstrap
    // ---------------------------------------------------------

    /**
     * Establishes the VPN TUN without selecting or starting an initial config.
     *
     * Bootstrap will test the local config pool and start the first healthy
     * candidate through switchActiveConfig(). Until that succeeds, the TUN
     * remains established while activeConfigId stays null.
     */
    private fun establishTunForBootstrap() {

        Log.i(
            "GoatVPN",
            "STARTUP_BOOTSTRAP_MODE=true; INITIAL_ACTIVE_SELECTION=DISABLED"
        )

        if (!createTunInterface()) {
            throw IllegalStateException(
                "Failed to create VPN interface"
            )
        }

        val fd = tunInterface?.fd
            ?: throw IllegalStateException(
                "TUN file descriptor is unavailable"
            )

        Log.i(
            "GoatVPN",
            "TUN_READY_FOR_BOOTSTRAP fd=$fd active=null"
        )
    }

    // ---------------------------------------------------------
    // تعویض Active
    // ---------------------------------------------------------

    /**
     * تعویض کانفیگ Active بدون بستن TUN.
     *
     * حالت عادی:
     * 1. وضعیت آخرین تست باید PASS یا SLOW باشد.
     * 2. سرعت آخرین تست باید finite و حداقل 40 KB/s باشد.
     *
     * حالت Bootstrap:
     * 1. فقط با مجوز صریح Scheduler فعال می‌شود.
     * 2. وضعیت باید PASS یا SLOW باشد.
     * 3. سرعت دانلود باید finite و حداقل 40 KB/s باشد.
     *
     * تصمیم درباره آستانه‌های مقایسه Bootstrap
     * فقط در ConfigTestScheduler انجام می‌شود.
     */
    suspend fun switchActiveConfig(
        newConfig: ConfigEntity,
        allowBootstrapSwitch: Boolean = false,
        allowPersistedCandidate: Boolean = false,
        allowFormerActiveAsReserve: Boolean = true,
        persistBootstrapRoles: Boolean = true
    ): Boolean = configSwitchMutex.withLock {
        val switchStartedAt = System.currentTimeMillis()
        DiagnosticLogger.record(
            category = "SWITCH", event = "ACTIVE_SWITCH_REQUESTED",
            module = "GoatVpnService",
            fields = mapOf(
                "oldActiveId" to activeConfigId,
                "candidateId" to newConfig.id,
                "allowBootstrapSwitch" to allowBootstrapSwitch,
                "allowPersistedCandidate" to allowPersistedCandidate,
                "allowFormerActiveAsReserve" to allowFormerActiveAsReserve,
                "vpnReady" to connectionStarted,
                "tunAvailable" to (tunInterface != null)
            )
        )

        if (!connectionStarted || (tunInterface == null && hiddifyPlatformInterface == null)) {
            Log.e("GoatVPN", "Cannot switch config: VPN service/platform adapter is not connected")
            return@withLock false
        }

        if (!isSupportedConfig(newConfig.config)) {
            Log.e(
                "GoatVPN",
                "Unsupported replacement config id=${newConfig.id}"
            )
            return@withLock false
        }

        val latestConfig = configDao.getConfigById(newConfig.id)

        if (latestConfig == null) {
            Log.e(
                "GoatVPN",
                "Cannot switch: config not found id=${newConfig.id}"
            )
            return@withLock false
        }

        val previousBootstrapState = configDao.getBootstrapState()
        val isSavedActiveCandidate =
            allowPersistedCandidate &&
                previousBootstrapState?.activeConfigId == latestConfig.id

        val testStatus = latestConfig.lastOverallTestStatus
        val downloadSpeed = latestConfig.downloadSpeedKbps

        val eligibleStatus =
            testStatus == "PASS" || testStatus == "SLOW"

        // PASS/SLOW status is the eligibility gate. The configured 40 KB/s
        // threshold classifies SLOW; it is not a separate eviction rule here.
        val validSpeed =
            downloadSpeed != null &&
                downloadSpeed.isFinite() &&
                downloadSpeed > 0.0

        val normalEligibility =
            eligibleStatus && validSpeed

        val bootstrapEligibility =
            allowBootstrapSwitch &&
                eligibleStatus &&
                validSpeed

        // A persisted role is not proof of health. The previous build restored
        // an Active that had already failed every sing-box test, then advertised
        // CORE_RUNNING merely because the native process started.
        val persistedCandidateEligibility =
            isSavedActiveCandidate && eligibleStatus && validSpeed

        if (isSavedActiveCandidate && !persistedCandidateEligibility) {
            DiagnosticLogger.record(
                category = "BOOTSTRAP",
                event = "PERSISTED_ACTIVE_RESTORE_REJECTED",
                level = "WARN",
                module = "GoatVpnService",
                fields = mapOf(
                    "configId" to latestConfig.id,
                    "historicalStatus" to testStatus,
                    "historicalDownloadKbps" to downloadSpeed,
                    "reason" to "PERSISTED_ACTIVE_NOT_PASS_OR_SLOW"
                )
            )
        }

        if (
            !normalEligibility &&
            !bootstrapEligibility &&
            !persistedCandidateEligibility
        ) {

            Log.w(
                "GoatVPN",
                "SWITCH_REJECTED_INVALID_CANDIDATE " +
                    "id=${latestConfig.id}, " +
                    "status=$testStatus, " +
                    "download=$downloadSpeed, " +
                    "bootstrapAllowed=$allowBootstrapSwitch, " +
                    "persistedCandidate=$isSavedActiveCandidate, " +
                    "normalEligible=$normalEligibility, " +
                    "bootstrapEligible=$bootstrapEligibility"
            )

            return@withLock false
        }

        val switchMode = when {
            isSavedActiveCandidate -> "PERSISTED_ACTIVE_RESTORE"
            allowBootstrapSwitch -> "BOOTSTRAP"
            else -> "NORMAL"
        }

        // Hiddify is the sole production engine. Return before any legacy
        // TUN-FD, Xray renderer, or sing-box Binder path can be reached.
        return@withLock switchActiveConfigWithHiddify(
            candidate = latestConfig,
            previousBootstrapState = previousBootstrapState,
            allowFormerActiveAsReserve = allowFormerActiveAsReserve,
            persistBootstrapRoles = persistBootstrapRoles,
            switchMode = switchMode,
            switchStartedAt = switchStartedAt
        )

        val ping = latestConfig.probeLatencyMs

        if (isSavedActiveCandidate) {
            Log.i(
                "GoatVPN",
                "PERSISTED_ACTIVE_CANDIDATE_ACCEPTED_PENDING_HEALTH " +
                    "id=${latestConfig.id}, " +
                    "historicalStatus=$testStatus, " +
                    "historicalDownload=$downloadSpeed, " +
                    "historicalPing=$ping, " +
                    "freshHealthCheckRequired=true"
            )
        } else {
            Log.i(
                "GoatVPN",
                "SWITCH_CANDIDATE_VALIDATED " +
                    "mode=$switchMode, " +
                    "id=${latestConfig.id}, " +
                    "status=$testStatus, " +
                    "download=$downloadSpeed, " +
                    "ping=$ping"
            )
        }

        val oldConfig = activeConfig
        val oldEngine = activeEngine

        // Query the actual owning engine before any switch. Unknown state is
        // never treated as a confirmed stop.
        val oldCoreState: Boolean? = if (oldConfig != null) {
            xrayStatsMutex.withLock {
                runCatching { isCoreRunning(oldEngine) }
                    .onFailure { error ->
                        Log.e("GoatVPN", "OLD_CORE_STATE_UNKNOWN engine=$oldEngine id=${oldConfig.id}", error)
                    }
                    .getOrNull()
            }
        } else {
            false
        }

        if (oldCoreState == null) {
            Log.e("GoatVPN", "SWITCH_ABORTED_OLD_CORE_STATE_UNKNOWN old=${oldConfig?.id}")
            return@withLock false
        }
        val oldCoreRunning = oldCoreState

        if (oldConfig?.id == latestConfig.id && oldCoreRunning) {
            Log.d(
                "GoatVPN",
                "Replacement config is already active and Core is running"
            )
            return@withLock true
        }

        val fd = tunInterface?.fd

        if (fd == null) {
            Log.e(
                "GoatVPN",
                "Cannot switch config: TUN FD unavailable"
            )
            return@withLock false
        }

        // Prepare the selected engine's native config before interrupting the
        // currently active data plane. sing-box is preferred by EngineRoutePlanner;
        // Xray is used only for native Xray input or a sing-box adapter gap.
        // Physical IP-family detection is used only to resolve/pin proxy-server
        // bootstrap hostnames on the phone's underlying network. Application DNS
        // always stays dual-stack (A + AAAA), because remote proxy egress may have
        // IPv6 even when the phone's own carrier/Wi-Fi does not.
        val initialIpFamily = withContext(Dispatchers.IO) { selectPhysicalIpFamily() }
        val newPreparedCore = try {
            prepareCoreConfig(
                fd = fd,
                rawConfig = latestConfig.config,
                ipFamily = initialIpFamily
            )
        } catch (error: Exception) {
            Log.e("GoatVPN", "SWITCH_CONFIG_PREPARATION_FAILED id=${latestConfig.id}", error)
            DiagnosticLogger.error(
                category = "ENGINE", event = "ENGINE_CONFIG_PREPARATION_FAILED",
                module = "GoatVpnService", error = error,
                fields = mapOf("configId" to latestConfig.id)
            )
            return@withLock false
        }

        var selectedPreparedCore = newPreparedCore

        // Prepare the previous engine/config rollback before stopping the old core.
        val rollbackPreparedCore = try {
            oldConfig?.let {
                prepareCoreConfig(
                    fd = fd,
                    rawConfig = it.config,
                    ipFamily = initialIpFamily,
                    preferredEngine = oldEngine
                )
            }
        } catch (error: Exception) {
            Log.e(
                "GoatVPN",
                "ROLLBACK_CONFIG_PREPARATION_FAILED id=${oldConfig?.id}; keepingCurrentCore=true",
                error
            )
            return@withLock false
        }

        Log.i(
            "GoatVPN",
            "SWITCH_START mode=$switchMode oldEngine=$oldEngine newEngine=${selectedPreparedCore.engine} " +
                "old=${oldConfig?.id} new=${latestConfig.id}"
        )
        DiagnosticLogger.record(
            category = "ENGINE", event = "ENGINE_ROUTE_SELECTED",
            module = "GoatVpnService",
            fields = mapOf(
                "engine" to selectedPreparedCore.engine,
                "protocol" to selectedPreparedCore.protocol,
                "configId" to latestConfig.id,
                "reason" to EngineRoutePlanner.plan(latestConfig.config).reason
            )
        )

        // Track whether the replacement start was attempted so a stop failure
        // cannot accidentally relabel the still-running old Core as the new one.
        var replacementStartAttempted = false

        xrayStatsMutex.withLock {
            lastRxBytes = null
            lastTxBytes = null
            lastTunRxBytes = null
            lastTunTxBytes = null

            resetHealthTrafficCounters()

            broadcastStats(0L, 0L)

            try {
                if (oldConfig != null && oldCoreRunning) {
                    stopCoreStrict(oldEngine)
                } else if (oldConfig != null) {
                    Log.w(
                        "GoatVPN",
                        "SWITCH_OLD_CORE_ALREADY_STOPPED old=${oldConfig.id}; startingReplacement=true"
                    )
                } else {
                    Log.i(
                        "GoatVPN",
                        "INITIAL_BOOTSTRAP_SWITCH_NO_EXISTING_CORE_TO_STOP"
                    )
                }
                if (oldEngine == CoreEngine.XRAY && selectedPreparedCore.engine == CoreEngine.SING_BOX) {
                    resetXrayDnsResolverSafely()
                }

                replacementStartAttempted = true
                try {
                    startCore(selectedPreparedCore.engine, selectedPreparedCore.json)
                } catch (startError: Exception) {
                    val classification = EngineFailureClassifier.classify(startError)
                    val routePlan = EngineRoutePlanner.plan(latestConfig.config)
                    val fallbackProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "ss", "socks")
                    val protocols = routePlan.protocol.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    val xrayShareLinkCompatible =
                        routePlan.format == EngineRoutePlanner.InputFormat.SHARE_LINK &&
                            protocols.isNotEmpty() && protocols.all { it in fallbackProtocols }
                    val xrayNativeShadowsocksCompatible =
                        routePlan.format == EngineRoutePlanner.InputFormat.SING_BOX_JSON &&
                            protocols == listOf("shadowsocks")
                    val fallbackAllowedForProtocol =
                        xrayShareLinkCompatible || xrayNativeShadowsocksCompatible
                    val canFallbackToXray = selectedPreparedCore.engine == CoreEngine.SING_BOX &&
                        classification.fallbackEligible &&
                        fallbackAllowedForProtocol
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = if (canFallbackToXray) "VPN_SINGBOX_XRAY_FALLBACK_REQUESTED" else "VPN_SINGBOX_FALLBACK_REJECTED",
                        level = if (canFallbackToXray) "WARN" else "ERROR",
                        module = "GoatVpnService",
                        message = classification.evidence,
                        fields = mapOf(
                            "configId" to latestConfig.id,
                            "configFingerprint" to EngineCompatibilityStore.fingerprint(latestConfig.config),
                            "selectedEngine" to selectedPreparedCore.engine.name,
                            "failureKind" to classification.kind.name,
                            "fallbackEligible" to classification.fallbackEligible,
                            "fallbackAllowedForProtocol" to fallbackAllowedForProtocol,
                            "fallbackCompatibilityPath" to when {
                                xrayShareLinkCompatible -> "XRAY_SHARE_LINK_CONVERTER"
                                xrayNativeShadowsocksCompatible -> "SINGBOX_SHADOWSOCKS_NATIVE_ADAPTER"
                                else -> "NONE"
                            },
                            "protocol" to routePlan.protocol
                        ),
                        error = startError
                    )
                    if (!canFallbackToXray) throw startError
                    val xrayPrepared = prepareCoreConfig(
                        fd = fd,
                        rawConfig = latestConfig.config,
                        ipFamily = initialIpFamily,
                        preferredEngine = CoreEngine.XRAY
                    )
                    selectedPreparedCore = xrayPrepared
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "VPN_SINGBOX_XRAY_FALLBACK_STARTING",
                        level = "WARN",
                        module = "GoatVpnService",
                        fields = mapOf(
                            "configId" to latestConfig.id,
                            "configFingerprint" to EngineCompatibilityStore.fingerprint(latestConfig.config),
                            "fallbackEngine" to xrayPrepared.engine.name,
                            "protocol" to xrayPrepared.protocol
                        )
                    )
                    startCore(xrayPrepared.engine, xrayPrepared.json)
                }

                if (!isCoreRunning(selectedPreparedCore.engine)) {
                    throw IllegalStateException(
                        "Replacement " + selectedPreparedCore.engine + " engine is not running"
                    )
                }

                activeConfig = latestConfig
                activeConfigId = latestConfig.id
                activeEngine = selectedPreparedCore.engine
                // A running native process is not enough: verify that a real
                // 16 KiB HTTPS response traverses Android's VPN Network before
                // persisting or publishing this config as Active.
                delay(1_500L)
                if (!verifyActiveCoreDataPlane(latestConfig.id)) {
                    throw IllegalStateException(
                        "Replacement Core started but the VPN data plane failed its HTTPS smoke test"
                    )
                }
                EngineCompatibilityStore.saveVpnRuntimeVerified(
                    context = this@GoatVpnService,
                    fingerprint = EngineCompatibilityStore.fingerprint(latestConfig.config),
                    engine = selectedPreparedCore.engine.name,
                    protocol = selectedPreparedCore.protocol,
                    reason = "PRODUCTION_VPN_RUNTIME_STARTED_AND_HTTPS_DATA_PLANE_VERIFIED"
                )

                /*
                 * Persist the new Active only after the Core is running and the
                 * VPN data plane has completed a real HTTPS transfer.
                 * If the selected config was the previous Reserve, the former
                 * Active becomes Reserve only when the caller permits it.
                 * Recovery from an inconclusive Active Health explicitly opts
                 * out so an unvalidated former Active is never promoted.
                 */
                if (persistBootstrapRoles) {
                    try {
                        val nextReserveId =
                            if (previousBootstrapState?.reserveConfigId == latestConfig.id) {
                                oldConfig?.id.takeIf { allowFormerActiveAsReserve }
                            } else {
                                previousBootstrapState?.reserveConfigId
                                    ?.takeUnless { it == latestConfig.id }
                            }
    
                        configDao.updateBootstrapRoles(
                            activeId = latestConfig.id,
                            reserveId = nextReserveId,
                            updatedAt = System.currentTimeMillis()
                        )
    
                        Log.i(
                            "GoatVPN",
                            "BOOTSTRAP_ROLE_PERSISTED active=${latestConfig.id} " +
                                "reserve=$nextReserveId"
                        )
                    } catch (roleError: Exception) {
                        Log.e(
                            "GoatVPN",
                            "BOOTSTRAP_ROLE_PERSIST_FAILED active=${latestConfig.id}; rollingBackCore=true",
                            roleError
                        )
                        throw IllegalStateException(
                            "Failed to persist Bootstrap roles for Active ${latestConfig.id}",
                            roleError
                        )
                    }
    
    
                }

                broadcastStatus(STATUS_CORE_RUNNING)

                Log.i(
                    "GoatVPN",
                    "SWITCH_SUCCESS mode=$switchMode " +
                        "active=${latestConfig.id}"
                )
                DiagnosticLogger.record(
                    category = "SWITCH", event = "ACTIVE_SWITCH_SUCCEEDED",
                    module = "GoatVpnService",
                    fields = mapOf(
                        "mode" to switchMode,
                        "oldActiveId" to oldConfig?.id,
                        "activeId" to latestConfig.id,
                        "durationMs" to (System.currentTimeMillis() - switchStartedAt)
                    )
                )

                true

            } catch (switchError: Exception) {
                Log.e(
                    "GoatVPN",
                    "SWITCH_FAILED new=${latestConfig.id}",
                    switchError
                )
                DiagnosticLogger.error(
                    category = "SWITCH", event = "ACTIVE_SWITCH_FAILED",
                    module = "GoatVpnService", error = switchError,
                    fields = mapOf(
                        "oldActiveId" to oldConfig?.id,
                        "candidateId" to latestConfig.id,
                        "mode" to switchMode,
                        "durationMs" to (System.currentTimeMillis() - switchStartedAt)
                    )
                )

                val replacementStopped = stopCoreSafely(selectedPreparedCore.engine)
                if (replacementStopped &&
                    selectedPreparedCore.engine == CoreEngine.XRAY &&
                    oldEngine == CoreEngine.SING_BOX
                ) {
                    resetXrayDnsResolverSafely()
                }
                if (!replacementStopped) {
                    // Do not launch the old Core while the failed replacement
                    // may still be alive. Keep the runtime pointer aligned with
                    // the Core that is actually reported as running.
                    val observedCoreRunning = runCatching { isCoreRunning(selectedPreparedCore.engine) }.getOrNull()
                    when (observedCoreRunning) {
                        true -> {
                            val runningConfig = if (replacementStartAttempted) {
                                latestConfig
                            } else {
                                oldConfig?.takeIf { oldCoreRunning }
                            }
                            activeConfig = runningConfig
                            activeConfigId = runningConfig?.id
                            activeEngine = if (replacementStartAttempted) selectedPreparedCore.engine else oldEngine
                        }
                        false, null -> {
                            activeConfig = null
                            activeConfigId = null
                            activeEngine = selectedPreparedCore.engine
                        }
                    }
                    broadcastStatus(STATUS_FAILED)
                    Log.e(
                        "GoatVPN",
                        "ROLLBACK_ABORTED replacementCoreStopUnconfirmed=true " +
                            "observedCoreRunning=$observedCoreRunning runtimeActive=$activeConfigId"
                    )
                    return@withLock false
                }

                if (oldConfig != null) {
                    try {
                        Log.w(
                            "GoatVPN",
                            "ROLLBACK_START id=${oldConfig.id}"
                        )

                        val oldCore = rollbackPreparedCore
                            ?: throw IllegalStateException("Rollback config was not prepared")

                        startCore(oldCore.engine, oldCore.json)

                        if (!isCoreRunning(oldCore.engine)) {
                            throw IllegalStateException(
                                "Rollback " + oldCore.engine + " engine is not running"
                            )
                        }

                        activeConfig = oldConfig
                        activeConfigId = oldConfig.id
                        activeEngine = oldCore.engine

                        if (persistBootstrapRoles) {
                            try {
                                if (previousBootstrapState != null) {
                                    configDao.saveBootstrapState(
                                        previousBootstrapState.copy(
                                            updatedAt = System.currentTimeMillis()
                                        )
                                    )
                                } else {
                                    configDao.updateBootstrapRoles(
                                        activeId = oldConfig.id,
                                        reserveId = null,
                                        updatedAt = System.currentTimeMillis()
                                    )
                                }
                            } catch (roleError: Exception) {
                                Log.e(
                                    "GoatVPN",
                                    "BOOTSTRAP_ROLE_ROLLBACK_PERSIST_FAILED active=${oldConfig.id}",
                                    roleError
                                )
                            }
    
    
                        }

                        Log.i(
                            "GoatVPN",
                            "ROLLBACK_SUCCESS id=${oldConfig.id}"
                        )
                        broadcastStatus(STATUS_CORE_RUNNING)
                        DiagnosticLogger.record(
                            category = "SWITCH", event = "ACTIVE_SWITCH_ROLLBACK_SUCCEEDED",
                            level = "WARN", module = "GoatVpnService",
                            fields = mapOf(
                                "restoredActiveId" to oldConfig.id,
                                "failedCandidateId" to latestConfig.id,
                                "mode" to switchMode
                            )
                        )

                    } catch (rollbackError: Exception) {
                        Log.e(
                            "GoatVPN",
                            "ROLLBACK_FAILED",
                            rollbackError
                        )
                        DiagnosticLogger.error(
                            category = "SWITCH", event = "ACTIVE_SWITCH_ROLLBACK_FAILED",
                            module = "GoatVpnService", error = rollbackError,
                            fields = mapOf(
                                "previousActiveId" to oldConfig.id,
                                "failedCandidateId" to latestConfig.id,
                                "mode" to switchMode
                            )
                        )

                        activeConfig = null
                        activeConfigId = null

                        if (persistBootstrapRoles) {
                            try {
                                configDao.updateBootstrapRoles(
                                    activeId = null,
                                    reserveId = previousBootstrapState?.reserveConfigId,
                                    updatedAt = System.currentTimeMillis()
                                )
                            } catch (roleError: Exception) {
                                Log.e(
                                    "GoatVPN",
                                    "BOOTSTRAP_ROLE_CLEAR_FAILED",
                                    roleError
                                )
                            }
                        }

                        broadcastStatus(STATUS_FAILED)
                    }
                } else {
                    activeConfig = null
                    activeConfigId = null

                    if (persistBootstrapRoles) {
                        try {
                            configDao.updateBootstrapRoles(
                                activeId = null,
                                reserveId = previousBootstrapState?.reserveConfigId,
                                updatedAt = System.currentTimeMillis()
                            )
                        } catch (roleError: Exception) {
                            Log.e(
                                "GoatVPN",
                                "BOOTSTRAP_ROLE_CLEAR_FAILED",
                                roleError
                            )
                        }
                    }

                    Log.w(
                        "GoatVPN",
                        "NO_OLD_ACTIVE_AVAILABLE_AFTER_SWITCH_FAILURE"
                    )
                }

                false
            }
        }
    }

    /** Exclusive Hiddify activation with a verified stop/start/rollback sequence. */
    private suspend fun switchActiveConfigWithHiddify(
        candidate: ConfigEntity,
        previousBootstrapState: com.goatvpn.app.data.BootstrapStateEntity?,
        allowFormerActiveAsReserve: Boolean,
        persistBootstrapRoles: Boolean,
        switchMode: String,
        switchStartedAt: Long
    ): Boolean {
        val session = hiddifyEngineSession ?: return false
        val adapter = hiddifyPlatformInterface ?: return false
        val previousConfig = activeConfig

        if (session.currentProfileId() == candidate.id && adapter.isTunEstablished) {
            return verifyActiveCoreDataPlane(candidate.id)
        }

        DiagnosticLogger.record(
            category = "ENGINE", event = "HIDDIFY_ACTIVE_SWITCH_BEGIN",
            module = "GoatVpnService",
            fields = mapOf(
                "candidateId" to candidate.id, "previousActiveId" to previousConfig?.id,
                "mode" to switchMode, "legacyTunOpen" to (tunInterface?.fileDescriptor?.valid() == true),
                "hiddifyTunOpen" to adapter.isTunEstablished
            )
        )

        try {
            if (session.currentProfileId() != null || adapter.isTunEstablished) {
                stopHiddifyTrafficMonitor()
                session.stopAndClose()
            }
            check(!adapter.isTunEstablished) { "Previous Hiddify TUN remains open; refusing a second TUN" }
            hiddifyCoreStoppedByCallback = false
            session.start(candidate)
            check(adapter.isTunEstablished) { "Hiddify start returned without establishing Android VPN TUN" }
            delay(1_500L)
            check(verifyActiveCoreDataPlane(candidate.id)) {
                "Hiddify Core started but HTTPS data-plane verification failed"
            }

            activeConfig = candidate
            activeConfigId = candidate.id
            EngineCompatibilityStore.saveVpnRuntimeVerified(
                context = this, fingerprint = EngineCompatibilityStore.fingerprint(candidate.config),
                engine = "HIDDIFY", protocol = candidate.protocol,
                reason = "HIDDIFY_CORE_TUN_AND_HTTPS_DATA_PLANE_VERIFIED"
            )
            if (persistBootstrapRoles) {
                val nextReserveId = if (previousBootstrapState?.reserveConfigId == candidate.id) {
                    previousConfig?.id.takeIf { allowFormerActiveAsReserve }
                } else previousBootstrapState?.reserveConfigId?.takeUnless { it == candidate.id }
                configDao.updateBootstrapRoles(
                    activeId = candidate.id, reserveId = nextReserveId,
                    updatedAt = System.currentTimeMillis()
                )
            }
            startStatsMonitoring()
            broadcastStatus(STATUS_CORE_RUNNING)
            DiagnosticLogger.record(
                category = "SWITCH", event = "HIDDIFY_ACTIVE_SWITCH_SUCCEEDED",
                module = "GoatVpnService",
                fields = mapOf(
                    "mode" to switchMode, "previousActiveId" to previousConfig?.id,
                    "activeId" to candidate.id, "tunEstablished" to adapter.isTunEstablished,
                    "durationMs" to (System.currentTimeMillis() - switchStartedAt)
                )
            )
            return true
        } catch (switchError: Exception) {
            Log.e("GoatVPN", "HIDDIFY_ACTIVE_SWITCH_FAILED candidate=${candidate.id}", switchError)
            DiagnosticLogger.error(
                category = "SWITCH", event = "HIDDIFY_ACTIVE_SWITCH_FAILED",
                module = "GoatVpnService", error = switchError,
                fields = mapOf("candidateId" to candidate.id, "previousActiveId" to previousConfig?.id)
            )

            val stopped = try {
                session.stopAndClose()
                !adapter.isTunEstablished
            } catch (stopError: Exception) {
                Log.e("GoatVPN", "HIDDIFY_FAILED_CANDIDATE_STOP_UNCONFIRMED", stopError)
                false
            }
            if (!stopped) {
                activeConfig = null
                activeConfigId = null
                broadcastStatus(STATUS_STOP_FAILED)
                return false
            }

            if (previousConfig != null) {
                try {
                    hiddifyCoreStoppedByCallback = false
                    session.start(previousConfig)
                    check(adapter.isTunEstablished) { "Rollback Hiddify TUN was not established" }
                    delay(1_500L)
                    check(verifyActiveCoreDataPlane(previousConfig.id)) {
                        "Rollback Hiddify profile failed HTTPS data-plane verification"
                    }
                    activeConfig = previousConfig
                    activeConfigId = previousConfig.id
                    startStatsMonitoring()
                    if (persistBootstrapRoles) {
                        if (previousBootstrapState != null) {
                            configDao.saveBootstrapState(previousBootstrapState.copy(updatedAt = System.currentTimeMillis()))
                        } else {
                            configDao.updateBootstrapRoles(
                                activeId = previousConfig.id, reserveId = null,
                                updatedAt = System.currentTimeMillis()
                            )
                        }
                    }
                    broadcastStatus(STATUS_CORE_RUNNING)
                    DiagnosticLogger.record(
                        category = "SWITCH", event = "HIDDIFY_ACTIVE_SWITCH_ROLLBACK_SUCCEEDED",
                        level = "WARN", module = "GoatVpnService",
                        fields = mapOf("restoredActiveId" to previousConfig.id, "failedCandidateId" to candidate.id)
                    )
                } catch (rollbackError: Exception) {
                    Log.e("GoatVPN", "HIDDIFY_ACTIVE_SWITCH_ROLLBACK_FAILED", rollbackError)
                    runCatching { session.stopAndClose() }
                    activeConfig = null
                    activeConfigId = null
                    if (persistBootstrapRoles) runCatching {
                        configDao.updateBootstrapRoles(
                            activeId = null, reserveId = previousBootstrapState?.reserveConfigId,
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                    broadcastStatus(STATUS_FAILED)
                }
            } else {
                activeConfig = null
                activeConfigId = null
                if (persistBootstrapRoles) runCatching {
                    configDao.updateBootstrapRoles(
                        activeId = null, reserveId = previousBootstrapState?.reserveConfigId,
                        updatedAt = System.currentTimeMillis()
                    )
                }
                broadcastStatus(STATUS_FAILED)
            }
            return false
        }
    }

    /** True when production activation is owned by the Hiddify session. */
    fun isHiddifyEngineActive(): Boolean =
        hiddifyEngineSession?.currentProfileId() != null &&
            !hiddifyCoreStoppedByCallback &&
            hiddifyPlatformInterface?.isTunEstablished == true

    /** Re-check the actual Android VPN Network rather than trusting FFI start return. */
    suspend fun verifyHiddifyActiveDataPlane(): Boolean {
        val id = activeConfigId ?: return false
        if (!isHiddifyEngineActive()) return false
        return verifyActiveCoreDataPlane(id)
    }

    /**
     * Stops a failed Active core while keeping the established TUN alive.
     * Bootstrap can then try the next candidate without routing traffic through
     * a config that failed post-switch verification.
     */
    suspend fun clearActiveForRecovery(reason: String): Boolean =
        configSwitchMutex.withLock {
            DiagnosticLogger.record(
                category = "ACTIVE", event = "ACTIVE_CORE_CLEAR_FOR_RECOVERY",
                level = "WARN", module = "GoatVpnService",
                fields = mapOf("activeId" to activeConfigId, "reason" to reason, "tunPreserved" to true)
            )
            if (!connectionStarted || (tunInterface == null && hiddifyPlatformInterface?.isTunEstablished != true)) {
                Log.e("GoatVPN", "CLEAR_ACTIVE_REJECTED reason=VPN_NOT_READY detail=$reason")
                return@withLock false
            }

            if (hiddifyEngineSession?.currentProfileId() != null) {
                val oldId = activeConfigId
                return@withLock try {
                    stopHiddifyTrafficMonitor()
                    hiddifyEngineSession?.stopAndClose()
                    check(hiddifyPlatformInterface?.isTunEstablished != true) {
                        "Hiddify TUN remained open after stop; recovery is unsafe"
                    }
                    val state = configDao.getBootstrapState()
                    configDao.updateBootstrapRoles(
                        activeId = null, reserveId = state?.reserveConfigId,
                        updatedAt = System.currentTimeMillis()
                    )
                    hiddifyCoreStoppedByCallback = true
                    activeConfig = null
                    activeConfigId = null
                    lastRxBytes = null
                    lastTxBytes = null
                    lastTunRxBytes = null
                    lastTunTxBytes = null
                    resetHealthTrafficCounters()
                    broadcastStats(0L, 0L)
                    broadcastStatus(STATUS_STARTING)
                    DiagnosticLogger.record(
                        category = "ACTIVE", event = "HIDDIFY_ACTIVE_CORE_CLEARED_FOR_RECOVERY",
                        level = "WARN", module = "GoatVpnService",
                        fields = mapOf("oldActiveId" to oldId, "reason" to reason, "tunReleased" to true)
                    )
                    true
                } catch (error: Exception) {
                    Log.e("GoatVPN", "HIDDIFY_CLEAR_ACTIVE_FAILED", error)
                    broadcastStatus(STATUS_STOP_FAILED)
                    false
                }
            }

            xrayStatsMutex.withLock {
                val oldId = activeConfigId
                try {
                    if (isCoreRunning(activeEngine)) {
                        stopCoreStrict(activeEngine)
                    }
                } catch (error: Exception) {
                    Log.e("GoatVPN", "CLEAR_ACTIVE_CORE_STOP_ERROR old=$oldId", error)
                    if (!stopCoreSafely(activeEngine)) {
                        Log.e(
                            "GoatVPN",
                            "CLEAR_ACTIVE_ABORTED coreStopUnconfirmed=true old=$oldId"
                        )
                        return@withLock false
                    }
                }

                val coreStopped = runCatching { !isCoreRunning(activeEngine) }.getOrDefault(false)
                if (!coreStopped) {
                    Log.e("GoatVPN", "CLEAR_ACTIVE_ABORTED coreStillRunning=true old=$oldId")
                    return@withLock false
                }

                try {
                    val state = configDao.getBootstrapState()
                    configDao.updateBootstrapRoles(
                        activeId = null,
                        reserveId = state?.reserveConfigId,
                        updatedAt = System.currentTimeMillis()
                    )
                } catch (error: Exception) {
                    Log.e("GoatVPN", "CLEAR_ACTIVE_ROLE_PERSIST_FAILED; runtimeStatePreserved=true", error)
                    return@withLock false
                }

                if (activeEngine == CoreEngine.XRAY) resetXrayDnsResolverSafely()
                activeConfig = null
                activeConfigId = null
                activeEngine = CoreEngine.XRAY
                lastRxBytes = null
                lastTxBytes = null
                lastTunRxBytes = null
                lastTunTxBytes = null
                resetHealthTrafficCounters()
                broadcastStats(0L, 0L)
                broadcastStatus(STATUS_STARTING)
                Log.w("GoatVPN", "ACTIVE_CORE_CLEARED_FOR_RECOVERY old=$oldId reason=$reason tunPreserved=true")
                true
            }
        }

    // ---------------------------------------------------------
    // آمار ترافیک
    // ---------------------------------------------------------

    private fun releaseTunInterface() {
        try {
            tunInterface?.close()
        } catch (e: Exception) {
            Log.e(
                "GoatVPN",
                "Failed to close TUN interface",
                e
            )
        } finally {
            tunInterface = null
        }
    }

    private fun broadcastStats(
        downloadBytes: Long,
        uploadBytes: Long
    ) {
        val duration =
            (SystemClock.elapsedRealtime() - connectionStartTime) / 1000

        val intent = Intent(ACTION_VPN_STATS).apply {
            setPackage(packageName)
            putExtra(EXTRA_DOWNLOAD_SPEED, downloadBytes)
            putExtra(EXTRA_UPLOAD_SPEED, uploadBytes)
            putExtra(EXTRA_TOTAL_USAGE, totalUsage)
            putExtra(EXTRA_DURATION, duration)
        }

        sendBroadcast(intent)
    }

    private fun stopHiddifyTrafficMonitor() {
        hiddifyTrafficMonitor?.stop()
        hiddifyTrafficMonitor = null
    }

    private fun startStatsMonitoring() {
        statsJob?.cancel()
        statsJob = null

        if (hiddifyEngineSession?.currentProfileId() != null) {
            stopHiddifyTrafficMonitor()
            lastRxBytes = null
            lastTxBytes = null
            lastTunRxBytes = null
            lastTunTxBytes = null
            totalUsage = 0L
            connectionStartTime = SystemClock.elapsedRealtime()
            serviceScope.launch { resetHealthTrafficCounters() }
            hiddifyTrafficMonitor = GoatHiddifyTrafficMonitor(this) { downloadBytes, uploadBytes ->
                if (isHiddifyEngineActive()) {
                    synchronized(this) {
                        totalUsage += downloadBytes + uploadBytes
                    }
                    serviceScope.launch {
                        addHealthTraffic(
                            downloadBytes = downloadBytes,
                            uploadBytes = uploadBytes,
                            tunDownloadBytes = 0L,
                            tunUploadBytes = 0L,
                            tunDownloadCounterAvailable = false,
                            tunUploadCounterAvailable = false
                        )
                    }
                    broadcastStats(downloadBytes, uploadBytes)
                }
            }.also { it.start() }
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_TRAFFIC_MONITOR_STARTED",
                module = "GoatVpnService",
                fields = mapOf("api" to "CLASH_WEBSOCKET", "endpoint" to "127.0.0.1:16756/traffic")
            )
            return
        }

        stopHiddifyTrafficMonitor()

        lastRxBytes = null
        lastTxBytes = null
        lastTunRxBytes = null
        lastTunTxBytes = null
        totalUsage = 0L
        connectionStartTime = SystemClock.elapsedRealtime()

        serviceScope.launch {
            resetHealthTrafficCounters()
        }

        statsJob = serviceScope.launch {
            while (true) {
                delay(1000)

                // وقتی هنوز Active نداریم، Xray ممکن است اجرا نشده باشد.
                // در این وضعیت آمارگیری متوقف می‌ماند تا Bootstrap
                // اولین کانفیگ را با موفقیت Active کند.
                if (activeConfigId == null) {
                    lastRxBytes = null
                    lastTxBytes = null
                    lastTunRxBytes = null
                    lastTunTxBytes = null
                    continue
                }

                // A missing metrics port is a monitoring limitation, not a
                // reason to repeatedly throw from the one-second sampler.
                if (activeEngine == CoreEngine.XRAY && xrayMetricsPort == null) {
                    continue
                }
                xrayStatsMutex.withLock {
                    try {
                        val snapshot = getActiveCoreTrafficSnapshot()

                        val previousRx = lastRxBytes
                        val previousTx = lastTxBytes
                        val previousTunRx = lastTunRxBytes
                        val previousTunTx = lastTunTxBytes

                        lastRxBytes = snapshot.downloadBytes
                        lastTxBytes = snapshot.uploadBytes
                        lastTunRxBytes = snapshot.tunDownloadBytes
                        lastTunTxBytes = snapshot.tunUploadBytes

                        if (
                            previousRx == null ||
                            previousTx == null ||
                            previousTunRx == null ||
                            previousTunTx == null
                        ) {
                            Log.d(
                                "GoatVPN",
                                "CORE_STATS_BASELINE engine=$activeEngine " +
                                    "proxyDownload=${snapshot.downloadBytes}, " +
                                    "proxyUpload=${snapshot.uploadBytes}, " +
                                    "tunDownload=${snapshot.tunDownloadBytes}, " +
                                    "tunUpload=${snapshot.tunUploadBytes}"
                            )
                        } else {
                            val downloadDelta =
                                (snapshot.downloadBytes - previousRx)
                                    .coerceAtLeast(0L)

                            val uploadDelta =
                                (snapshot.uploadBytes - previousTx)
                                    .coerceAtLeast(0L)

                            val tunDownloadDelta =
                                (snapshot.tunDownloadBytes - previousTunRx)
                                    .coerceAtLeast(0L)

                            val tunUploadDelta =
                                (snapshot.tunUploadBytes - previousTunTx)
                                    .coerceAtLeast(0L)

                            totalUsage += downloadDelta + uploadDelta

                            addHealthTraffic(
                                downloadBytes = downloadDelta,
                                uploadBytes = uploadDelta,
                                tunDownloadBytes = tunDownloadDelta,
                                tunUploadBytes = tunUploadDelta,
                                tunDownloadCounterAvailable = snapshot.tunDownloadCounterAvailable,
                                tunUploadCounterAvailable = snapshot.tunUploadCounterAvailable
                            )

                            broadcastStats(
                                downloadBytes = downloadDelta,
                                uploadBytes = uploadDelta
                            )
                        }
                    } catch (e: Exception) {
                        Log.e(
                            "GoatVPN",
                            "CORE_STATS_READ_FAILED engine=$activeEngine",
                            e
                        )
                        // Mark this sample unavailable so a partial window
                        // cannot trigger Active Health from incomplete counters.
                        addHealthTraffic(
                            downloadBytes = 0L,
                            uploadBytes = 0L,
                            tunDownloadBytes = 0L,
                            tunUploadBytes = 0L,
                            tunDownloadCounterAvailable = false,
                            tunUploadCounterAvailable = false
                        )
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------
    // شروع سرویس
    // ---------------------------------------------------------

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        if (intent?.action == ACTION_STOP_VPN) {
            Log.i("GoatVPN", "VPN_STOP_REQUEST_RECEIVED")
            DiagnosticLogger.record(
                category = "VPN", event = "VPN_STOP_REQUEST_RECEIVED",
                module = "GoatVpnService", fields = mapOf("startId" to startId)
            )
            requestGracefulShutdown(startId)
            return START_NOT_STICKY
        }

        val notificationBuilder =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                Notification.Builder(this)
            }

        val notification = notificationBuilder
            .setContentTitle("GoatVPN")
            .setContentText("Preparing VPN connection...")
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setOngoing(true)
            .build()

        // Only a new service initialization preempts VPN-off maintenance.
        // Repeated start commands for an already-running VPN must not cancel
        // an in-flight Active/Reserve health cycle.
        if (!connectionStarted) {
            DiagnosticLogger.record(
                category = "VPN", event = "VPN_START_REQUEST_RECEIVED",
                module = "GoatVpnService", fields = mapOf("startId" to startId)
            )
            ProcessTestGate.preemptAll("FOREGROUND_VPN_START_REQUESTED")
        }

        startForeground(
            NOTIFICATION_ID,
            notification
        )

        // Restore the actual service state on repeated start commands. A stale
        // Activity must not downgrade a working tunnel to STARTING.
        val reportedStatus = if (
            connectionStarted &&
            !activeConfigId.isNullOrBlank()
        ) {
            (if (hiddifyEngineSession?.currentProfileId() != null) {
                hiddifyPlatformInterface?.isTunEstablished == true
            } else {
                runCatching { isCoreRunning(activeEngine) }
                    .onFailure { error ->
                        Log.w("GoatVPN", "REPEATED_START_CORE_STATE_UNKNOWN engine=$activeEngine", error)
                    }
                    .getOrDefault(currentStatus == STATUS_CORE_RUNNING)
            }).let { running ->
                    if (running) STATUS_CORE_RUNNING else STATUS_STARTING
                }
        } else {
            STATUS_STARTING
        }
        broadcastStatus(reportedStatus)

        if (!connectionStarted) {
            connectionStarted = true

            serviceScope.launch {
                try {
                    val repository = ConfigRepository(applicationContext)

                    configRepository = repository

                    val testClient = XrayTestClient(
                        applicationContext
                    ) { ready ->
                        Log.i(
                            "GoatVPN",
                            "TEST_SERVICE_READY=$ready"
                        )
                    }

                    xrayTestClient = testClient

                    // Hiddify creates the VPN TUN only after receiving the selected profile.
                    check(tunInterface == null) { "Legacy TUN must remain closed during Hiddify migration" }
                    DiagnosticLogger.record(
                        category = "ENGINE", event = "HIDDIFY_BOOTSTRAP_READY_WITHOUT_LEGACY_TUN",
                        module = "GoatVpnService",
                        fields = mapOf("platformAttached" to (hiddifyPlatformInterface != null))
                    )

                    val persistedState = repository.getBootstrapState()
                    DiagnosticLogger.record(
                        category = "BOOTSTRAP", event = "PERSISTED_BOOTSTRAP_ROLES_LOADED",
                        module = "GoatVpnService",
                        fields = mapOf(
                            "activeId" to persistedState.activeConfigId,
                            "reserveId" to persistedState.reserveConfigId,
                            "poolCount" to repository.getConfigCount()
                        )
                    )
                    val persistedActiveId = persistedState.activeConfigId
                    val persistedActive = repository.getActiveConfig()

                    if (persistedActive != null) {
                        val restored = switchActiveConfig(
                            newConfig = persistedActive,
                            allowPersistedCandidate = true
                        )

                        Log.i(
                            "GoatVPN",
                            "PERSISTED_ACTIVE_RESTORE_RESULT " +
                                "id=${persistedActive.id} restored=$restored"
                        )
                    } else if (!persistedActiveId.isNullOrBlank()) {
                        Log.w(
                            "GoatVPN",
                            "PERSISTED_ACTIVE_MISSING_FROM_POOL id=$persistedActiveId"
                        )
                        val survivingReserveId =
                            persistedState.reserveConfigId?.takeIf {
                                configDao.getConfigById(it) != null
                            }

                        configDao.updateBootstrapRoles(
                            activeId = null,
                            reserveId = survivingReserveId,
                            updatedAt = System.currentTimeMillis()
                        )
                    }

                    // A successful persisted-Active restore already emitted CORE_RUNNING
                    // from switchActiveConfig(). Do not overwrite that live state with
                    // STARTING after the restore has completed.
                    if (activeConfigId.isNullOrBlank() || currentStatus != STATUS_CORE_RUNNING) {
                        broadcastStatus(STATUS_STARTING)
                    }

                    startStatsMonitoring()

                    Log.i(
                        "GoatVPN",
                        "VPN_TUN_ESTABLISHED initialActive=$activeConfigId"
                    )

                    logDatabaseConfigReport()

                    val scheduler = ConfigTestScheduler(
                        service = this@GoatVpnService,
                        dao = configDao,
                        repository = repository,
                        testClient = testClient
                    )

                    configTestScheduler = scheduler

                    scheduler.start()

                    Log.i(
                        "GoatVPN",
                        "CONFIG_TEST_SCHEDULER_STARTED"
                    )

                    // اگر Active ذخیره‌شده بازیابی نشده باشد، Bootstrap اولیه اجرا می‌شود.
                    // در صورت بازیابی، Health Monitor سبک آن را بررسی می‌کند و فقط
                    // در صورت شکست Probe همراه با Direct سالم، Full Test اجرا می‌شود.
                    if (activeConfigId == null) {
                        scheduler.startBootstrapWithoutActive(
                            reason = "APP_STARTUP_BOOTSTRAP"
                        )

                        Log.i(
                            "GoatVPN",
                            "INITIAL_BOOTSTRAP_WITHOUT_ACTIVE_REQUESTED"
                        )
                    } else {
                        Log.i(
                            "GoatVPN",
                            "PERSISTED_ACTIVE_RESTORED_PENDING_LIGHTWEIGHT_PROBE active=$activeConfigId"
                        )
                    }

                    val runningNotificationBuilder =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            Notification.Builder(
                                this@GoatVpnService,
                                CHANNEL_ID
                            )
                        } else {
                            Notification.Builder(this@GoatVpnService)
                        }

                    val runningNotification =
                        runningNotificationBuilder
                            .setContentTitle("GoatVPN")
                            .setContentText(
                                if (activeConfigId == null) {
                                    "First connection may take longer while a working server is selected..."
                                } else {
                                    "Restoring and checking your saved connection..."
                                }
                            )
                            .setSmallIcon(
                                android.R.drawable.ic_lock_lock
                            )
                            .setOngoing(true)
                            .build()

                    val manager = getSystemService(
                        NotificationManager::class.java
                    )

                    manager.notify(
                        NOTIFICATION_ID,
                        runningNotification
                    )

                    Log.i(
                        "GoatVPN",
                        "VPN_SERVICE_INITIALIZATION_COMPLETED " +
                            "active=$activeConfigId, " +
                            "bootstrapRequired=true"
                    )

                } catch (e: CancellationException) {
                    throw e

                } catch (e: Exception) {
                    broadcastStatus(STATUS_FAILED)

                    Log.e(
                        "GoatVPN",
                        "VPN connection failed due to infrastructure/setup error",
                        e
                    )

                    val schedulerToStop = configTestScheduler
                    schedulerToStop?.stop()
                    configTestScheduler = null

                    xrayTestClient?.disconnect()
                    xrayTestClient = null

                    val schedulerStopped = try {
                        withTimeoutOrNull(2_500L) {
                            schedulerToStop?.awaitStopped()
                            true
                        } ?: false
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (shutdownError: Exception) {
                        Log.e("GoatVPN", "STARTUP_FAILURE_SCHEDULER_JOIN_FAILED", shutdownError)
                        false
                    }

                    val engineAtFailure = activeEngine
                    val coreStopped = if (schedulerStopped) {
                        stopCoreSafely(engineAtFailure)
                    } else {
                        Log.e(
                            "GoatVPN",
                            "STARTUP_FAILURE_SCHEDULER_STILL_RUNNING; skippingConcurrentCoreStop=true"
                        )
                        false
                    }
                    if (coreStopped) {
                        resetXrayDnsResolverSafely()
                        releaseTunInterface()
                        activeConfig = null
                        activeConfigId = null
                        activeEngine = CoreEngine.XRAY
                        connectionStarted = false
                        stopSelf()
                    } else {
                        // Keep this service alive so the native Core retains
                        // its DialerController/protect callback and can be
                        // stopped by a later recovery attempt. Do not clear the
                        // runtime identity or release its TUN underneath it.
                        Log.e(
                            "GoatVPN",
                            "VPN_START_FAILURE_CLEANUP_UNCONFIRMED; serviceRetained=true"
                        )
                    }
                }
            }
        }

        // If Android reclaims this foreground VPN process, ask it to
        // recreate the service so the TUN/Core can be rebuilt from persisted roles.
        // Explicit user disconnect still returns START_NOT_STICKY above.
        return START_STICKY
    }

    // ---------------------------------------------------------
    // Controlled VPN shutdown
    // ---------------------------------------------------------

    private fun requestGracefulShutdown(startId: Int) {
        if (shutdownCompleted) {
            stopSelf()
            return
        }
        if (shutdownRequested) {
            Log.i("GoatVPN", "VPN_SHUTDOWN_ALREADY_IN_PROGRESS")
            return
        }

        shutdownRequested = true
        broadcastStatus(STATUS_STOPPING)
        DiagnosticLogger.record(
            category = "VPN",
            event = "VPN_GRACEFUL_SHUTDOWN_STARTED",
            module = "GoatVpnService",
            fields = mapOf("startId" to startId, "activeId" to activeConfigId)
        )

        shutdownScope.launch {
            val schedulerToStop = configTestScheduler
            try {
                schedulerToStop?.stop()
                serviceJob.cancel()

                val workersStopped = withTimeoutOrNull(15_000L) {
                    schedulerToStop?.awaitStopped()
                    serviceJob.join()
                    true
                } ?: false

                if (!workersStopped) {
                    shutdownRequested = false
                    Log.e("GoatVPN", "VPN_SHUTDOWN_ABORTED workersStillRunning=true; coreAndTunPreserved=true")
                    DiagnosticLogger.record(
                        category = "VPN", event = "VPN_SHUTDOWN_INCOMPLETE",
                        level = "ERROR", module = "GoatVpnService",
                        fields = mapOf("reason" to "WORKERS_STILL_RUNNING")
                    )
                    broadcastStatus(STATUS_STOP_FAILED)
                    return@launch
                }

                val coreStopped = if (hiddifyEngineSession != null) {
                    runCatching {
                        stopHiddifyTrafficMonitor()
                        hiddifyEngineSession?.stopAndClose()
                        hiddifyPlatformInterface?.isTunEstablished != true
                    }.onFailure { Log.e("GoatVPN", "HIDDIFY_GRACEFUL_SHUTDOWN_FAILED", it) }
                        .getOrDefault(false).also { hiddifyCoreStoppedByCallback = it }
                } else stopCoreSafely(activeEngine)
                if (!coreStopped) {
                    shutdownRequested = false
                    Log.e("GoatVPN", "VPN_SHUTDOWN_ABORTED coreStopUnconfirmed=true; tunAndProtectionPreserved=true")
                    DiagnosticLogger.record(
                        category = "VPN", event = "VPN_SHUTDOWN_INCOMPLETE",
                        level = "ERROR", module = "GoatVpnService",
                        fields = mapOf("reason" to "XRAY_STOP_UNCONFIRMED")
                    )
                    broadcastStatus(STATUS_STOP_FAILED)
                    return@launch
                }

                if (hiddifyEngineSession == null) resetXrayDnsResolverSafely()
                if (activeInstance === this@GoatVpnService) {
                    activeInstance = null
                }
                activeConfig = null
                activeConfigId = null
                activeEngine = CoreEngine.XRAY
                releaseTunInterface()
                connectionStarted = false

                statsJob?.cancel()
                statsJob = null
                configTestScheduler = null
                xrayTestClient?.disconnect()
                xrayTestClient = null
                configRepository = null

                shutdownCompleted = true
                shutdownRequested = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)

                DiagnosticLogger.record(
                    category = "VPN",
                    event = "VPN_GRACEFUL_SHUTDOWN_COMPLETED",
                    module = "GoatVpnService",
                    fields = mapOf("coreStopped" to true, "tunReleased" to (tunInterface == null))
                )
                broadcastStatus(STATUS_DISCONNECTED)
                stopSelf()
            } catch (cancelled: CancellationException) {
                shutdownRequested = false
                Log.w("GoatVPN", "VPN_GRACEFUL_SHUTDOWN_CANCELLED", cancelled)
                broadcastStatus(STATUS_STOP_FAILED)
                throw cancelled
            } catch (error: Exception) {
                shutdownRequested = false
                Log.e("GoatVPN", "VPN_GRACEFUL_SHUTDOWN_FAILED", error)
                DiagnosticLogger.error(
                    category = "VPN", event = "VPN_GRACEFUL_SHUTDOWN_FAILED",
                    module = "GoatVpnService", error = error
                )
                broadcastStatus(STATUS_STOP_FAILED)
            }
        }
    }

    // ---------------------------------------------------------
    // پایان سرویس
    // ---------------------------------------------------------

    override fun onDestroy() {
        DiagnosticLogger.record(
            category = "VPN", event = "VPN_SERVICE_DESTROYED",
            module = "GoatVpnService",
            fields = mapOf("activeId" to activeConfigId, "status" to currentStatus)
        )
        val schedulerToStop = configTestScheduler
        schedulerToStop?.stop()
        configTestScheduler = null

        xrayTestClient?.disconnect()
        xrayTestClient = null

        configRepository = null

        Log.i(
            "GoatVPN",
            "CONFIG_TEST_SCHEDULER_STOPPED"
        )

        // Cancel every owner that can mutate the Active Core, then wait for
        // both the scheduler/coordinator action and service startup jobs to
        // exit. A bounded wait avoids an ANR; on timeout we fail closed and
        // retain the Core's TUN/protection resources instead of racing stopXray.
        serviceJob.cancel()
        val teardownJobsStopped = try {
            runBlocking {
                withTimeoutOrNull(1_000L) {
                    schedulerToStop?.awaitStopped()
                    serviceJob.join()
                    true
                } ?: false
            }
        } catch (error: Exception) {
            Log.e("GoatVPN", "VPN_TEARDOWN_JOBS_JOIN_FAILED", error)
            false
        }

        /*
         * Stop the main Core before restoring Go's previous resolver.
         * Keep activeInstance available until Core shutdown is attempted,
         * because its DialerController may still need VpnService.protect().
         */
        val coreStopped = if (teardownJobsStopped) {
            if (hiddifyEngineSession != null) {
                runCatching {
                    stopHiddifyTrafficMonitor()
                    hiddifyEngineSession?.stopAndClose()
                    hiddifyPlatformInterface?.isTunEstablished != true
                }.onFailure { Log.e("GoatVPN", "HIDDIFY_DESTROY_STOP_FAILED", it) }
                    .getOrDefault(false).also { hiddifyCoreStoppedByCallback = it }
            } else stopCoreSafely(activeEngine)
        } else {
            Log.e(
                "GoatVPN",
                "VPN_TEARDOWN_JOBS_STILL_RUNNING; skippingConcurrentCoreStop=true"
            )
            false
        }
        if (!coreStopped) {
            Log.e(
                "GoatVPN",
                "VPN_DESTROY_CORE_STOP_UNCONFIRMED; refusingDnsResetAndRuntimeStateClear=true"
            )
            // Keep the resolver and runtime identity intact: a Core that may
            // still be alive can depend on both while the process is winding down.
        } else if (hiddifyEngineSession == null) {
            resetXrayDnsResolverSafely()
        }

        if (coreStopped) {
            singBoxEngineClient.shutdown()
            activeEngine = CoreEngine.XRAY
            if (activeInstance === this) {
                activeInstance = null
            }
            activeConfig = null
            activeConfigId = null
            releaseTunInterface()
            connectionStarted = false
            broadcastStatus(STATUS_DISCONNECTED)
        } else {
            // The native Core may still be using both the TUN FD and the
            // VpnService protection callback. Do not close either resource
            // while shutdown is unconfirmed; the OS will reclaim them when
            // the process itself exits.
            Log.e(
                "GoatVPN",
                "VPN_DESTROY_RESOURCES_RETAINED reason=CORE_STOP_UNCONFIRMED " +
                    "tunOpen=${tunInterface != null} activeId=$activeConfigId"
            )
            broadcastStatus(STATUS_STOP_FAILED)
        }

        statsJob?.cancel()
        statsJob = null

        Log.i(
            "GoatVPN",
            "VPN service destroyed"
        )

        stopPhysicalNetworkMonitor()
        if (coreStopped) {
            // Only release the future Core adapter after the active native
            // engine has confirmed shutdown; it may own a TUN FD in later stages.
            hiddifyPlatformInterface?.close()
            attachHiddifyPlatformInterface(null)
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_PLATFORM_ADAPTER_CLOSED",
                module = "GoatVpnService",
                fields = mapOf("coreStopConfirmed" to true)
            )
        } else {
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "HIDDIFY_PLATFORM_ADAPTER_RETAINED",
                level = "WARN",
                module = "GoatVpnService",
                fields = mapOf("reason" to "LEGACY_CORE_STOP_UNCONFIRMED")
            )
        }
        shutdownScope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------
    // Notification
    // ---------------------------------------------------------

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VPN Connection",
                NotificationManager.IMPORTANCE_LOW
            )

            val manager = getSystemService(
                NotificationManager::class.java
            )

            manager.createNotificationChannel(channel)
        }
    }
}
