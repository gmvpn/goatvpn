package com.goatvpn.app

import android.net.Network
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Manual, read-only path diagnostics. It never changes VPN roles, DNS policy,
 * config selection, or health thresholds.
 *
 * Active uses the Android VPN Network. Reserve and General use their own
 * process-local Xray SOCKS listener, so their DNS queries are sent through
 * that SOCKS route using DNS-over-HTTPS (not the device's physical resolver).
 */
internal object NetworkPathDiagnosticRunner {
    private const val TAG = "NetworkPathDiagnostics"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 5_000
    private const val MAX_ADDRESSES_PER_FAMILY = 2
    private const val MAX_HTTP_BODY_BYTES = 262_144

    private data class Route(
        val network: Network? = null,
        val proxy: Proxy? = null
    ) {
        init {
            require((network == null) xor (proxy == null)) {
                "Exactly one diagnostic route must be selected"
            }
        }
    }

    private data class Endpoint(val host: String, val label: String)

    // Include the actual failing service plus its common API/static-media
    // hostnames. Each host is independently resolved and tested over A and AAAA.
    private val endpoints = listOf(
        Endpoint("ipv4.icanhazip.com", "IPV4_ONLY"),
        Endpoint("ipv6.icanhazip.com", "IPV6_ONLY"),
        Endpoint("www.cloudflare.com", "DUAL_STACK"),
        Endpoint("fast.com", "FAST_MAIN"),
        Endpoint("www.fast.com", "FAST_WWW"),
        Endpoint("api.fast.com", "FAST_API"),
        Endpoint("www.netflix.com", "NETFLIX_WEB"),
        Endpoint("assets.nflxext.com", "NETFLIX_STATIC_CDN"),
        Endpoint("www.pornhub.com", "PORN_SITE_WEB"),
        Endpoint("ci.phncdn.com", "PORN_MEDIA_CDN")
    )

    fun run(
        path: String,
        testRunId: String,
        network: Network? = null,
        proxy: Proxy? = null,
        engine: String = if (network != null) "ACTIVE_TUNNEL" else "UNKNOWN_SOCKS_ENGINE"
    ): String {
        val route = Route(network, proxy)
        val startedAt = System.currentTimeMillis()
        event(testRunId, path, "RUN_START", fields = mapOf(
            "route_type" to if (network != null) "ANDROID_VPN_NETWORK" else "LOCAL_SOCKS",
            "engine" to engine,
            "network_handle" to network?.networkHandle,
            "timeoutMs" to READ_TIMEOUT_MS
        ))

        for (endpoint in endpoints) {
            ensureNotInterrupted()
            for (type in listOf("A", "AAAA")) {
                ensureNotInterrupted()
                val queryStarted = System.nanoTime()
                event(testRunId, path, "DNS_START", endpoint, type)
                val addresses = try {
                    resolve(endpoint.host, type, route)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw error
                } catch (error: Exception) {
                    event(testRunId, path, "DNS_FAILED", endpoint, type,
                        error = error, elapsedMs = elapsed(queryStarted))
                    emptyList()
                }

                if (addresses.isNotEmpty()) {
                    event(testRunId, path, "DNS_SUCCESS", endpoint, type,
                        fields = mapOf("dns_answers" to JSONArray(addresses)),
                        elapsedMs = elapsed(queryStarted))
                } else {
                    event(testRunId, path, "DNS_EMPTY", endpoint, type,
                        fields = mapOf("dns_answers" to JSONArray()))
                }

                addresses.take(MAX_ADDRESSES_PER_FAMILY).forEach { ip ->
                    ensureNotInterrupted()
                    testPinnedIp(testRunId, path, endpoint, type, ip, route)
                }
            }
        }

        val elapsedMs = System.currentTimeMillis() - startedAt
        event(testRunId, path, "RUN_FINISHED", fields = mapOf("elapsed_ms" to elapsedMs))
        return JSONObject().put("testRunId", testRunId).put("path", path)
            .put("elapsedMs", elapsedMs).toString()
    }

    private fun resolve(host: String, type: String, route: Route): List<String> {
        val encodedHost = URLEncoder.encode(host, "UTF-8")
        val url = URL("https://cloudflare-dns.com/dns-query?name=$encodedHost&type=$type")
        val rawConnection = if (route.network != null) {
            route.network.openConnection(url)
        } else {
            url.openConnection(route.proxy)
        }
        val connection = (rawConnection as javax.net.ssl.HttpsURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            useCaches = false
            setRequestProperty("Accept", "application/dns-json")
            setRequestProperty("User-Agent", "GoatVPN-PathDiagnostics/1.0")
        }
        try {
            val status = connection.responseCode
            if (status != 200) throw IllegalStateException("DoH HTTP $status")
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val json = JSONObject(body)
            if (json.optInt("Status", -1) != 0) {
                throw IllegalStateException("DoH DNS status=${json.optInt("Status", -1)}")
            }
            val answers = json.optJSONArray("Answer") ?: return emptyList()
            val expectedType = if (type == "A") 1 else 28
            return buildList {
                for (index in 0 until answers.length()) {
                    val answer = answers.optJSONObject(index) ?: continue
                    if (answer.optInt("type") == expectedType) {
                        val value = answer.optString("data").trim()
                        if (value.isNotEmpty() && !value.contains(" ")) add(value)
                    }
                }
            }.distinct()
        } finally {
            connection.disconnect()
        }
    }

    private fun testPinnedIp(
        runId: String,
        path: String,
        endpoint: Endpoint,
        type: String,
        ip: String,
        route: Route
    ) {
        var raw: Socket? = null
        var tls: SSLSocket? = null
        var currentFailureStage = "TCP_CONNECT_FAILED"
        var stageStarted = System.nanoTime()
        event(runId, path, "TCP_CONNECT_START", endpoint, type, ip)
        try {
            ensureNotInterrupted()
            val address = InetAddress.getByName(ip)
            raw = if (route.proxy != null) Socket(route.proxy) else route.network!!.socketFactory.createSocket()
            raw.connect(InetSocketAddress(address, 443), CONNECT_TIMEOUT_MS)
            raw.soTimeout = READ_TIMEOUT_MS
            event(runId, path, "TCP_CONNECT_SUCCESS", endpoint, type, ip,
                fields = mapOf(
                    "socket_remote" to raw.remoteSocketAddress?.toString(),
                    "requested_ip" to ip
                ), elapsedMs = elapsed(stageStarted))

            currentFailureStage = "TLS_HANDSHAKE_FAILED"
            stageStarted = System.nanoTime()
            event(runId, path, "TLS_HANDSHAKE_START", endpoint, type, ip)
            tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(raw, endpoint.host, 443, true) as SSLSocket
            val parameters = tls.sslParameters
            parameters.endpointIdentificationAlgorithm = "HTTPS"
            parameters.serverNames = listOf(SNIHostName(endpoint.host))
            tls.sslParameters = parameters
            tls.soTimeout = READ_TIMEOUT_MS
            tls.startHandshake()
            val certificate = tls.session.peerCertificates.firstOrNull()
            event(runId, path, "TLS_HANDSHAKE_SUCCESS", endpoint, type, ip,
                fields = mapOf(
                    "tls_protocol" to tls.session.protocol,
                    "tls_cipher" to tls.session.cipherSuite,
                    "certificate_subject" to (certificate as? java.security.cert.X509Certificate)
                        ?.subjectX500Principal?.name
                ), elapsedMs = elapsed(stageStarted))

            currentFailureStage = "HTTP_FAILED"
            stageStarted = System.nanoTime()
            event(runId, path, "HTTP_REQUEST", endpoint, type, ip)
            val output = tls.outputStream
            output.write(
                ("GET / HTTP/1.1\r\n" +
                    "Host: ${endpoint.host}\r\n" +
                    "User-Agent: GoatVPN-PathDiagnostics/1.0\r\n" +
                    "Accept: */*\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
            )
            output.flush()
            val reader = BufferedReader(InputStreamReader(tls.inputStream, Charsets.ISO_8859_1))
            val statusLine = reader.readLine() ?: throw IllegalStateException("Empty HTTP response")
            val statusCode = Regex("^HTTP/\\d(?:\\.\\d)?\\s+(\\d{3})").find(statusLine)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: throw IllegalStateException("Malformed HTTP status line")
            val responseHeaders = JSONObject()
            var headerBytes = statusLine.length
            var headerCount = 0
            while (headerCount < 64 && headerBytes <= 16_384) {
                val line = reader.readLine() ?: break
                headerCount++
                headerBytes += line.length
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) {
                    val name = line.substring(0, separator).trim().lowercase()
                    if (name in setOf("server", "content-type", "content-length", "location", "alt-svc")) {
                        responseHeaders.put(name, line.substring(separator + 1).trim().take(512))
                    }
                }
            }
            event(runId, path, "HTTP_RESPONSE", endpoint, type, ip,
                fields = mapOf(
                    "http_status" to statusCode,
                    "status_line" to statusLine,
                    "response_headers" to responseHeaders
                ),
                elapsedMs = elapsed(stageStarted))

            // Receiving headers alone is not enough: the reported symptom is
            // that pages render while their assets fail. Read a bounded body to
            // detect stalled/partial transfers and MTU/TCP-path symptoms.
            currentFailureStage = "HTTP_BODY_FAILED"
            stageStarted = System.nanoTime()
            val expectedBytes = responseHeaders.optString("content-length")
                .toLongOrNull()
            var receivedBytes = 0L
            while (receivedBytes < MAX_HTTP_BODY_BYTES) {
                ensureNotInterrupted()
                val value = reader.read()
                if (value < 0) break
                receivedBytes++
            }
            val bodyComplete = expectedBytes == null ||
                expectedBytes <= receivedBytes ||
                receivedBytes >= MAX_HTTP_BODY_BYTES
            event(
                runId,
                path,
                if (bodyComplete) "HTTP_BODY_SUCCESS" else "HTTP_BODY_PARTIAL",
                endpoint,
                type,
                ip,
                fields = mapOf(
                    "http_status" to statusCode,
                    "body_bytes_received" to receivedBytes,
                    "content_length_bytes" to expectedBytes,
                    "body_read_limit_bytes" to MAX_HTTP_BODY_BYTES,
                    "body_truncated_by_diagnostic_limit" to (receivedBytes >= MAX_HTTP_BODY_BYTES)
                ),
                elapsedMs = elapsed(stageStarted)
            )
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        } catch (error: Exception) {
            event(runId, path, currentFailureStage, endpoint, type, ip, error = error,
                elapsedMs = elapsed(stageStarted))
        } finally {
            runCatching { tls?.close() }
            if (tls == null) runCatching { raw?.close() }
        }
    }

    private fun ensureNotInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException("Network path diagnostic cancelled")
        }
    }

    private fun elapsed(started: Long): Long =
        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

    private fun event(
        runId: String,
        path: String,
        stage: String,
        endpoint: Endpoint? = null,
        queryType: String? = null,
        requestedIp: String? = null,
        error: Throwable? = null,
        elapsedMs: Long? = null,
        fields: Map<String, Any?> = emptyMap()
    ) {
        val values = mutableMapOf<String, Any?>(
            "test_run_id" to runId,
            "path" to path,
            "endpoint" to endpoint?.host,
            "endpoint_class" to endpoint?.label,
            "dns_query_type" to queryType,
            "requested_ip" to requestedIp,
            "stage" to stage,
            "elapsed_ms" to elapsedMs,
            "error_class" to error?.javaClass?.name,
            "error_message" to error?.message
        )
        values.putAll(fields)
        DiagnosticLogger.record(
            category = "NETWORK_PATH_DIAGNOSTICS",
            event = stage,
            level = if (stage.endsWith("FAILED") || stage.endsWith("PARTIAL")) "WARN" else "INFO",
            module = "NetworkPathDiagnosticRunner",
            message = error?.let { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.orEmpty(),
            fields = values,
            error = error
        )
        if (error != null) Log.w(TAG, "$stage path=$path endpoint=${endpoint?.host} ip=$requestedIp", error)
    }
}
