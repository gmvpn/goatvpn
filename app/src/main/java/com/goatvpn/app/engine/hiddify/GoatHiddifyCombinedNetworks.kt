package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log

/**
 * Keeps Wi-Fi, cellular and Ethernet requested while Hiddify Core network-bonding
 * is enabled. Core discovers all requested networks through allNetworks.
 */
internal class GoatHiddifyCombinedNetworks(
    context: Context,
    private val onNetworksChanged: () -> Unit,
) {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        ?: error("ConnectivityManager unavailable")
    private val lock = Any()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()

    fun start() {
        stop()
        val transports = intArrayOf(
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_ETHERNET,
        )
        transports.forEach { transport ->
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(transport)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = notifyCore()
                override fun onLost(network: Network) = notifyCore()
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    notifyCore()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                    notifyCore()
            }
            try {
                manager.requestNetwork(request, callback)
                synchronized(lock) { callbacks += callback }
                Log.i(TAG, "NETWORK_BONDING_REQUEST_STARTED transport=$transport")
            } catch (error: Throwable) {
                runCatching { manager.unregisterNetworkCallback(callback) }
                Log.w(TAG, "NETWORK_BONDING_REQUEST_FAILED transport=$transport", error)
            }
        }
    }

    fun stop() {
        val old = synchronized(lock) { callbacks.toList().also { callbacks.clear() } }
        old.forEach { callback ->
            runCatching { manager.unregisterNetworkCallback(callback) }
                .onFailure { Log.w(TAG, "NETWORK_BONDING_REQUEST_STOP_FAILED", it) }
        }
        if (old.isNotEmpty()) Log.i(TAG, "NETWORK_BONDING_REQUESTS_STOPPED count=" + old.size)
    }

    private fun notifyCore() {
        runCatching { onNetworksChanged() }
            .onFailure { Log.w(TAG, "NETWORK_BONDING_CORE_REFRESH_FAILED", it) }
    }

    private companion object { const val TAG = "GoatHiddifyNetworks" }
}
