package com.goatvpn.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.IOException

object ApiClient {

    private const val BASE_URL = "http://10.238.177.9:8000"

    private const val TCP_PROBE_TIMEOUT_MS = 3500

    private data class NetworkCandidate(
        val network: android.net.Network,
        val transport: String,
        val transportPriority: Int,
        val hasInternet: Boolean,
        val validated: Boolean,
        val isDefault: Boolean
    )

    /**
     * API/control-plane traffic must bypass GoatVPN's VPN network.
     *
     * Do not select the first non-VPN network by transport alone: Android can
     * keep Wi-Fi connected while it has no route to the backend, even when
     * cellular data is working. Rank physical networks using Android's
     * validation/default-network signals, then verify the actual backend TCP
     * route over each candidate before creating the HTTP connection.
     *
     * The TCP probe is deliberately made to the API host and port (not to a
     * generic public health-check host), because private backend routing can
     * differ between Wi-Fi and cellular networks.
     */
    private fun openDirectConnection(
        context: Context,
        url: String
    ): HttpURLConnection {
        val connectivityManager = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
            ?: throw IOException("ConnectivityManager is unavailable")

        val endpoint = URL(url)
        val port = if (endpoint.port >= 0) endpoint.port else endpoint.defaultPort
        val defaultNetwork = connectivityManager.activeNetwork

        val candidates = connectivityManager.allNetworks.mapNotNull { candidate ->
            val capabilities =
                connectivityManager.getNetworkCapabilities(candidate)
                    ?: return@mapNotNull null

            // A VPN network does not advertise NOT_VPN. Never send API traffic
            // through the GoatVPN tunnel itself.
            if (!capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_VPN
                )
            ) {
                return@mapNotNull null
            }

            val (transport, transportPriority) = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                    "WIFI" to 0
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                    "ETHERNET" to 1
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                    "CELLULAR" to 2
                else -> "OTHER" to 3
            }

            NetworkCandidate(
                network = candidate,
                transport = transport,
                transportPriority = transportPriority,
                hasInternet = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET
                ),
                validated = capabilities.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED
                ),
                isDefault = candidate == defaultNetwork
            )
        }.sortedWith(
            compareByDescending<NetworkCandidate> { it.validated }
                .thenByDescending { it.isDefault }
                .thenByDescending { it.hasInternet }
                .thenBy { it.transportPriority }
        )

        if (candidates.isEmpty()) {
            throw IOException("No physical non-VPN network is available")
        }

        for ((index, candidate) in candidates.withIndex()) {
            android.util.Log.d(
                "GoatVPN",
                "API_NETWORK_CANDIDATE index=$index " +
                    "network=${candidate.network} " +
                    "transport=${candidate.transport} " +
                    "internet=${candidate.hasInternet} " +
                    "validated=${candidate.validated} " +
                    "default=${candidate.isDefault} " +
                    "target=${endpoint.host}:$port"
            )

            val probeStartedAt = android.os.SystemClock.elapsedRealtime()
            try {
                // Resolve through this Network as well. This matters for
                // hostnames whose DNS answers differ between networks.
                val address = candidate.network.getAllByName(endpoint.host)
                    .firstOrNull()
                    ?: throw IOException("DNS returned no address for ${endpoint.host}")

                candidate.network.socketFactory.createSocket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.connect(
                        java.net.InetSocketAddress(address, port),
                        TCP_PROBE_TIMEOUT_MS
                    )
                }

                val probeDuration =
                    android.os.SystemClock.elapsedRealtime() - probeStartedAt

                android.util.Log.i(
                    "GoatVPN",
                    "API_NETWORK_PROBE_SUCCESS network=${candidate.network} " +
                        "transport=${candidate.transport} " +
                        "validated=${candidate.validated} " +
                        "default=${candidate.isDefault} " +
                        "remote=${address.hostAddress}:$port " +
                        "durationMs=$probeDuration"
                )

                android.util.Log.i(
                    "GoatVPN",
                    "API_DIRECT_NETWORK_SELECTED network=${candidate.network} " +
                        "transport=${candidate.transport} " +
                        "validated=${candidate.validated} " +
                        "default=${candidate.isDefault} url=$url"
                )

                // Network.openConnection creates a URLConnection whose sockets
                // are bound to this exact Android Network.
                return candidate.network.openConnection(endpoint) as HttpURLConnection
            } catch (error: Exception) {
                val probeDuration =
                    android.os.SystemClock.elapsedRealtime() - probeStartedAt

                android.util.Log.w(
                    "GoatVPN",
                    "API_NETWORK_PROBE_FAILED network=${candidate.network} " +
                        "transport=${candidate.transport} " +
                        "validated=${candidate.validated} " +
                        "default=${candidate.isDefault} " +
                        "durationMs=$probeDuration " +
                        "error=${error.javaClass.simpleName}: ${error.message}"
                )

                // If Android already marks this physical network as the process
                // default, retry through the normal URLConnection route. This
                // matches the route used by browser traffic and avoids forcing
                // an explicit Network socket binding when the default route is
                // already the intended non-VPN path. Never use this fallback
                // when a VPN is the default network.
                if (candidate.isDefault) {
                    android.util.Log.w(
                        "GoatVPN",
                        "API_DEFAULT_NETWORK_FALLBACK_SELECTED " +
                            "network=${candidate.network} url=$url"
                    )
                    return endpoint.openConnection() as HttpURLConnection
                }
            }
        }

        throw IOException(
            "Backend is unreachable through all physical networks " +
                "(${candidates.size} candidates tested): ${endpoint.host}:$port"
        )
    }

    sealed class RegistrationResult {
        data object Success : RegistrationResult()
        data object AlreadyRegistered : RegistrationResult()
        data class Error(val message: String) : RegistrationResult()
    }

    suspend fun checkHealth(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                connection = openDirectConnection(
                    context,
                    "$BASE_URL/health"
                )

                connection.requestMethod = "GET"
                connection.connectTimeout = 10000
                connection.readTimeout = 10000

                connection.responseCode == 200

            } catch (e: Exception) {
                android.util.Log.e("GoatVPN", "Health check failed", e)
                false
            } finally {
                connection?.disconnect()
            }
        }
    suspend fun registerDevice(context: Context): RegistrationResult =
        withContext(Dispatchers.IO) {
            if (DeviceManager.getToken(context) != null) {
                return@withContext RegistrationResult.Success
            }

            // A lost/decryption-failed token cannot be recovered from the backend:
            // it stores only the token hash. If the old installation UUID is still
            // registered, rotate the local UUID once and register a fresh identity.
            for (attempt in 0..1) {
                var connection: HttpURLConnection? = null
                try {
                    val deviceId = DeviceManager.getDeviceId(context)
                    connection = openDirectConnection(
                        context,
                        "$BASE_URL/api/v1/devices/register"
                    )

                    connection.requestMethod = "POST"
                    connection.connectTimeout = 15000
                    connection.readTimeout = 15000
                    connection.doOutput = true
                    connection.setRequestProperty(
                        "Content-Type",
                        "application/json; charset=UTF-8"
                    )

                    val requestBody = JSONObject().apply {
                        put("device_id", deviceId)
                        put("app_version", "1.0.0")
                        put("platform", "android")
                    }.toString()

                    connection.outputStream.use { output ->
                        output.write(requestBody.toByteArray(Charsets.UTF_8))
                    }

                    val statusCode = connection.responseCode
                    when (statusCode) {
                        201 -> {
                            val response = connection.inputStream.bufferedReader().use {
                                it.readText()
                            }
                            val accessToken = JSONObject(response).getString("access_token")
                            DeviceManager.saveToken(context, accessToken)
                            return@withContext RegistrationResult.Success
                        }

                        409 -> {
                            if (attempt == 0) {
                                android.util.Log.w(
                                    "GoatVPN",
                                    "DEVICE_REGISTRATION_CONFLICT; rotating local device identity"
                                )
                                DeviceManager.resetRegistration(context)
                                continue
                            }
                            return@withContext RegistrationResult.AlreadyRegistered
                        }

                        else -> {
                            val errorBody = connection.errorStream
                                ?.bufferedReader()
                                ?.use { it.readText() }
                                .orEmpty()
                            return@withContext RegistrationResult.Error(
                                "HTTP $statusCode: $errorBody"
                            )
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("GoatVPN", "Device registration failed", e)
                    return@withContext RegistrationResult.Error(
                        e.message ?: "Unknown error"
                    )
                } finally {
                    connection?.disconnect()
                }
            }

            RegistrationResult.Error("Device registration could not be completed")
        }

            sealed class ConfigFetchResult {
                data class Success(val json: String) : ConfigFetchResult()
                data object MissingToken : ConfigFetchResult()
                data class Error(val message: String) : ConfigFetchResult()
            }

            suspend fun fetchBestConfigs(
                context: Context,
                limit: Int = 50,
                excludeIds: List<String> = emptyList(),
                cursor: String? = null
            ): ConfigFetchResult =
                withContext(Dispatchers.IO) {
                    val token = DeviceManager.getToken(context)
                        ?: return@withContext ConfigFetchResult.MissingToken

                    var connection: HttpURLConnection? = null

                    try {
                        val query = buildString {
                            append("limit=$limit")
                            if (excludeIds.isNotEmpty()) {
                                append("&exclude_ids=")
                                append(
                                    URLEncoder.encode(
                                        excludeIds.distinct().joinToString(","),
                                        Charsets.UTF_8.name()
                                    )
                                )
                            }
                            if (!cursor.isNullOrBlank()) {
                                append("&cursor=")
                                append(URLEncoder.encode(cursor, Charsets.UTF_8.name()))
                            }
                        }

                        connection = openDirectConnection(
                            context,
                            "$BASE_URL/api/v1/configs/best?$query"
                        )

                        connection.requestMethod = "GET"
                        connection.connectTimeout = 15000
                        connection.readTimeout = 15000

                        connection.setRequestProperty(
                            "Authorization",
                            "Bearer $token"
                        )

                        val statusCode = connection.responseCode

                        when (statusCode) {
                            200 -> {
                                val response = connection.inputStream
                                    .bufferedReader()
                                    .use { it.readText() }

                                ConfigFetchResult.Success(response)
                            }

                            401 -> ConfigFetchResult.Error(
                                "Unauthorized: token is invalid or expired"
                            )

                            else -> {
                                val errorBody = connection.errorStream
                                    ?.bufferedReader()
                                    ?.use { it.readText() }
                                    .orEmpty()

                                ConfigFetchResult.Error(
                                    "HTTP $statusCode: $errorBody"
                                )
                            }
                        }

                    } catch (e: Exception) {
                        android.util.Log.e(
                            "GoatVPN",
                            "Fetching configs failed",
                            e
                        )

                        ConfigFetchResult.Error(
                            e.message ?: "Unknown error"
                        )

                    } finally {
                        connection?.disconnect()
                    }
                }
}