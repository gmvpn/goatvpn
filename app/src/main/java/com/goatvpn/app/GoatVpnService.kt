package com.goatvpn.app

import com.goatvpn.app.engine.hiddify.GoatHiddifyPlatformInterface
import com.goatvpn.app.engine.hiddify.GoatHiddifyEngineSession
import com.goatvpn.app.engine.hiddify.GoatHiddifyCombinedNetworks
import com.goatvpn.app.engine.hiddify.GoatHiddifyNetworkSettings
import com.goatvpn.app.engine.hiddify.GoatHiddifyTrafficMonitor
import com.gmvpn.engine.PhysicalDnsResolver
import com.gmvpn.engine.hiddify.HiddifyCoreDownloadTestResult

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ComponentCallbacks2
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
import kotlinx.coroutines.NonCancellable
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
import java.math.BigInteger
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

class GoatVpnService : VpnService() {
    companion object {
                
        const val CHANNEL_ID = "goatvpn_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_VPN_STATUS = "com.goatvpn.app.VPN_STATUS"
        const val EXTRA_STATUS = "status"
        const val ACTION_STOP_VPN = "com.goatvpn.app.ACTION_STOP_VPN"
        const val ACTION_REAPPLY_TUN_SETTINGS = "com.goatvpn.app.ACTION_REAPPLY_TUN_SETTINGS"
        const val ACTION_APPLY_HIDDIFY_SETTINGS = "com.goatvpn.app.ACTION_APPLY_HIDDIFY_SETTINGS"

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
         * The bootstrap DNS fallback must be an IP endpoint containing a port.
         * This endpoint is used only as a physical-network bootstrap DNS fallback.
         * is protected from the VPN tunnel.
         */
        private const val BOOTSTRAP_DNS_ENDPOINT = "1.1.1.1:53"

        @Volatile
        private var activeInstance: GoatVpnService? = null

        fun isVpnServiceActive(): Boolean = activeInstance != null

        fun hasEstablishedHiddifyTunForDiagnostics(): Boolean =
            activeInstance?.hiddifyPlatformInterface?.isTunEstablished == true

        suspend fun verifyActiveTunnelForDiagnostics(): Boolean =
            activeInstance?.awaitActiveTunnelReady(timeoutMs = 12_000L) == true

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
    @Volatile private var connectionStarted = false
    private val startupRecoveryLock = Any()
    @Volatile private var startupRecoveryRequired = false
    @Volatile private var startupRecoveryInFlight = false

    private val physicalNetworkLock = Any()
    @Volatile private var preferredPhysicalNetwork: Network? = null
    @Volatile private var hiddifyPlatformInterface: GoatHiddifyPlatformInterface? = null
    @Volatile private var combinedNetworks: GoatHiddifyCombinedNetworks? = null
    @Volatile private var hiddifyEngineSession: GoatHiddifyEngineSession? = null
    @Volatile private var hiddifyCoreStoppedByCallback: Boolean = false
    @Volatile private var physicalNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var physicalNetworkThread: HandlerThread? = null
    private var physicalNetworkHandler: Handler? = null

    @Volatile
    var activeConfigId: String? = null
        private set

    private var activeConfig: ConfigEntity? = null

    private var statsJob: Job? = null
    @Volatile private var hiddifyTrafficMonitor: GoatHiddifyTrafficMonitor? = null

    // Hiddify traffic monitor counters.
    private var lastRxBytes: Long? = null
    private var lastTxBytes: Long? = null

    // The Core traffic monitor does not expose per-TUN counters:
    // traffic entering/leaving the Android TUN boundary.
    private var lastTunRxBytes: Long? = null
    private var lastTunTxBytes: Long? = null

    private var totalUsage = 0L
    /** Last cumulative total observed from the current Core instance. */
    private var lastCoreTotalBytes = 0L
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

    private val serviceJob = SupervisorJob()

    private val serviceScope = CoroutineScope(
        serviceJob + Dispatchers.IO
    )

    // Independent scope: serviceJob is cancelled during shutdown.
    // Hiddify Core teardown is serialized off the main thread.
    private val shutdownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var shutdownRequested = false

    @Volatile
    private var shutdownCompleted = false

    private val configDao: ConfigDao by lazy {
        DatabaseProvider.getDatabase(this).configDao()
    }

    private var configRepository: ConfigRepository? = null

    private var hiddifyTestClient: XrayTestClient? = null
    private var configTestScheduler: ConfigTestScheduler? = null

    private val configSwitchMutex = Mutex()
    private val coreStateMutex = Mutex()

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        listOf(
            packageName, "$packageName:hiddify_test"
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
        // Hiddify is the production engine. Attach its Android platform adapter
        // before startup so physical-network and DNS state are ready before Core
        // asks Android to establish the VPN TUN.
        attachHiddifyPlatformInterface(
            GoatHiddifyPlatformInterface(this, { preferredPhysicalNetwork }) {
                updateVpnUnderlyingNetwork(preferredPhysicalNetwork)
            }
        )
        combinedNetworks = GoatHiddifyCombinedNetworks(this) {
            hiddifyPlatformInterface?.publishPhysicalNetworkChanged(preferredPhysicalNetwork)
        }
        syncCombinedNetworks()
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_PLATFORM_ADAPTER_ATTACHED",
            module = "GoatVpnService",
            fields = mapOf(
                "coreStarted" to false,
                "productionEngine" to "HIDDIFY",
                "legacyEnginesReachableFromActivation" to false,
                "physicalNetworkAvailable" to (preferredPhysicalNetwork != null)
            )
        )

        // Foreground VPN startup has priority over every VPN-off maintenance test.
        ProcessTestGate.preemptAll("FOREGROUND_VPN_SERVICE_CREATED")
        createNotificationChannel()

        Log.i("GoatVPN", "VPN service created")
    }

    private fun syncCombinedNetworks() {
        val enabled = runCatching { GoatHiddifyNetworkSettings.load(applicationContext).networkBonding }
            .getOrDefault(false)
        if (enabled) combinedNetworks?.start() else combinedNetworks?.stop()
        DiagnosticLogger.record(
            category = "NETWORK",
            event = if (enabled) "NETWORK_BONDING_ENABLED" else "NETWORK_BONDING_DISABLED",
            module = "GoatVpnService"
        )
    }

    // ---------------------------------------------------------
    private fun startPhysicalNetworkMonitor() {
        PhysicalNetworkInventoryMonitor.start(this)
        synchronized(physicalNetworkLock) {
            if (physicalNetworkCallback != null) return
            physicalNetworkThread = HandlerThread("GoatVPN-Physical-Network").apply { start() }
            physicalNetworkHandler = Handler(physicalNetworkThread!!.looper)
        }
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        // Match Hiddify Next's DefaultNetworkMonitor.start(): seed the physical
        // default synchronously before the asynchronous NetworkCallback arrives.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            preferredPhysicalNetwork = manager.activeNetwork?.takeIf(::isUsablePhysicalNetwork)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                updatePreferredPhysicalNetwork(network, forceRefresh = true)
            }

            override fun onLost(network: Network) {
                if (preferredPhysicalNetwork == network) {
                    updatePreferredPhysicalNetwork(null, forceRefresh = true)
                }
            }

            // Hiddify forwards same-Network capability/link-property changes to
            // the Core too. Do not drop them just because the Network handle is unchanged.
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                updatePreferredPhysicalNetwork(network, forceRefresh = true)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                updatePreferredPhysicalNetwork(network, forceRefresh = true)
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
        combinedNetworks?.stop()
        combinedNetworks = null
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

    private fun updatePreferredPhysicalNetwork(network: Network?, forceRefresh: Boolean = false) {
        val selected = network?.takeIf(::isUsablePhysicalNetwork)
        val previous = preferredPhysicalNetwork
        if (selected == previous && !forceRefresh) return
        preferredPhysicalNetwork = selected
        if (selected != previous) {
            updateVpnUnderlyingNetwork(selected)
            configTestScheduler?.onPhysicalNetworkChanged()
        }
        // Hiddify updates its default interface on both network changes and
        // same-Network capability/link-property changes.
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
                    handleUnexpectedHiddifyCoreStop(messageType, message)
                }
            )
        }
    }

    /**
     * An unsolicited Core stop must not leave Android's VPN TUN installed with
     * no engine behind it. Clear the failed Active role through the same
     * serialized recovery path; the scheduler then bootstraps a replacement.
     */
    private fun handleUnexpectedHiddifyCoreStop(messageType: Int, message: String) {
        if (shutdownRequested || shutdownCompleted || hiddifyCoreStoppedByCallback) return
        hiddifyCoreStoppedByCallback = true
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "HIDDIFY_CORE_STOPPED_ASYNCHRONOUSLY",
            level = "ERROR",
            module = "GoatVpnService",
            message = message.take(1200),
            fields = mapOf("messageType" to messageType, "activeId" to activeConfigId)
        )
        broadcastStatus(STATUS_STOPPING)
        shutdownScope.launch {
            if (shutdownRequested || !hiddifyCoreStoppedByCallback) return@launch
            val reason = "HIDDIFY_CORE_STOPPED_ASYNCHRONOUSLY:" + messageType + ":" + message.take(300)
            val recovered = runCatching { clearActiveForRecovery(reason) }
                .onFailure { error ->
                    DiagnosticLogger.error(
                        category = "ENGINE",
                        event = "HIDDIFY_CORE_STOP_RECOVERY_FAILED",
                        module = "GoatVpnService",
                        error = error,
                        fields = mapOf("messageType" to messageType, "activeId" to activeConfigId)
                    )
                }.getOrDefault(false)
            if (recovered) {
                configTestScheduler?.startBootstrapWithoutActive("HIDDIFY_CORE_STOPPED")
            } else if (!shutdownRequested && hiddifyCoreStoppedByCallback) {
                broadcastStatus(STATUS_STOP_FAILED)
            }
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

    private fun selectPhysicalIpFamily(): String {
        // Keep the existing IPv4-only Hiddify profile policy. Public IPv4/IPv6
        // reachability probes are retired and never gate config health or roles.
        DiagnosticLogger.record(
            category = "DNS",
            event = "IP_FAMILY_POLICY_SELECTED",
            module = "GoatVpnService",
            fields = mapOf(
                "selectedPolicy" to IpFamilyPolicy.IPV4,
                "bootstrapIpFamily" to IpFamilyPolicy.IPV4,
                "applicationDnsFamily" to IpFamilyPolicy.IPV4,
                "mode" to "IPV4_ONLY_NO_FAMILY_PROBES",
                "tunIpv4Enabled" to true,
                "tunIpv6KernelSupported" to supportsIpv6Tun(),
                "ipv6BlockedByProfilePolicy" to true,
                "familyReachabilityProbe" to false
            )
        )
        return IpFamilyPolicy.IPV4
    }

    private fun resolveProxyHostOnPhysicalNetwork(hostname: String, family: String): List<InetAddress> {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val candidates = physicalNetworkCandidates(manager)

        for (network in candidates) {
            // Apply the caller's configured bootstrap family. No public
            // IPv4/IPv6 reachability test is performed before resolution.
            val resolverFamily = family
            val result = PhysicalDnsResolver.resolve(hostname, resolverFamily, network)
            val addresses = result.addresses.filter { address ->
                IpFamilyPolicy.isUsableResolvedAddress(address) && when (family) {
                    IpFamilyPolicy.IPV4 -> address is Inet4Address
                    IpFamilyPolicy.IPV6, IpFamilyPolicy.AUTO -> true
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
                        "familyReachabilityProbe" to false,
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
                // The production Hiddify profile is IPv4-only; prefer an
                // IPv4 system resolver and retain a deterministic fallback.
                val servers = manager.getLinkProperties(network)?.dnsServers.orEmpty()
                    .filter { it is Inet4Address || it is Inet6Address }
                    .sortedBy { if (it is Inet4Address) 0 else 1 }
                val selection = DirectDnsResolver.select(servers)
                if (selection != null) return@runCatching selection.endpoint to selection.source
            }
            BOOTSTRAP_DNS_ENDPOINT to "FALLBACK_NO_PHYSICAL_DNS"
        }.getOrElse { BOOTSTRAP_DNS_ENDPOINT to "FALLBACK_ERROR" }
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
    // Hiddify Core API
    // ---------------------------------------------------------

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

    /**
     * Verify the production Core with Hiddify's official UrlTestActive RPC.
     * A Java socket explicitly bound to Android's VPN Network can fail with
     * EPERM on Android 12. The official Hiddify UrlTestActive is the outbound
     * proof; VPN Network handles are optional diagnostics, not readiness gates.
     */
    private suspend fun verifyActiveCoreDataPlane(configId: String, outboundAlreadyVerified: Boolean = false): Boolean {
        val session = hiddifyEngineSession
        val adapter = hiddifyPlatformInterface
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val vpnNetwork = manager.allNetworks.firstOrNull { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        val tunEstablished = adapter?.isTunEstablished == true
        val profileMatches = session?.currentProfileId() == configId
        val startedAt = SystemClock.elapsedRealtime()
        // The retained TUN descriptor and Hiddify profile identity are the
        // authoritative local readiness signals. ConnectivityManager may omit
        // the VPN Network handle on some Android/OEM builds; that is diagnostic
        // only because the official Hiddify UrlTestActive verifies the outbound.
        if (!tunEstablished || !profileMatches) {
            DiagnosticLogger.record(category = "ACTIVE", event = "ACTIVE_CORE_SMOKE_TEST_FAILED",
                level = "ERROR", module = "GoatVpnService",
                message = "TUN ownership or active profile identity is not ready",
                fields = mapOf("configId" to configId, "vpnNetworkAvailable" to (vpnNetwork != null),
                    "tunEstablished" to tunEstablished, "profileMatches" to profileMatches,
                    "reason" to "PRECONDITION_FAILED"))
            return false
        }
        val verified = outboundAlreadyVerified ||
            runCatching { session?.verifyActiveOutbound() == true }.getOrDefault(false)
        DiagnosticLogger.record(
            category = "ACTIVE",
            event = if (verified) "ACTIVE_CORE_SMOKE_TEST_PASSED" else "ACTIVE_CORE_SMOKE_TEST_FAILED",
            level = if (verified) "INFO" else "ERROR",
            module = "GoatVpnService",
            fields = mapOf("configId" to configId, "engine" to "HIDDIFY",
                "verification" to if (outboundAlreadyVerified) "HOT_RELOAD_OUTBOUND_ALREADY_VERIFIED" else "OFFICIAL_URL_TEST_ACTIVE",
                "vpnNetworkHandle" to vpnNetwork?.networkHandle,
                "tunEstablished" to tunEstablished, "profileMatches" to profileMatches,
                "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt), "verified" to verified)
        )
        return verified
    }
    /** Core-native lightweight/full download probe on the live Active tunnel. */
    suspend fun testActiveCoreDownload(sizeBytes: Long): HiddifyCoreDownloadTestResult? {
        val expectedId = activeConfigId ?: return null
        val session = hiddifyEngineSession ?: return null
        if (!connectionStarted ||
            session.currentProfileId() != expectedId ||
            hiddifyPlatformInterface?.isTunEstablished != true
        ) return null
        return session.testDownloadSpeed(sizeBytes)
    }

    /** Runs the active profile's official Hiddify Core UrlTestActive. */
    suspend fun testActiveCoreUrlTest(): Boolean? {
        val expectedId = activeConfigId ?: return null
        val session = hiddifyEngineSession ?: return null
        if (!connectionStarted ||
            session.currentProfileId() != expectedId ||
            hiddifyPlatformInterface?.isTunEstablished != true
        ) return null
        return session.verifyActiveOutbound()
    }

    suspend fun isMainCoreRunning(): Boolean? = coreStateMutex.withLock {
        if (!connectionStarted) return@withLock false
        isHiddifyEngineActive()
    }

    /**
     * Wait until the expected Hiddify profile is active, its Android TUN is
     * established, and the official Hiddify outbound/data-plane verification
     * succeeds. Legacy Xray/TUN counters are deliberately not a readiness gate.
     */
    suspend fun awaitActiveTunnelReady(timeoutMs: Long = 8_000L): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
        var readyProfileId: String? = null
        do {
            val id = activeConfigId
            if (!id.isNullOrBlank() && hiddifyEngineSession?.currentProfileId() == id &&
                isHiddifyEngineActive() && hiddifyPlatformInterface?.isTunEstablished == true) {
                readyProfileId = id
                break
            }
            if (SystemClock.elapsedRealtime() >= deadline) break
            delay(250L)
        } while (true)
        val id = readyProfileId
        if (id != null && verifyActiveCoreDataPlane(id)) {
            DiagnosticLogger.record(
                category = "VPN", event = "HIDDIFY_ACTIVE_TUNNEL_READY",
                module = "GoatVpnService",
                fields = mapOf("activeId" to id, "tunEstablished" to true, "officialOutboundVerified" to true)
            )
            return true
        }
        DiagnosticLogger.record(
            category = "VPN", event = "ACTIVE_TUNNEL_READY_TIMEOUT",
            level = "WARN", module = "GoatVpnService",
            fields = mapOf("activeId" to activeConfigId, "engine" to "HIDDIFY", "timeoutMs" to timeoutMs)
        )
        return false
    }

    /**
     * Legacy diagnostic hook retained for compatibility. Active Lightweight no
     * longer depends on Xray counters; route proof comes from verified Hiddify
     * TUN readiness followed by a real unbound app-socket transfer.
     */
    suspend fun captureActiveTunnelTrafficSnapshot(): ActiveTunnelTrafficSnapshot? = null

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

    suspend fun switchActiveConfig(
        newConfig: ConfigEntity,
        allowBootstrapSwitch: Boolean = false,
        allowPersistedCandidate: Boolean = false,
        allowFormerActiveAsReserve: Boolean = true,
        persistBootstrapRoles: Boolean = true
    ): Boolean = configSwitchMutex.withLock {
        val switchStartedAt = System.currentTimeMillis()
        DiagnosticLogger.record(
            category = "SWITCH",
            event = "ACTIVE_SWITCH_REQUESTED",
            module = "GoatVpnService",
            fields = mapOf(
                "oldActiveId" to activeConfigId,
                "candidateId" to newConfig.id,
                "allowBootstrapSwitch" to allowBootstrapSwitch,
                "allowPersistedCandidate" to allowPersistedCandidate,
                "allowFormerActiveAsReserve" to allowFormerActiveAsReserve,
                "vpnReady" to connectionStarted,
                "hiddifyPlatformAttached" to (hiddifyPlatformInterface != null),
                "legacyTunOpen" to (tunInterface?.fileDescriptor?.valid() == true)
            )
        )

        if (!connectionStarted || hiddifyPlatformInterface == null || hiddifyEngineSession == null) {
            Log.e("GoatVPN", "HIDDIFY_SWITCH_REJECTED serviceOrSessionNotReady=true")
            return@withLock false
        }
        if (!isSupportedConfig(newConfig.config)) {
            Log.e("GoatVPN", "HIDDIFY_SWITCH_REJECTED blankOrOversizedProfile id=${newConfig.id}")
            return@withLock false
        }

        val candidate = configDao.getConfigById(newConfig.id) ?: run {
            Log.e("GoatVPN", "HIDDIFY_SWITCH_REJECTED configNotFound id=${newConfig.id}")
            return@withLock false
        }
        val previousBootstrapState = configDao.getBootstrapState()
        val isSavedActiveCandidate =
            allowPersistedCandidate && previousBootstrapState?.activeConfigId == candidate.id
        val testStatus = candidate.lastOverallTestStatus
        val downloadSpeed = candidate.downloadSpeedKbps
        // Active promotion/restoration is exclusively authorized by a full
        // PASS. SLOW is useful for General ranking but is never role-eligible.
        val eligibleStatus = testStatus.equals("PASS", ignoreCase = true)
        val validSpeed = downloadSpeed != null &&
            downloadSpeed.isFinite() &&
            downloadSpeed >= TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
        val fullPassEligible = TestSpeedPolicy.isFullRolePass(
            status = testStatus,
            downloadSpeedKbps = downloadSpeed,
            failed = false,
            inconclusive = false,
            cancelled = false
        )
        val normalEligibility = fullPassEligible
        val bootstrapEligibility = allowBootstrapSwitch && fullPassEligible
        val persistedCandidateEligibility = isSavedActiveCandidate && fullPassEligible

        if (isSavedActiveCandidate && !persistedCandidateEligibility) {
            DiagnosticLogger.record(
                category = "BOOTSTRAP",
                event = "PERSISTED_ACTIVE_RESTORE_REJECTED",
                level = "WARN",
                module = "GoatVpnService",
                fields = mapOf(
                    "configId" to candidate.id,
                    "historicalStatus" to testStatus,
                    "historicalDownloadKbps" to downloadSpeed,
                    "reason" to "PERSISTED_ACTIVE_NOT_FULL_PASS"
                )
            )
        }
        if (!normalEligibility && !bootstrapEligibility && !persistedCandidateEligibility) {
            DiagnosticLogger.record(
                category = "SWITCH",
                event = "HIDDIFY_SWITCH_REJECTED_INELIGIBLE",
                level = "WARN",
                module = "GoatVpnService",
                fields = mapOf(
                    "candidateId" to candidate.id,
                    "status" to testStatus,
                    "downloadKbps" to downloadSpeed,
                    "allowBootstrapSwitch" to allowBootstrapSwitch,
                    "allowPersistedCandidate" to allowPersistedCandidate
                )
            )
            return@withLock false
        }

        val switchMode = when {
            isSavedActiveCandidate -> "PERSISTED_ACTIVE_RESTORE"
            allowBootstrapSwitch -> "BOOTSTRAP"
            else -> "NORMAL"
        }
        switchActiveConfigWithHiddify(
            candidate = candidate,
            previousBootstrapState = previousBootstrapState,
            allowFormerActiveAsReserve = allowFormerActiveAsReserve,
            persistBootstrapRoles = persistBootstrapRoles,
            switchMode = switchMode,
            switchStartedAt = switchStartedAt
        )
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

        var hotReloadUsed = false
        try {
            val previousId = session.currentProfileId()
            if (previousId != null && adapter.isTunEstablished) {
                stopHiddifyTrafficMonitor()
                hotReloadUsed = runCatching { session.hotReload(candidate) }
                    .onFailure { reloadError ->
                        if (reloadError is CancellationException) throw reloadError
                        DiagnosticLogger.error(category = "ENGINE", event = "HIDDIFY_ACTIVE_HOT_RELOAD_REJECTED",
                            module = "GoatVpnService", error = reloadError,
                            fields = mapOf("previousConfigId" to previousId, "candidateConfigId" to candidate.id,
                                "fallback" to "CONTROLLED_RESTART", "tunPreservedBeforeFallback" to adapter.isTunEstablished))
                    }.getOrDefault(false)
            }
            if (!hotReloadUsed) {
                if (session.currentProfileId() != null || adapter.isTunEstablished) {
                    DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_ACTIVE_RESTART_FALLBACK_BEGIN",
                        level = "WARN", module = "GoatVpnService",
                        fields = mapOf("candidateId" to candidate.id, "previousActiveId" to previousId,
                            "reason" to "HOT_RELOAD_UNAVAILABLE_OR_REJECTED"))
                    session.stopAndClose()
                }
                check(!adapter.isTunEstablished) { "Previous Hiddify TUN remains open; refusing a second TUN" }
                hiddifyCoreStoppedByCallback = false
                session.start(candidate)
            }
            check(adapter.isTunEstablished) { "Hiddify activation returned without retaining/establishing Android VPN TUN" }
            delay(500L)
            check(verifyActiveCoreDataPlane(candidate.id, outboundAlreadyVerified = hotReloadUsed)) {
                "Hiddify Core did not pass official Core outbound verification"
            }
            DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_ACTIVE_PROFILE_APPLY_MODE",
                module = "GoatVpnService",
                fields = mapOf("candidateId" to candidate.id, "previousActiveId" to previousId,
                    "mode" to if (hotReloadUsed) "HOT_RELOAD" else "CONTROLLED_RESTART",
                    "tunPreserved" to hotReloadUsed))

            activeConfig = candidate
            activeConfigId = candidate.id
            EngineCompatibilityStore.saveVpnRuntimeVerified(
                context = this, fingerprint = EngineCompatibilityStore.fingerprint(candidate.config),
                engine = "HIDDIFY", protocol = candidate.protocol,
                reason = if (hotReloadUsed) "HIDDIFY_CORE_HOT_RELOAD_TUN_AND_OFFICIAL_OUTBOUND_VERIFIED" else "HIDDIFY_CORE_RESTART_TUN_AND_OFFICIAL_OUTBOUND_VERIFIED"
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
            startStatsMonitoring(preserveCoreCounters = hotReloadUsed)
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
            if (switchError is CancellationException) {
                // HotReload may have partially applied; finish teardown/rollback outside the cancelled Job.
                withContext(NonCancellable) {
                    DiagnosticLogger.error(category = "SWITCH", event = "HIDDIFY_ACTIVE_SWITCH_CANCELLED",
                        module = "GoatVpnService", error = switchError,
                        fields = mapOf("candidateId" to candidate.id, "previousActiveId" to previousConfig?.id,
                            "cleanup" to "NON_CANCELLABLE_STOP_AND_ROLLBACK"))
                    stopHiddifyTrafficMonitor()
                    val stopped = runCatching { session.stopAndClose(); !adapter.isTunEstablished }
                        .onFailure { DiagnosticLogger.error(category = "SWITCH", event = "HIDDIFY_CANCELLED_SWITCH_STOP_FAILED",
                            module = "GoatVpnService", error = it) }.getOrDefault(false)
                    if (stopped && previousConfig != null) {
                        val restored = runCatching {
                            hiddifyCoreStoppedByCallback = false
                            session.start(previousConfig)
                            check(adapter.isTunEstablished) { "Cancelled switch rollback did not establish TUN" }
                            delay(1_500L)
                            check(verifyActiveCoreDataPlane(previousConfig.id)) {
                                "Cancelled switch rollback failed official Core outbound verification"
                            }
                            activeConfig = previousConfig
                            activeConfigId = previousConfig.id
                            startStatsMonitoring()
                            broadcastStatus(STATUS_CORE_RUNNING)
                            true
                        }.onFailure {
                            DiagnosticLogger.error(category = "SWITCH", event = "HIDDIFY_CANCELLED_SWITCH_ROLLBACK_FAILED",
                                module = "GoatVpnService", error = it)
                            runCatching { session.stopAndClose() }
                            activeConfig = null
                            activeConfigId = null
                            if (persistBootstrapRoles) runCatching {
                                configDao.updateBootstrapRoles(activeId = null,
                                    reserveId = previousBootstrapState?.reserveConfigId,
                                    updatedAt = System.currentTimeMillis())
                            }
                            broadcastStatus(STATUS_FAILED)
                        }.getOrDefault(false)
                        DiagnosticLogger.record(category = "SWITCH", event = "HIDDIFY_CANCELLED_SWITCH_RECOVERY_RESULT",
                            level = if (restored) "INFO" else "ERROR", module = "GoatVpnService",
                            fields = mapOf("restoredPreviousConfigId" to previousConfig.id, "restored" to restored))
                    } else {
                        activeConfig = null
                        activeConfigId = null
                        if (persistBootstrapRoles) runCatching {
                            configDao.updateBootstrapRoles(activeId = null,
                                reserveId = previousBootstrapState?.reserveConfigId,
                                updatedAt = System.currentTimeMillis())
                        }
                        broadcastStatus(if (stopped) STATUS_DISCONNECTED else STATUS_STOP_FAILED)
                    }
                }
                throw switchError
            }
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
                        "Rollback Hiddify profile failed official Core outbound verification"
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
     * Stops a failed Hiddify Active core and releases its TUN before Bootstrap
     * tries another candidate. A candidate is never retained as Active until
     * its VPN Network data path has passed verification.
     */
    suspend fun clearActiveForRecovery(reason: String): Boolean =
        configSwitchMutex.withLock {
            val session = hiddifyEngineSession
            if (!connectionStarted ||
                (session?.currentProfileId() == null && hiddifyPlatformInterface?.isTunEstablished != false)
            ) {
                Log.e("GoatVPN", "CLEAR_ACTIVE_REJECTED reason=HIDDIFY_SESSION_NOT_READY detail=$reason")
                return@withLock false
            }
            val oldId = activeConfigId
            try {
                stopHiddifyTrafficMonitor()
                if (session?.currentProfileId() != null) session.stopAndClose()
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

    private suspend fun stopHiddifyTrafficMonitor() {
        val monitor = hiddifyTrafficMonitor ?: return
        check(monitor.stopAndJoin()) { "Hiddify traffic monitor did not stop within its join deadline" }
        if (hiddifyTrafficMonitor === monitor) hiddifyTrafficMonitor = null
    }

    private fun stopHiddifyCoreSafely(): Boolean = runBlocking {
        try {
            stopHiddifyTrafficMonitor()
            hiddifyEngineSession?.stopAndClose()
            val stopped = hiddifyPlatformInterface?.isTunEstablished != true
            if (stopped) hiddifyCoreStoppedByCallback = true
            stopped
        } catch (error: Throwable) {
            Log.e("GoatVPN", "HIDDIFY_STOP_UNCONFIRMED", error)
            false
        }
    }

    /** Rebuild the Hiddify-owned TUN so Android can apply changed per-app/proxy rules. */
    private suspend fun reapplyTunSettings(reason: String) = configSwitchMutex.withLock {
        val config = activeConfig
        val session = hiddifyEngineSession
        val adapter = hiddifyPlatformInterface
        if (!connectionStarted || config == null || session == null || adapter == null) {
            DiagnosticLogger.record(category = "VPN", event = "TUN_SETTINGS_REAPPLY_SKIPPED",
                module = "GoatVpnService", fields = mapOf("reason" to reason,
                    "connected" to connectionStarted, "hasConfig" to (config != null),
                    "hasSession" to (session != null), "hasAdapter" to (adapter != null)))
            return@withLock
        }
        val activeId = config.id
        DiagnosticLogger.record(category = "VPN", event = "TUN_SETTINGS_REAPPLY_BEGIN",
            module = "GoatVpnService", fields = mapOf("reason" to reason, "activeId" to activeId))
        val scheduler = configTestScheduler
        scheduler?.pauseActiveHealthForTunReapply()
        try {
            stopHiddifyTrafficMonitor()
            session.stopAndClose()
            check(!adapter.isTunEstablished) { "Old Hiddify TUN remained open during settings reapply" }
            hiddifyCoreStoppedByCallback = false
            session.start(config)
            check(adapter.isTunEstablished) { "Hiddify did not establish a TUN after settings reapply" }
            delay(500L)
            check(verifyActiveCoreDataPlane(activeId)) { "Active data-plane verification failed after settings reapply" }
            startStatsMonitoring()
            broadcastStatus(STATUS_CORE_RUNNING)
            DiagnosticLogger.record(category = "VPN", event = "TUN_SETTINGS_REAPPLY_SUCCEEDED",
                module = "GoatVpnService", fields = mapOf("reason" to reason, "activeId" to activeId,
                    "tunEstablished" to adapter.isTunEstablished))
        } catch (cancelled: CancellationException) {
            // Service teardown owns the partially applied Core; do not resurrect it here.
            throw cancelled
        } catch (error: Throwable) {
            DiagnosticLogger.error(category = "VPN", event = "TUN_SETTINGS_REAPPLY_FAILED",
                module = "GoatVpnService", error = error,
                fields = mapOf("reason" to reason, "activeId" to activeId))
            val restored = runCatching {
                if (session.currentProfileId() != null || adapter.isTunEstablished) session.stopAndClose()
                hiddifyCoreStoppedByCallback = false
                session.start(config)
                check(adapter.isTunEstablished)
                delay(500L)
                check(verifyActiveCoreDataPlane(activeId))
                startStatsMonitoring()
                true
            }.getOrDefault(false)
            broadcastStatus(if (restored) STATUS_CORE_RUNNING else STATUS_STOP_FAILED)
            DiagnosticLogger.record(category = "VPN", event = "TUN_SETTINGS_REAPPLY_ROLLBACK",
                level = if (restored) "WARN" else "ERROR", module = "GoatVpnService",
                fields = mapOf("reason" to reason, "activeId" to activeId, "restored" to restored))
        } finally {
            scheduler?.resumeActiveHealthAfterTunReapply()
        }
    }

    private suspend fun startStatsMonitoring(preserveCoreCounters: Boolean = false) {
        statsJob?.cancel()
        statsJob = null
        stopHiddifyTrafficMonitor()
        lastRxBytes = null
        lastTxBytes = null
        lastTunRxBytes = null
        lastTunTxBytes = null
        if (!preserveCoreCounters) lastCoreTotalBytes = 0L
        // A profile switch is still the same VPN session: retain usage and duration.
        if (connectionStartTime == 0L) connectionStartTime = SystemClock.elapsedRealtime()
        serviceScope.launch { resetHealthTrafficCounters() }

        val session = hiddifyEngineSession
        val profileId = session?.currentProfileId()
        if (profileId == null || session == null || !isHiddifyEngineActive()) {
            DiagnosticLogger.record(
                category = "ENGINE", event = "HIDDIFY_TRAFFIC_MONITOR_NOT_STARTED",
                level = "WARN", module = "GoatVpnService",
                fields = mapOf("reason" to "HIDDIFY_SESSION_NOT_ACTIVE", "activeId" to activeConfigId)
            )
            return
        }

        var lastCoreTelemetryLogAt = 0L
        hiddifyTrafficMonitor = GoatHiddifyTrafficMonitor(session) { stats ->
            if (isHiddifyEngineActive()) {
                synchronized(this) {
                    // Hiddify SystemInfo totals are cumulative bytes, not rates.
                    val coreTotal = stats.downloadTotalBytes + stats.uploadTotalBytes
                    val delta = if (coreTotal >= lastCoreTotalBytes) coreTotal - lastCoreTotalBytes else coreTotal
                    totalUsage += delta
                    lastCoreTotalBytes = coreTotal
                }
                serviceScope.launch {
                    addHealthTraffic(
                        downloadBytes = stats.downloadDeltaBytes,
                        uploadBytes = stats.uploadDeltaBytes,
                        tunDownloadBytes = 0L,
                        tunUploadBytes = 0L,
                        tunDownloadCounterAvailable = false,
                        tunUploadCounterAvailable = false
                    )
                }
                // The UI's speed fields are bytes/second; usage is the Core's
                // cumulative downlink_total + uplink_total.
                broadcastStats(
                    stats.downloadSpeedBytesPerSecond,
                    stats.uploadSpeedBytesPerSecond
                )
                val now = SystemClock.elapsedRealtime()
                if (now - lastCoreTelemetryLogAt >= 30_000L) {
                    lastCoreTelemetryLogAt = now
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "HIDDIFY_CORE_SYSTEM_STATS",
                        module = "GoatVpnService",
                        fields = mapOf(
                            "memoryBytes" to stats.memoryBytes,
                            "goroutines" to stats.goroutines,
                            "connectionsIn" to stats.connectionsIn,
                            "connectionsOut" to stats.connectionsOut,
                            "downloadSpeedBytesPerSecond" to stats.downloadSpeedBytesPerSecond,
                            "uploadSpeedBytesPerSecond" to stats.uploadSpeedBytesPerSecond,
                            "downloadTotalBytes" to stats.downloadTotalBytes,
                            "uploadTotalBytes" to stats.uploadTotalBytes,
                            "currentOutbound" to stats.currentOutbound,
                            "currentProfile" to stats.currentProfile,
                            "protoTrafficAvailableFlag" to stats.rawTrafficAvailableFlag
                        )
                    )
                }
            }
        }.also { it.start() }
        DiagnosticLogger.record(
            category = "ENGINE", event = "HIDDIFY_TRAFFIC_MONITOR_STARTED",
            module = "GoatVpnService",
            fields = mapOf(
                "api" to "GRPC_GET_SYSTEM_INFO_STREAM",
                "profileId" to profileId,
                "ratesUnit" to "BYTES_PER_SECOND",
                "totalsUnit" to "BYTES",
                "tunCounters" to "NOT_EXPOSED_BY_CORE"
            )
        )
    }

    // ---------------------------------------------------------
    // شروع سرویس
    // ---------------------------------------------------------

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        configTestScheduler?.onSystemMemoryPressure(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        configTestScheduler?.onSystemMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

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

        // A mandatory update blocks new tunnel starts even if a caller bypasses the UI.
        // Explicit stop requests above remain available so an existing tunnel can be closed.
        if (!connectionStarted && AppUpdateManager.isMandatoryUpdate(this)) {
            DiagnosticLogger.record(
                category = "UPDATE",
                event = "VPN_START_BLOCKED_MANDATORY_UPDATE",
                level = "WARN",
                module = "GoatVpnService",
                fields = mapOf("startId" to startId)
            )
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

        if (intent?.action == ACTION_APPLY_HIDDIFY_SETTINGS) {
            syncCombinedNetworks()
            val session = hiddifyEngineSession
            val configId = activeConfigId
            if (!connectionStarted || session == null || configId.isNullOrBlank()) {
                DiagnosticLogger.record(
                    category = "ENGINE", event = "HIDDIFY_SETTINGS_APPLY_IGNORED",
                    level = "WARN", module = "GoatVpnService",
                    fields = mapOf("connectionStarted" to connectionStarted, "activeIdPresent" to !configId.isNullOrBlank())
                )
                // Do not stop a service that may still be in STARTING; the saved
                // settings will be used by the next successful Core setup.
                return START_STICKY
            }
            serviceScope.launch(Dispatchers.IO) {
                try {
                    ConfigTrafficGate.withRoleAndConfigLocks(
                        context = applicationContext,
                        configId = configId,
                        owner = "HIDDIFY_SETTINGS_LIVE_APPLY",
                        roleLockKey = ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY
                    ) {
                        kotlinx.coroutines.runBlocking(Dispatchers.IO) { session.applyCurrentSettings() }
                    }
                    DiagnosticLogger.record(
                        category = "ENGINE", event = "HIDDIFY_NETWORK_SETTINGS_APPLIED",
                        module = "GoatVpnService", fields = mapOf("activeId" to configId, "method" to "CHANGE_HIDDIFY_SETTINGS_RPC")
                    )
                } catch (error: Throwable) {
                    DiagnosticLogger.record(
                        category = "ENGINE", event = "HIDDIFY_NETWORK_SETTINGS_LIVE_APPLY_FAILED",
                        level = "ERROR", module = "GoatVpnService", error = error,
                        fields = mapOf("activeId" to configId, "fallback" to "REAPPLY_TUN_SETTINGS")
                    )
                    try { reapplyTunSettings("HIDDIFY_SETTINGS_LIVE_APPLY_FAILED") }
                    catch (fallbackError: Throwable) {
                        DiagnosticLogger.record(category = "ENGINE", event = "HIDDIFY_SETTINGS_TUN_REAPPLY_FAILED",
                            level = "ERROR", module = "GoatVpnService", error = fallbackError)
                    }
                }
            }
            return START_STICKY
        }

        if (intent?.action == ACTION_REAPPLY_TUN_SETTINGS) {
            if (connectionStarted) {
                val reason = intent.getStringExtra("reason") ?: "USER_ROUTING_SETTINGS_CHANGED"
                ProcessTestGate.preemptAll("TUN_SETTINGS_REAPPLY")
                broadcastStatus(STATUS_STARTING)
                serviceScope.launch { reapplyTunSettings(reason) }
            } else {
                DiagnosticLogger.record(category = "VPN", event = "TUN_SETTINGS_REAPPLY_IGNORED",
                    module = "GoatVpnService", fields = mapOf("reason" to "VPN_NOT_CONNECTED"))
            }
            return START_STICKY
        }

        // A previous startup may have retained a native Core because shutdown
        // could not be confirmed. Never start a second Core/TUN over it; retry
        // serialized cleanup first, then ask Android to deliver a fresh start.
        if (startupRecoveryRequired) {
            scheduleFailedStartupRecovery()
            return START_STICKY
        }

        // Restore the actual service state on repeated start commands. A stale
        // Activity must not downgrade a working tunnel to STARTING.
        val reportedStatus = if (
            connectionStarted &&
            !activeConfigId.isNullOrBlank()
        ) {
            (if (hiddifyEngineSession?.currentProfileId() != null) {
                isHiddifyEngineActive()
            } else {
                runCatching { isHiddifyEngineActive() }
                    .onFailure { error ->
                        Log.w("GoatVPN", "REPEATED_START_CORE_STATE_UNKNOWN engine=HIDDIFY", error)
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
                        applicationContext,
                        onResult = { ready ->
                            Log.i(
                                "GoatVPN",
                                "TEST_SERVICE_READY=$ready"
                            )
                        }
                    )

                    hiddifyTestClient = testClient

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

                    if (schedulerStopped) {
                        configTestScheduler = null
                        hiddifyTestClient?.disconnect()
                        hiddifyTestClient = null
                    }

                    val coreStopped = if (schedulerStopped) {
                        stopHiddifyCoreSafely()
                    } else {
                        Log.e(
                            "GoatVPN",
                            "STARTUP_FAILURE_SCHEDULER_STILL_RUNNING; skippingConcurrentCoreStop=true"
                        )
                        false
                    }
                    if (coreStopped) {
                        releaseTunInterface()
                        activeConfig = null
                        activeConfigId = null
                        connectionStarted = false
                        stopSelf()
                    } else {
                        // Keep the service, Core identity and TUN alive until
                        // native shutdown is positively confirmed. A bounded
                        // retry is started now; subsequent Start requests can
                        // resume it if the native runtime remains unavailable.
                        startupRecoveryRequired = true
                        Log.e(
                            "GoatVPN",
                            "VPN_START_FAILURE_CLEANUP_UNCONFIRMED; serviceRetained=true recoveryScheduled=true"
                        )
                        scheduleFailedStartupRecovery()
                    }
                }
            }
        }

        // If Android reclaims this foreground VPN process, ask it to
        // recreate the service so the TUN/Core can be rebuilt from persisted roles.
        // Explicit user disconnect still returns START_NOT_STICKY above.
        return START_STICKY
    }

    private fun scheduleFailedStartupRecovery() {
        synchronized(startupRecoveryLock) {
            if (startupRecoveryInFlight || !startupRecoveryRequired) return
            startupRecoveryInFlight = true
        }
        serviceScope.launch {
            try {
                repeat(3) { attempt ->
                    val scheduler = configTestScheduler
                    scheduler?.stop()
                    val schedulerStopped = withTimeoutOrNull(2_500L) {
                        scheduler?.awaitStopped()
                        true
                    } ?: false
                    val coreStopped = schedulerStopped && stopHiddifyCoreSafely()
                    DiagnosticLogger.record(
                        category = "VPN",
                        event = "STARTUP_FAILURE_RECOVERY_ATTEMPT",
                        level = if (coreStopped) "INFO" else "WARN",
                        module = "GoatVpnService",
                        fields = mapOf(
                            "attempt" to (attempt + 1),
                            "schedulerStopped" to schedulerStopped,
                            "coreStopped" to coreStopped
                        )
                    )
                    if (coreStopped) {
                        configTestScheduler = null
                        hiddifyTestClient?.disconnect()
                        hiddifyTestClient = null
                        configRepository = null
                        activeConfig = null
                        activeConfigId = null
                        releaseTunInterface()
                        connectionStarted = false
                        startupRecoveryRequired = false
                        broadcastStatus(STATUS_STARTING)
                        val restartIntent = Intent(this@GoatVpnService, GoatVpnService::class.java)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(restartIntent)
                        } else {
                            startService(restartIntent)
                        }
                        DiagnosticLogger.record(
                            category = "VPN",
                            event = "STARTUP_FAILURE_RECOVERY_COMPLETED_RESTART_REQUESTED",
                            module = "GoatVpnService",
                            fields = mapOf("tunReleased" to (tunInterface == null))
                        )
                        return@launch
                    }
                    if (attempt < 2) delay(2_000L)
                }
                Log.e("GoatVPN", "STARTUP_FAILURE_RECOVERY_RETRIES_EXHAUSTED; waitingForNextStart=true")
            } finally {
                synchronized(startupRecoveryLock) {
                    startupRecoveryInFlight = false
                }
            }
        }
    }

    override fun onRevoke() {
        Log.w("GoatVPN", "ANDROID_VPN_PERMISSION_REVOKED")
        DiagnosticLogger.record(
            category = "VPN",
            event = "ANDROID_VPN_PERMISSION_REVOKED",
            level = "WARN",
            module = "GoatVpnService"
        )
        requestGracefulShutdown(-1)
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
                } else stopHiddifyCoreSafely()
                if (!coreStopped) {
                    shutdownRequested = false
                    Log.e("GoatVPN", "VPN_SHUTDOWN_ABORTED coreStopUnconfirmed=true; tunAndProtectionPreserved=true")
                    DiagnosticLogger.record(
                        category = "VPN", event = "VPN_SHUTDOWN_INCOMPLETE",
                        level = "ERROR", module = "GoatVpnService",
                        fields = mapOf("reason" to "HIDDIFY_STOP_UNCONFIRMED")
                    )
                    broadcastStatus(STATUS_STOP_FAILED)
                    return@launch
                }

                if (activeInstance === this@GoatVpnService) {
                    activeInstance = null
                }
                activeConfig = null
                activeConfigId = null
                
                releaseTunInterface()
                connectionStarted = false

                statsJob?.cancel()
                statsJob = null
                configTestScheduler = null
                hiddifyTestClient?.disconnect()
                hiddifyTestClient = null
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

        hiddifyTestClient?.disconnect()
        hiddifyTestClient = null

        configRepository = null

        Log.i(
            "GoatVPN",
            "CONFIG_TEST_SCHEDULER_STOPPED"
        )

        // Cancel every owner that can mutate the Active Core, then wait for
        // both the scheduler/coordinator action and service startup jobs to
        // exit. A bounded wait avoids an ANR; on timeout we fail closed and
        // retain the Hiddify Core's TUN/platform resources instead of racing shutdown.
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
                    runBlocking {
                        stopHiddifyTrafficMonitor()
                        hiddifyEngineSession?.stopAndClose()
                    }
                    hiddifyPlatformInterface?.isTunEstablished != true
                }.onFailure { Log.e("GoatVPN", "HIDDIFY_DESTROY_STOP_FAILED", it) }
                    .getOrDefault(false).also { hiddifyCoreStoppedByCallback = it }
            } else stopHiddifyCoreSafely()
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
        }

        if (coreStopped) {
            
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

        if (coreStopped) {
            stopPhysicalNetworkMonitor()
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
