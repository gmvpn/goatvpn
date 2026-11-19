package com.goatvpn.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import android.content.Context
import org.json.JSONObject

object ApiClient {

    private const val BASE_URL = "http://10.238.177.9:8000"
    sealed class RegistrationResult {
        data object Success : RegistrationResult()
        data object AlreadyRegistered : RegistrationResult()
        data class Error(val message: String) : RegistrationResult()
    }

    suspend fun checkHealth(): Boolean = withContext(Dispatchers.IO) {
        try {
            val connection = URL("$BASE_URL/health")
                .openConnection() as HttpURLConnection

            connection.requestMethod = "GET"
            connection.connectTimeout = 10000
            connection.readTimeout = 10000

            val success = connection.responseCode == 200

            connection.disconnect()

            success

        } catch (e: Exception) {
            android.util.Log.e("GoatVPN", "Health check failed", e)
            false
        }
    }
    suspend fun registerDevice(context: Context): RegistrationResult =
        withContext(Dispatchers.IO) {
            try {
                // Reuse the saved token if this device is already registered.
                if (DeviceManager.getToken(context) != null) {
                    return@withContext RegistrationResult.Success
                }

                val deviceId = DeviceManager.getDeviceId(context)

                val connection = URL("$BASE_URL/api/v1/devices/register")
                    .openConnection() as HttpURLConnection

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

                        val accessToken = JSONObject(response)
                            .getString("access_token")

                        DeviceManager.saveToken(context, accessToken)
                        RegistrationResult.Success
                    }

                    409 -> RegistrationResult.AlreadyRegistered

                    else -> {
                        val errorBody = connection.errorStream
                            ?.bufferedReader()
                            ?.use { it.readText() }
                            .orEmpty()

                        RegistrationResult.Error(
                            "HTTP $statusCode: $errorBody"
                        )
                    }
                }.also {
                    connection.disconnect()
                }

            } catch (e: Exception) {
                android.util.Log.e("GoatVPN", "Device registration failed", e)
                RegistrationResult.Error(e.message ?: "Unknown error")
            }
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

                        connection = URL("$BASE_URL/api/v1/configs/best?$query")
                            .openConnection() as HttpURLConnection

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