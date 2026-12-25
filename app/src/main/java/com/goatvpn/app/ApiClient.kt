package com.goatvpn.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

object ApiClient {

    private const val SUBSCRIPTION_URL = "https://raw.githubusercontent.com/gmvpn/gmvpn-subscription/gh-pages/subscription.txt"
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
    private class ProtectedHttpConnection(private val url: URL, private val resolvedAddress: InetAddress) {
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
                    InetSocketAddress(resolvedAddress, port),
                    connectTimeout.coerceAtLeast(1)
                )

                Log.i(
                    TAG,
                    "API_TCP_CONNECTED host=${url.host} port=$port localPort=${rawSocket.localPort}"
                )

                val activeSocket: Socket = if (url.protocol == "https") {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        .createSocket(rawSocket, url.host, port, true) as SSLSocket
                    ssl.sslParameters = ssl.sslParameters.apply {
                        endpointIdentificationAlgorithm = "HTTPS"
                    }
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

    private fun openDirectConnection(url: String, context: Context): ProtectedHttpConnection {
        val parsedUrl = URL(url)
        val resolvedAddress = resolveDirectAddress(context, parsedUrl.host)
        return ProtectedHttpConnection(parsedUrl, resolvedAddress)
    }

    /**
     * Resolve the direct-fallback host on a validated non-VPN Android Network.
     * Socket protection alone does not force InetAddress DNS lookups outside
     * the VPN; resolving here avoids reusing a broken tunnel DNS path.
     */
    private fun resolveDirectAddress(context: Context, host: String): InetAddress {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val candidates = manager.allNetworks.mapNotNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) return@mapNotNull null
            val priority = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                else -> 2
            }
            network to priority
        }.sortedBy { it.second }

        val failures = mutableListOf<String>()
        for ((network, _) in candidates) {
            try {
                val addresses = network.getAllByName(host)
                val address = addresses.firstOrNull {
                    !it.isAnyLocalAddress && !it.isLoopbackAddress &&
                        !it.isMulticastAddress && !it.isLinkLocalAddress
                } ?: addresses.firstOrNull()
                if (address != null) {
                    DiagnosticLogger.record(
                        category = "SUBSCRIPTION",
                        event = "SUBSCRIPTION_DIRECT_DNS_RESOLVED",
                        module = "ApiClient",
                        fields = mapOf(
                            "host" to host,
                            "address" to address.hostAddress,
                            "network" to network.toString()
                        )
                    )
                    return address
                }
            } catch (error: Exception) {
                failures += "${network}: ${error.javaClass.simpleName}"
            }
        }

        throw UnknownHostException(
            "Unable to resolve $host on a validated non-VPN network: " +
                failures.joinToString("; ").ifBlank { "no usable direct network" }
        )
    }

    sealed class SubscriptionFetchResult {
        data class Success(val text: String) : SubscriptionFetchResult()
        data class Error(val message: String) : SubscriptionFetchResult()
    }

    /**
     * Fetch the public feed through Android's default route while the VPN is
     * active. Do not call Network.openConnection() on the VPN Network: Android
     * may attempt an explicit socket bind to the VPN Network and reject it with
     * EPERM. The app's default route is already captured by VpnService, while
     * the physical fallback below explicitly protects its socket.
     */
    suspend fun fetchSubscription(context: Context): SubscriptionFetchResult =
        withContext(Dispatchers.IO) {
            val vpnNetwork = findActiveVpnNetwork(context)
            var vpnFailure: String? = null
            if (vpnNetwork != null) {
                DiagnosticLogger.record(category = "SUBSCRIPTION", event = "SUBSCRIPTION_TUNNEL_ATTEMPT",
                    module = "ApiClient", fields = mapOf("networkHandle" to vpnNetwork.networkHandle))
                when (val tunnelResult = fetchViaActiveVpnDefaultRoute(vpnNetwork)) {
                    is SubscriptionFetchResult.Success -> return@withContext tunnelResult
                    is SubscriptionFetchResult.Error -> {
                        vpnFailure = tunnelResult.message
                        DiagnosticLogger.record(category = "SUBSCRIPTION",
                            event = "SUBSCRIPTION_TUNNEL_FAILED_DIRECT_FALLBACK", level = "WARN",
                            module = "ApiClient", message = tunnelResult.message,
                            fields = mapOf("networkHandle" to vpnNetwork.networkHandle))
                    }
                }
            } else {
                vpnFailure = "No active Android VPN Network was available"
                DiagnosticLogger.record(category = "SUBSCRIPTION",
                    event = "SUBSCRIPTION_TUNNEL_UNAVAILABLE_DIRECT_FALLBACK",
                    level = "WARN", module = "ApiClient")
            }
            when (val directResult = fetchDirectSubscription(context)) {
                is SubscriptionFetchResult.Success -> directResult
                is SubscriptionFetchResult.Error -> SubscriptionFetchResult.Error(
                    "VPN request failed: ${vpnFailure ?: "unknown error"}; " +
                        "direct fallback failed: ${directResult.message}"
                )
            }
        }

    private fun findActiveVpnNetwork(context: Context): Network? {
        return try {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            // The request below intentionally uses URL.openConnection() and
            // therefore follows the process default route. Only label it as a
            // VPN attempt when the active default Network is actually a VPN.
            manager.activeNetwork?.takeIf { active ->
                manager.getNetworkCapabilities(active)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (error: Exception) {
            Log.w(TAG, "SUBSCRIPTION_VPN_NETWORK_LOOKUP_FAILED", error)
            null
        }
    }

    private fun fetchViaActiveVpnDefaultRoute(network: Network): SubscriptionFetchResult {
        var connection: HttpURLConnection? = null
        try {
            // Use the process default route so Android applies the active VPN
            // routing table without an explicit Network.bindSocket() operation.
            connection = URL(SUBSCRIPTION_URL).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Accept", "text/plain")
            connection.setRequestProperty("User-Agent", "GoatVPN-Android")
            val statusCode = connection.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                val errorBody = connection.errorStream?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }.orEmpty()
                return SubscriptionFetchResult.Error("VPN HTTP $statusCode: $errorBody")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (body.isBlank()) return SubscriptionFetchResult.Error("VPN subscription response is empty")
            DiagnosticLogger.record(category = "SUBSCRIPTION", event = "SUBSCRIPTION_HTTP_RESPONSE",
                module = "ApiClient", fields = mapOf("route" to "VPN",
                    "networkHandle" to network.networkHandle, "httpStatus" to statusCode,
                    "bytes" to body.toByteArray(Charsets.UTF_8).size))
            return SubscriptionFetchResult.Success(body)
        } catch (error: Exception) {
            Log.w(TAG, "VPN-routed subscription request failed", error)
            DiagnosticLogger.error(category = "SUBSCRIPTION", event = "SUBSCRIPTION_TUNNEL_EXCEPTION",
                module = "ApiClient", error = error,
                fields = mapOf("networkHandle" to network.networkHandle))
            return SubscriptionFetchResult.Error(error.message ?: error.javaClass.simpleName)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    /**
     * Physical-network fallback. The socket is protected before connect and
     * TLS hostname verification remains enabled by ProtectedHttpConnection.
     */
    private fun fetchDirectSubscription(context: Context): SubscriptionFetchResult {
        var connection: ProtectedHttpConnection? = null
        try {
            connection = openDirectConnection(SUBSCRIPTION_URL, context)
            connection.requestMethod = "GET"
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Accept", "text/plain")
            connection.setRequestProperty("User-Agent", "GoatVPN-Android")
            val statusCode = connection.responseCode
            if (statusCode != HttpURLConnection.HTTP_OK) {
                val errorBody = connection.errorStream?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }.orEmpty()
                DiagnosticLogger.record(category = "SUBSCRIPTION",
                    event = "SUBSCRIPTION_DIRECT_HTTP_FAILED", level = "ERROR",
                    module = "ApiClient", fields = mapOf("httpStatus" to statusCode))
                return SubscriptionFetchResult.Error("Direct HTTP $statusCode: $errorBody")
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (body.isBlank()) return SubscriptionFetchResult.Error("Direct subscription response is empty")
            DiagnosticLogger.record(category = "SUBSCRIPTION", event = "SUBSCRIPTION_HTTP_RESPONSE",
                module = "ApiClient", fields = mapOf("route" to "DIRECT_FALLBACK",
                    "httpStatus" to statusCode, "bytes" to body.toByteArray(Charsets.UTF_8).size))
            return SubscriptionFetchResult.Success(body)
        } catch (error: Exception) {
            Log.e(TAG, "Direct subscription fallback failed", error)
            DiagnosticLogger.error(category = "SUBSCRIPTION",
                event = "SUBSCRIPTION_DIRECT_FALLBACK_EXCEPTION", module = "ApiClient", error = error)
            return SubscriptionFetchResult.Error(error.message ?: error.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }
}
