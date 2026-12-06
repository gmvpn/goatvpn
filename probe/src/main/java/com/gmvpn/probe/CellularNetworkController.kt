package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.Manifest
import android.content.pm.PackageManager
import android.util.Log

/**
 * Fail-closed process-wide cellular binding for the Probe process.
 *
 * No test or GitHub request may be started until [isReady] is true.
 * On cellular loss, the controller does not rebind to the default network.
 */
class CellularNetworkController(context: Context) {
    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var cellularNetwork: Network? = null

    @Volatile
    private var ready = false

    private var callback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun requestCellular(onState: (Boolean, String) -> Unit) {
        if (isReady()) {
            onState(true, "IranCell verified (PLMN 43235); direct cellular network already bound (VPN bypass)")
            return
        }
        if (callback != null) {
            // A callback with no selected Network is still an in-flight request.
            // If a previously selected Network no longer passes verification,
            // discard that stale binding/callback and request a fresh one.
            if (cellularNetwork == null) return
            ready = false
            cellularNetwork = null
            clearCallback()
        }

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            // Explicitly request the underlying network, never a VpnService tunnel.
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = connectivity.getNetworkCapabilities(network)
                val isCellular = caps?.hasTransport(
                    NetworkCapabilities.TRANSPORT_CELLULAR
                ) == true
                val hasInternet = caps?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                ) == true
                val isNotVpn = caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                if (!isCellular || !hasInternet || !isNotVpn) {
                    ready = false
                    cellularNetwork = null
                    // Release an invalid callback before notifying the service,
                    // so its scheduled retry can issue a fresh cellular request.
                    clearCallback()
                    onState(false, "Rejected network: Probe requires direct cellular internet, not a VPN transport")
                    return
                }

                if (appContext.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                    != PackageManager.PERMISSION_GRANTED) {
                    ready = false
                    cellularNetwork = null
                    onState(false, "NOT READY: grant Phone permission to verify IranCell")
                    clearCallback()
                    return
                }

                val dataSubscriptionId = SubscriptionManager.getDefaultDataSubscriptionId()
                if (dataSubscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    ready = false
                    cellularNetwork = null
                    onState(false, "NOT READY: Android has no default mobile-data SIM")
                    clearCallback()
                    return
                }

                val telephony = appContext.getSystemService(TelephonyManager::class.java)
                    .createForSubscriptionId(dataSubscriptionId)
                val operator = runCatching { telephony.networkOperator.orEmpty() }
                    .getOrDefault("")
                if (operator != IRANCELL_PLMN) {
                    ready = false
                    cellularNetwork = null
                    onState(false, "NOT READY: active data operator is not verified as IranCell (PLMN=$operator)")
                    clearCallback()
                    return
                }

                val bound = connectivity.bindProcessToNetwork(network)
                if (bound) {
                    cellularNetwork = network
                    ready = connectivity.boundNetworkForProcess == network
                    if (!ready) {
                        cellularNetwork = null
                        onState(false, "Cellular bind could not be verified; refusing VPN/default route")
                        clearCallback()
                        return
                    }
                    Log.i(TAG, "CELLULAR_PROCESS_BIND_SUCCESS")
                    onState(true, "IranCell verified (PLMN 43235); cellular network bound")
                } else {
                    ready = false
                    cellularNetwork = null
                    onState(false, "Could not bind Probe process to cellular network")
                    clearCallback()
                }
            }

            override fun onLost(network: Network) {
                if (cellularNetwork == network) {
                    ready = false
                    cellularNetwork = null
                    // Deliberately do not bind to null here: that could restore
                    // the default route (including the personal VPN).
                    Log.w(TAG, "CELLULAR_NETWORK_LOST_FAIL_CLOSED")
                    // Release the dead callback so a later request can acquire a
                    // fresh cellular Network. Never bind to null on loss.
                    clearCallback()
                    onState(false, "Cellular network lost; tests are blocked until direct cellular is reacquired")
                }
            }

            override fun onUnavailable() {
                ready = false
                cellularNetwork = null
                onState(false, "No cellular internet network available")
                clearCallback()
            }
        }

        callback = networkCallback
        try {
            connectivity.requestNetwork(request, networkCallback)
        } catch (error: Exception) {
            callback = null
            ready = false
            onState(false, "Cellular request failed: ${error.javaClass.simpleName}")
        }
    }

    fun isReady(): Boolean {
        val network = cellularNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        val stillCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val processStillBound = connectivity.boundNetworkForProcess == network
        val permissionGranted = appContext.checkSelfPermission(
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        val dataSubscriptionId = SubscriptionManager.getDefaultDataSubscriptionId()
        val operator = if (permissionGranted &&
            dataSubscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID
        ) {
            runCatching {
                appContext.getSystemService(TelephonyManager::class.java)
                    .createForSubscriptionId(dataSubscriptionId).networkOperator.orEmpty()
            }.getOrDefault("")
        } else {
            ""
        }
        val carrierVerified = operator == IRANCELL_PLMN
        if (!stillCellular || !hasInternet || !isNotVpn || !processStillBound || !carrierVerified) {
            ready = false
            return false
        }
        return ready
    }

    @Synchronized
    private fun clearCallback() {
        callback?.let {
            runCatching { connectivity.unregisterNetworkCallback(it) }
        }
        callback = null
    }

    @Synchronized
    fun stop() {
        ready = false
        cellularNetwork = null
        clearCallback()
        // Only called when the Probe service itself is stopped.
        connectivity.bindProcessToNetwork(null)
    }

    companion object {
        private const val TAG = "GMVPNProbeNetwork"
        private const val IRANCELL_PLMN = "43235"
    }
}
