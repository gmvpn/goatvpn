package com.goatvpn.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Measures the currently active config through the app's normal Android
 * socket route while the main Hiddify TUN is already established.
 *
 * Do not require ConnectivityManager to expose a TRANSPORT_VPN Network here:
 * on some Android/OEM builds the VPN is the process default route while the
 * VPN Network handle/capabilities are not surfaced consistently. A normal
 * unprotected app socket is captured by the VpnService TUN. TUN readiness and
 * the official Hiddify outbound check are verified by GoatVpnService before
 * this class is called.
 */
class MainVpnPathTester(
    context: Context,
    private val activeConfigId: () -> String?
) {
    private val appContext = context.applicationContext

    @Suppress("UNUSED_PARAMETER")
    suspend fun test(
        request: IndependentTestTopology.TestRequest
    ): IndependentTestTopology.TestOutcome = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        fun inconclusive(reason: String) = IndependentTestTopology.TestOutcome(
            request.configId, "INCONCLUSIVE", null, reason,
            request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
        )

        if (activeConfigId() != request.configId) {
            return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_BEFORE_PROBE")
        }

        // This is intentionally a regular, unbound app socket. Do not call
        // Network.bindSocket() or VpnService.protect(): either would bypass
        // the main TUN path this probe is intended to measure.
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
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Cache-Control", "no-cache, no-store")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "close")
            }

            val response = connection.responseCode
            if (response !in 200..299) {
                return@withContext inconclusive("MAIN_VPN_DOWNLOAD_HTTP_$response")
            }

            var received = 0L
            val buffer = ByteArray(16 * 1024)
            connection.inputStream.use { input ->
                while (received < expectedBytes) {
                    val count = input.read(
                        buffer, 0,
                        minOf(buffer.size.toLong(), expectedBytes - received).toInt()
                    )
                    if (count < 0) break
                    if (count > 0) received += count
                }
            }

            if (activeConfigId() != request.configId) {
                return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_DURING_PROBE")
            }

            val elapsed = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
            val speed = received.toDouble() / 1024.0 / (elapsed.toDouble() / 1_000.0)
            val status = if (received >= expectedBytes) "PASS" else "FAIL"
            IndependentTestTopology.TestOutcome(
                request.configId, status, speed,
                if (status == "PASS") null else "MAIN_VPN_DOWNLOAD_INCOMPLETE:$received/$expectedBytes",
                request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
            )
        } catch (error: Exception) {
            inconclusive("MAIN_VPN_DOWNLOAD_${error.javaClass.simpleName}:${error.message.orEmpty()}")
        } finally {
            connection?.disconnect()
        }
    }
}
