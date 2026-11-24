package com.goatvpn.app

import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

object ApiClient {

    private const val BASE_URL = "http://10.134.103.9:8000"
    private const val TAG = "GoatVPN"

    /**
     * HTTP client for control-plane traffic.
     *
     * Do not bind this socket to ConnectivityManager.Network. On tethered
     * topologies Android can expose only the cellular Network even though the
     * API host is reachable through a local tether route. A Network-bound
     * socket then uses the cellular route and cannot reach that local host.
     *
     * A regular Socket follows the system routing table. Protecting its file
     * descriptor before connect() excludes it from GoatVPN's TUN while
     * preserving Android's route selection, including local tether routes.
     */
    private class ProtectedHttpConnection(private val url: URL) {
        var requestMethod: String = "GET"
        var connectTimeout: Int = 15000
        var readTimeout: Int = 15000
        var doOutput: Boolean = false

        private val requestHeaders = linkedMapOf<String, String>()
        private val requestBody = ByteArrayOutputStream()
        private var executed = false
        private var status = -1
        private var responseBytes = ByteArray(0)
        private var socket: Socket? = null

        val outputStream: OutputStream
            get() {
                if (executed) throw IOException("Request has already been sent")
                return requestBody
            }

        val responseCode: Int
            get() {
                execute()
                return status
            }

        val inputStream: InputStream
            get() {
                execute()
                if (status >= 400) throw IOException("HTTP $status")
                return ByteArrayInputStream(responseBytes)
            }

        val errorStream: InputStream?
            get() {
                execute()
                return if (status >= 400) ByteArrayInputStream(responseBytes) else null
            }

        fun setRequestProperty(name: String, value: String) {
            if (executed) throw IOException("Request has already been sent")
            requestHeaders[name] = value
        }

        fun disconnect() {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = null
        }

        private fun execute() {
            if (executed) return
            executed = true

            if (url.protocol != "http" && url.protocol != "https") {
                throw IOException("Unsupported API URL scheme: ${url.protocol}")
            }

            val port = if (url.port >= 0) url.port
                else if (url.protocol == "https") 443 else 80

            val rawSocket = Socket()
            socket = rawSocket

            try {
                /*
                 * Socket() is lazy on Android: it creates the Java Socket wrapper,
                 * but the native socket/FileDescriptor may not exist yet.
                 *
                 * bind(null) forces creation of the native socket and performs
                 * the same wildcard/ephemeral-port bind that Socket.connect()
                 * would otherwise do automatically. It sends no TCP SYN and
                 * does not select/bind a specific Android Network.
                 *
                 * We need a valid FD before connect() so VpnService.protect()
                 * can exclude the socket from the VPN TUN before its first packet.
                 */
                if (!rawSocket.isBound) {
                    rawSocket.bind(null)
                }

                Log.d(
                    TAG,
                    "API_SOCKET_BOUND host=${url.host} port=$port localPort=${rawSocket.localPort}"
                )

                // On API 28 and lower, fromSocket() wraps the Socket's original
                // descriptor instead of duplicating it. dup() gives protect()
                // an independently closable descriptor, as required on these APIs.
                val socketDescriptor = ParcelFileDescriptor.fromSocket(rawSocket)
                    ?: throw IOException("Unable to obtain API socket FileDescriptor")

                val descriptor = if (android.os.Build.VERSION.SDK_INT < 29) {
                    socketDescriptor.dup()
                } else {
                    socketDescriptor
                }

                val protected = try {
                    Log.d(
                        TAG,
                        "API_SOCKET_PROTECT_START host=${url.host} fd=${descriptor.fd} sdk=${android.os.Build.VERSION.SDK_INT}"
                    )
                    GoatVpnService.protectSocket(descriptor.fd)
                } finally {
                    descriptor.close()
                }

                Log.i(
                    TAG,
                    "API_SOCKET_PROTECT_RESULT host=${url.host} protected=$protected"
                )
                DiagnosticLogger.record(
                    category = "API", event = "API_SOCKET_PROTECT_RESULT",
                    level = if (protected) "INFO" else "ERROR",
                    module = "ApiClient",
                    fields = mapOf("host" to url.host, "protected" to protected, "sdk" to android.os.Build.VERSION.SDK_INT)
                )

                if (!protected) {
                    throw IOException("VpnService.protect failed for API socket")
                }

                rawSocket.tcpNoDelay = true
                rawSocket.soTimeout = readTimeout.coerceAtLeast(1)

                Log.d(TAG, "API_TCP_CONNECT_START host=${url.host} port=$port")

                rawSocket.connect(
                    InetSocketAddress(url.host, port),
                    connectTimeout.coerceAtLeast(1)
                )

                Log.i(
                    TAG,
                    "API_TCP_CONNECTED host=${url.host} port=$port localPort=${rawSocket.localPort}"
                )

                val activeSocket: Socket = if (url.protocol == "https") {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(rawSocket, url.host, port, true) as SSLSocket
                    ssl.startHandshake()
                    ssl
                } else {
                    rawSocket
                }

                val output = BufferedOutputStream(activeSocket.getOutputStream())
                val body = requestBody.toByteArray()
                val path = url.file.ifEmpty { "/" }
                val host = if (url.host.contains(":")) "[${url.host}]" else url.host
                val defaultPort = (url.protocol == "https" && port == 443) ||
                    (url.protocol == "http" && port == 80)
                val hostValue = if (defaultPort) host else "$host:$port"

                val headers = linkedMapOf<String, String>()
                headers["Host"] = hostValue
                headers["Connection"] = "close"
                headers.putAll(requestHeaders)

                if (doOutput || body.isNotEmpty()) {
                    if (headers.keys.none { it.equals("Content-Length", true) }) {
                        headers["Content-Length"] = body.size.toString()
                    }
                }

                val request = StringBuilder()
                request.append(requestMethod).append(' ').append(path)
                    .append(" HTTP/1.1\r\n")

                for ((name, value) in headers) {
                    request.append(name).append(": ").append(value).append("\r\n")
                }

                request.append("\r\n")

                output.write(request.toString().toByteArray(Charsets.ISO_8859_1))

                if (body.isNotEmpty()) {
                    output.write(body)
                }

                output.flush()

                Log.d(
                    TAG,
                    "API_HTTP_REQUEST_SENT method=$requestMethod host=${url.host} path=$path bodyBytes=${body.size}"
                )

                val input = BufferedInputStream(activeSocket.getInputStream())

                var parsedStatus: Int
                var parsedHeaders: Map<String, String>

                do {
                    val statusLine = readAsciiLine(input)
                        ?: throw IOException("API returned an empty HTTP response")

                    val parts = statusLine.split(" ", limit = 3)

                    if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
                        throw IOException("Invalid HTTP status line: $statusLine")
                    }

                    parsedStatus = parts[1].toIntOrNull()
                        ?: throw IOException("Invalid HTTP status code: $statusLine")

                    val responseHeaders = linkedMapOf<String, String>()

                    while (true) {
                        val line = readAsciiLine(input)
                            ?: throw IOException("Unexpected EOF in HTTP headers")

                        if (line.isEmpty()) break

                        val separator = line.indexOf(':')

                        if (separator > 0) {
                            val name = line.substring(0, separator).trim().lowercase()
                            val value = line.substring(separator + 1).trim()

                            responseHeaders[name] = listOfNotNull(
                                responseHeaders[name],
                                value
                            ).joinToString(", ")
                        }
                    }

                    parsedHeaders = responseHeaders

                } while (parsedStatus == 100)

                status = parsedStatus

                Log.i(
                    TAG,
                    "API_HTTP_STATUS_RECEIVED status=$status host=${url.host}"
                )

                responseBytes = when {
                    requestMethod.equals("HEAD", true) ||
                        status == 204 || status == 304 -> ByteArray(0)

                    parsedHeaders["transfer-encoding"]
                        ?.contains("chunked", ignoreCase = true) == true ->
                        readChunkedBody(input)

                    parsedHeaders["content-length"]?.toLongOrNull() != null ->
                        readExactly(input, parsedHeaders.getValue("content-length").toLong())

                    else -> input.readBytes()
                }

                Log.d(
                    TAG,
                    "API_PROTECTED_HTTP_RESPONSE status=$status bytes=${responseBytes.size} " +
                        "host=${url.host}"
                )

            } catch (error: Exception) {
                Log.e(TAG, "Protected API request failed: ${url.host}", error)
                disconnect()
                throw error

            } finally {
                // The response is fully buffered before this connection closes.
                disconnect()
            }
        }

        private fun readAsciiLine(input: InputStream): String? {
            val bytes = ByteArrayOutputStream()

            while (true) {
                val value = input.read()

                if (value == -1) {
                    if (bytes.size() == 0) return null
                    break
                }

                if (value == 10) break

                if (value != 13) {
                    bytes.write(value)
                }

                if (bytes.size() > 65536) {
                    throw IOException("HTTP line exceeds 64 KiB")
                }
            }

            return bytes.toString(Charsets.ISO_8859_1.name())
        }

        private fun readExactly(input: InputStream, length: Long): ByteArray {
            if (length < 0 || length > Int.MAX_VALUE) {
                throw IOException("Invalid HTTP Content-Length: $length")
            }

            val result = ByteArray(length.toInt())
            var offset = 0

            while (offset < result.size) {
                val count = input.read(result, offset, result.size - offset)

                if (count < 0) {
                    throw IOException("Unexpected EOF in HTTP response body")
                }

                offset += count
            }

            return result
        }

        private fun readChunkedBody(input: InputStream): ByteArray {
            val result = ByteArrayOutputStream()

            while (true) {
                val sizeLine = readAsciiLine(input)
                    ?: throw IOException("Unexpected EOF in chunk header")

                val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw IOException("Invalid HTTP chunk size: $sizeLine")

                if (chunkSize == 0L) {
                    while (true) {
                        val trailer = readAsciiLine(input)
                            ?: throw IOException("Unexpected EOF in HTTP trailers")

                        if (trailer.isEmpty()) break
                    }

                    break
                }

                result.write(readExactly(input, chunkSize))

                if (input.read() != 13 || input.read() != 10) {
                    throw IOException("Malformed HTTP chunk terminator")
                }
            }

            return result.toByteArray()
        }
    }

    private fun openDirectConnection(url: String): ProtectedHttpConnection =
        ProtectedHttpConnection(URL(url))

    sealed class RegistrationResult {
        data object Success : RegistrationResult()
        data object AlreadyRegistered : RegistrationResult()
        data class Error(val message: String) : RegistrationResult()
    }

    suspend fun checkHealth(context: android.content.Context): Boolean =
        withContext(Dispatchers.IO) {
            var connection: ProtectedHttpConnection? = null

            try {
                connection = openDirectConnection("$BASE_URL/health")
                connection.requestMethod = "GET"
                connection.connectTimeout = 10000
                connection.readTimeout = 10000

                connection.responseCode == 200

            } catch (e: Exception) {
                Log.e(TAG, "Health check failed", e)
                false

            } finally {
                connection?.disconnect()
            }
        }

    suspend fun registerDevice(context: android.content.Context): RegistrationResult =
        withContext(Dispatchers.IO) {

            if (DeviceManager.getToken(context) != null) {
                DiagnosticLogger.record(
                    category = "API", event = "DEVICE_REGISTRATION_SKIPPED_TOKEN_PRESENT",
                    module = "ApiClient"
                )
                return@withContext RegistrationResult.Success
            }

            // The backend stores only the token hash. If the local token was
            // lost and the installation UUID is registered, rotate it once.
            for (attempt in 0..1) {
                var connection: ProtectedHttpConnection? = null

                try {
                    val deviceId = DeviceManager.getDeviceId(context)

                    connection = openDirectConnection(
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

                    connection.outputStream.use {
                        it.write(requestBody.toByteArray(Charsets.UTF_8))
                    }

                    when (val statusCode = connection.responseCode) {

                        201 -> {
                            DiagnosticLogger.record(
                                category = "API", event = "DEVICE_REGISTRATION_HTTP_RESULT",
                                module = "ApiClient", fields = mapOf("httpStatus" to statusCode, "attempt" to attempt + 1)
                            )
                            val response = connection.inputStream.bufferedReader().use {
                                it.readText()
                            }

                            val token = JSONObject(response).getString("access_token")

                            DeviceManager.saveToken(context, token)

                            return@withContext RegistrationResult.Success
                        }

                        409 -> {
                            DiagnosticLogger.record(
                                category = "API", event = "DEVICE_REGISTRATION_CONFLICT",
                                level = "WARN", module = "ApiClient",
                                fields = mapOf("httpStatus" to statusCode, "attempt" to attempt + 1)
                            )
                            if (attempt == 0) {
                                Log.w(
                                    TAG,
                                    "DEVICE_REGISTRATION_CONFLICT; rotating local device identity"
                                )

                                DeviceManager.resetRegistration(context)
                                continue
                            }

                            return@withContext RegistrationResult.AlreadyRegistered
                        }

                        else -> {
                            DiagnosticLogger.record(
                                category = "API", event = "DEVICE_REGISTRATION_HTTP_FAILED",
                                level = "ERROR", module = "ApiClient",
                                fields = mapOf("httpStatus" to statusCode, "attempt" to attempt + 1)
                            )
                            val errorBody = connection.errorStream?.bufferedReader()
                                ?.use { it.readText() }.orEmpty()

                            return@withContext RegistrationResult.Error(
                                "HTTP $statusCode: $errorBody"
                            )
                        }
                    }

                } catch (e: Exception) {
                    Log.e(TAG, "Device registration failed", e)
                    DiagnosticLogger.error(
                        category = "API", event = "DEVICE_REGISTRATION_EXCEPTION",
                        module = "ApiClient", error = e
                    )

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
        context: android.content.Context,
        limit: Int = 50,
        excludeIds: List<String> = emptyList(),
        cursor: String? = null
    ): ConfigFetchResult =
        withContext(Dispatchers.IO) {

            val token = DeviceManager.getToken(context)
                ?: return@withContext ConfigFetchResult.MissingToken

            var connection: ProtectedHttpConnection? = null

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
                        append(
                            URLEncoder.encode(
                                cursor,
                                Charsets.UTF_8.name()
                            )
                        )
                    }
                }

                connection = openDirectConnection(
                    "$BASE_URL/api/v1/configs/best?$query"
                )

                connection.requestMethod = "GET"
                connection.connectTimeout = 15000
                connection.readTimeout = 15000

                connection.setRequestProperty(
                    "Authorization",
                    "Bearer $token"
                )

                when (val statusCode = connection.responseCode) {

                    200 -> {
                        DiagnosticLogger.record(
                            category = "API", event = "CONFIG_ENDPOINT_HTTP_RESPONSE",
                            module = "ApiClient",
                            fields = mapOf("httpStatus" to statusCode, "limit" to limit, "excludeCount" to excludeIds.size, "cursorPresent" to !cursor.isNullOrBlank())
                        )
                        val response = connection.inputStream.bufferedReader().use {
                            it.readText()
                        }

                        ConfigFetchResult.Success(response)
                    }

                    401 -> {
                        DiagnosticLogger.record(
                            category = "API", event = "CONFIG_ENDPOINT_UNAUTHORIZED",
                            level = "ERROR", module = "ApiClient", fields = mapOf("httpStatus" to statusCode)
                        )
                        ConfigFetchResult.Error(
                            "Unauthorized: token is invalid or expired"
                        )
                    }

                    else -> {
                        DiagnosticLogger.record(
                            category = "API", event = "CONFIG_ENDPOINT_HTTP_FAILED",
                            level = "ERROR", module = "ApiClient", fields = mapOf("httpStatus" to statusCode)
                        )
                        val errorBody = connection.errorStream?.bufferedReader()
                            ?.use { it.readText() }.orEmpty()

                        ConfigFetchResult.Error(
                            "HTTP $statusCode: $errorBody"
                        )
                    }
                }

            } catch (e: Exception) {
                Log.e(TAG, "Fetching configs failed", e)
                DiagnosticLogger.error(
                    category = "API", event = "CONFIG_ENDPOINT_EXCEPTION",
                    module = "ApiClient", error = e
                )

                ConfigFetchResult.Error(
                    e.message ?: "Unknown error"
                )

            } finally {
                connection?.disconnect()
            }
        }
}
