package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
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
import com.hiddify.core.WIFIState
import kotlinx.coroutines.Dispatchers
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
            "usePlatformAutoDetectInterfaceControl" -> false
            "autoDetectInterfaceControl", "clearDNSCache", "registerMyInterface",
            "sendNotification", "cancelNotification" -> null
            "getInterfaces" -> getBoundNetworkInterfaces()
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

    private fun getBoundNetworkInterfaces(): List<CoreNetworkInterface> {
        val network = connectivity.boundNetworkForProcess ?: return emptyList()
        val links = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return emptyList()
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return emptyList()
        val name = links.interfaceName ?: return emptyList()
        val iface = runCatching { NetworkInterface.getByName(name) }.getOrNull() ?: return emptyList()
        val type = when {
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
        return listOf(
            CoreNetworkInterface(
                index = iface.index,
                mtu = runCatching { iface.mtu }.getOrDefault(0),
                name = name,
                addresses = iface.interfaceAddresses.map {
                    val address = it.address.hostAddress
                    "$address/${it.networkPrefixLength}"
                },
                flags = flags,
                type = type,
                dnsServer = links.dnsServers.mapNotNull { it.hostAddress },
                dnsSearchDomain = emptyList(),
                gateway = emptyList(),
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            )
        )
    }

    private fun publishDefaultInterface(listener: Any?) {
        val network = connectivity.boundNetworkForProcess ?: return
        val links = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return
        val name = links.interfaceName ?: return
        val index = runCatching { NetworkInterface.getByName(name)?.index ?: 0 }.getOrDefault(0)
        if (index <= 0) return
        runCatching {
            listener?.javaClass?.methods
                ?.firstOrNull { it.name == "updateDefaultInterface" && it.parameterTypes.size == 4 }
                ?.invoke(listener, name, index, !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED), false)
        }.onFailure { Log.w(TAG, "PROBE_HIDDIFY_DEFAULT_INTERFACE_UPDATE_FAILED", it) }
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

    private fun requireNetwork(): Network =
        physicalNetwork() ?: error("Probe has no bound physical Network for Hiddify DNS")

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
