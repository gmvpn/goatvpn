package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** Measures the currently active config through Android's actual VPN route. */
class MainVpnPathTester(
    context: Context,
    private val activeConfigId: () -> String?
) {
    private val appContext = context.applicationContext

    suspend fun test(
        request: IndependentTestTopology.TestRequest
    ): IndependentTestTopology.TestOutcome = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        fun inconclusive(reason: String) = IndependentTestTopology.TestOutcome(
            request.configId, "INCONCLUSIVE", null, reason,
            request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
        )

        if (activeConfigId() != request.configId) return@withContext inconclusive("ACTIVE_CONFIG_CHANGED")
        val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
            ?: return@withContext inconclusive("CONNECTIVITY_SERVICE_UNAVAILABLE")
        // activeNetwork can refer to the physical default network from a
        // VpnService-owned process. Select the actual VPN Network explicitly,
        // preferring the default only when it is itself the VPN.
        val vpnNetworks = connectivity.allNetworks.filter { candidate ->
            connectivity.getNetworkCapabilities(candidate)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
        // A VPN Network is not a physical Network that an app can bind
        // sockets to directly. Confirm it is Android's default route, then let
        // URLConnection follow that route through the VPN without bindSocket().
        val defaultNetwork = connectivity.activeNetwork
        val network = defaultNetwork?.takeIf { it in vpnNetworks }
            ?: return@withContext inconclusive(
                if (vpnNetworks.isEmpty()) "VPN_NETWORK_UNAVAILABLE"
                else "VPN_NOT_DEFAULT_NETWORK"
            )
        val capabilities = connectivity.getNetworkCapabilities(network)
        if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) {
            return@withContext inconclusive("VPN_TRANSPORT_NOT_ACTIVE")
        }

        val expectedBytes = if (request.kind.contains("LIGHT", ignoreCase = true)) {
            64L * 1024L
        } else {
            512L * 1024L
        }
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("https://speed.cloudflare.com/__down?bytes=$expectedBytes")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 15_000
                requestMethod = "GET"
                setRequestProperty("Cache-Control", "no-cache")
            }
            val response = connection.responseCode
            if (response !in 200..299) return@withContext inconclusive("VPN_DOWNLOAD_HTTP_$response")
            var received = 0L
            val buffer = ByteArray(16 * 1024)
            connection.inputStream.use { input ->
                while (received < expectedBytes) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), expectedBytes - received).toInt())
                    if (count < 0) break
                    received += count
                }
            }
            val networkStillVpn = connectivity.activeNetwork == network &&
                network in connectivity.allNetworks &&
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            if (!networkStillVpn) {
                return@withContext inconclusive("VPN_NETWORK_CHANGED_DURING_TEST")
            }
            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val speed = received.toDouble() / 1024.0 / (elapsed.toDouble() / 1_000.0)
            val status = if (received >= expectedBytes) "PASS" else "FAIL"
            IndependentTestTopology.TestOutcome(
                request.configId, status, speed,
                if (status == "PASS") null else "VPN_DOWNLOAD_INCOMPLETE:$received/$expectedBytes",
                request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
            )
        } catch (error: Exception) {
            inconclusive("VPN_DOWNLOAD_${error.javaClass.simpleName}:${error.message.orEmpty()}")
        } finally {
            connection?.disconnect()
        }
    }
}
