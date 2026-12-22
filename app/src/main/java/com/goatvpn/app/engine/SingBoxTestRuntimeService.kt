package com.goatvpn.app.engine

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.system.OsConstants
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.os.Debug
import com.goatvpn.app.DiagnosticLogger
import android.util.Log
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import org.json.JSONObject
import java.io.File
import java.net.Inet6Address
import java.net.NetworkInterface as AndroidNetworkInterface
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated sing-box runtime for automated config tests.
 *
 * This service MUST remain in :singbox_test. It never opens a TUN: the
 * caller supplies a test-only loopback SOCKS inbound in configJson and owns
 * the HTTP/download measurements. The production VPN runtime remains in
 * :singbox_engine, and Xray remains in :xray_test.
 */
class SingBoxTestRuntimeService : Service() {
    companion object {
        private const val TAG = "GoatVPN-SingBoxTest"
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
    private var server: CommandServer? = null
    private var running = false

    private val binder = object : ISingBoxTestEngine.Stub() {
        override fun startTest(configJson: String, host: ISingBoxVpnHost) =
            startRuntime(configJson, host)
        override fun stopTest(): Boolean = stopRuntime()
        override fun isTestRunning(): Boolean = synchronized(lock) { running }
        override fun engineVersion(): String = runCatching { Libbox.version() }.getOrDefault(ENGINE_VERSION)
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.recordHistoricalProcessExitInfo(applicationContext, "$packageName:singbox_test")
        recordDiagnostic("SINGBOX_TEST_RUNTIME_PROCESS_CREATED", fields = mapOf(
            "pid" to android.os.Process.myPid(), "sdk" to Build.VERSION.SDK_INT,
            "androidRelease" to Build.VERSION.RELEASE, "manufacturer" to Build.MANUFACTURER,
            "model" to Build.MODEL, "libboxExpectedVersion" to ENGINE_VERSION
        ))
    }

    override fun onBind(intent: Intent?): IBinder {
        recordDiagnostic("SINGBOX_TEST_RUNTIME_BIND_REQUESTED")
        return binder
    }

    private fun recordDiagnostic(event: String, level: String = "INFO", message: String = "",
        fields: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
        DiagnosticLogger.record("ENGINE", event, level = level, module = "SingBoxTestRuntimeService",
            message = message, fields = fields + mapOf(
                "runtimePid" to android.os.Process.myPid(), "runtimeProcess" to ":singbox_test",
                "libboxVersion" to ENGINE_VERSION, "thread" to Thread.currentThread().name
            ), error = error)
    }

    private fun memorySnapshot(): Map<String, Any?> = runCatching {
        val manager = getSystemService(android.content.Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        val runtime = Runtime.getRuntime()
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        mapOf(
            "pssKb" to Debug.getPss(),
            "runtimeUsedMb" to (usedBytes / (1024L * 1024L)),
            "runtimeMaxMb" to (runtime.maxMemory() / (1024L * 1024L)),
            "systemAvailableMb" to (info.availMem / (1024L * 1024L)),
            "systemLowMemory" to info.lowMemory,
            "systemThresholdMb" to (info.threshold / (1024L * 1024L))
        )
    }.getOrDefault(emptyMap())

    private fun ensureSetup() {
        if (setupComplete) return
        synchronized(setupLock) {
            if (setupComplete) return
            val base = File(filesDir, "singbox-test").apply { mkdirs() }
            val work = File(filesDir, "singbox-test-work").apply { mkdirs() }
            val temp = File(cacheDir, "singbox-test").apply { mkdirs() }
            val info = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val version = info.versionName ?: "1.0"
            DiagnosticLogger.collectSingBoxCrashReports(applicationContext, "singbox-test-work", "GoatVPN-SingBox-Test")
            Libbox.setup(SetupOptions().apply {
                basePath = base.absolutePath
                workingPath = work.absolutePath
                tempPath = temp.absolutePath
                fixAndroidStack = true
                commandServerListenPort = 0
                commandServerSecret = ""
                // Isolated runtime: bounded native logs expose dialer/routing failures.
                logMaxLines = 600L
                debug = true
                crashReportSource = "GoatVPN-SingBox-Test"
                appVersion = version
                appMarketingVersion = version
                oomKillerEnabled = false
                oomKillerDisabled = true
                oomMemoryLimit = 0L
                powerReportEnabled = false
                platformMetadata = JSONObject().apply {
                    put("os", "Android " + Build.VERSION.RELEASE)
                    put("sdk", Build.VERSION.SDK_INT)
                    put("device", Build.MANUFACTURER + "/" + Build.MODEL)
                    put("role", "isolated-config-test")
                }.toString()
            })
            setupComplete = true
            Log.i(TAG, "SINGBOX_TEST_SETUP_OK version=$ENGINE_VERSION pid=${android.os.Process.myPid()}")
        }
    }

    private fun startRuntime(configJson: String, host: ISingBoxVpnHost) {
        require(configJson.isNotBlank()) { "sing-box test config is empty" }
        val startRequestedAt = SystemClock.elapsedRealtime()
        recordDiagnostic("SINGBOX_TEST_RUNTIME_START_REQUESTED", fields = mapOf(
            "configBytes" to configJson.toByteArray(Charsets.UTF_8).size,
            "inboundCount" to (runCatching { JSONObject(configJson).optJSONArray("inbounds")?.length() }.getOrNull() ?: -1),
            "outboundCount" to (runCatching { JSONObject(configJson).optJSONArray("outbounds")?.length() }.getOrNull() ?: -1),
            "memory" to memorySnapshot()
        ))
        val config = JSONObject(configJson)
        val inbounds = config.optJSONArray("inbounds")
            ?: throw IllegalArgumentException("sing-box test config has no inbounds")
        val hasLoopbackSocks = (0 until inbounds.length()).any { index ->
            val inbound = inbounds.optJSONObject(index) ?: return@any false
            inbound.optString("type") == "socks" &&
                inbound.optString("listen") in setOf("127.0.0.1", "localhost") &&
                inbound.optInt("listen_port") in 1..65535
        }
        require(hasLoopbackSocks) { "test config must expose a loopback SOCKS inbound" }
        require((0 until inbounds.length()).none {
            inbounds.optJSONObject(it)?.optString("type") == "tun"
        }) { "isolated sing-box test runtime must never create a TUN inbound" }

        synchronized(lock) {
            check(server == null) { "sing-box test runtime is already allocated" }
            ensureSetup()
            val next = Libbox.newCommandServer(commandHandler(host), platformInterface(host))
            var startupStage = "COMMAND_SERVER_START"
            try {
                recordDiagnostic("SINGBOX_TEST_COMMAND_SERVER_START_BEGIN")
                Log.i(TAG, "SINGBOX_TEST_COMMAND_SERVER_START_BEGIN")
                next.start()
                recordDiagnostic("SINGBOX_TEST_COMMAND_SERVER_START_SUCCEEDED")
                startupStage = "CONFIG_CHECK"
                Log.i(TAG, "SINGBOX_TEST_CONFIG_CHECK_BEGIN")
                try {
                    Libbox.checkConfig(configJson)
                } catch (error: Throwable) {
                    recordDiagnostic("SINGBOX_TEST_CONFIG_CHECK_FAILED", "ERROR", error.message.orEmpty(), error = error)
                    Log.e(TAG, "SINGBOX_STRUCTURAL_CONFIG_REJECTION stage=CONFIG_CHECK", error)
                    throw IllegalStateException(
                        "SINGBOX_STRUCTURAL_CONFIG_REJECTION: Libbox.checkConfig rejected the generated sing-box config",
                        error
                    )
                }
                recordDiagnostic("SINGBOX_TEST_CONFIG_CHECK_SUCCEEDED", fields = mapOf("version" to Libbox.version()))
                Log.i(TAG, "SINGBOX_TEST_CONFIG_CHECK_OK version=${Libbox.version()}")
                startupStage = "SERVICE_START"
                val overrides = OverrideOptions().apply {
                    autoRedirect = false
                    includePackage = emptyStringIterator()
                    excludePackage = emptyStringIterator()
                }
                recordDiagnostic("SINGBOX_TEST_SERVICE_START_BEGIN")
                next.startOrReloadService(configJson, overrides)
                server = next
                running = true
                recordDiagnostic("SINGBOX_TEST_RUNTIME_RUNNING", fields = mapOf(
                    "version" to Libbox.version(), "elapsedMs" to (SystemClock.elapsedRealtime() - startRequestedAt)
                ))
                Log.i(TAG, "SINGBOX_TEST_RUNTIME_RUNNING version=${Libbox.version()}")
            } catch (error: Throwable) {
                val closeServiceResult = runCatching { next.closeService() }
                val closeServerResult = runCatching { next.close() }
                running = false
                server = null
                recordDiagnostic("SINGBOX_TEST_RUNTIME_START_FAILED", "ERROR", error.message.orEmpty(),
                    fields = mapOf("startupStage" to startupStage,
                        "closeServiceSucceeded" to closeServiceResult.isSuccess,
                        "closeServerSucceeded" to closeServerResult.isSuccess,
                        "elapsedMs" to (SystemClock.elapsedRealtime() - startRequestedAt)), error = error)
                Log.e(TAG, "SINGBOX_TEST_START_FAILED stage=$startupStage", error)
                val prefix = if (startupStage == "CONFIG_CHECK") {
                    "SINGBOX_STRUCTURAL_CONFIG_REJECTION"
                } else {
                    "SINGBOX_RUNTIME_START_FAILURE"
                }
                throw IllegalStateException("$prefix stage=$startupStage: ${error.message}", error)
            }
        }
    }

    private fun stopRuntime(): Boolean = synchronized(lock) {
        val current = server ?: return@synchronized true
        var serviceClosed = false
        var serverClosed = false
        try {
            current.closeService()
            serviceClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_TEST_CLOSE_SERVICE_FAILED", error)
        }
        try {
            current.close()
            serverClosed = true
        } catch (error: Throwable) {
            Log.e(TAG, "SINGBOX_TEST_CLOSE_SERVER_FAILED", error)
        }
        if (serviceClosed && serverClosed) {
            server = null
            running = false
            recordDiagnostic("SINGBOX_TEST_RUNTIME_STOP_CONFIRMED", fields = mapOf("memory" to memorySnapshot()))
            Log.i(TAG, "SINGBOX_TEST_STOP_CONFIRMED")
            true
        } else {
            running = true
            recordDiagnostic("SINGBOX_TEST_RUNTIME_STOP_UNCONFIRMED", "ERROR", fields = mapOf(
                "closeServiceSucceeded" to serviceClosed, "closeServerSucceeded" to serverClosed
            ))
            false
        }
    }

    private fun platformInterface(host: ISingBoxVpnHost): PlatformInterface {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "usePlatformAutoDetectInterfaceControl" -> {
                    recordDiagnostic("SINGBOX_TEST_PLATFORM_PROTECT_CONTROL_QUERIED",
                        fields = mapOf("enabled" to true, "callbackMethod" to "autoDetectInterfaceControl"))
                    true
                }
                "autoDetectInterfaceControl" -> {
                    val startedAt = SystemClock.elapsedRealtime()
                    val fd = (args?.firstOrNull() as? Number)?.toInt()
                        ?: throw IllegalStateException("sing-box protect callback omitted socket fd")
                    recordDiagnostic("SINGBOX_TEST_SOCKET_PROTECT_BEGIN", fields = mapOf("fdAvailable" to true))
                    try {
                        val socket = ParcelFileDescriptor.fromFd(fd)
                        val protected = try { host.protectSocket(socket) } finally { runCatching { socket.close() } }
                        recordDiagnostic("SINGBOX_TEST_SOCKET_PROTECT_RESULT",
                            level = if (protected) "INFO" else "ERROR",
                            fields = mapOf("protected" to protected, "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)))
                        if (!protected) throw IllegalStateException("VpnService.protect() rejected sing-box test socket")
                        null
                    } catch (error: Throwable) {
                        recordDiagnostic("SINGBOX_TEST_SOCKET_PROTECT_FAILED", "ERROR", error.message.orEmpty(),
                            fields = mapOf("elapsedMs" to (SystemClock.elapsedRealtime() - startedAt)), error = error)
                        throw error
                    }
                }
                "openTun" -> {
                    recordDiagnostic("SINGBOX_TEST_UNEXPECTED_OPEN_TUN", "ERROR")
                    throw UnsupportedOperationException("sing-box test runtime must not open TUN")
                }
                "getInterfaces" -> networkInterfaceIterator()
                "startDefaultInterfaceMonitor" -> {
                    notifyDefaultInterface(args?.firstOrNull())
                    null
                }
                "closeDefaultInterfaceMonitor" -> null
                "clearDNSCache", "registerMyInterface", "closeNeighborMonitor", "startNeighborMonitor",
                "sendNotification", "cancelNotification" -> null
                "underNetworkExtension", "underAppStore", "includeAllNetworks",
                "usePlatformShell", "usePlatformBridge", "useProcFS" -> false
                "readWIFIState" -> Libbox.newWIFIState("", "")
                "localDNSTransport" -> null
                "tailscaleHostname" -> "GoatVPN-Test"
                "findConnectionOwner" -> throw UnsupportedOperationException("Connection owner lookup is disabled")
                "checkPlatformShell", "openShellSession", "lookupUser", "lookupSFTPServer",
                "readSystemSSHHostKey", "createBridge" ->
                    throw UnsupportedOperationException("Unused sing-box test platform callback: ${method.name}")
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxTestPlatform"
                else -> {
                    if (method.declaringClass != Any::class.java) {
                        recordDiagnostic("SINGBOX_TEST_PLATFORM_METHOD", level = "DEBUG",
                            fields = mapOf("method" to method.name,
                                "argumentTypes" to args?.map { it?.javaClass?.simpleName ?: "null" },
                                "returnType" to method.returnType.simpleName))
                    }
                    defaultValue(method.returnType)
                }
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
                "getSystemProxyStatus" -> SystemProxyStatus().apply { available = false; enabled = false }
                "connectSSHAgent" -> -1
                "writeDebugMessage" -> {
                    val message = args?.firstOrNull()?.toString().orEmpty()
                    val safe = message
                        .replace(Regex("(?i)(password|secret|uuid|token|private[_-]?key)(\\s*[=:]\\s*)[^\\s,;]+"), "$1$2[REDACTED]")
                        .take(2000)
                    Log.d(TAG, safe)
                    runCatching { host.recordEngineLog("DEBUG", safe) }
                    null
                }
                "serviceStop", "serviceReload", "setSystemProxyEnabled", "triggerNativeCrash" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxTestCommandHandler"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java),
            handler
        ) as CommandServerHandler
    }

    /**
     * libbox's Android platform wrapper uses this inventory to resolve the
     * default outbound interface. Returning an empty iterator makes the core
     * report "missing default interface" even while Android has a validated
     * cellular/Wi-Fi network.
     */
    private fun physicalNetworkInterfaces(): List<LibboxNetworkInterface> = runCatching {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val osInterfaces = AndroidNetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        connectivity.allNetworks.mapNotNull { network ->
            val capabilities = connectivity.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return@mapNotNull null
            val link = connectivity.getLinkProperties(network) ?: return@mapNotNull null
            val name = link.interfaceName?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val osInterface = osInterfaces.firstOrNull { it.name == name } ?: return@mapNotNull null
            val addresses = osInterface.interfaceAddresses.mapNotNull { entry ->
                val address = entry.address ?: return@mapNotNull null
                val host = if (address is Inet6Address) {
                    Inet6Address.getByAddress(address.address).hostAddress
                } else {
                    address.hostAddress
                }
                host?.let { "$it/${entry.networkPrefixLength}" }
            }
            val dnsServers = link.dnsServers.mapNotNull { it.hostAddress }
            val searchDomains = link.domains?.split(Regex("""[,\s]+"""))
                ?.filter(String::isNotBlank).orEmpty()
            val gateways = link.routes
                .filter { it.destination.prefixLength == 0 }
                .mapNotNull { it.gateway }
                .filterNot { it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }
            val type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            var flags = 0
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (runCatching { osInterface.isLoopback }.getOrDefault(false)) flags = flags or OsConstants.IFF_LOOPBACK
            if (runCatching { osInterface.isPointToPoint }.getOrDefault(false)) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { osInterface.supportsMulticast() }.getOrDefault(false)) flags = flags or OsConstants.IFF_MULTICAST
            val mtu = runCatching { osInterface.mtu }.getOrDefault(0)
            LibboxNetworkInterface().apply {
                index = osInterface.index
                this.mtu = mtu
                this.name = name
                this.addresses = stringIterator(addresses)
                this.flags = flags
                this.type = type
                this.dnsServer = stringIterator(dnsServers)
                // libbox 1.14.9's generated Android NetworkInterface binding does not
                // expose DNSSearchDomain; keep the parsed domains in diagnostics only.
                this.gateway = stringIterator(gateways)
                this.metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }
        }.sortedBy { networkInterface ->
            when (networkInterface.type) {
                Libbox.InterfaceTypeCellular -> 0
                Libbox.InterfaceTypeWIFI -> 1
                Libbox.InterfaceTypeEthernet -> 2
                else -> 3
            }
        }.also { interfaces ->
            recordDiagnostic("SINGBOX_TEST_PLATFORM_INTERFACES_ENUMERATED",
                level = if (interfaces.isNotEmpty()) "INFO" else "ERROR",
                fields = mapOf("count" to interfaces.size,
                    "interfaces" to interfaces.map { mapOf("name" to it.name,
                        "index" to it.index, "mtu" to it.mtu, "type" to it.type,
                        "flags" to it.flags, "addressCount" to it.addresses?.let { iterator -> iterator.len() },
                        "metered" to it.metered) }))
        }
    }.getOrElse { error ->
        recordDiagnostic("SINGBOX_TEST_PLATFORM_INTERFACES_ENUMERATION_FAILED", "ERROR",
            error.message.orEmpty(), error = error)
        emptyList()
    }

    private fun notifyDefaultInterface(listener: Any?) {
        val selected = physicalNetworkInterfaces().firstOrNull()
        if (selected == null) {
            recordDiagnostic("SINGBOX_TEST_DEFAULT_INTERFACE_UNAVAILABLE", "ERROR")
            return
        }
        if (listener == null) {
            recordDiagnostic("SINGBOX_TEST_DEFAULT_INTERFACE_LISTENER_MISSING", "ERROR")
            return
        }
        try {
            val callback = listener.javaClass.methods.firstOrNull {
                it.name == "updateDefaultInterface" && it.parameterTypes.size == 4
            } ?: throw NoSuchMethodException("updateDefaultInterface")
            callback.invoke(listener, selected.name, selected.index,
                selected.metered, false)
            recordDiagnostic("SINGBOX_TEST_DEFAULT_INTERFACE_UPDATE_SENT", fields = mapOf(
                "interfaceName" to selected.name, "interfaceIndex" to selected.index,
                "interfaceType" to selected.type, "metered" to selected.metered))
        } catch (error: Throwable) {
            recordDiagnostic("SINGBOX_TEST_DEFAULT_INTERFACE_UPDATE_FAILED", "ERROR",
                error.message.orEmpty(), error = error,
                fields = mapOf("interfaceName" to selected.name, "interfaceIndex" to selected.index))
        }
    }

    private fun networkInterfaceIterator(): NetworkInterfaceIterator {
        val interfaces = physicalNetworkInterfaces()
        var index = 0
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "hasNext" -> index < interfaces.size
                "next" -> interfaces.getOrNull(index++)
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GoatVPNSingBoxTestInterfaces(${interfaces.size})"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            NetworkInterfaceIterator::class.java.classLoader,
            arrayOf(NetworkInterfaceIterator::class.java),
            handler
        ) as NetworkInterfaceIterator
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
                "toString" -> "GoatVpnStringIterator(${values.size})"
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

    override fun onDestroy() {
        recordDiagnostic("SINGBOX_TEST_RUNTIME_SERVICE_DESTROYED", "WARN", fields = mapOf("running" to running))
        stopRuntime()
        super.onDestroy()
    }
}
