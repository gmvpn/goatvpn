package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import com.hiddify.core.ConnectionOwner
import com.hiddify.core.NetworkInterface as CoreNetworkInterface
import com.hiddify.core.InterfaceTypeCellular
import com.hiddify.core.InterfaceTypeEthernet
import com.hiddify.core.InterfaceTypeOther
import com.hiddify.core.InterfaceTypeWIFI
import com.hiddify.core.LocalDNSExchangeResult
import com.hiddify.core.LocalDNSLookupResult
import com.hiddify.core.LocalDNSTransport
import com.hiddify.core.PlatformInterface
import com.hiddify.core.PlatformUser
import com.hiddify.core.ShellSession
import com.hiddify.core.AutoRedirectHandlerRef
import com.hiddify.core.AutoRedirectSession
import com.hiddify.core.BridgeOptions
import com.hiddify.core.BridgeSession
import com.hiddify.core.NeighborUpdateListenerRef
import com.hiddify.core.InterfaceUpdateListenerRef
import com.hiddify.core.Notification
import com.hiddify.core.findConnectionOwnerUid
import com.hiddify.core.WIFIState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.security.KeyStore
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal Hiddify platform bridge for the standalone Probe process.
 * The process is already bound to the selected physical Network; this bridge
 * supplies that network's Android DNS transport and interface metadata while
 * explicitly refusing to create a second VPN TUN.
 */
internal class ProbeHiddifyPlatform(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val dnsTransport = ProbeHiddifyLocalDnsTransport { connectivity.boundNetworkForProcess }
    private var defaultListener: Any? = null

    val platform: PlatformInterface = Proxy.newProxyInstance(
        PlatformInterface::class.java.classLoader,
        arrayOf(PlatformInterface::class.java),
        InvocationHandler { proxy, method, args -> invoke(proxy, method, args) }
    ) as PlatformInterface

    private fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
        return when (method.name) {
            "openTun" -> throw UnsupportedOperationException("Probe Hiddify runtime is non-TUN; openTun is forbidden")
            "localDNSTransport" -> dnsTransport
            "usePlatformAutoDetectInterfaceControl" -> true
            // Same as Hiddify Next Android: default-network monitoring drives
            // interface selection; this optional callback itself is a no-op.
            "autoDetectInterfaceControl", "clearDNSCache", "registerMyInterface",
            "sendNotification", "cancelNotification" -> null
            "getInterfaces" -> getNetworkInterfaces()
            "findConnectionOwner" -> findConnectionOwner(args)
            "tailscaleHostname" -> android.provider.Settings.Global.getString(
                app.contentResolver, android.provider.Settings.Global.DEVICE_NAME
            )?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}"
            "includeAllNetworks", "underNetworkExtension", "underAppStore",
            "usePlatformAutoRedirect", "usePlatformBridge", "usePlatformShell" -> false
            "readWIFIState" -> WIFIState("", "")
            "systemCertificates" -> systemCertificates()
            "startDefaultInterfaceMonitor" -> {
                defaultListener = args?.firstOrNull()
                publishDefaultInterface(defaultListener)
                null
            }
            "closeDefaultInterfaceMonitor" -> {
                if (defaultListener === args?.firstOrNull()) defaultListener = null
                closeListener(args?.firstOrNull())
                null
            }
            "startNeighborMonitor", "closeNeighborMonitor" -> {
                closeListener(args?.firstOrNull())
                null
            }
            "findConnectionOwner" -> ConnectionOwner(-1, "", "", emptyList(), emptyList())
            "toString" -> "ProbeHiddifyPlatform"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> defaultValue(method.returnType)
        }
    }

    private fun getNetworkInterfaces(): List<CoreNetworkInterface> {
        val javaInterfaces = runCatching { NetworkInterface.getNetworkInterfaces().toList() }
            .getOrDefault(emptyList())
        return connectivity.allNetworks.mapNotNull { network ->
            val links = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return@mapNotNull null
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return@mapNotNull null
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
            if (runCatching { iface.supportsMulticast() }.getOrDefault(false)) flags = flags or OsConstants.IFF_MULTICAST
            CoreNetworkInterface(
                index = iface.index,
                mtu = runCatching { iface.mtu }.getOrDefault(0),
                name = name,
                addresses = iface.interfaceAddresses.map {
                    val address = if (it.address is Inet6Address) {
                        Inet6Address.getByAddress(it.address.address).hostAddress
                    } else it.address.hostAddress
                    "$address/${it.networkPrefixLength}"
                },
                flags = flags,
                type = type,
                dnsServer = links.dnsServers.mapNotNull { it.hostAddress },
                dnsSearchDomain = emptyList(),
                gateway = emptyList(),
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            )
        }
    }

    private fun findConnectionOwner(args: Array<out Any?>?): ConnectionOwner {
        val ipProtocol = args?.getOrNull(0) as? Int ?: return ConnectionOwner(-1, "", "", emptyList(), emptyList())
        val sourceAddress = args.getOrNull(1) as? String ?: return ConnectionOwner(-1, "", "", emptyList(), emptyList())
        val sourcePort = args.getOrNull(2) as? Int ?: return ConnectionOwner(-1, "", "", emptyList(), emptyList())
        val destinationAddress = args.getOrNull(3) as? String ?: return ConnectionOwner(-1, "", "", emptyList(), emptyList())
        val destinationPort = args.getOrNull(4) as? Int ?: return ConnectionOwner(-1, "", "", emptyList(), emptyList())
        val uid = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                connectivity.getConnectionOwnerUid(
                    ipProtocol,
                    java.net.InetSocketAddress(sourceAddress, sourcePort),
                    java.net.InetSocketAddress(destinationAddress, destinationPort)
                )
            } else {
                findConnectionOwnerUid(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
            }
        } catch (error: Exception) {
            Log.e(TAG, "findConnectionOwner failed", error)
            throw error
        }
        val packages = if (uid != Process.INVALID_UID) app.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
            else emptyList()
        return ConnectionOwner(uid, packages.firstOrNull() ?: "", "", emptyList(), packages)
    }

    private fun publishDefaultInterface(listener: Any?) {
        repeat(10) { attempt ->
            val network = connectivity.boundNetworkForProcess
            val links = network?.let { runCatching { connectivity.getLinkProperties(it) }.getOrNull() }
            val caps = network?.let { runCatching { connectivity.getNetworkCapabilities(it) }.getOrNull() }
            val name = links?.interfaceName
            val index = name?.let { runCatching { NetworkInterface.getByName(it)?.index ?: 0 }.getOrDefault(0) } ?: 0
            if (!name.isNullOrBlank() && index > 0) {
                runCatching {
                    listener?.javaClass?.methods
                        ?.firstOrNull { it.name == "updateDefaultInterface" && it.parameterTypes.size == 4 }
                        ?.invoke(listener, name, index, caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false, false)
                }.onFailure { Log.w(TAG, "PROBE_HIDDIFY_DEFAULT_INTERFACE_UPDATE_FAILED", it) }
                return
            }
            if (attempt < 9) Thread.sleep(100L)
        }
        runCatching {
            listener?.javaClass?.methods
                ?.firstOrNull { it.name == "updateDefaultInterface" && it.parameterTypes.size == 4 }
                ?.invoke(listener, "", -1, false, false)
        }.onFailure { Log.w(TAG, "PROBE_HIDDIFY_DEFAULT_INTERFACE_CLEAR_FAILED", it) }
    }

    private fun closeListener(listener: Any?) {
        runCatching {
            listener?.javaClass?.methods?.firstOrNull { it.name == "close" && it.parameterTypes.isEmpty() }
                ?.invoke(listener)
        }
    }

    private fun systemCertificates(): List<String> = runCatching {
        val store = KeyStore.getInstance("AndroidCAStore")
        store.load(null, null)
        val aliases = store.aliases()
        buildList {
            while (aliases.hasMoreElements()) {
                val cert = store.getCertificate(aliases.nextElement()) ?: continue
                add("-----BEGIN CERTIFICATE-----\n" +
                    Base64.encodeToString(cert.encoded, Base64.NO_WRAP) +
                    "\n-----END CERTIFICATE-----")
            }
        }
    }.getOrDefault(emptyList())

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

    override fun close() {
        closeListener(defaultListener)
        defaultListener = null
    }

    companion object {
        private const val TAG = "ProbeHiddifyPlatform"
    }
}

private class ProbeHiddifyLocalDnsTransport(
    private val physicalNetwork: () -> Network?
) : LocalDNSTransport {
    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override suspend fun exchange(message: ByteArray): LocalDNSExchangeResult {
        check(raw()) { "Raw DNS exchange requires Android 10 or newer" }
        val network = requireNetwork()
        return query(
            onAnswer = { answer: ByteArray, rcode -> LocalDNSExchangeResult(answer, rcode, 0) },
            onErrno = { errno -> LocalDNSExchangeResult(ByteArray(0), 0, errno) }
        ) { signal, callback ->
            DnsResolver.getInstance().rawQuery(
                network, message, DnsResolver.FLAG_NO_RETRY,
                Dispatchers.IO.asExecutor(), signal, callback
            )
        }
    }

    override suspend fun lookup(network: String, domain: String): LocalDNSLookupResult {
        val selected = requireNetwork()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                LocalDNSLookupResult(selected.getAllByName(domain).mapNotNull { it.hostAddress }, 0, 0)
            } catch (_: UnknownHostException) {
                LocalDNSLookupResult(emptyList(), 3, 0)
            }
        }
        val type = when {
            network.endsWith("4") -> DnsResolver.TYPE_A
            network.endsWith("6") -> DnsResolver.TYPE_AAAA
            else -> null
        }
        return query(
            onAnswer = { answer: Collection<InetAddress>, rcode ->
                LocalDNSLookupResult(answer.mapNotNull { it.hostAddress }, rcode, 0)
            },
            onErrno = { errno -> LocalDNSLookupResult(emptyList(), 0, errno) }
        ) { signal, callback ->
            if (type != null) {
                DnsResolver.getInstance().query(
                    selected, domain, type, DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(), signal, callback
                )
            } else {
                DnsResolver.getInstance().query(
                    selected, domain, DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(), signal, callback
                )
            }
        }
    }

    private suspend fun requireNetwork(): Network {
        while (true) {
            physicalNetwork()?.let { return it }
            // Match Hiddify's pending default-network wait; DNS cancellation
            // cancels this delay instead of turning a handover into a failure.
            delay(100L)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any, R> query(
        onAnswer: (T, Int) -> R,
        onErrno: (Int) -> R,
        start: (CancellationSignal, DnsResolver.Callback<T>) -> Unit
    ): R = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        start(signal, object : DnsResolver.Callback<T> {
            override fun onAnswer(answer: T, rcode: Int) {
                if (continuation.isActive) continuation.resume(onAnswer(answer, rcode))
            }

            override fun onError(error: DnsResolver.DnsException) {
                if (!continuation.isActive) return
                val cause = error.cause
                if (cause is ErrnoException) continuation.resume(onErrno(cause.errno))
                else continuation.resumeWithException(error)
            }
        })
    }
}
