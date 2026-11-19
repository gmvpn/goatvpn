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

    /**
     * API/control-plane traffic must not be sent through GoatVPN's active
     * tunnel. Bind the HTTP socket to a physical non-VPN Android Network.
     * Wi-Fi is preferred because the configured backend address is private
     * and is expected to be reachable on the user's local network.
     */
    private fun openDirectConnection(
        context: Context,
        url: String
    ): HttpURLConnection {
        val connectivityManager = context.applicationContext
            .getSystemService(ConnectivityManager::class.java)
            ?: throw IOException("ConnectivityManager is unavailable")

        val network = connectivityManager.allNetworks
            .mapNotNull { candidate ->
                val capabilities =
                    connectivityManager.getNetworkCapabilities(candidate)
                        ?: return@mapNotNull null

                if (!capabilities.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_NOT_VPN
                    )
                ) {
                    return@mapNotNull null
                }

                val priority = when {
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                    else -> 3
                }

                candidate to priority
            }
            .sortedBy { it.second }
            .firstOrNull()
            ?.first
            ?: throw IOException("No physical non-VPN network is available")

        android.util.Log.d(
            "GoatVPN",
            "API_DIRECT_NETWORK_SELECTED network=$network url=$url"
        )

        return network.openConnection(URL(url)) as HttpURLConnection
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