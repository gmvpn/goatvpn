package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build

/**
 * Observes every currently available non-VPN network in parallel with the
 * default-network monitor. This is an inventory/diagnostics callback, not a
 * request that forces an inactive SIM to attach.
 */
internal object PhysicalNetworkInventoryMonitor {
    private val lock = Any()
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var connectivity: ConnectivityManager? = null

    fun start(context: Context) {
        synchronized(lock) {
            if (callback != null) return
            val manager = context.applicationContext
                .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()

            fun record(event: String, network: Network) {
                val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
                val link = runCatching { manager.getLinkProperties(network) }.getOrNull()
                val transports = buildList {
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
                    if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
                }
                DiagnosticLogger.record(
                    category = "NETWORK",
                    event = event,
                    module = "PhysicalNetworkInventoryMonitor",
                    fields = mapOf(
                        "networkHandle" to network.networkHandle,
                        "transports" to transports,
                        "networkSpecifier" to if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) caps?.networkSpecifier?.toString() else null,
                        "interfaceName" to link?.interfaceName,
                        "internet" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true),
                        "validated" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true),
                        "notVpn" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true),
                        "notMetered" to (caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true),
                        "dnsServers" to link?.dnsServers?.mapNotNull { it.hostAddress },
                        "routeCount" to link?.routes?.size
                    )
                )
            }

            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = record("PHYSICAL_NETWORK_INVENTORY_AVAILABLE", network)
                override fun onLost(network: Network) = record("PHYSICAL_NETWORK_INVENTORY_LOST", network)
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    record("PHYSICAL_NETWORK_INVENTORY_CAPABILITIES", network)
                override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) =
                    record("PHYSICAL_NETWORK_INVENTORY_LINK_PROPERTIES", network)
            }
            try {
                manager.registerNetworkCallback(request, networkCallback)
                connectivity = manager
                callback = networkCallback
                DiagnosticLogger.record(
                    category = "NETWORK",
                    event = "PHYSICAL_NETWORK_INVENTORY_STARTED",
                    module = "PhysicalNetworkInventoryMonitor",
                    fields = mapOf("existingNetworkCount" to manager.allNetworks.size)
                )
            } catch (error: Throwable) {
                runCatching { manager.unregisterNetworkCallback(networkCallback) }
                DiagnosticLogger.error(
                    "NETWORK",
                    "PHYSICAL_NETWORK_INVENTORY_START_FAILED",
                    "PhysicalNetworkInventoryMonitor",
                    error
                )
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            val current = callback
            val manager = connectivity
            callback = null
            connectivity = null
            if (current != null && manager != null) {
                runCatching { manager.unregisterNetworkCallback(current) }
            }
            DiagnosticLogger.record(
                category = "NETWORK",
                event = "PHYSICAL_NETWORK_INVENTORY_STOPPED",
                module = "PhysicalNetworkInventoryMonitor"
            )
        }
    }
}
