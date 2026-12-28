package com.gmvpn.probe

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import android.telephony.SubscriptionManager
import android.net.TelephonyNetworkSpecifier
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject

/**
 * Fail-closed process-wide binding to a validated, direct Internet network.
 *
 * Wi-Fi and cellular are both supported. VPN transports are explicitly
 * excluded, and all Probe HTTP/native sockets use the exact process-bound
 * Network. A lost network is never replaced with Android's default route.
 */
class ProbeNetworkController(context: Context) {
    private val appContext = context.applicationContext
    private val ownershipToken = ProbeProcessOwnership.claim()
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile private var selectedNetwork: Network? = null
    @Volatile private var ready = false
    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var stateListener: ((Boolean, String) -> Unit)? = null
    @Volatile private var selectionGeneration: Long = 0L
    @Volatile private var usesBestMatchingNetworkCallback: Boolean = false

    @Synchronized
    fun requestNetwork(onState: (Boolean, String) -> Unit) {
        stateListener = onState
        registerDefaultNetworkMonitor()
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
            ProbeCrashLog.mark(appContext, "NETWORK_REQUEST_IGNORED_STALE_OWNER token=$ownershipToken")
            onState(false, "Network request belongs to an obsolete Probe service instance")
            return
        }
        if (isReady()) {
            onState(true, readyMessage())
            return
        }
        if (callback != null) {
            // A callback with no selected Network is still an in-flight request.
            if (selectedNetwork == null) return
            ready = false
            selectedNetwork = null
            clearCallback()
        }

        val request = try {
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
        } catch (error: Exception) {
            ready = false
            selectedNetwork = null
            onState(false, "Direct network request build failed: ${error.javaClass.simpleName}")
            Log.e(TAG, "NETWORK_REQUEST_BUILD_FAILED", error)
            return
        }

        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                evaluateAndBind(network, onState, isBestMatching = usesBestMatchingNetworkCallback)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                evaluateAndBind(network, onState, caps, usesBestMatchingNetworkCallback)
            }

            override fun onLost(network: Network) {
                if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return
                if (selectedNetwork == network || selectedNetwork == null) {
                    Log.w(TAG, "DIRECT_NETWORK_LOST_FAIL_CLOSED network=$network bestMatching=$usesBestMatchingNetworkCallback")
                    invalidateForDefaultHandover("Selected direct Internet network was lost: $network")
                }
            }

            override fun onUnavailable() {
                if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return
                ready = false
                selectedNetwork = null
                onState(false, "No validated direct Wi-Fi or cellular Internet network is available")
                clearCallback()
            }
        }

        callback = networkCallback
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+: follow the single best matching non-VPN network, as Hiddify Next does.
                // A plain requestNetwork callback can report Wi-Fi and cellular concurrently and
                // leave selection dependent on callback arrival order.
                usesBestMatchingNetworkCallback = true
                connectivity.registerBestMatchingNetworkCallback(
                    request, networkCallback, Handler(Looper.getMainLooper())
                )
                ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_BEST_MATCH_CALLBACK_REGISTERED api=31+ transports=WIFI,CELLULAR vpnExcluded=true processBinding=true")
            } else {
                usesBestMatchingNetworkCallback = false
                connectivity.requestNetwork(request, networkCallback, NETWORK_REQUEST_TIMEOUT_MS)
                ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_REQUESTED transports=WIFI,CELLULAR vpnExcluded=true selection=legacy-requestNetwork")
            }
        } catch (error: Exception) {
            callback = null
            ready = false
            selectedNetwork = null
            onState(false, "Direct network request failed: ${error.javaClass.simpleName}")
            Log.e(TAG, "DIRECT_NETWORK_REQUEST_FAILED", error)
        }
    }

    private fun evaluateAndBind(
        network: Network,
        onState: (Boolean, String) -> Unit,
        suppliedCaps: NetworkCapabilities? = null,
        isBestMatching: Boolean = false
    ) {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
            ProbeCrashLog.mark(appContext, "NETWORK_CALLBACK_IGNORED_STALE token=$ownershipToken")
            return
        }
        val caps = suppliedCaps ?: connectivity.getNetworkCapabilities(network)
        if (caps == null) {
            ready = false
            selectedNetwork = null
            onState(false, "Android has not reported direct network capabilities yet")
            return
        }

        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val notVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        if ((!wifi && !cellular) || !hasInternet || !notVpn) {
            ready = false
            selectedNetwork = null
            onState(false, "Rejected network: only direct Wi-Fi or cellular Internet is allowed; VPN routes are excluded")
            clearCallback()
            return
        }
        if (!validated) {
            ready = false
            selectedNetwork = null
            onState(false, "Wi-Fi/mobile network is connected but Android has not validated Internet yet")
            return
        }

        // NetworkRequest can report Wi-Fi and cellular concurrently. Pin the
        // process to one stable physical network for the entire test; prefer
        // Android's active default when it is an eligible direct network.
        val existing = selectedNetwork
        if (!isBestMatching && existing != null && existing != network && isBoundAndVerified()) {
            ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_CANDIDATE_IGNORED alreadySelected=$existing candidate=$network")
            return
        }
        val preferred = connectivity.activeNetwork
        if (!isBestMatching && selectedNetwork == null && preferred != null && preferred != network) {
            val preferredCaps = connectivity.getNetworkCapabilities(preferred)
            val preferredIsEligible = preferredCaps?.let {
                (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                    !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
            if (preferredIsEligible) {
                ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_CANDIDATE_DEFERRED preferred=$preferred candidate=$network")
                return
            }
        }
        val bound = synchronized(ProbeProcessOwnership.lock) {
            if (!ProbeProcessOwnership.isCurrent(ownershipToken)) false
            else connectivity.bindProcessToNetwork(network)
        }
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) {
            ProbeCrashLog.mark(appContext, "NETWORK_BIND_SUPERSEDED token=$ownershipToken")
            clearCallback()
            return
        }
        if (!bound || connectivity.boundNetworkForProcess != network) {
            ready = false
            selectedNetwork = null
            onState(false, "Could not verify process binding to the selected direct network")
            clearCallback()
            return
        }

        if (selectedNetwork != network) {
            selectionGeneration += 1L
            ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_SELECTION_CHANGED generation=" + selectionGeneration + " previous=" + (selectedNetwork ?: "none") + " selected=" + network + " transport=" + transportName(caps))
        }
        selectedNetwork = network
        ready = true
        val message = readyMessage()
        Log.i(TAG, "DIRECT_NETWORK_PROCESS_BIND_SUCCESS transport=${transportName(caps)}")
        ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_PROCESS_BIND_SUCCESS transport=${transportName(caps)} vpnBypassed=true")
        onState(true, message)
    }

    fun isReady(): Boolean {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return false
        if (!isBoundAndVerified()) return false
        return ready
    }

    /** Lightweight check used inside download-buffer loops. */
    fun isBoundAndVerified(): Boolean {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return false
        val network = selectedNetwork ?: return false
        val caps = connectivity.getNetworkCapabilities(network) ?: return false
        val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val valid = (wifi || cellular) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            connectivity.boundNetworkForProcess == network
        if (!valid) ready = false
        return valid && ready
    }

    /** Immutable evidence for the exact physical network selected by this controller. */
    fun networkMetadataJson(): JSONObject {
        val network = selectedNetwork
        val caps = network?.let { connectivity.getNetworkCapabilities(it) }
        val link = network?.let { connectivity.getLinkProperties(it) }
        val transport = if (caps == null) "UNKNOWN" else transportName(caps)
        val processBound = network != null && connectivity.boundNetworkForProcess == network
        val vpnBypassed = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val subId = subscriptionId(caps)
        val active = connectivity.activeNetwork
        val activeCaps = active?.let { connectivity.getNetworkCapabilities(it) }
        return JSONObject()
            .put("transport", transport)
            .put("process_bound", processBound)
            .put("vpn_bypassed", vpnBypassed)
            .put("internet_validated", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put("network_id", network?.toString() ?: JSONObject.NULL)
            .put("active_network_id", active?.toString() ?: JSONObject.NULL)
            .put("active_transport", activeCaps?.let { transportName(it) } ?: if (activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) "VPN" else "UNKNOWN")
            .put("best_matching_selection", usesBestMatchingNetworkCallback)
            .put("interface_name", link?.interfaceName ?: JSONObject.NULL)
            .put("metered", caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true)
            .put("subscription_id", subId ?: JSONObject.NULL)
            .put("carrier_name", carrierName(subId) ?: JSONObject.NULL)
            .put("selection_generation", selectionGeneration)
    }

    fun isSameNetwork(snapshot: JSONObject): Boolean {
        if (!isReady()) return false
        val now = networkMetadataJson()
        return snapshot.optLong("selection_generation", -1L) == now.optLong("selection_generation", -2L) &&
            snapshot.optString("network_id") == now.optString("network_id") &&
            snapshot.optString("transport") == now.optString("transport") &&
            snapshot.optInt("subscription_id", -1) == now.optInt("subscription_id", -1)
    }

    private fun subscriptionId(caps: NetworkCapabilities?): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return null
        val specified = (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId?.takeIf { it >= 0 }
        return specified ?: SubscriptionManager.getDefaultDataSubscriptionId().takeIf { it >= 0 }
    }

    private fun carrierName(subscriptionId: Int?): String? {
        if (subscriptionId == null || appContext.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val telephony = appContext.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            telephony.createForSubscriptionId(subscriptionId).simOperatorName?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun registerDefaultNetworkMonitor() {
        if (defaultCallback != null) return
        val monitor = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { handleDefaultNetwork(network, "onAvailable") }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { handleDefaultNetwork(network, "onCapabilitiesChanged", caps) }
            override fun onLost(network: Network) {
                if (selectedNetwork == network) invalidateForDefaultHandover("Android default network was lost: " + network)
            }
        }
        defaultCallback = monitor
        try {
            connectivity.registerDefaultNetworkCallback(monitor)
            ProbeCrashLog.mark(appContext, "DEFAULT_NETWORK_MONITOR_REGISTERED")
        } catch (error: Exception) {
            defaultCallback = null
            ProbeCrashLog.recordException(appContext, "DEFAULT_NETWORK_MONITOR_REGISTER_FAILED", error)
        }
    }

    private fun handleDefaultNetwork(network: Network, event: String, suppliedCaps: NetworkCapabilities? = null) {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return
        val caps = suppliedCaps ?: connectivity.getNetworkCapabilities(network) ?: return
        val direct = (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (!direct) return
        val selected = selectedNetwork
        if (selected != null && selected != network) {
            ProbeCrashLog.mark(appContext, "DEFAULT_NETWORK_HANDOVER event=" + event + " previous=" + selected + " current=" + network + " transport=" + transportName(caps))
            invalidateForDefaultHandover("Android default Internet changed from " + selected + " to " + network)
        }
    }

    @Synchronized private fun invalidateForDefaultHandover(reason: String) {
        if (!ProbeProcessOwnership.isCurrent(ownershipToken)) return
        ready = false
        val previous = selectedNetwork
        selectedNetwork = null
        selectionGeneration += 1L
        clearCallback()
        ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_INVALIDATED generation=" + selectionGeneration + " previous=" + (previous ?: "none") + " reason=" + reason)
        stateListener?.invoke(false, reason + "; reacquiring current default Internet network")
    }
    private fun readyMessage(): String {
        val caps = selectedNetwork?.let { connectivity.getNetworkCapabilities(it) }
        return "Direct ${if (caps == null) "Internet" else transportName(caps)} verified; Probe bound to best matching non-VPN network"
    }

    private fun transportName(caps: NetworkCapabilities): String = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
        else -> "UNKNOWN"
    }

    @Synchronized
    private fun clearCallback() {
        callback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        callback = null
    }

    @Synchronized
    fun stop() {
        ready = false
        val previousNetwork = selectedNetwork
        selectedNetwork = null
        clearCallback()
        defaultCallback?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
        defaultCallback = null
        stateListener = null
        // Serialize release with a new controller's ownership claim. A stale
        // shutdown thread must never clear a newer service's process binding.
        synchronized(ProbeProcessOwnership.lock) {
            if (ProbeProcessOwnership.isCurrent(ownershipToken) && previousNetwork != null &&
                connectivity.boundNetworkForProcess == previousNetwork) {
                val released = connectivity.bindProcessToNetwork(null)
                ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_PROCESS_UNBIND token=$ownershipToken released=$released")
            } else {
                ProbeCrashLog.mark(appContext, "DIRECT_NETWORK_PROCESS_UNBIND_SKIPPED_STALE token=$ownershipToken current=${ProbeProcessOwnership.currentToken()}")
            }
        }
    }

    companion object {
        private const val TAG = "GMVPNProbeNetwork"
        private const val NETWORK_REQUEST_TIMEOUT_MS = 30_000
    }
}
