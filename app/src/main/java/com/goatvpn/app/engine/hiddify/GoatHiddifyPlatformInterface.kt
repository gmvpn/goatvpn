package com.goatvpn.app.engine.hiddify

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.net.VpnService
import android.content.Context
import android.os.Build
import java.util.concurrent.atomic.AtomicLong
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import com.hiddify.core.AutoRedirectHandlerRef
import com.hiddify.core.AutoRedirectSession
import com.hiddify.core.BridgeOptions
import com.hiddify.core.BridgeSession
import com.hiddify.core.ConnectionOwner
import com.hiddify.core.InterfaceTypeCellular
import com.hiddify.core.InterfaceTypeEthernet
import com.hiddify.core.InterfaceTypeOther
import com.hiddify.core.InterfaceTypeWIFI
import com.hiddify.core.InterfaceUpdateListenerRef
import com.hiddify.core.LocalDNSTransport
import com.hiddify.core.NeighborUpdateListenerRef
import com.hiddify.core.Notification
import com.hiddify.core.PlatformInterface
import com.hiddify.core.PlatformUser
import com.hiddify.core.ShellSession
import com.hiddify.core.TunOptions
import com.hiddify.core.WIFIState
import com.hiddify.core.RoutePrefix
import com.hiddify.core.NetworkInterface as CoreNetworkInterface
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.util.Locale
import java.net.InetAddress
import java.io.File
import java.net.InterfaceAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.security.KeyStore

/**
 * Android host adapter for the pinned Hiddify Core ABI.
 *
 * This adapter is used by the production VPN session and isolated full-test
 * process. Production mode lets Hiddify own the Android TUN; test mode forbids
 * TUN creation while retaining physical-network DNS and interface integration.
 */
class GoatHiddifyPlatformInterface(
    private val context: Context,
    private val preferredPhysicalNetwork: () -> Network? = { null },
    private val allowTun: Boolean = true,
    private val onTunEstablished: () -> Unit = {},
) : PlatformInterface, AutoCloseable {

    private val vpnService: VpnService? = context as? VpnService

    @Volatile
    private var defaultInterfaceListener: InterfaceUpdateListenerRef? = null

    // The adapter outlives individual Core sessions: Active switches stop/close
    // and set up the same process-global Core again. Recreate this handler thread
    // whenever the Core registers its default-interface monitor.
    private val monitorThreadLock = Any()
    @Volatile private var defaultInterfaceThread: HandlerThread? = null
    @Volatile private var defaultInterfaceHandler: Handler? = null
    private val defaultInterfaceGeneration = AtomicLong(0L)

    private fun ensureDefaultInterfaceHandler(): Handler = synchronized(monitorThreadLock) {
        defaultInterfaceHandler ?: run {
            val thread = HandlerThread("GoatHiddifyDefaultNetwork").apply { start() }
            val handler = Handler(thread.looper)
            defaultInterfaceThread = thread
            defaultInterfaceHandler = handler
            handler
        }
    }
    private val localDnsTransport = GoatHiddifyLocalDnsTransport(preferredPhysicalNetwork)

    /**
     * Called by GoatVpnService's existing physical-network monitor after a
     * Wi-Fi/cellular handover. Never use ConnectivityManager.activeNetwork
     * here: while VPN is active it can refer to the VPN itself.
     */
    fun publishPhysicalNetworkChanged(network: Network? = preferredPhysicalNetwork()) {
        val listener = defaultInterfaceListener ?: return
        val handler = defaultInterfaceHandler ?: return
        val generation = defaultInterfaceGeneration.incrementAndGet()
        handler.removeCallbacksAndMessages(null)
        if (network == null) {
            runCatching { listener.updateDefaultInterface("", -1, false, false) }
                .onFailure { Log.w(TAG, "Unable to clear Hiddify default interface", it) }
            return
        }
        publishPhysicalNetworkChangedAttempt(network, listener, generation, 0)
    }

    /**
     * Android may publish a Network before LinkProperties and the kernel
     * interface index are ready. Retry discovery rather than silently leaving
     * Hiddify with a stale default interface.
     */
    private fun publishPhysicalNetworkChangedAttempt(
        network: Network,
        listener: InterfaceUpdateListenerRef,
        generation: Long,
        attempt: Int,
    ) {
        if (generation != defaultInterfaceGeneration.get() || defaultInterfaceListener !== listener) return
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
        val linkProperties = runCatching { manager.getLinkProperties(network) }.getOrNull()
        val interfaceName = linkProperties?.interfaceName
        val interfaceIndex = interfaceName?.let { name ->
            runCatching { JavaNetworkInterface.getByName(name)?.index ?: 0 }.getOrDefault(0)
        } ?: 0

        if (capabilities == null || linkProperties == null || interfaceName.isNullOrBlank() || interfaceIndex <= 0) {
            if (attempt < DEFAULT_INTERFACE_RETRY_ATTEMPTS - 1) {
                (defaultInterfaceHandler ?: return).postDelayed(
                    { publishPhysicalNetworkChangedAttempt(network, listener, generation, attempt + 1) },
                    DEFAULT_INTERFACE_RETRY_DELAY_MS,
                )
            } else {
                Log.w(
                    TAG,
                    "Physical interface discovery failed after ${DEFAULT_INTERFACE_RETRY_ATTEMPTS} attempts " +
                        "network=${network.networkHandle} interface=$interfaceName index=$interfaceIndex",
                )
            }
            return
        }

        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        ) {
            Log.w(TAG, "Ignoring non-physical default network handle=${network.networkHandle}")
            return
        }

        runCatching {
            listener.updateDefaultInterface(
                interfaceName,
                interfaceIndex,
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                false,
            )
        }.onFailure { Log.w(TAG, "Hiddify default-interface update failed", it) }
    }

    @Volatile
    private var coreTun: ParcelFileDescriptor? = null

    /** True only while this adapter still owns a live Android VPN descriptor. */
    val isTunEstablished: Boolean
        get() = coreTun?.fileDescriptor?.valid() == true

    override fun openTun(options: TunOptions): Int {
        check(allowTun) { "TUN creation is disabled for this Hiddify non-VPN runtime" }
        check(coreTun == null) { "Hiddify Core requested a TUN while one is already open" }
        val service = vpnService ?: error("Android VpnService is required to establish a Hiddify TUN")

        // Mirror Hiddify Next's permission-race handling: Android may take a
        // short interval to reflect the VPN grant when Core reaches openTun().
        var hasVpnPermission = false
        for (attempt in 0 until 20) {
            if (VpnService.prepare(service) == null) {
                hasVpnPermission = true
                break
            }
            Log.w(TAG, "Waiting for Android VPN permission before TUN establish (attempt=" + (attempt + 1) + ")")
            Thread.sleep(50L)
        }
        check(hasVpnPermission) { "Android VPN permission is missing or was revoked" }

        val builder = service.Builder()
            .setSession("GoatVPN")
            .setMtu(options.mtu)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Do not pin a metered bit at TUN creation: Android derives it from
            // setUnderlyingNetworks(), which is updated on every Wi-Fi/cellular handover.
            val underlyingMetered = isPreferredPhysicalNetworkMetered()
            Log.i(TAG, "Hiddify VPN underlyingMetered=$underlyingMetered " +
                "mode=ANDROID_INFER_FROM_UNDERLYING_NETWORK physicalNetwork=${preferredPhysicalNetwork()?.networkHandle}")
        }

        options.inet4Address.forEach { builder.addAddress(it.address, it.prefix) }
        options.inet6Address.forEach { builder.addAddress(it.address, it.prefix) }

        if (options.autoRoute) {
            if (options.dnsMode != com.hiddify.core.DNSModeDisabled) {
                options.dnsServerAddress.forEach { builder.addDnsServer(it) }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (options.inet4RouteAddress.isEmpty()) builder.addRoute("0.0.0.0", 0)
                else options.inet4RouteAddress.forEach { builder.addRoute(it.toAndroidPrefix()) }

                if (options.inet6RouteAddress.isEmpty()) builder.addRoute("::", 0)
                else options.inet6RouteAddress.forEach { builder.addRoute(it.toAndroidPrefix()) }

                options.inet4RouteExcludeAddress.forEach { builder.excludeRoute(it.toAndroidPrefix()) }
                options.inet6RouteExcludeAddress.forEach { builder.excludeRoute(it.toAndroidPrefix()) }
            } else {
                options.inet4RouteRange.forEach { builder.addRoute(it.address, it.prefix) }
                options.inet6RouteRange.forEach { builder.addRoute(it.address, it.prefix) }
            }

            val preferences = context.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE)
            val storedPackages = preferences.getStringSet("selected_apps", emptySet())
                ?.toSet().orEmpty()
            val selectedPackages = storedPackages - context.packageName
            val perAppMode = preferences.getString("per_app_mode", "EXCLUDE")
                ?.uppercase(java.util.Locale.ROOT) ?: "EXCLUDE"
            val userRoutingConfigured = preferences.getBoolean(
                "per_app_settings_configured",
                preferences.contains("per_app_mode") || storedPackages.isNotEmpty()
            )

            if (selectedPackages != storedPackages) {
                preferences.edit().putStringSet("selected_apps", selectedPackages).apply()
                Log.w(TAG, "Removed GoatVPN itself from the per-app selection")
            }

            // Explicit user rules supersede profile rules. Without a saved user
            // selection, retain the profile's own include/exclude policy.
            if (userRoutingConfigured) {
                HiddifyPerAppRoutingPolicy.validate(perAppMode, selectedPackages, configured = true)
                if (perAppMode == "INCLUDE") {
                    var allowedApplicationCount = 0
                    selectedPackages.forEach { packageName ->
                        runCatching { builder.addAllowedApplication(packageName) }
                            .onSuccess { allowedApplicationCount++ }
                            .onFailure { Log.w(TAG, "Ignoring unavailable included package: $packageName", it) }
                    }
                    check(allowedApplicationCount > 0) {
                        "Per-app INCLUDE mode has no installed selected apps; refusing unrestricted VPN routing"
                    }
                } else {
                    // EXCLUDE with an empty selection means all apps except GoatVPN.
                    (selectedPackages + context.packageName).forEach { packageName ->
                        runCatching { builder.addDisallowedApplication(packageName) }
                            .onFailure { Log.w(TAG, "Ignoring unavailable excluded package: $packageName", it) }
                    }
                }
                Log.i(TAG, "Per-app routing applied mode=$perAppMode selected=${selectedPackages.size}")
            } else if (options.includePackage.isNotEmpty()) {
                // Match Hiddify Android: the VPN app itself must never be added
                // to the allowed list, otherwise its Core sockets can loop into TUN.
                var allowedApplicationCount = 0
                options.includePackage
                    .filterNot { it == context.packageName }
                    .forEach { packageName ->
                        runCatching { builder.addAllowedApplication(packageName) }
                            .onSuccess { allowedApplicationCount++ }
                            .onFailure {
                                Log.w(TAG, "Ignoring unavailable profile include package: $packageName", it)
                            }
                    }
                // Android interprets an empty allowed-app list as "all apps".
                // Fail closed rather than silently converting an invalid/empty
                // profile allow-list into full-device VPN routing.
                check(allowedApplicationCount > 0) {
                    "Profile includePackage has no installed non-GoatVPN applications; refusing unrestricted VPN routing"
                }
            } else {
                (options.excludePackage.toSet() + context.packageName).forEach { packageName ->
                    runCatching { builder.addDisallowedApplication(packageName) }
                        .onFailure { Log.w(TAG, "Ignoring unavailable profile exclude package: $packageName", it) }
                }
            }
        }

        val systemProxyEnabled = context.getSharedPreferences("goatvpn_settings", Context.MODE_PRIVATE)
            .getBoolean("system_proxy_enabled", false)
        if (systemProxyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            check(options.httpProxyEnabled) {
                "System proxy was requested but Hiddify Core did not enable the HTTP proxy listener"
            }
        }
        if (options.httpProxyEnabled && systemProxyEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setHttpProxy(
                android.net.ProxyInfo.buildDirectProxy(
                    options.httpProxyServer,
                    options.httpProxyServerPort,
                ),
            )
            Log.i(TAG, "Android system HTTP proxy enabled from Hiddify profile")
        } else if (options.httpProxyEnabled && systemProxyEnabled) {
            Log.w(TAG, "Android system HTTP proxy is unavailable below Android 10")
        }

        val descriptor = builder.establish()
            ?: error("Android refused to establish the Hiddify Core TUN")
        coreTun = descriptor
        runCatching { onTunEstablished() }
            .onFailure { Log.w(TAG, "Unable to publish Hiddify TUN underlying network", it) }
        Log.i(TAG, "Hiddify Core TUN established fd=${descriptor.fd}, mtu=${options.mtu}")
        return descriptor.fd
    }

    /** The descriptor is retained here until Core has stopped and the service closes this adapter. */
    override fun close() {
        val resources = synchronized(monitorThreadLock) {
            val listener = defaultInterfaceListener
            defaultInterfaceListener = null
            defaultInterfaceGeneration.incrementAndGet()
            defaultInterfaceHandler?.removeCallbacksAndMessages(null)
            val thread = defaultInterfaceThread
            defaultInterfaceHandler = null
            defaultInterfaceThread = null
            Triple(listener, thread, coreTun)
        }
        runCatching { resources.first?.close() }
            .onFailure { Log.w(TAG, "Failed to close Hiddify default-interface listener", it) }

        val descriptor = resources.third
        var closeFailure: Throwable? = null
        try {
            descriptor?.close()
        } catch (error: Throwable) {
            closeFailure = error
            Log.e(TAG, "Failed to close Hiddify TUN descriptor; retaining ownership", error)
        } finally {
            if (descriptor == null ||
                runCatching { !descriptor.fileDescriptor.valid() }.getOrDefault(false)
            ) {
                coreTun = null
            }
            resources.second?.quitSafely()
        }
        closeFailure?.let { throw IllegalStateException("Unable to release Hiddify TUN descriptor", it) }
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    // Hiddify's VPNService protects Core-created sockets so they use the
    // underlying Android network instead of being captured by this VPN TUN.
    // Non-VPN test runtimes have no VpnService and do not own a TUN.
    override fun autoDetectInterfaceControl(fd: Int) {
        val service = vpnService ?: return
        check(service.protect(fd)) {
            val message = "Unable to protect Hiddify Core socket fd=$fd; refusing an unprotected socket that could loop into TUN"
            Log.e(TAG, message)
            message
        }
    }

    /** Resolver for Core-only bootstrap lookups; application DNS remains remote-only. */
    fun directDnsAddress(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = preferredPhysicalNetwork()?.takeIf(::isUsablePhysicalNetworkForDns)
            ?: manager.allNetworks.firstOrNull(::isUsablePhysicalNetworkForDns)
        val resolver = network?.let { runCatching { manager.getLinkProperties(it)?.dnsServers }.getOrNull() }
            ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
        val host = resolver?.hostAddress ?: "1.1.1.1"
        return "udp://$host"
    }

    private fun isPreferredPhysicalNetworkMetered(): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = preferredPhysicalNetwork()?.takeIf(::isUsablePhysicalNetworkForDns)
            ?: manager.allNetworks.firstOrNull(::isUsablePhysicalNetworkForDns)
            ?: return true // Unknown is treated as metered, never as unlimited.
        val capabilities = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
            ?: return true
        return !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun isUsablePhysicalNetworkForDns(network: Network): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = runCatching { manager.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    override fun getInterfaces(): List<CoreNetworkInterface> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val javaInterfaces = runCatching { JavaNetworkInterface.getNetworkInterfaces().toList() }
            .getOrDefault(emptyList())
        // Hiddify Next exposes ConnectivityManager.allNetworks in both VPN and
        // proxy modes. The test/Probe process is separately bound to its chosen
        // physical Network; hiding the rest here changes Core interface discovery.
        val networks = manager.allNetworks.toList()
        return networks.mapNotNull { network ->
            val links = manager.getLinkProperties(network) ?: return@mapNotNull null
            val caps = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            val name = links.interfaceName ?: return@mapNotNull null
            val iface = javaInterfaces.firstOrNull { it.name == name } ?: return@mapNotNull null
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> InterfaceTypeOther
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> InterfaceTypeEthernet
                else -> InterfaceTypeOther
            }
            var flags = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (iface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (iface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { iface.supportsMulticast() }.getOrDefault(false)) {
                flags = flags or OsConstants.IFF_MULTICAST
            }
            CoreNetworkInterface(
                index = iface.index,
                mtu = runCatching { iface.mtu }.getOrDefault(0),
                name = name,
                addresses = iface.interfaceAddresses.map { it.toPrefix() },
                flags = flags,
                type = type,
                dnsServer = links.dnsServers.mapNotNull { it.hostAddress },
                dnsSearchDomain = emptyList(),
                gateway = emptyList(),
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            )
        }
    }

    override fun includeAllNetworks(): Boolean = false
    override fun localDNSTransport(): LocalDNSTransport = localDnsTransport
    override fun readWIFIState(): WIFIState = WIFIState("", "")
    // Hiddify Next Android leaves this hook empty; the Core handles its own
    // interface registration and Android's allNetworks inventory is unchanged.
    override fun registerMyInterface(name: String) = Unit
    override fun clearDNSCache() = Unit

    override fun systemCertificates(): List<String> = runCatching {
        val store = KeyStore.getInstance("AndroidCAStore")
        store.load(null, null)
        val aliases = store.aliases()
        buildList {
            while (aliases.hasMoreElements()) {
                val certificate = store.getCertificate(aliases.nextElement()) ?: continue
                add(
                    "-----BEGIN CERTIFICATE-----\n" +
                        android.util.Base64.encodeToString(certificate.encoded, android.util.Base64.NO_WRAP) +
                        "\n-----END CERTIFICATE-----",
                )
            }
        }
    }.onFailure { Log.w(TAG, "Unable to enumerate Android system certificates", it) }
        .getOrDefault(emptyList())

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
        val handler = ensureDefaultInterfaceHandler()
        defaultInterfaceGeneration.incrementAndGet()
        handler.removeCallbacksAndMessages(null)
        defaultInterfaceListener?.takeIf { it !== listener }?.close()
        defaultInterfaceListener = listener
        publishPhysicalNetworkChanged()
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
        if (defaultInterfaceListener === listener) {
            defaultInterfaceListener = null
            defaultInterfaceGeneration.incrementAndGet()
            defaultInterfaceHandler?.removeCallbacksAndMessages(null)
        }
        listener?.close()
    }

    override fun startNeighborMonitor(listener: NeighborUpdateListenerRef?) {
        listener?.close()
    }

    override fun closeNeighborMonitor(listener: NeighborUpdateListenerRef?) {
        listener?.close()
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val uid = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                manager.getConnectionOwnerUid(
                    ipProtocol,
                    InetSocketAddress(sourceAddress, sourcePort),
                    InetSocketAddress(destinationAddress, destinationPort),
                )
            } else {
                findConnectionOwnerUidFromProc(
                    ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort,
                )
            }
        } catch (error: Exception) {
            Log.e(TAG, "findConnectionOwner failed", error)
            throw error
        }
        val packages = if (uid >= 0) {
            context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        } else emptyList()
        return ConnectionOwner(uid, packages.firstOrNull().orEmpty(), "", emptyList(), packages)
    }

    /**
     * Android 7-9 do not expose ConnectivityManager.getConnectionOwnerUid.
     * Mirror Hiddify's fallback by matching the socket tuple in /proc/net.
     */
    private fun findConnectionOwnerUidFromProc(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): Int {
        val table = when (ipProtocol) {
            6 -> "tcp"
            17 -> "udp"
            else -> return -1
        }
        val sourceBytes = runCatching { InetAddress.getByName(sourceAddress).address }.getOrNull()
            ?: return -1
        val destinationBytes = runCatching { InetAddress.getByName(destinationAddress).address }.getOrNull()
            ?: return -1
        if (sourceBytes.size != destinationBytes.size || sourceBytes.size !in setOf(4, 16)) return -1

        val suffix = if (sourceBytes.size == 16) "6" else ""
        val file = File("/proc/net/$table$suffix")
        if (!file.canRead()) return -1
        val sourceEndpoint = procEndpoint(sourceBytes, sourcePort)
        val destinationEndpoint = procEndpoint(destinationBytes, destinationPort)

        return runCatching {
            file.useLines { lines ->
                lines.drop(1).firstNotNullOfOrNull { line ->
                    val fields = line.trim().split(Regex("\\s+"))
                    if (fields.size <= 7) return@firstNotNullOfOrNull null
                    val direct = fields[1].equals(sourceEndpoint, ignoreCase = true) &&
                        fields[2].equals(destinationEndpoint, ignoreCase = true)
                    val reverse = fields[1].equals(destinationEndpoint, ignoreCase = true) &&
                        fields[2].equals(sourceEndpoint, ignoreCase = true)
                    if (direct || reverse) fields[7].toIntOrNull() else null
                } ?: -1
            }
        }.getOrDefault(-1)
    }

    private fun procEndpoint(address: ByteArray, port: Int): String {
        val bytes = address.copyOf()
        if (bytes.size == 4) {
            bytes.reverse()
        } else {
            for (offset in 0 until bytes.size step 4) {
                val first = bytes[offset]
                val second = bytes[offset + 1]
                bytes[offset] = bytes[offset + 3]
                bytes[offset + 1] = bytes[offset + 2]
                bytes[offset + 2] = second
                bytes[offset + 3] = first
            }
        }
        val addressHex = bytes.joinToString("") {
            String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF)
        }
        val portHex = port.coerceIn(0, 65535).toString(16).uppercase(Locale.ROOT).padStart(4, '0')
        return "$addressHex:$portHex"
    }

    override fun sendNotification(notification: Notification) {
        Log.d(TAG, "Core notification bridge is not enabled yet")
    }

    override fun cancelNotification(identifier: String, typeID: Int) = Unit

    override fun usePlatformAutoRedirect(): Boolean = false
    override fun createAutoRedirect(options: ByteArray, handler: AutoRedirectHandlerRef?): AutoRedirectSession? {
        handler?.close()
        error("GoatVPN does not provide the optional platform auto-redirect helper")
    }

    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions): BridgeSession? {
        error("GoatVPN does not provide the optional platform bridge helper")
    }

    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() = error("Platform shell is not supported on Android")
    override fun lookupUser(username: String): PlatformUser = error("Platform shell is not supported on Android")
    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: List<String>,
        term: String,
        rows: Int,
        cols: Int,
    ): ShellSession? = error("Platform shell is not supported on Android")
    override fun lookupSFTPServer(): String = error("Platform SFTP is not supported on Android")
    override fun readSystemSSHHostKey(): String = error("Platform SSH host keys are not supported on Android")

    override fun tailscaleHostname(): String =
        android.provider.Settings.Global.getString(
            context.contentResolver,
            android.provider.Settings.Global.DEVICE_NAME,
        )?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    override fun underAppStore(): Boolean = false
    override fun underNetworkExtension(): Boolean = false

    private fun InterfaceAddress.toPrefix(): String {
        val normalized = if (address is Inet6Address) {
            Inet6Address.getByAddress(address.address).hostAddress
        } else {
            address.hostAddress
        }
        return "${normalized}/$networkPrefixLength"
    }

    private fun RoutePrefix.toAndroidPrefix(): android.net.IpPrefix =
        android.net.IpPrefix(java.net.InetAddress.getByName(address), prefix)

    private companion object {
        const val TAG = "GoatHiddifyPlatform"
        const val DEFAULT_INTERFACE_RETRY_ATTEMPTS = 10
        const val DEFAULT_INTERFACE_RETRY_DELAY_MS = 100L
    }
}
