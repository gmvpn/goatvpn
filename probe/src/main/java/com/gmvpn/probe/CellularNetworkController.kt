package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TelephonyNetworkSpecifier
import android.os.Build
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
    private val ownershipToken = ProbeProcessOwnership.claim()
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var cellularNetwork: Network? = null

    @Volatile
    private var ready = false

    @Volatile
    private var verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID

    private var callback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    fun requestCellular(onState: (Boolean, String) -> Unit) {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
            ProbeCrashLog.mark(appContext, "CELLULAR_REQUEST_IGNORED_STALE_OWNER token=$ownershipToken")
            onState(false, "Cellular request belongs to an obsolete Probe service instance")
            return
        }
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

        if (appContext.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            onState(false, "NOT READY: grant Phone permission to verify IranCell")
            return
        }
        val dataSubscriptionId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (dataSubscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            onState(false, "NOT READY: Android has no default mobile-data SIM")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onState(false, "NOT READY: this Android version cannot prove the cellular Network-to-SIM mapping")
            return
        }
        verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        val request = try {
            NetworkRequest.Builder()
            // Android requires exactly one transport to be selected before
            // applying a TelephonyNetworkSpecifier (Android 10+).
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .setNetworkSpecifier(TelephonyNetworkSpecifier.Builder().setSubscriptionId(dataSubscriptionId).build())
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            // Explicitly request the underlying network, never a VpnService tunnel.
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        } catch (error: Exception) {
            ready = false
            cellularNetwork = null
            verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
            onState(false, "Cellular request build failed: ${error.javaClass.simpleName}")
            Log.e(TAG, "CELLULAR_NETWORK_REQUEST_BUILD_FAILED", error)
            return
        }

        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
                    ProbeCrashLog.mark(appContext, "CELLULAR_CALLBACK_IGNORED_STALE token=$ownershipToken event=onAvailable")
                    clearCallback()
                    return
                }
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
                val networkSubscriptionId = (caps?.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
                if (!isCellular || !hasInternet || !isNotVpn || networkSubscriptionId != dataSubscriptionId ||
                    SubscriptionManager.getDefaultDataSubscriptionId() != dataSubscriptionId) {
                    ready = false
                    cellularNetwork = null
                    verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    // Release an invalid callback before notifying the service,
                    // so its scheduled retry can issue a fresh cellular request.
                    clearCallback()
                    onState(false, "Rejected network: Probe requires direct cellular internet, not a VPN transport")
                    return
                }

                val telephony = appContext.getSystemService(TelephonyManager::class.java)
                    .createForSubscriptionId(dataSubscriptionId)
                val operator = runCatching { telephony.networkOperator.orEmpty() }
                    .getOrDefault("")
                if (operator != IRANCELL_PLMN) {
                    ready = false
                    cellularNetwork = null
                    verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    onState(false, "NOT READY: active data operator is not verified as IranCell (PLMN=$operator)")
                    clearCallback()
                    return
                }

                val bound = synchronized(ProbeProcessOwnership.lock) {
                    if (!ProbeProcessOwnership.isCurrent(ownershipToken)) false
                    else connectivity.bindProcessToNetwork(network)
                }
                if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
                    ProbeCrashLog.mark(appContext, "CELLULAR_BIND_SUPERSEDED token=$ownershipToken")
                    clearCallback()
                    return
                }
                if (bound) {
                    cellularNetwork = network
                    verifiedDataSubscriptionId = dataSubscriptionId
                    ready = connectivity.boundNetworkForProcess == network
                    if (!ready) {
                        cellularNetwork = null
                        verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
                        onState(false, "Cellular bind could not be verified; refusing VPN/default route")
                        clearCallback()
                        return
                    }
                    Log.i(TAG, "CELLULAR_PROCESS_BIND_SUCCESS")
                    onState(true, "IranCell verified (PLMN 43235); cellular network bound")
                } else {
                    ready = false
                    cellularNetwork = null
                    verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    onState(false, "Could not bind Probe process to cellular network")
                    clearCallback()
                }
            }

            override fun onLost(network: Network) {
                if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
                    ProbeCrashLog.mark(appContext, "CELLULAR_CALLBACK_IGNORED_STALE token=$ownershipToken event=onLost")
                    return
                }
                if (cellularNetwork == network) {
                    ready = false
                    cellularNetwork = null
                    verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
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
                if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
                    ProbeCrashLog.mark(appContext, "CELLULAR_CALLBACK_IGNORED_STALE token=$ownershipToken event=onUnavailable")
                    return
                }
                ready = false
                cellularNetwork = null
                verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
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

    /**
     * Full verification is used at test boundaries and before each request.
     * The carrier is queried here, not inside every download-buffer iteration.
     */
    fun isReady(): Boolean {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return false
        if (!isBoundAndVerified()) return false
        val network = cellularNetwork ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            (connectivity.getNetworkCapabilities(network)?.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId != verifiedDataSubscriptionId) {
            ready = false
            return false
        }
        val dataSubscriptionId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (dataSubscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID || dataSubscriptionId != verifiedDataSubscriptionId) {
            ready = false
            return false
        }
        val operator = runCatching {
            appContext.getSystemService(TelephonyManager::class.java)
                .createForSubscriptionId(dataSubscriptionId).networkOperator.orEmpty()
        }.getOrDefault("")
        if (operator != IRANCELL_PLMN) {
            ready = false
            verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
            return false
        }
        return ready
    }

    /**
     * Lightweight fail-closed check for the hot download loop. It verifies
     * the same direct cellular Network, its Internet/non-VPN capabilities and
     * process binding without querying TelephonyManager or SubscriptionManager
     * for every buffer. Full PLMN and active-data-SIM verification remains in
     * isReady(), which is called at test and HTTP-request boundaries.
     */
    fun isBoundAndVerified(): Boolean {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return false
        val network = cellularNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        val stillCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isNotVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val networkSubscriptionId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
        else null
        val processStillBound = connectivity.boundNetworkForProcess == network
        if (!stillCellular || !hasInternet || !isNotVpn || !processStillBound ||
            networkSubscriptionId == null || networkSubscriptionId != verifiedDataSubscriptionId) {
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
        val previousNetwork = cellularNetwork
        cellularNetwork = null
        verifiedDataSubscriptionId = SubscriptionManager.INVALID_SUBSCRIPTION_ID
        clearCallback()
        // Serialize lease validation with a new controller's claim. A stale
        // shutdown thread must never clear a newer service's process binding.
        synchronized(ProbeProcessOwnership.lock) {
            if (ProbeProcessOwnership.isCurrent(ownershipToken) && previousNetwork != null &&
                connectivity.boundNetworkForProcess == previousNetwork) {
                val released = connectivity.bindProcessToNetwork(null)
                ProbeCrashLog.mark(appContext, "CELLULAR_PROCESS_UNBIND token=$ownershipToken released=$released")
            } else {
                ProbeCrashLog.mark(appContext, "CELLULAR_PROCESS_UNBIND_SKIPPED_STALE token=$ownershipToken current=${ProbeProcessOwnership.currentToken()}")
            }
        }
    }

    companion object {
        private const val TAG = "GMVPNProbeNetwork"
        private const val IRANCELL_PLMN = "43235"
    }
}
