package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import com.gmvpn.engine.SingBoxRenderer
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.WIFIState
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.StringIterator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.net.InetAddress
import java.net.NetworkInterface as JavaNetworkInterface

/**
 * Real sing-box 1.14.9 runtime for Probe's local SOCKS-only measurements.
 * The Probe process is already bound to the verified direct Wi-Fi or cellular Network.
 */
internal class SingBoxProbeCore(context: Context) {
    private val app = context.applicationContext

    data class Session internal constructor(
        val port: Int,
        internal val commandServer: CommandServer,
        val outboundTag: String
    )

    data class NativeSpeedMeasurement(
        val bytesRead: Long,
        val speedBytesPerSecond: Double,
        val ttfbMs: Long,
        val transferMs: Long,
        val targetBytes: Long,
        val warmupBytes: Long,
        val countedBytes: Long,
        val timeoutMs: Long,
        val statusCode: Int,
        val complete: Boolean,
        val error: String?
    )

    companion object {
        private const val TAG = "GMVPNProbeSingBox"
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

    private fun ensureSetup() {
        if (setupComplete) return
        synchronized(setupLock) {
            if (setupComplete) return
            val base = File(app.filesDir, "singbox").apply { mkdirs() }
            val work = File(app.filesDir, "singbox-work").apply { mkdirs() }
            val temp = File(app.cacheDir, "singbox").apply { mkdirs() }
            val setupOptions = SetupOptions().apply {
                basePath = base.absolutePath
                workingPath = work.absolutePath
                tempPath = temp.absolutePath
                fixAndroidStack = false
                commandServerListenPort = 0
                commandServerSecret = ""
                logMaxLines = 2000L
                debug = true
                crashReportSource = "GMVPN-Probe"
                appVersion = "0.1.0"
                appMarketingVersion = "0.1.0"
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
            Libbox.setup(setupOptions)
            setupComplete = true
            Log.i(TAG, "LIBBOX_SETUP_OK engine=" + ENGINE_VERSION)
        }
    }

    private fun platformInterface(): PlatformInterface {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "usePlatformAutoDetectInterfaceControl" -> {
                    ProbeCrashLog.mark(app, "SINGBOX_PLATFORM_CALLBACK name=usePlatformAutoDetectInterfaceControl result=true")
                    true
                }
                // The whole Probe process is already bound to the validated
                // selected direct Network; do not rebind native sockets to another net.
                "autoDetectInterfaceControl", "clearDNSCache", "registerMyInterface",
                "closeDefaultInterfaceMonitor", "startNeighborMonitor", "closeNeighborMonitor",
                "sendNotification", "cancelNotification" -> null
                "openTun" -> {
                    ProbeCrashLog.mark(app, "SINGBOX_PLATFORM_UNEXPECTED_CALLBACK name=openTun")
                    throw UnsupportedOperationException("Probe sing-box runtime does not use TUN")
                }
                "findConnectionOwner" -> throw UnsupportedOperationException("Connection owner lookup is not used by Probe")
                "getInterfaces" -> {
                    val interfaces = readBoundNetworkInterfaces()
                    ProbeCrashLog.mark(app, "SINGBOX_PLATFORM_CALLBACK name=getInterfaces count=${interfaces.size} boundInterface=${boundInterfaceName() ?: "unknown"} cellularBindingOwnedByProbe=true")
                    networkInterfaceIterator(interfaces)
                }
                "startDefaultInterfaceMonitor" -> {
                    val listener = args?.firstOrNull()
                    val (name, index) = boundInterfaceName()?.let { interfaceName ->
                        val networkInterface = runCatching { JavaNetworkInterface.getByName(interfaceName) }.getOrNull()
                        if (networkInterface != null) interfaceName to networkInterface.index else null
                    } ?: ("" to -1)
                    if (listener != null && name.isNotBlank() && index > 0) {
                        runCatching {
                            listener.javaClass.methods.firstOrNull { it.name == "updateDefaultInterface" && it.parameterTypes.size == 4 }
                                ?.invoke(listener, name, index, false, false)
                        }.onFailure { ProbeCrashLog.recordException(app, "SINGBOX_DEFAULT_INTERFACE_CALLBACK_FAILED", it) }
                    }
                    ProbeCrashLog.mark(app, "SINGBOX_DEFAULT_INTERFACE_MONITOR_STARTED name=${name.ifBlank { "none" }} index=$index")
                    null
                }
                "underNetworkExtension", "underAppStore", "includeAllNetworks",
                "usePlatformShell", "usePlatformBridge" -> false
                "readWIFIState" -> Libbox.newWIFIState("", "")
                "localDNSTransport" -> {
                    // Probe resolves proxy bootstrap hosts against DNS servers from
                    // the selected Network's LinkProperties before starting libbox.
                    // No carrier-specific local DNS transport is installed here.
                    ProbeCrashLog.mark(app, "SINGBOX_PLATFORM_CALLBACK name=localDNSTransport enabled=false reason=probe_uses_selected_network_linkproperties_dns")
                    null
                }
                "tailscaleHostname" -> "GMVPN-Probe"
                "checkPlatformShell", "openShellSession", "lookupUser",
                "lookupSFTPServer", "readSystemSSHHostKey", "createBridge" ->
                    throw UnsupportedOperationException("Platform operation is not used by Probe: " + method.name)
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbePlatformInterface"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            PlatformInterface::class.java.classLoader,
            arrayOf(PlatformInterface::class.java),
            handler
        ) as PlatformInterface
    }

    private fun boundNetwork(): Network? = runCatching {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val candidate = connectivity.boundNetworkForProcess ?: connectivity.activeNetwork
        val capabilities = candidate?.let { connectivity.getNetworkCapabilities(it) }
        val directTransport = capabilities?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        } == true
        val verified = capabilities?.let {
            it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } == true
        if (directTransport && verified) candidate else null
    }.getOrNull()

    /**
     * Return DNS resolvers belonging to the exact selected direct network
     * (Wi-Fi or cellular). Bootstrap DNS must follow the process-bound route.
     */
    private fun logDnsNormalization(config: JSONObject, stage: String) {
        val dns = config.optJSONObject("dns") ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        val serverSummary = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
            .joinToString("|") { server ->
                "${server.optString("tag")}:${server.optString("type")}:${server.optString("server")}:${server.optString("detour")}:${server.optJSONObject("domain_resolver")?.optString("server").orEmpty()}"
            }
        val route = config.optJSONObject("route") ?: JSONObject()
        val firstRule = route.optJSONArray("rules")?.optJSONObject(0)
        val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
        val resolverCount = (0 until outbounds.length()).count {
            outbounds.optJSONObject(it)?.has("domain_resolver") == true
        }
        ProbeCrashLog.mark(
            app,
            "SINGBOX_DNS_NORMALIZED stage=$stage final=${dns.optString("final")} defaultResolver=${route.optString("default_domain_resolver")} serverCount=${servers.length()} servers=$serverSummary firstRouteAction=${firstRule?.optString("action").orEmpty()} outboundResolverCount=$resolverCount"
        )
    }

    private fun directNetworkDnsServers(): List<String> {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = boundNetwork()
        if (network == null) {
            ProbeCrashLog.mark(app, "PROBE_DIRECT_DNS_UNAVAILABLE reason=no-verified-bound-network")
            throw IllegalStateException("No verified direct Wi-Fi/cellular network is available for sing-box DNS bootstrap")
        }
        val linkProperties = runCatching { connectivity.getLinkProperties(network) }.getOrNull()
        val dnsServers = linkProperties?.dnsServers.orEmpty().mapNotNull { address ->
            val raw = address.hostAddress?.substringBefore('%')?.trim().orEmpty()
            if (raw.isBlank()) return@mapNotNull null
            val parsed = runCatching { InetAddress.getByName(raw) }.getOrNull() ?: return@mapNotNull null
            if (parsed.isLoopbackAddress || parsed.isAnyLocalAddress || parsed.isMulticastAddress || parsed.isLinkLocalAddress) return@mapNotNull null
            parsed.hostAddress?.substringBefore('%')
        }.distinct()
        ProbeCrashLog.mark(
            app,
            "PROBE_DIRECT_DNS_RESOLVERS network=$network interface=${linkProperties?.interfaceName ?: "unknown"} " +
                "count=${dnsServers.size} resolvers=${dnsServers.joinToString(",").ifBlank { "none" }}"
        )
        if (dnsServers.isEmpty()) {
            throw IllegalStateException("The selected direct network did not expose a usable DNS resolver")
        }
        return dnsServers
    }

    private fun boundNetworkTransport(): String = runCatching {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = connectivity.boundNetworkForProcess ?: connectivity.activeNetwork
        val caps = network?.let { connectivity.getNetworkCapabilities(it) }
        when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI"
            else -> "UNKNOWN"
        }
    }.getOrDefault("UNKNOWN")

    private fun boundInterfaceName(): String? {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = boundNetwork() ?: return null
        return runCatching { connectivity.getLinkProperties(network)?.interfaceName }
            .getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun readBoundNetworkInterfaces(): List<Any> {
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = boundNetwork()
        val linkProperties = network?.let { runCatching { connectivity.getLinkProperties(it) }.getOrNull() }
        val capabilities = network?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull() }
        val selectedName = linkProperties?.interfaceName
        val selectedType = when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> 0 // InterfaceTypeWIFI
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> 1 // InterfaceTypeCellular
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> 2 // InterfaceTypeEthernet
            else -> 3 // InterfaceTypeOther
        }
        val selectedMetered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
        ProbeCrashLog.mark(
            app,
            "SINGBOX_BOUND_INTERFACE network=$network name=${selectedName ?: "unknown"} " +
                "androidTransport=${boundNetworkTransport()} libboxType=$selectedType metered=$selectedMetered " +
                "notMeteredCapability=${capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)}"
        )
        val dnsServers = linkProperties?.dnsServers.orEmpty().mapNotNull { it.hostAddress?.substringBefore('%') }
        val gateways = linkProperties?.routes.orEmpty()
            .filter { it.isDefaultRoute }
            .mapNotNull { it.gateway?.hostAddress?.substringBefore('%') }
        val result = mutableListOf<Any>()

        val enumeration = runCatching { JavaNetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return result
        while (enumeration.hasMoreElements()) {
            val item = enumeration.nextElement()
            val addresses = runCatching {
                item.interfaceAddresses.mapNotNull { entry ->
                    val host = entry.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    "$host/${entry.networkPrefixLength}"
                }
            }.getOrDefault(emptyList())
            if (addresses.isEmpty() && item.name != selectedName) continue

            val flags = (if (runCatching { item.isUp }.getOrDefault(false)) 0x1 else 0) or
                (if (runCatching { item.supportsMulticast() }.getOrDefault(false)) 0x1000 else 0) or
                (if (runCatching { item.isLoopback }.getOrDefault(false)) 0x8 else 0) or
                (if (runCatching { item.isPointToPoint }.getOrDefault(false)) 0x10 else 0)
            val nativeInterface = newLibboxNetworkInterface(
                index = item.index,
                mtu = runCatching { item.mtu }.getOrDefault(1500),
                name = item.name,
                addresses = addresses,
                flags = flags,
                type = if (item.name == selectedName) selectedType else 3,
                dnsServers = if (item.name == selectedName) dnsServers else emptyList(),
                gateways = if (item.name == selectedName) gateways else emptyList(),
                metered = if (item.name == selectedName) selectedMetered else false
            )
            if (nativeInterface != null) result += nativeInterface
        }
        return result
    }

    private fun newLibboxNetworkInterface(
        index: Int,
        mtu: Int,
        name: String,
        addresses: List<String>,
        flags: Int,
        type: Int,
        dnsServers: List<String>,
        gateways: List<String>,
        metered: Boolean
    ): Any? = runCatching {
        val clazz = Class.forName("io.nekohasekai.libbox.NetworkInterface")
        val instance = clazz.getDeclaredConstructor().newInstance()
        fun set(property: String, value: Any) {
            val suffix = property.replaceFirstChar { it.uppercase() }
            val setter = clazz.methods.firstOrNull {
                it.name == "set$suffix" && it.parameterTypes.size == 1
            }
            if (setter != null) {
                setter.invoke(instance, value)
            } else {
                val field = runCatching { clazz.getDeclaredField(property) }.getOrNull()
                field?.isAccessible = true
                field?.set(instance, value)
            }
        }
        set("index", index)
        set("mtu", mtu)
        set("name", name)
        set("addresses", stringIterator(addresses))
        set("flags", flags)
        set("type", type)
        set("DNSServer", stringIterator(dnsServers))
        set("gateway", stringIterator(gateways))
        set("metered", metered)
        instance
    }.onFailure {
        ProbeCrashLog.recordException(app, "SINGBOX_NETWORK_INTERFACE_BUILD_FAILED name=$name", it)
    }.getOrNull()

    private fun stringIterator(values: List<String>): StringIterator {
        var index = 0
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "len" -> values.size
                "hasNext" -> index < values.size
                "next" -> values.getOrNull(index++) ?: ""
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbeStringIterator"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            StringIterator::class.java.classLoader,
            arrayOf(StringIterator::class.java),
            handler
        ) as StringIterator
    }

    private fun networkInterfaceIterator(values: List<Any>): NetworkInterfaceIterator {
        var index = 0
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "hasNext" -> index < values.size
                "next" -> values.getOrNull(index++)
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbeNetworkInterfaceIterator"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            NetworkInterfaceIterator::class.java.classLoader,
            arrayOf(NetworkInterfaceIterator::class.java),
            handler
        ) as NetworkInterfaceIterator
    }

    private fun emptyStringIterator(): StringIterator {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "len" -> 0
                "hasNext" -> false
                "next" -> ""
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbeEmptyStringIterator"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            StringIterator::class.java.classLoader,
            arrayOf(StringIterator::class.java),
            handler
        ) as StringIterator
    }

    private fun commandHandler(): CommandServerHandler {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "getSystemProxyStatus" -> SystemProxyStatus().apply {
                    available = false
                    enabled = false
                }
                "connectSSHAgent" -> -1
                "writeDebugMessage" -> {
                    val nativeMessage = args?.firstOrNull()?.toString().orEmpty()
                    ProbeCrashLog.recordNativeLog(app, nativeMessage)
                    Log.d(TAG, ProbeCrashLog.redactSensitiveText(nativeMessage).take(3000))
                    null
                }
                "serviceStop", "serviceReload", "setSystemProxyEnabled",
                "triggerNativeCrash" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "GMVPNProbeCommandHandler"
                else -> defaultValue(method.returnType)
            }
        }
        return Proxy.newProxyInstance(
            CommandServerHandler::class.java.classLoader,
            arrayOf(CommandServerHandler::class.java),
            handler
        ) as CommandServerHandler
    }

    /** Validate renderer output before selecting the native runtime. */
    fun validateDescriptor(descriptor: Map<String, Any?>) {
        ensureSetup()
        val port = ServerSocket(0).use { it.localPort }
        val config = JSONObject(SingBoxRenderer.renderConfig(descriptor, port))
        val physicalNetwork = boundNetwork()
            ?: throw IllegalStateException("No verified direct Wi-Fi/cellular network for sing-box bootstrap DNS")
        val pinResult = ProbeSingBoxConfigNormalizer.prepare(
            config, "proxy", port, directNetworkDnsServers(), physicalNetwork
        )
        ProbeCrashLog.mark(
            app,
            "SINGBOX_PROXY_HOSTS_PINNED ipFamilyPolicy=IPV4 ipv6Enabled=false resolved=${pinResult?.resolvedHostCount ?: 0} " +
                "addresses=${pinResult?.pinnedAddressCount ?: 0} pinStatus=${when { pinResult == null -> "NOT_RUN"; pinResult?.resolvedHostCount == 0 -> "NO_HOSTNAME_CANDIDATES_TO_RESOLVE"; pinResult?.pinnedAddressCount == 0 -> "NO_ADDRESSES_PINNED"; else -> "PINNED" }} stage=capability-validation transport=${boundNetworkTransport()}"
        )
        logDnsNormalization(config, "capability-validation")
        val configJson = config.toString()
        ProbeCrashLog.mark(app, "SINGBOX_CAPABILITY_VALIDATION_BEGIN protocol=${descriptor["protocol"]}")
        Libbox.checkConfig(configJson)
        ProbeCrashLog.mark(app, "SINGBOX_CAPABILITY_VALIDATION_OK protocol=${descriptor["protocol"]} engine=${Libbox.version()}")
    }

    fun start(descriptor: Map<String, Any?>): Session {
        ensureSetup()
        val port = ServerSocket(0).use { it.localPort }
        ProbeCrashLog.mark(app, "SINGBOX_START_BEGIN engine=${ENGINE_VERSION} protocol=${descriptor["protocol"]} socksPort=${port}")
        val server = Libbox.newCommandServer(commandHandler(), platformInterface())
        try {
            ProbeCrashLog.mark(app, "SINGBOX_COMMAND_SERVER_START_BEGIN")
            server.start()
            ProbeCrashLog.mark(app, "SINGBOX_COMMAND_SERVER_STARTED")
            val config = JSONObject(SingBoxRenderer.renderConfig(descriptor, port))
            val physicalNetwork = boundNetwork()
                ?: throw IllegalStateException("No verified direct Wi-Fi/cellular network for sing-box bootstrap DNS")
            val pinResult = ProbeSingBoxConfigNormalizer.prepare(
                config, "proxy", port, directNetworkDnsServers(), physicalNetwork
            )
            ProbeCrashLog.mark(
                app,
                "SINGBOX_PROXY_HOSTS_PINNED ipFamilyPolicy=IPV4 ipv6Enabled=false resolved=${pinResult?.resolvedHostCount ?: 0} " +
                    "addresses=${pinResult?.pinnedAddressCount ?: 0} pinStatus=${when { pinResult == null -> "NOT_RUN"; pinResult?.resolvedHostCount == 0 -> "NO_HOSTNAME_CANDIDATES_TO_RESOLVE"; pinResult?.pinnedAddressCount == 0 -> "NO_ADDRESSES_PINNED"; else -> "PINNED" }} stage=descriptor-start"
            )
            logDnsNormalization(config, "descriptor-start")
            val configJson = config.toString()
            val summary = safeConfigSummary(JSONObject(configJson), descriptor, port)
            ProbeCrashLog.mark(app, "SINGBOX_CONFIG_RENDERED $summary")
            ProbeCrashLog.mark(app, "SINGBOX_CONFIG_CHECK_BEGIN")
            Libbox.checkConfig(configJson)
            ProbeCrashLog.mark(app, "SINGBOX_CONFIG_CHECK_OK engine=${Libbox.version()} $summary")
            Log.i(TAG, "SINGBOX_CONFIG_VALIDATED engine=" + Libbox.version())
            val overrideOptions = OverrideOptions().apply {
                autoRedirect = false
                includePackage = emptyStringIterator()
                excludePackage = emptyStringIterator()
            }
            ProbeCrashLog.mark(app, "SINGBOX_SERVICE_START_BEGIN")
            server.startOrReloadService(configJson, overrideOptions)
            ProbeCrashLog.mark(app, "SINGBOX_SERVICE_START_RETURNED engine=${ENGINE_VERSION} port=${port}")
            Log.i(TAG, "SINGBOX_START_REQUEST engine=" + ENGINE_VERSION + " port=" + port +
                " protocol=" + descriptor["protocol"])
            val selectedOutboundTag = config.optJSONObject("route")?.optString("final")
                ?.takeIf { it.isNotBlank() } ?: "proxy"
            ProbeCrashLog.mark(app, "SINGBOX_SELECTED_SPEED_OUTBOUND tag=$selectedOutboundTag source=normalized-route-final")
            return Session(port, server, selectedOutboundTag)
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(app, "SINGBOX_START_FAILED protocol=${descriptor["protocol"]} port=${port}", error)
            val serviceClose = runCatching { server.closeService() }.isSuccess
            val serverClose = runCatching { server.close() }.isSuccess
            ProbeCrashLog.mark(app, "SINGBOX_START_CLEANUP serviceClose=${serviceClose} serverClose=${serverClose}")
            throw error
        }
    }

    /**
     * Accept a complete sing-box JSON config as a lossless path for protocol
     * families and options that do not have a share-URI adapter yet.
     * Probe replaces the source inbound/route with a local SOCKS-only test path
     * while preserving the supplied outbounds and DNS configuration.
     */
    fun startRawConfig(rawConfig: String): Session {
        ensureSetup()
        val classified = NativeConfigClassifier.classify(rawConfig)
            ?: throw IllegalArgumentException("Input is not a supported sing-box JSON document")
        require(classified.kind == NativeConfigClassifier.Kind.SING_BOX) {
            "Input is an Xray JSON document, not a sing-box config"
        }
        val config = classified.config
        val outbounds = config.optJSONArray("outbounds") ?: org.json.JSONArray()
        val endpoints = config.optJSONArray("endpoints") ?: org.json.JSONArray()

        // The profile's route.final is the actual default route. Selecting the first
        // non-direct outbound instead can silently benchmark an unused node while the
        // profile routes through a selector/urltest group later in the config.
        var selectedTag: String? = ProbeSingBoxConfigNormalizer.preferredFinalTag(config)
        if (selectedTag == null) {
            for (index in 0 until outbounds.length()) {
                val outbound = outbounds.optJSONObject(index)
                    ?: throw IllegalArgumentException("Invalid sing-box outbound at index $index")
                val type = outbound.optString("type").lowercase()
                if (type.isBlank()) throw IllegalArgumentException("sing-box outbound has no type")
                if (type !in setOf("direct", "block", "dns")) {
                    val tag = outbound.optString("tag").ifBlank { "probe-outbound-$index" }
                    outbound.put("tag", tag)
                    selectedTag = tag
                    break
                }
            }
        }

        // sing-box 1.14 models WireGuard and other L3 clients as endpoints,
        // not ordinary outbounds. Hiddify's builder exposes usable endpoints
        // through a selector; reproduce that small routing wrapper for Probe.
        if (selectedTag == null && endpoints.length() > 0) {
            val endpointTags = org.json.JSONArray()
            for (index in 0 until endpoints.length()) {
                val endpoint = endpoints.optJSONObject(index) ?: continue
                val type = endpoint.optString("type").lowercase()
                if (type.isBlank()) throw IllegalArgumentException("sing-box endpoint[$index] has no type")
                val tag = endpoint.optString("tag").ifBlank { "probe-endpoint-$index" }
                endpoint.put("tag", tag)
                endpointTags.put(tag)
            }
            if (endpointTags.length() > 0) {
                val endpointTag = endpointTags.getString(0)
                val selectorTag = "gm-probe-endpoint-selector"
                val hasDirect = (0 until outbounds.length()).any {
                    outbounds.optJSONObject(it)?.optString("type")?.equals("direct", true) == true
                }
                if (!hasDirect) outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
                outbounds.put(JSONObject()
                    .put("type", "selector")
                    .put("tag", selectorTag)
                    .put("outbounds", endpointTags)
                    .put("default", endpointTag))
                selectedTag = selectorTag
            }
        }
        val finalTag = selectedTag ?: throw IllegalArgumentException("sing-box JSON has no usable proxy outbound or endpoint")
        // Keep a direct outbound available for imported route rules. DNS
        // bootstrap itself uses sing-box's implicit direct dialer; DNS servers
        // must not carry an explicit detour to an empty direct outbound.
        val hasDirectTag = (0 until outbounds.length()).any {
            val item = outbounds.optJSONObject(it)
            item != null && item.optString("type").equals("direct", true) &&
                item.optString("tag") == "direct"
        }
        if (!hasDirectTag) outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        config.put("outbounds", outbounds)
        if (endpoints.length() > 0) config.put("endpoints", endpoints)

        val port = ServerSocket(0).use { it.localPort }
        val physicalNetwork = boundNetwork()
            ?: throw IllegalStateException("No verified direct Wi-Fi/cellular network for sing-box bootstrap DNS")
        val pinResult = ProbeSingBoxConfigNormalizer.prepare(
            config, finalTag, port, directNetworkDnsServers(), physicalNetwork
        )
        ProbeCrashLog.mark(
            app,
            "SINGBOX_PROXY_HOSTS_PINNED ipFamilyPolicy=IPV4 ipv6Enabled=false resolved=${pinResult?.resolvedHostCount ?: 0} " +
                "addresses=${pinResult?.pinnedAddressCount ?: 0} pinStatus=${when { pinResult == null -> "NOT_RUN"; pinResult?.resolvedHostCount == 0 -> "NO_HOSTNAME_CANDIDATES_TO_RESOLVE"; pinResult?.pinnedAddressCount == 0 -> "NO_ADDRESSES_PINNED"; else -> "PINNED" }} stage=raw-config"
        )
        logDnsNormalization(config, "raw-config")
        // Preserve supplied log settings while ensuring diagnostics remain
        // available when an imported config omits its log section.
        if (!config.has("log")) {
            config.put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
        }

        val configJson = config.toString()
        val dns = config.optJSONObject("dns")
        val dnsServers = dns?.optJSONArray("servers")
        val dnsFinalTag = dns?.optString("final").orEmpty()
        val dnsFinalServer = (0 until (dnsServers?.length() ?: 0))
            .mapNotNull { dnsServers?.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == dnsFinalTag }
        val summary = "rawSingBoxConfig=true outboundCount=${outbounds.length()} selectedOutbound=$finalTag " +
            "dnsFinalTag=${dnsFinalTag.ifBlank { "none" }} dnsServerType=${dnsFinalServer?.optString("type") ?: "none"} " +
            "dnsServerAddress=${dnsFinalServer?.optString("server") ?: "none"} socksPort=$port"
        ProbeCrashLog.mark(app, "SINGBOX_RAW_CONFIG_CHECK_BEGIN $summary")
        Libbox.checkConfig(configJson)
        ProbeCrashLog.mark(app, "SINGBOX_RAW_CONFIG_CHECK_OK engine=${Libbox.version()} $summary")

        val server = Libbox.newCommandServer(commandHandler(), platformInterface())
        try {
            server.start()
            val overrideOptions = OverrideOptions().apply {
                autoRedirect = false
                includePackage = emptyStringIterator()
                excludePackage = emptyStringIterator()
            }
            server.startOrReloadService(configJson, overrideOptions)
            ProbeCrashLog.mark(app, "SINGBOX_RAW_CONFIG_SERVICE_STARTED $summary")
            val selectedOutboundTag = config.optJSONObject("route")?.optString("final")
                ?.takeIf { it.isNotBlank() } ?: finalTag
            ProbeCrashLog.mark(app, "SINGBOX_SELECTED_SPEED_OUTBOUND tag=$selectedOutboundTag source=normalized-raw-route-final")
            return Session(port, server, selectedOutboundTag)
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(app, "SINGBOX_RAW_CONFIG_START_FAILED $summary", error)
            runCatching { server.closeService() }
            runCatching { server.close() }
            throw error
        }
    }

    private fun safeConfigSummary(config: JSONObject, descriptor: Map<String, Any?>, port: Int): String {
        val inbounds = config.optJSONArray("inbounds")
        val outbounds = config.optJSONArray("outbounds")
        val outbound = outbounds?.optJSONObject(0)
        val tls = outbound?.optJSONObject("tls")
        val transport = outbound?.optJSONObject("transport")
        val dns = config.optJSONObject("dns")
        val dnsServers = dns?.optJSONArray("servers")
        val dnsFinalTag = dns?.optString("final").orEmpty()
        val dnsFinalServer = (0 until (dnsServers?.length() ?: 0))
            .mapNotNull { dnsServers?.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == dnsFinalTag }
        return "protocol=${descriptor["protocol"]} server=${descriptor["server"] ?: "unknown"} serverPort=${descriptor["port"] ?: -1} " +
            "transport=${descriptor["transport"] ?: "tcp"} security=${descriptor["security"] ?: "none"} " +
            "flow=${descriptor["flow"] ?: "none"} sniPresent=${!descriptor["sni"].toString().isNullOrBlank()} " +
            "fingerprintPresent=${!descriptor["fingerprint"].toString().isNullOrBlank()} " +
            "realityPublicKeyPresent=${!descriptor["publicKey"].toString().isNullOrBlank()} " +
            "realityShortIdPresent=${!descriptor["shortId"].toString().isNullOrBlank()} " +
            "inboundCount=${inbounds?.length() ?: 0} outboundCount=${outbounds?.length() ?: 0} " +
            "inboundType=${inbounds?.optJSONObject(0)?.optString("type") ?: "none"} " +
            "outboundType=${outbound?.optString("type") ?: "none"} tlsEnabled=${tls?.optBoolean("enabled", false) ?: false} " +
            "utlsEnabled=${tls?.optJSONObject("utls")?.optBoolean("enabled", false) ?: false} " +
            "utlsFingerprint=${tls?.optJSONObject("utls")?.optString("fingerprint") ?: "none"} " +
            "realityEnabled=${tls?.optJSONObject("reality")?.optBoolean("enabled", false) ?: false} " +
            "outboundTransportType=${transport?.optString("type") ?: "none"} " +
            "dnsFinalTag=${dnsFinalTag.ifBlank { "none" }} dnsServerType=${dnsFinalServer?.optString("type") ?: "none"} " +
            "dnsServerAddress=${dnsFinalServer?.optString("server") ?: "none"} socksPort=${port}"
    }


    /**
     * Run the Probe speed request inside libbox and dial the selected native
     * Outbound directly. This intentionally does not use the local SOCKS
     * inbound, OkHttp, or Android's HTTP proxy path.
     */
    fun downloadSpeedTest(session: Session, targetBytes: Long): NativeSpeedMeasurement {
        require(targetBytes == ProbeSpeedPolicy.SINGBOX_PROXY_TARGET_BYTES) {
            "Probe Sing-box speed target must remain fixed at 1 MiB"
        }
        val method = session.commandServer.javaClass.methods.firstOrNull {
            it.name.equals("downloadTest", ignoreCase = true) && it.parameterCount == 2
        } ?: throw IllegalStateException(
            "NATIVE_SPEED_API_UNAVAILABLE: custom libbox Probe DownloadTest method is missing; rebuild probe/libs/libbox-probe-native.aar"
        )
        val nativeResult = try {
            method.invoke(session.commandServer, session.outboundTag, targetBytes)
                ?: throw IllegalStateException("NATIVE_SPEED_EMPTY_RESULT")
        } catch (error: Exception) {
            val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
            throw IllegalStateException("NATIVE_SPEED_LOCAL_ERROR: ${cause.javaClass.simpleName}: ${cause.message.orEmpty()}", cause)
        }
        fun read(name: String): Any? {
            val getter = nativeResult.javaClass.methods.firstOrNull {
                it.parameterCount == 0 &&
                    (it.name.equals("get$name", ignoreCase = true) || it.name.equals(name, ignoreCase = true))
            } ?: return null
            return try {
                getter.invoke(nativeResult)
            } catch (error: Exception) {
                throw IllegalStateException("NATIVE_SPEED_LOCAL_ERROR: cannot read libbox result field $name", error)
            }
        }
        fun long(name: String): Long = (read(name) as? Number)?.toLong() ?: 0L
        fun double(name: String): Double = (read(name) as? Number)?.toDouble() ?: 0.0
        fun int(name: String): Int = (read(name) as? Number)?.toInt() ?: 0
        val bytesValue = read("BytesRead") as? Number
            ?: throw IllegalStateException("NATIVE_SPEED_LOCAL_ERROR: libbox result has no BytesRead field")
        val speedValue = read("SpeedBytesPerSecond") as? Number
            ?: throw IllegalStateException("NATIVE_SPEED_LOCAL_ERROR: libbox result has no SpeedBytesPerSecond field")
        val completeValue = read("Complete") as? Boolean
            ?: throw IllegalStateException("NATIVE_SPEED_LOCAL_ERROR: libbox result has no Complete field")
        val errorText = read("Error")?.toString()?.takeIf { it.isNotBlank() }
        val measurement = NativeSpeedMeasurement(
            bytesRead = bytesValue.toLong(),
            speedBytesPerSecond = speedValue.toDouble(),
            ttfbMs = long("TTFBMillis"),
            transferMs = long("TransferMillis"),
            targetBytes = long("TargetBytes").takeIf { it > 0L } ?: targetBytes,
            warmupBytes = long("WarmupBytes"),
            countedBytes = long("CountedBytes"),
            timeoutMs = long("TimeoutMillis"),
            statusCode = int("StatusCode"),
            complete = completeValue,
            error = errorText
        )
        ProbeCrashLog.mark(
            app,
            "SINGBOX_NATIVE_SPEED_RESULT outbound=${session.outboundTag} targetBytes=${measurement.targetBytes} " +
                "bytes=${measurement.bytesRead} complete=${measurement.complete} status=${measurement.statusCode} " +
                "ttfbMs=${measurement.ttfbMs} transferMs=${measurement.transferMs} " +
                "warmupBytes=${measurement.warmupBytes} countedBytes=${measurement.countedBytes} " +
                "speedBytesPerSecond=${measurement.speedBytesPerSecond} timeoutMs=${measurement.timeoutMs} " +
                "error=${measurement.error?.take(240)}"
        )
        return measurement
    }

    /** Abort an in-flight native request when Android changes the selected direct Network. */
    fun abortSpeedTest(session: Session) {
        runCatching { session.commandServer.closeService() }
            .onFailure { ProbeCrashLog.recordException(app, "SINGBOX_NATIVE_SPEED_ABORT_FAILED", it) }
    }

    fun stop(session: Session): Boolean {
        return try {
            ProbeCrashLog.mark(app, "SINGBOX_STOP_BEGIN port=${session.port}")
            session.commandServer.closeService()
            ProbeCrashLog.mark(app, "SINGBOX_CLOSE_SERVICE_OK port=${session.port}")
            session.commandServer.close()
            ProbeCrashLog.mark(app, "SINGBOX_COMMAND_SERVER_CLOSE_OK port=${session.port}")
            Log.i(TAG, "SINGBOX_STOP_REQUEST port=" + session.port)
            true
        } catch (error: Throwable) {
            ProbeCrashLog.recordException(app, "SINGBOX_STOP_FAILED port=${session.port}", error)
            Log.e(TAG, "SINGBOX_STOP_FAILED type=" + error.javaClass.simpleName)
            false
        }
    }
}
