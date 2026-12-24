package com.goatvpn.app.engine

import android.app.Service
import android.content.Intent
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.content.pm.PackageInfo
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.HandlerThread
import android.system.OsConstants
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import com.goatvpn.app.DiagnosticLogger
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import org.json.JSONObject
import java.io.File
import java.net.Inet6Address
import java.net.NetworkInterface as JavaNetworkInterface
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * Owns the sing-box Go runtime in :singbox_engine.
 * TUN creation and VpnService.protect() remain owned by GoatVpnService and
 * are reached only through the narrow Binder host API.
 */
class SingBoxRuntimeService : Service() {
    companion object {
        private const val TAG = "GoatVPN-SingBox"
        private const val ENGINE_VERSION = "1.14.9"
        private val setupLock = Any()
        @Volatile private var setupComplete = false

        private fun defaultValue(type: Class<*>): Any? = when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Character.TYPE -> 0.toChar()
            else -> null
        }
    }

    private val lock = Any()
    private val networkMonitorLock = Any()
    private val connectivity by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    @Volatile private var defaultInterfaceListener: InterfaceUpdateListener? = null
    @Volatile private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var defaultInterfaceGeneration = 0
    private var networkMonitorThread: HandlerThread? = null
    private var networkMonitorHandler: Handler? = null
    private var hasReportedDefaultInterface = false
    private var lastDefaultNetwork: Network? = null
    private var lastDefaultInterfaceName: String? = null
    private var lastDefaultInterfaceIndex = -1
    private var commandServer: CommandServer? = null
    private var statusClient: CommandClient? = null
    private var trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
    private var statusClientConnected = false
    private var running = false

    private val binder = object : ISingBoxEngine.Stub() {
        override fun start(configJson: String, host: ISingBoxVpnHost) {
            startRuntime(configJson, host)
        }
        override fun stop(): Boolean = stopRuntime()
        override fun isRunning(): Boolean = synchronized(lock) { running }
        override fun engineVersion(): String =
            runCatching { Libbox.version() }.getOrDefault(ENGINE_VERSION)
        override fun trafficStats(): LongArray = synchronized(lock) {
            trafficSnapshot.copyOf().also { counters ->
                if (!statusClientConnected) counters[4] = 0L
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, "$packageName:singbox_engine")
        recordDiagnostic("SINGBOX_RUNTIME_PROCESS_CREATED", fields = mapOf(
            "pid" to android.os.Process.myPid(), "sdk" to Build.VERSION.SDK_INT,
            "androidRelease" to Build.VERSION.RELEASE, "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL, "libboxExpectedVersion" to ENGINE_VERSION
        ))
    }

    override fun onBind(intent: Intent?): IBinder {
        recordDiagnostic("SINGBOX_RUNTIME_BIND_REQUESTED", fields = mapOf("pid" to android.os.Process.myPid()))
        return binder
    }

    private fun recordDiagnostic(
        event: String, level: String = "INFO", message: String = "",
        fields: Map<String, Any?> = emptyMap(), error: Throwable? = null
    ) {
        DiagnosticLogger.record(
            category = "ENGINE", event = event, level = level,
            module = "SingBoxRuntimeService", message = message,
            fields = fields + mapOf(
                "runtimePid" to android.os.Process.myPid(),
                "runtimeProcess" to ":singbox_engine",
                "libboxVersion" to ENGINE_VERSION,
                "thread" to Thread.currentThread().name
            ),
            error = error
        )
    }

    private fun configDiagnosticSummary(configJson: String): Map<String, Any?> {
        val root = JSONObject(configJson)
        fun summarize(key: String, outbound: Boolean): List<Map<String, Any?>> {
            val array = root.optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                buildMap<String, Any?> {
                    put("type", item.optString("type"))
                    put("tag", item.optString("tag"))
                    if (outbound) {
                        if (item.has("server")) put("server", item.optString("server"))
                        if (item.has("server_port")) put("serverPort", item.optInt("server_port"))
                        if (item.has("network")) put("network", item.optString("network"))
                        if (item.has("bind_interface")) put("bindInterface", item.optString("bind_interface"))
                        if (item.has("udp_over_tcp")) put("udpOverTcp", item.opt("udp_over_tcp"))
                        item.optJSONObject("tls")?.let { tls ->
                            put("tlsEnabled", tls.optBoolean("enabled"))
                            put("tlsServerName", tls.optString("server_name"))
                            put("tlsInsecure", tls.optBoolean("insecure"))
                            put("tlsAlpn", tls.optJSONArray("alpn")?.let { arr -> (0 until arr.length()).map { arr.optString(it) } } ?: emptyList<String>())
                        }
                        item.optJSONObject("transport")?.let { transport ->
                            put("transportType", transport.optString("type"))
                            put("transportHost", transport.optString("host"))
                            put("transportPathLength", transport.optString("path").length)
                            put("transportServiceNameLength", transport.optString("service_name").length)
                        }
                        item.optJSONObject("multiplex")?.let { put("multiplexEnabled", it.optBoolean("enabled")) }
                        item.optJSONObject("domain_resolver")?.let { put("domainResolverTag", it.optString("server")) }
                    } else {
                        if (item.has("listen")) put("listen", item.optString("listen"))
                        if (item.has("listen_port")) put("listenPort", item.optInt("listen_port"))
                        if (item.has("mtu")) put("mtu", item.optInt("mtu"))
                        if (item.has("auto_route")) put("autoRoute", item.optBoolean("auto_route"))
                        item.optJSONArray("address")?.let { addresses ->
                            val values = (0 until addresses.length()).map { addresses.optString(it) }
                            put("addressCount", values.size)
                            put("addresses", values)
                            put("ipv6AddressCount", values.count { it.contains(":") })
                        }
                    }
                }
            }
        }
        return mapOf(
            "configBytes" to configJson.toByteArray(Charsets.UTF_8).size,
            "inbounds" to summarize("inbounds", false),
            "outbounds" to summarize("outbounds", true),
            "dnsServerCount" to (root.optJSONObject("dns")?.optJSONArray("servers")?.length() ?: 0),
            "routeRuleCount" to (root.optJSONObject("route")?.optJSONArray("rules")?.length() ?: 0),
            "routeFinal" to root.optJSONObject("route")?.optString("final").orEmpty()
        )
    }

    private fun activeNetworkDiagnosticSnapshot(): Map<String, Any?> {
        val network = runCatching { connectivity.activeNetwork }.getOrNull()
        val caps = network?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull() }
        val link = network?.let { runCatching { connectivity.getLinkProperties(it) }.getOrNull() }
        val transports = mutableListOf<String>()
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) transports += "CELLULAR"
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) transports += "WIFI"
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) transports += "ETHERNET"
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) transports += "VPN"
        return mapOf(
            "networkHandle" to network?.networkHandle, "transports" to transports,
            "internet" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true),
            "validated" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true),
            "notVpn" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true),
            "notMetered" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true),
            "downstreamKbps" to caps?.linkDownstreamBandwidthKbps,
            "upstreamKbps" to caps?.linkUpstreamBandwidthKbps,
            "interfaceName" to link?.interfaceName,
            "dnsServers" to link?.dnsServers?.mapNotNull { it.hostAddress },
            "linkAddressCount" to link?.linkAddresses?.size,
            "routeCount" to link?.routes?.size,
            "proxyConfigured" to (link?.httpProxy != null)
        )
    }

    private fun ensureSetup() {
        if (setupComplete) return
        synchronized(setupLock) {
            if (setupComplete) return
            val base = File(filesDir, "singbox").apply { mkdirs() }
            val work = File(filesDir, "singbox-work").apply { mkdirs() }
            val temp = File(cacheDir, "singbox").apply { mkdirs() }
            val packageInfo = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val appVersion = packageInfo.versionName ?: "1.0"
            val options = SetupOptions().apply {
                basePath = base.absolutePath
                workingPath = work.absolutePath
                tempPath = temp.absolutePath
                fixAndroidStack = true
                commandServerListenPort = 0
                commandServerSecret = ""
                logMaxLines = 2000L
                debug = false
                crashReportSource = "GoatVPN"
                this.appVersion = appVersion
                appMarketingVersion = appVersion
                oomKillerEnabled = false
                oomKillerDisabled = true
                oomMemoryLimit = 0L
                powerReportEnabled = false
                platformMetadata = JSONObject().apply {
                    put("os", "Android " + Build.VERSION.RELEASE)
                    put("sdk", Build.VERSION.SDK_INT)
                    put("device", Build.MANUFACTURER + "/" + Build.MODEL)
                }.toString()
            }
            recordDiagnostic("SINGBOX_LIBBOX_SETUP_BEGIN", fields = mapOf(
                "baseDirReady" to base.exists(), "workDirReady" to work.exists(), "tempDirReady" to temp.exists(),
                "fixAndroidStack" to true,
                "fixAndroidStackReason" to "ENABLE_GO_ANDROID_STACK_WORKAROUND_FOR_RUNTIME_INTERFACE_CALLBACKS"
            ))
            DiagnosticLogger.collectSingBoxCrashReports(applicationContext, "singbox-work", "GoatVPN")
            try {
                Libbox.setup(options)
                setupComplete = true
                recordDiagnostic("SINGBOX_LIBBOX_SETUP_SUCCEEDED")
                Log.i(TAG, "LIBBOX_SETUP_OK version=" + ENGINE_VERSION + " pid=" + android.os.Process.myPid())
            } catch (error: Throwable) {
                recordDiagnostic("SINGBOX_LIBBOX_SETUP_FAILED", "ERROR", error.message.orEmpty(), error = error)
                throw error
            }
        }
    }

    private fun startRuntime(configJson: String, host: ISingBoxVpnHost) {
        require(configJson.isNotBlank()) { "sing-box config is empty" }
        recordDiagnostic("SINGBOX_RUNTIME_START_REQUESTED", fields =
            runCatching { configDiagnosticSummary(configJson) }.getOrElse { mapOf("configSummaryError" to it.javaClass.simpleName) } +
                activeNetworkDiagnosticSnapshot()
        )
        synchronized(lock) {
            check(commandServer == null) { "sing-box runtime is already allocated" }
            ensureSetup()
            statusClientConnected = false
            trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
            recordDiagnostic("SINGBOX_COMMAND_SERVER_CREATE_BEGIN")
            val server = try {
                Libbox.newCommandServer(commandHandler(host), platformInterface(host)).also {
                    recordDiagnostic("SINGBOX_COMMAND_SERVER_CREATED")
                }
            } catch (error: Throwable) {
                recordDiagnostic("SINGBOX_COMMAND_SERVER_CREATE_FAILED", "ERROR", error.message.orEmpty(), error = error)
                throw error
            }
            var startupStage = "COMMAND_SERVER_START"
            try {
                recordDiagnostic("SINGBOX_COMMAND_SERVER_START_BEGIN")
                Log.i(TAG, "SINGBOX_COMMAND_SERVER_START_BEGIN")
                server.start()
                recordDiagnostic("SINGBOX_COMMAND_SERVER_START_SUCCEEDED")
                startupStage = "CONFIG_CHECK"
                Log.i(TAG, "SINGBOX_CONFIG_CHECK_BEGIN")
                try {
                    Libbox.checkConfig(configJson)
                } catch (error: Throwable) {
                    recordDiagnostic("SINGBOX_CONFIG_CHECK_FAILED", "ERROR", error.message.orEmpty(),
                        fields = mapOf("startupStage" to startupStage), error = error)
                    Log.e(TAG, "SINGBOX_STRUCTURAL_CONFIG_REJECTION stage=CONFIG_CHECK", error)
                    throw IllegalStateException(
                        "SINGBOX_STRUCTURAL_CONFIG_REJECTION: Libbox.checkConfig rejected the VPN config",
                        error
                    )
                }
                recordDiagnostic("SINGBOX_CONFIG_CHECK_SUCCEEDED", fields = mapOf("version" to Libbox.version()))
                Log.i(TAG, "SINGBOX_CONFIG_CHECK_OK version=" + Libbox.version())
                val overrides = OverrideOptions().apply {
                    autoRedirect = false
                    includePackage = emptyStringIterator()
                    excludePackage = emptyStringIterator()
                }
                startupStage = "SERVICE_START"
                recordDiagnostic("SINGBOX_SERVICE_START_BEGIN", fields = mapOf("startupStage" to startupStage))
                Log.i(TAG, "SINGBOX_SERVICE_START_BEGIN")
                server.startOrReloadService(configJson, overrides)
                recordDiagnostic("SINGBOX_SERVICE_START_SUCCEEDED")
                commandServer = server
                running = true
                recordDiagnostic("SINGBOX_RUNTIME_RUNNING", fields = mapOf(
                    "version" to Libbox.version(), "network" to activeNetworkDiagnosticSnapshot()
                ))
                Log.i(TAG, "SINGBOX_SERVICE_RUNNING version=" + Libbox.version())
            } catch (error: Throwable) {
                val failedClient = statusClient
                statusClient = null
                if (failedClient != null) {
                    Thread({ runCatching { failedClient.disconnect() } }, "GoatVPN-SingBox-StatusStop").start()
                }
                commandServer = null
                running = false
                val closeServiceResult = runCatching { server.closeService() }
                val closeServerResult = runCatching { server.close() }
                recordDiagnostic("SINGBOX_RUNTIME_START_FAILED", "ERROR", error.message.orEmpty(),
                    fields = mapOf(
                        "startupStage" to startupStage,
                        "closeServiceSucceeded" to closeServiceResult.isSuccess,
                        "closeServerSucceeded" to closeServerResult.isSuccess,
                        "closeServiceError" to closeServiceResult.exceptionOrNull()?.javaClass?.simpleName,
                        "closeServerError" to closeServerResult.exceptionOrNull()?.javaClass?.simpleName
                    ), error = error)
                Log.e(TAG, "SINGBOX_START_FAILED type=" + error.javaClass.simpleName, error)
                val failurePrefix = if (startupStage == "CONFIG_CHECK") {
                    "SINGBOX_STRUCTURAL_CONFIG_REJECTION"
                } else {
                    "SINGBOX_RUNTIME_START_FAILURE"
                }
                throw IllegalStateException(
                    "$failurePrefix stage=$startupStage: " + (error.message ?: error.javaClass.simpleName),
                    error
                )
            }
        }
        // CommandClient.connect() performs a blocking local handshake. Run it
        // off the Binder call while the VPN engine is already live.
        runCatching { startStatusClient() }
            .onFailure { Log.e(TAG, "SINGBOX_STATUS_CLIENT_START_FAILED", it) }
    }

    private fun startStatusClient() {
        val handler = Proxy.newProxyInstance(
            CommandClientHandler::class.java.classLoader,
            arrayOf(CommandClientHandler::class.java)
        ) { proxy, method, args ->
            when (method.name) {
                "writeStatus" -> {
                    val status = args?.firstOrNull() as? StatusMessage
                    if (status != null) {
                        synchronized(lock) {
                            trafficSnapshot = longArrayOf(
                                status.uplink,
                                status.downlink,
                                status.uplinkTotal,
                                status.downlinkTotal,
                                if (status.trafficAvailable) 1L else 0L
                            )
                        }
                    }
                    null
                }
                "connected" -> {
                    synchronized(lock) { statusClientConnected = true }
                    recordDiagnostic("SINGBOX_STATUS_CLIENT_CONNECTED_CALLBACK")
                    Log.i(TAG, "SINGBOX_STATUS_CLIENT_CONNECTED_CALLBACK")
                    null
                }
                "disconnected" -> {
                    synchronized(lock) {
                        statusClientConnected = false
                        trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
                    }
                    recordDiagnostic("SINGBOX_STATUS_CLIENT_DISCONNECTED_CALLBACK", "WARN")
                    Log.w(TAG, "SINGBOX_STATUS_CLIENT_DISCONNECTED_CALLBACK")
                    null
                }
                "setDefaultLogLevel", "clearLogs", "writeLogs", "writeGroups",
                "writeOutbounds", "initializeClashMode", "updateClashMode",
                "writeConnectionEvents" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxStatusHandler"
                else -> defaultValue(method.returnType)
            }
        } as CommandClientHandler
        val options = CommandClientOptions().apply {
            statusInterval = 1_000_000_000L
            // libbox v1.14.x command enum: CommandLog=0, CommandStatus=1.
            addCommand(1)
        }
        val client = Libbox.newCommandClient(handler, options)
            ?: throw IllegalStateException("Unable to create sing-box status client")
        statusClient = client
        Thread({
            try {
                recordDiagnostic("SINGBOX_STATUS_CLIENT_CONNECT_BEGIN")
                client.connect()
                recordDiagnostic("SINGBOX_STATUS_CLIENT_CONNECT_RETURNED")
                Log.i(TAG, "SINGBOX_STATUS_CLIENT_CONNECTED")
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (statusClient === client) statusClient = null
                    statusClientConnected = false
                    trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
                }
                recordDiagnostic("SINGBOX_STATUS_CLIENT_CONNECT_FAILED", "ERROR", error.message.orEmpty(), error = error)
                Log.e(TAG, "SINGBOX_STATUS_CLIENT_CONNECT_FAILED", error)
            }
        }, "GoatVPN-SingBox-Status").start()
    }

    private fun stopRuntime(): Boolean = synchronized(lock) {
        recordDiagnostic("SINGBOX_RUNTIME_STOP_REQUESTED", fields = mapOf(
            "running" to running, "commandServerPresent" to (commandServer != null)
        ))
        val server = commandServer ?: run {
            closeDefaultInterfaceMonitor(null)
            statusClientConnected = false
            trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
            running = false
            return@synchronized true
        }
        val client = statusClient
        statusClient = null
        if (client != null) {
            Thread({ runCatching { client.disconnect() } }, "GoatVPN-SingBox-StatusStop").start()
        }
        var serviceClosed = false
        var serverClosed = false
        try {
            server.closeService()
            serviceClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_CLOSE_SERVICE_FAILED", error)
        }
        try {
            server.close()
            serverClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_COMMAND_SERVER_CLOSE_FAILED", error)
        }
        if (serviceClosed && serverClosed) {
            closeDefaultInterfaceMonitor(null)
            commandServer = null
            trafficSnapshot = longArrayOf(0L, 0L, 0L, 0L, 0L)
            statusClientConnected = false
            running = false
            recordDiagnostic("SINGBOX_RUNTIME_STOP_CONFIRMED")
            Log.i(TAG, "SINGBOX_STOP_CONFIRMED")
            true
        } else {
            running = true
            recordDiagnostic("SINGBOX_RUNTIME_STOP_UNCONFIRMED", "ERROR", fields = mapOf(
                "closeServiceSucceeded" to serviceClosed, "closeServerSucceeded" to serverClosed
            ))
            false
        }
    }

    private fun platformInterface(host: ISingBoxVpnHost): PlatformInterface {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "usePlatformAutoDetectInterfaceControl" -> {
                    recordDiagnostic("SINGBOX_PLATFORM_PROTECT_CONTROL_QUERIED", fields = mapOf("enabled" to true))
                    true
                }
                "autoDetectInterfaceControl" -> {
                    val startedAt = SystemClock.elapsedRealtime()
                    val fd = (args?.firstOrNull() as? Number)?.toInt()
                        ?: throw IllegalStateException("sing-box protect callback did not include a socket fd")
                    recordDiagnostic("SINGBOX_SOCKET_PROTECT_BEGIN", fields = mapOf("fdAvailable" to true))
                    try {
                        val socket = ParcelFileDescriptor.fromFd(fd)
                        val network = currentPhysicalNetworkForDns()
                        val boundToPhysicalNetwork = try {
                            if (network != null) {
                                network.bindSocket(socket.fileDescriptor)
                                true
                            } else false
                        } catch (bindError: Throwable) {
                            recordDiagnostic("SINGBOX_SOCKET_NETWORK_BIND_FAILED", "WARN",
                                bindError.message.orEmpty(), fields = mapOf(
                                    "networkHandle" to network?.networkHandle,
                                    "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)
                                ), error = bindError)
                            false
                        }
                        val protected = try { host.protectSocket(socket) } finally { runCatching { socket.close() } }
                        recordDiagnostic("SINGBOX_SOCKET_PROTECT_RESULT",
                            level = if (protected) "INFO" else "ERROR",
                            fields = mapOf(
                                "protected" to protected,
                                "boundToPhysicalNetwork" to boundToPhysicalNetwork,
                                "networkHandle" to network?.networkHandle,
                                "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)
                            ))
                        if (!protected) throw IllegalStateException("VpnService.protect() rejected sing-box socket")
                        null
                    } catch (error: Throwable) {
                        recordDiagnostic("SINGBOX_SOCKET_PROTECT_FAILED", "ERROR", error.message.orEmpty(),
                            fields = mapOf("elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)), error = error)
                        throw error
                    }
                }
                "openTun" -> {
                    val startedAt = SystemClock.elapsedRealtime()
                    val options = args?.firstOrNull() as? TunOptions
                        ?: throw IllegalStateException("sing-box openTun callback omitted TunOptions")
                    recordDiagnostic("SINGBOX_OPEN_TUN_CALLBACK_ENTERED", fields = mapOf(
                        "autoRoute" to options.autoRoute, "mtu" to options.mtu
                    ))
                    try {
                        check(!options.autoRoute) { "sing-box requested auto_route, but GoatVpnService owns Android routes" }
                        check(options.mtu == 9000) { "sing-box TUN MTU mismatch: " + options.mtu }
                        val tun = host.duplicateTunFd()
                            ?: throw IllegalStateException("GoatVpnService did not provide an established TUN")
                        try {
                            val fdBeforeDetach = tun.fd
                            val validBeforeDetach = runCatching { tun.fileDescriptor.valid() }.getOrDefault(false)
                            val fd = tun.detachFd()
                            recordDiagnostic("SINGBOX_OPEN_TUN_FD_DETACHED", fields = mapOf(
                                "fdAvailable" to (fd >= 0),
                                "detachedFd" to fd,
                                "fdBeforeDetach" to fdBeforeDetach,
                                "validBeforeDetach" to validBeforeDetach,
                                "validAfterDetach" to runCatching { tun.fileDescriptor.valid() }.getOrDefault(false),
                                "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)
                            ))
                            recordDiagnostic("SINGBOX_OPEN_TUN_FD_RETURNED", fields = mapOf(
                                "fdAvailable" to (fd >= 0), "detachedFd" to fd,
                                "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)
                            ))
                            check(fd >= 0) { "Detached TUN file descriptor is invalid" }
                            Log.i(TAG, "SINGBOX_TUN_FD_RECEIVED")
                            fd
                        } finally { runCatching { tun.close() } }
                    } catch (error: Throwable) {
                        recordDiagnostic("SINGBOX_OPEN_TUN_FAILED", "ERROR", error.message.orEmpty(),
                            fields = mapOf("elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)), error = error)
                        throw error
                    }
                }
                "usePlatformInterfaceGetter" -> {
                    recordDiagnostic("SINGBOX_PLATFORM_INTERFACE_GETTER_ENABLED", fields = mapOf("enabled" to true))
                    true
                }
                "systemCertificates" -> {
                    val startedAt = SystemClock.elapsedRealtime()
                    val certificates = runCatching {
                        val store = java.security.KeyStore.getInstance("AndroidCAStore").apply { load(null, null) }
                        val values = mutableListOf<String>()
                        val aliases = store.aliases()
                        while (aliases.hasMoreElements()) {
                            val certificate = store.getCertificate(aliases.nextElement()) ?: continue
                            val encoded = android.util.Base64.encodeToString(certificate.encoded, android.util.Base64.NO_WRAP)
                            values += "-----BEGIN CERTIFICATE-----\n$encoded\n-----END CERTIFICATE-----"
                        }
                        values
                    }.onFailure { error ->
                        recordDiagnostic("SINGBOX_SYSTEM_CERTIFICATES_READ_FAILED", "WARN",
                            error.message.orEmpty(), error = error)
                    }.getOrDefault(emptyList())
                    recordDiagnostic("SINGBOX_SYSTEM_CERTIFICATES_READY", fields = mapOf(
                        "count" to certificates.size,
                        "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)
                    ))
                    stringIterator(certificates)
                }
                "getInterfaces" -> {
                    val callbackStartedAt = SystemClock.elapsedRealtime()
                    recordDiagnostic("SINGBOX_PLATFORM_GET_INTERFACES_BEGIN", fields = mapOf(
                        "callbackThread" to Thread.currentThread().name,
                        "callbackArgsCount" to (args?.size ?: 0),
                        "monitorListenerAvailable" to synchronized(networkMonitorLock) { defaultInterfaceListener != null }
                    ))
                    try {
                        val snapshot = buildNetworkInterfaces()
                        recordDiagnostic("SINGBOX_PLATFORM_GET_INTERFACES", fields = mapOf(
                            "interfaceCount" to snapshot.size,
                            "interfaces" to snapshot.map { mapOf("name" to it.name, "index" to it.index, "type" to it.type, "mtu" to it.mtu, "metered" to it.metered) },
                            "network" to activeNetworkDiagnosticSnapshot(),
                            "elapsedMs" to (SystemClock.elapsedRealtime() - callbackStartedAt)
                        ))
                        networkInterfaceIterator(snapshot)
                    } catch (error: Throwable) {
                        recordDiagnostic("SINGBOX_PLATFORM_GET_INTERFACES_FAILED", "ERROR",
                            error.message.orEmpty(), fields = mapOf(
                                "elapsedMs" to (SystemClock.elapsedRealtime() - callbackStartedAt),
                                "callbackThread" to Thread.currentThread().name
                            ), error = error)
                        throw error
                    }
                }
                "startDefaultInterfaceMonitor" -> {
                    val listener = args?.firstOrNull() as? InterfaceUpdateListener
                    recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_MONITOR_REQUESTED", fields = mapOf("listenerAvailable" to (listener != null)))
                    if (listener != null) startDefaultInterfaceMonitor(listener)
                    null
                }
                "closeDefaultInterfaceMonitor" -> {
                    val listener = args?.firstOrNull() as? InterfaceUpdateListener
                    recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_MONITOR_CLOSE_REQUESTED", fields = mapOf(
                        "listenerAvailable" to (listener != null),
                        "listenerIdentity" to (listener?.let { System.identityHashCode(it) }),
                        "callbackThread" to Thread.currentThread().name
                    ))
                    closeDefaultInterfaceMonitor(listener)
                    null
                }
                "clearDNSCache", "registerMyInterface", "closeNeighborMonitor",
                "startNeighborMonitor", "sendNotification", "cancelNotification" -> null
                "underNetworkExtension", "underAppStore", "includeAllNetworks",
                "usePlatformShell", "usePlatformBridge", "useProcFS" -> false
                "readWIFIState" -> Libbox.newWIFIState("", "")
                "localDNSTransport" -> AndroidLocalDnsTransport(::currentPhysicalNetworkForDns)
                "tailscaleHostname" -> "GoatVPN"
                "findConnectionOwner" -> throw UnsupportedOperationException("Connection owner lookup is not enabled")
                "checkPlatformShell", "openShellSession", "lookupUser",
                "lookupSFTPServer", "readSystemSSHHostKey", "createBridge" ->
                    throw UnsupportedOperationException("Unused platform callback: " + method.name)
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxPlatformInterface"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java),
            handler
        ) as PlatformInterface
    }

    private fun commandHandler(host: ISingBoxVpnHost): CommandServerHandler {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "getSystemProxyStatus" -> SystemProxyStatus().apply {
                    available = false
                    enabled = false
                }
                "connectSSHAgent" -> -1
                "writeDebugMessage" -> {
                    val message = args?.firstOrNull()?.toString().orEmpty()
                    val safeMessage = redactNativeLog(message).take(2500)
                    Log.d(TAG, safeMessage)
                    runCatching { host.recordEngineLog("DEBUG", safeMessage) }
                    null
                }
                "serviceStop", "serviceReload", "setSystemProxyEnabled",
                "triggerNativeCrash" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxCommandHandler"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java),
            handler
        ) as CommandServerHandler
    }

    private fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val monitorStartedAt = SystemClock.elapsedRealtime()
        recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_MONITOR_START_BEGIN", fields = mapOf(
            "listenerIdentity" to System.identityHashCode(listener),
            "callbackThread" to Thread.currentThread().name,
            "sdk" to Build.VERSION.SDK_INT
        ))
        closeDefaultInterfaceMonitor(null)
        synchronized(networkMonitorLock) {
            defaultInterfaceListener = listener
            defaultInterfaceGeneration++
            networkMonitorThread = HandlerThread("GoatVPN-SingBox-Network").apply { start() }
            networkMonitorHandler = Handler(networkMonitorThread!!.looper)
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val physical = isPhysicalNetwork(network)
                recordDiagnostic("SINGBOX_NETWORK_CALLBACK_AVAILABLE", fields = networkCallbackSnapshot(network) +
                    mapOf("physicalCandidate" to physical, "listenerIdentity" to System.identityHashCode(listener)))
                if (physical) updateDefaultInterface(network, listener)
            }

            override fun onLost(network: Network) {
                val isCurrent = synchronized(networkMonitorLock) { lastDefaultNetwork == network }
                recordDiagnostic("SINGBOX_NETWORK_CALLBACK_LOST", level = if (isCurrent) "WARN" else "INFO",
                    fields = networkCallbackSnapshot(network) + mapOf("wasCurrentDefault" to isCurrent))
                if (isCurrent) updateDefaultInterface(null, listener)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val physical = isPhysicalNetwork(network)
                recordDiagnostic("SINGBOX_NETWORK_CALLBACK_CAPABILITIES_CHANGED", fields = mapOf(
                    "networkHandle" to network.networkHandle,
                    "transports" to listOf(
                        "CELLULAR" to NetworkCapabilities.TRANSPORT_CELLULAR,
                        "WIFI" to NetworkCapabilities.TRANSPORT_WIFI,
                        "VPN" to NetworkCapabilities.TRANSPORT_VPN
                    ).filter { networkCapabilities.hasTransport(it.second) }.map { it.first },
                    "internet" to networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    "notVpn" to networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                    "validated" to networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    "physicalCandidate" to physical,
                    "listenerIdentity" to System.identityHashCode(listener),
                    "thread" to Thread.currentThread().name
                ))
                if (physical) updateDefaultInterface(network, listener)
                else {
                    val isCurrent = synchronized(networkMonitorLock) { lastDefaultNetwork == network }
                    if (isCurrent) updateDefaultInterface(null, listener)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) {
                val physical = isPhysicalNetwork(network)
                recordDiagnostic("SINGBOX_NETWORK_CALLBACK_LINK_PROPERTIES_CHANGED", fields = mapOf(
                    "networkHandle" to network.networkHandle,
                    "interfaceName" to linkProperties.interfaceName,
                    "dnsServerCount" to linkProperties.dnsServers.size,
                    "routeCount" to linkProperties.routes.size,
                    "linkAddressCount" to linkProperties.linkAddresses.size,
                    "physicalCandidate" to physical,
                    "thread" to Thread.currentThread().name
                ))
                if (physical) updateDefaultInterface(network, listener)
            }
        }
        val handler: Handler = synchronized(networkMonitorLock) {
            defaultNetworkCallback = callback
            networkMonitorHandler ?: Handler(
                requireNotNull(networkMonitorThread) { "Sing-box network monitor thread is unavailable" }.looper
            ).also { networkMonitorHandler = it }
        }
        try {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .build()
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    connectivity.registerBestMatchingNetworkCallback(request, callback, handler)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                    // Android 9-11 registerDefaultNetworkCallback can report the VPN
                    // interface instead of the underlying physical network.
                    connectivity.requestNetwork(request, callback, handler)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                    connectivity.registerDefaultNetworkCallback(callback, handler)
                }
                else -> {
                    connectivity.registerDefaultNetworkCallback(callback)
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                connectivity.activeNetwork?.let { updateDefaultInterface(it, listener) }
            }
            recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_MONITOR_STARTED", fields = activeNetworkDiagnosticSnapshot() + mapOf(
                "elapsedMs" to (SystemClock.elapsedRealtime() - monitorStartedAt),
                "listenerIdentity" to System.identityHashCode(listener),
                "callbackRegistered" to true
            ))
            Log.i(TAG, "SINGBOX_DEFAULT_INTERFACE_MONITOR_STARTED sdk=\${Build.VERSION.SDK_INT}")
        } catch (error: Throwable) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            synchronized(networkMonitorLock) {
                if (defaultNetworkCallback === callback) defaultNetworkCallback = null
                if (defaultInterfaceListener === listener) {
                    defaultInterfaceListener = null
                    defaultInterfaceGeneration++
                }
            }
            networkMonitorThread?.quitSafely()
            networkMonitorThread = null
            networkMonitorHandler = null
            recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_MONITOR_START_FAILED", "ERROR", error.message.orEmpty(), error = error)
            Log.e(TAG, "SINGBOX_DEFAULT_INTERFACE_MONITOR_START_FAILED", error)
        }
    }

    private fun networkCallbackSnapshot(network: Network): Map<String, Any?> {
        val capabilities = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
        val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull()
        return mapOf(
            "networkHandle" to network.networkHandle,
            "transports" to capabilities?.let { caps ->
                listOf(
                    "CELLULAR" to NetworkCapabilities.TRANSPORT_CELLULAR,
                    "WIFI" to NetworkCapabilities.TRANSPORT_WIFI,
                    "VPN" to NetworkCapabilities.TRANSPORT_VPN
                ).filter { caps.hasTransport(it.second) }.map { it.first }
            },
            "internet" to capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            "notVpn" to capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            "validated" to capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            "interfaceName" to link?.interfaceName,
            "dnsServerCount" to link?.dnsServers?.size,
            "routeCount" to link?.routes?.size,
            "thread" to Thread.currentThread().name
        )
    }

    private fun currentPhysicalNetworkForDns(): Network? {
        val monitored = synchronized(networkMonitorLock) { lastDefaultNetwork }
        if (monitored != null && isPhysicalNetwork(monitored)) return monitored
        return connectivity.allNetworks.asSequence()
            .filter(::isPhysicalNetwork)
            .sortedWith(compareByDescending<Network> { network ->
                runCatching { connectivity.getNetworkCapabilities(network)
                    ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                }.getOrDefault(false)
            }.thenByDescending { network ->
                runCatching { connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                }.getOrDefault(false)
            })
            .firstOrNull()
    }

    private fun isPhysicalNetwork(network: Network): Boolean {
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
            ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        val closeStartedAt = SystemClock.elapsedRealtime()
        val cleanup = synchronized(networkMonitorLock) {
            if (listener != null && defaultInterfaceListener !== listener) return
            defaultInterfaceListener = null
            defaultInterfaceGeneration++
            hasReportedDefaultInterface = false
            lastDefaultNetwork = null
            lastDefaultInterfaceName = null
            lastDefaultInterfaceIndex = -1
            val callback = defaultNetworkCallback
            defaultNetworkCallback = null
            val thread = networkMonitorThread
            networkMonitorThread = null
            networkMonitorHandler = null
            callback to thread
        }
        val callback = cleanup.first
        if (callback != null) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
                .onFailure { Log.w(TAG, "SINGBOX_DEFAULT_INTERFACE_MONITOR_CLOSE_FAILED", it) }
        }
        cleanup.second?.quitSafely()
        recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_MONITOR_CLOSED", fields = mapOf(
            "callbackWasRegistered" to (callback != null),
            "threadWasRunning" to (cleanup.second != null),
            "requestedListenerAvailable" to (listener != null),
            "elapsedMs" to (SystemClock.elapsedRealtime() - closeStartedAt),
            "callbackThread" to Thread.currentThread().name
        ))
    }

    private fun updateDefaultInterface(network: Network?, listener: InterfaceUpdateListener) {
        val generation = synchronized(networkMonitorLock) {
            if (defaultInterfaceListener !== listener) return
            defaultInterfaceGeneration++
            defaultInterfaceGeneration
        }
        if (network == null) {
            val shouldClear = synchronized(networkMonitorLock) {
                if (defaultInterfaceListener !== listener || generation != defaultInterfaceGeneration) false
                else {
                    val changed = !hasReportedDefaultInterface ||
                        lastDefaultNetwork != null || lastDefaultInterfaceName != null
                    hasReportedDefaultInterface = true
                    lastDefaultNetwork = null
                    lastDefaultInterfaceName = null
                    lastDefaultInterfaceIndex = -1
                    changed
                }
            }
            if (shouldClear) {
                recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_CLEARED", "WARN", fields = activeNetworkDiagnosticSnapshot())
                runCatching { listener.updateDefaultInterface("", -1, false, false) }
                    .onFailure {
                        recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_CLEAR_FAILED", "ERROR", it.message.orEmpty(), error = it)
                        Log.e(TAG, "SINGBOX_DEFAULT_INTERFACE_CLEAR_FAILED", it)
                    }
            }
            return
        }
        val interfaceName = runCatching {
            connectivity.getLinkProperties(network)?.interfaceName
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return

        Thread({
            repeat(10) {
                val stillCurrent = synchronized(networkMonitorLock) {
                    defaultInterfaceListener === listener && generation == defaultInterfaceGeneration
                }
                if (!stillCurrent) return@Thread
                val index = runCatching {
                    JavaNetworkInterface.getByName(interfaceName)?.index
                }.getOrNull()
                if (index != null && index > 0) {
                    val shouldUpdate = synchronized(networkMonitorLock) {
                        if (defaultInterfaceListener !== listener || generation != defaultInterfaceGeneration) false
                        else {
                            val changed = !hasReportedDefaultInterface ||
                                lastDefaultNetwork != network ||
                                lastDefaultInterfaceName != interfaceName ||
                                lastDefaultInterfaceIndex != index
                            hasReportedDefaultInterface = true
                            lastDefaultNetwork = network
                            lastDefaultInterfaceName = interfaceName
                            lastDefaultInterfaceIndex = index
                            changed
                        }
                    }
                    if (shouldUpdate) {
                        recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_UPDATED", fields = mapOf(
                            "interfaceName" to interfaceName, "interfaceIndex" to index,
                            "network" to activeNetworkDiagnosticSnapshot()
                        ))
                        runCatching { listener.updateDefaultInterface(interfaceName, index, false, false) }
                            .onFailure {
                                recordDiagnostic("SINGBOX_DEFAULT_INTERFACE_UPDATE_FAILED", "ERROR", it.message.orEmpty(), error = it)
                                Log.e(TAG, "SINGBOX_DEFAULT_INTERFACE_UPDATE_FAILED", it)
                            }
                        Log.i(TAG, "SINGBOX_DEFAULT_INTERFACE_UPDATED name=$interfaceName index=$index")
                    }
                    return@Thread
                }
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
            Log.w(TAG, "SINGBOX_DEFAULT_INTERFACE_INDEX_UNAVAILABLE name=$interfaceName")
        }, "GoatVPN-SingBox-DefaultInterface").apply { isDaemon = true }.start()
    }

    private fun networkInterfaceIterator(interfaces: List<LibboxNetworkInterface> = buildNetworkInterfaces()): NetworkInterfaceIterator {
        var index = 0
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "hasNext" -> index < interfaces.size
                "next" -> interfaces.getOrNull(index++)
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxNetworkInterfaceIterator(size=\${interfaces.size})"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            NetworkInterfaceIterator::class.java.classLoader,
            arrayOf(NetworkInterfaceIterator::class.java),
            handler
        ) as NetworkInterfaceIterator
    }

    private fun buildNetworkInterfaces(): List<LibboxNetworkInterface> {
        val javaInterfaces = runCatching {
            JavaNetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val result = mutableListOf<LibboxNetworkInterface>()
        val seen = mutableSetOf<String>()
        for (network in runCatching { connectivity.allNetworks.toList() }.getOrDefault(emptyList())) {
            val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: continue
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: continue
            // Never expose the VPN TUN created by this service as an outbound
            // physical interface. Doing so can make libbox select its own TUN
            // as the default route and recursively route the VPN through itself.
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                continue
            }
            val name = link.interfaceName?.takeIf { it.isNotBlank() } ?: continue
            if (!seen.add(name)) continue
            val javaInterface = javaInterfaces.firstOrNull { it.name == name } ?: continue
            val item = LibboxNetworkInterface().apply {
                this.name = name
                this.index = javaInterface.index
                this.dnsServer = stringIterator(link.dnsServers.mapNotNull { it.hostAddress })
                // The libbox 1.14.9 generated Android NetworkInterface binding does not
                // expose dnsSearchDomain. Keep the supported gateway iterator non-null.
                this.gateway = emptyStringIterator()
                this.addresses = stringIterator(javaInterface.interfaceAddresses.mapNotNull { address ->
                    val host = if (address.address is Inet6Address) {
                        runCatching { Inet6Address.getByAddress(address.address.address).hostAddress }.getOrNull()
                    } else {
                        address.address.hostAddress
                    }
                    host?.let { "$it/${address.networkPrefixLength}" }
                })
                this.type = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                    else -> Libbox.InterfaceTypeOther
                }
                this.mtu = runCatching { javaInterface.mtu }.getOrDefault(0)
                this.metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                var interfaceFlags = 0
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    interfaceFlags = interfaceFlags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
                }
                if (runCatching { javaInterface.isLoopback }.getOrDefault(false)) {
                    interfaceFlags = interfaceFlags or OsConstants.IFF_LOOPBACK
                }
                if (runCatching { javaInterface.isPointToPoint }.getOrDefault(false)) {
                    interfaceFlags = interfaceFlags or OsConstants.IFF_POINTOPOINT
                }
                if (runCatching { javaInterface.supportsMulticast() }.getOrDefault(false)) {
                    interfaceFlags = interfaceFlags or OsConstants.IFF_MULTICAST
                }
                this.flags = interfaceFlags
            }
            result += item
        }
        recordDiagnostic(
            "SINGBOX_PLATFORM_INTERFACES_ENUMERATED",
            level = if (result.isNotEmpty()) "INFO" else "WARN",
            fields = mapOf(
                "count" to result.size,
                "interfaces" to result.map { item ->
                    mapOf("name" to item.name, "index" to item.index, "type" to item.type,
                        "mtu" to item.mtu, "flags" to item.flags,
                        "addressCount" to runCatching { item.addresses?.len() }.getOrNull())
                },
                "vpnInterfacesExcluded" to true
            )
        )
        return result
    }

    private fun stringIterator(values: List<String>): StringIterator {
        var index = 0
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "len" -> values.size
                "hasNext" -> index < values.size
                "next" -> values.getOrNull(index++) ?: ""
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxStringIterator(size=\${values.size})"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            StringIterator::class.java.classLoader,
            arrayOf(StringIterator::class.java),
            handler
        ) as StringIterator
    }

    private fun emptyStringIterator(): StringIterator = stringIterator(emptyList())

    private fun redactNativeLog(input: String): String {
        return input
            .replace(Regex("(?i)(password|passwd|auth(?:_str)?|secret|uuid|token|authorization|private[_-]?key)(\\s*[=:]\\s*)[^\\s,;]+"), "$1$2[REDACTED]")
            .replace(Regex("(?i)(vless|vmess|trojan|ss|ssr|hysteria|hysteria2|tuic|anytls|shadowtls|masque|wireguard|wg|naive|socks5|socks4|socks|https?|ssh)://[^\\s]+"), "$1://[REDACTED]")
    }

    override fun onDestroy() {
        recordDiagnostic("SINGBOX_RUNTIME_SERVICE_DESTROYED", "WARN", fields = mapOf("running" to running))
        closeDefaultInterfaceMonitor(null)
        stopRuntime()
        super.onDestroy()
    }
}
