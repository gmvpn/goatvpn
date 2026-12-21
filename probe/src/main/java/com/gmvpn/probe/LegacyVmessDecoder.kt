package com.gmvpn.probe

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Parses legacy vmess://Base64(JSON) locally. The returned legacy-shaped
 * object is only an intermediate input to the GM Engine descriptor adapter;
 * it is converted into the canonical GM Engine descriptor and executed only by sing-box.
 */
internal object LegacyVmessDecoder {
    fun normalizeShareText(rawText: String): String {
        val text = rawText.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return text
        return text.split('\n').joinToString("\n") { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("vmess://", ignoreCase = true)) rawLine
            else normalizeVmessLink(line)
        }
    }

    /**
     * Build the legacy parser's intermediate VMess outbound shape.
     * Returns null for non-legacy links so they use the native GM Engine URI parser.
     */
    fun buildLegacyVmessOutbound(linkText: String): JSONObject? {
        val lines = linkText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size != 1) return null
        val link = lines.single()
        if (!link.startsWith("vmess://", ignoreCase = true)) return null

        val payload = link.substringAfter("://").substringBefore("#").trim()
        require(payload.isNotEmpty()) { "Empty VMess payload" }
        if (payload.contains('@')) return null

        val node = decodeLegacyNode(payload)
        val address = normalizeServer(firstString(node, "add", "address", "server"))
        require(address.isNotEmpty()) { "Legacy VMess link is missing server address (add)" }
        val port = firstValue(node, "port", "serverPort")?.toString()?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy VMess port")
        require(port in 1..65535) { "Legacy VMess port is out of range" }

        val uuid = firstString(node, "id", "uuid").lowercase()
        require(uuid.isNotEmpty()) { "Legacy VMess link is missing UUID (id)" }
        val alterId = (firstValue(node, "aid", "alterId")?.toString() ?: "0").toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy VMess alterId")
        val cipher = firstString(node, "scy", "encryption", "cipher").ifBlank { "auto" }
        val rawNetwork = firstString(node, "net", "network", "transport").lowercase().ifBlank { "tcp" }
        val network = mapNetwork(rawNetwork, node)
        val streamSettings = buildStreamSettings(node, address, network)

        return JSONObject()
            .put("protocol", "vmess")
            .put("tag", "proxy-out")
            .put(
                "settings",
                JSONObject().put(
                    "vnext",
                    JSONArray().put(
                        JSONObject()
                            .put("address", address)
                            .put("port", port)
                            .put(
                                "users",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", uuid)
                                        .put("alterId", alterId)
                                        .put("security", cipher)
                                )
                            )
                    )
                )
            )
            .put("streamSettings", streamSettings)
            .put("packetEncoding", firstString(node, "packetEncoding", "packet_encoding").ifBlank { "xudp" })
            .put("globalPadding", firstBoolean(node, false, "globalPadding", "global_padding"))
            .put("authenticatedLength", firstBoolean(node, true, "authenticatedLength", "authenticated_length"))
            .put("transportAlpnOverride", rawNetwork in setOf("ws", "websocket", "grpc", "httpupgrade", "h2"))
            .put("transportHttpMethod", if (network == "http" && node.optString("security").trim().lowercase() != "tls") "GET" else "")
    }

    /**
     * Kept for legacy links embedded in multi-link text. The usual one-link
     * Probe path uses buildLegacyVmessOutbound and bypasses share-link parsing.
     */
    fun normalizeVmessLink(link: String): String {
        require(link.startsWith("vmess://", ignoreCase = true)) { "Not a VMess share link" }
        val payload = link.substringAfter("://").substringBefore("#").trim()
        require(payload.isNotEmpty()) { "Empty VMess payload" }
        if (payload.contains('@')) return link

        val node = decodeLegacyNode(payload)
        val address = normalizeServer(firstString(node, "add", "address", "server"))
        require(address.isNotEmpty()) { "Legacy VMess link is missing server address (add)" }
        val port = firstValue(node, "port", "serverPort")?.toString()?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy VMess port")
        require(port in 1..65535) { "Legacy VMess port is out of range" }
        val uuid = firstString(node, "id", "uuid").lowercase()
        require(uuid.isNotEmpty()) { "Legacy VMess link is missing UUID (id)" }

        val alterId = (firstValue(node, "aid", "alterId")?.toString() ?: "0").toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy VMess alterId")
        val rawNetwork = firstString(node, "net", "network", "transport").lowercase().ifBlank { "tcp" }
        val network = mapNetwork(rawNetwork, node)
        val query = mutableListOf<Pair<String, String>>()
        query += "type" to network
        query += "encryption" to firstString(node, "scy", "encryption", "cipher").ifBlank { "auto" }
        query += "aid" to alterId.toString()
        query += "packetEncoding" to firstString(node, "packetEncoding", "packet_encoding").ifBlank { "xudp" }
        query += "globalPadding" to firstBoolean(node, false, "globalPadding", "global_padding").toString()
        query += "authenticatedLength" to firstBoolean(node, true, "authenticatedLength", "authenticated_length").toString()

        val host = node.optString("host").trim()
        val path = node.optString("path").trim()
        when (network) {
            "ws" -> {
                if (host.isNotEmpty()) query += "host" to host
                val parsedWs = parseWebSocketPath(path, node)
                val eh = firstString(node, "eh", "earlyDataHeaderName")
                if (parsedWs.first.isBlank() && (parsedWs.second > 0 || eh.isNotBlank()))
                    throw UnsupportedVmessFeatureException("VMess WebSocket early-data requires a non-empty path")
                if (parsedWs.first.isNotBlank()) query += "path" to parsedWs.first
                if (parsedWs.second > 0) query += "ed" to parsedWs.second.toString()
                if (eh.isNotBlank()) query += "eh" to eh
            }
            "httpupgrade", "http" -> {
                if (host.isNotEmpty()) query += "host" to host
                if (path.isNotEmpty()) query += "path" to path
                if (network == "http" && node.optString("security").trim().lowercase() != "tls")
                    query += "httpMethod" to "GET"
            }
            "grpc" -> {
                val serviceName = firstString(node, "serviceName", "service_name").ifBlank { path.trimStart('/') }
                if (serviceName.isNotEmpty()) query += "serviceName" to serviceName
                val authority = node.optString("authority").trim()
                if (authority.isNotEmpty()) query += "authority" to authority
                if (node.optString("mode").equals("multi", true) ||
                    firstBoolean(node, false, "multiMode", "multi_mode")) query += "mode" to "multi"
            }
            "raw" -> {
                val headerType = firstString(node, "headerType", "header_type").ifBlank { firstString(node, "type") }
                if (headerType.isNotEmpty() && !headerType.equals("none", true)) {
                    throw UnsupportedVmessFeatureException("VMess TCP header type '$headerType' is not supported by sing-box 1.14.9")
                }
            }
            "kcp" -> {
                val seed = node.optString("seed").trim()
                if (seed.isNotEmpty()) query += "seed" to seed
                val headerType = node.optString("headerType").trim()
                if (headerType.isNotEmpty()) query += "headerType" to headerType
            }
        }

        val tlsMode = legacyTlsMode(node)
        if (tlsMode !in setOf("", "none", "tls")) {
            throw UnsupportedVmessFeatureException("Legacy VMess TLS security '$tlsMode' is not supported")
        }
        if (tlsMode == "tls") query += "security" to "tls"
        if (firstBoolean(node, false, "allowInsecure", "allow_insecure", "insecure")) query += "insecure" to "1"
        val sni = firstString(node, "sni", "serverName").ifBlank { if (tlsMode == "tls") address else "" }
        if (sni.isNotEmpty()) query += "sni" to sni
        val alpn = splitAlpn(node.opt("alpn"))
        if (alpn.length() > 0) query += "alpn" to (0 until alpn.length()).joinToString(",") { alpn.getString(it) }
        val fingerprint = firstString(node, "fp", "fingerprint")
        if (fingerprint.isNotEmpty()) query += "fp" to fingerprint

        val authority = if (address.contains(':') && !address.startsWith("[")) "[$address]" else address
        val queryText = query.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }
        val remark = node.optString("ps").trim()
        val fragment = if (remark.isEmpty()) "" else "#${encode(remark)}"
        return "vmess://${uuid}@${authority}:${port}?${queryText}${fragment}"
    }

    private fun decodeLegacyNode(payload: String): JSONObject {
        val jsonText = decodeLegacyPayload(payload)
        val node = try {
            JSONObject(jsonText)
        } catch (error: Exception) {
            throw IllegalArgumentException("Invalid legacy VMess JSON payload", error)
        }
        validateLegacyNode(node)
        return node
    }

    private fun validateLegacyNode(node: JSONObject) {
        val supported = setOf(
            "v", "ps", "name", "remark", "remarks", "tag",
            "add", "address", "server", "port", "serverport", "id", "uuid", "aid", "alterid",
            "scy", "cipher", "encryption", "net", "network", "transport", "type", "host", "path",
            "tls", "security", "sni", "servername", "alpn", "fp", "fingerprint",
            "allowinsecure", "insecure", "skipcertverify", "packetencoding", "globalpadding", "authenticatedlength",
            "ed", "eh", "maxearlydata", "earlydataheadername", "servicename", "authority",
            "multimode", "mode", "headertype"
        )
        val keys = node.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val normalized = key.trim().lowercase().replace("_", "").replace("-", "")
            val value = node.opt(key)
            if (normalized !in supported && value != null && value != JSONObject.NULL &&
                value != "" && value != false && value != 0) {
                throw UnsupportedVmessFeatureException("Unsupported legacy VMess field: $key")
            }
        }
    }

    private fun firstValue(node: JSONObject, vararg keys: String): Any? {
        val values = keys.asSequence().map { node.opt(it) }.filter {
            it != null && it != JSONObject.NULL && it != ""
        }.toList()
        // Legacy feeds may emit canonical fields alongside compatibility aliases.
        // The ordered key list is authoritative: prefer its canonical value.
        return values.firstOrNull()
    }

    private fun firstString(node: JSONObject, vararg keys: String): String =
        firstValue(node, *keys)?.toString()?.trim().orEmpty()

    private fun firstBoolean(node: JSONObject, default: Boolean, vararg keys: String): Boolean {
        val value = firstValue(node, *keys) ?: return default
        return when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "1", "true", "yes", "on" -> true
                "0", "false", "no", "off", "" -> false
                else -> throw UnsupportedVmessFeatureException("Invalid legacy VMess boolean option")
            }
            else -> throw UnsupportedVmessFeatureException("Invalid legacy VMess boolean option")
        }
    }

    private fun legacyTlsMode(node: JSONObject): String {
        fun mode(value: Any?): String = when (value) {
            is Boolean -> if (value) "tls" else "none"
            else -> value?.toString()?.trim()?.lowercase().orEmpty()
        }
        val tlsField = mode(firstValue(node, "tls"))
        val securityField = mode(firstValue(node, "security"))
        if (tlsField in setOf("tls", "none") && securityField in setOf("tls", "none") &&
            tlsField != securityField) {
            throw UnsupportedVmessFeatureException("Conflicting legacy VMess TLS fields")
        }
        return tlsField.ifBlank { if (securityField == "tls") "tls" else "" }
    }

    private fun buildStreamSettings(node: JSONObject, serverAddress: String, network: String): JSONObject {
        val settings = JSONObject().put("network", network).put("security", "none")
        val tlsMode = legacyTlsMode(node)
        if (tlsMode !in setOf("", "none", "tls")) {
            throw UnsupportedVmessFeatureException(
                "Legacy VMess TLS security '$tlsMode' is not supported by sing-box VMess outbound"
            )
        }
        if (tlsMode == "tls") {
            val tls = JSONObject().put(
                "serverName",
                normalizeServer(firstString(node, "sni", "serverName")).ifBlank { serverAddress }
            )
            val alpn = splitAlpn(node.opt("alpn"))
            if (alpn.length() > 0) tls.put("alpn", alpn)
            val fingerprint = firstString(node, "fp", "fingerprint").lowercase()
            if (fingerprint.isNotEmpty()) tls.put("fingerprint", fingerprint)
            if (firstBoolean(node, false, "allowInsecure", "allow_insecure", "insecure", "skip-cert-verify", "skipCertVerify"))
                tls.put("allowInsecure", true)
            settings.put("security", "tls").put("tlsSettings", tls)
        }

        when (network) {
            "ws" -> {
                val ws = JSONObject()
                val parsedPath = parseWebSocketPath(node.optString("path").trim(), node)
                if (parsedPath.first.isNotBlank()) ws.put("path", parsedPath.first)
                val host = node.optString("host").trim()
                if (host.isNotEmpty()) ws.put("headers", JSONObject().put("Host", host))
                if (parsedPath.second < 0) throw UnsupportedVmessFeatureException("Negative VMess WebSocket early-data value")
                val earlyHeader = firstString(node, "eh", "earlyDataHeaderName")
                if (parsedPath.first.isBlank() && (parsedPath.second > 0 || earlyHeader.isNotBlank()))
                    throw UnsupportedVmessFeatureException("VMess WebSocket early-data requires a non-empty path")
                if (parsedPath.second > 0) ws.put("maxEarlyData", parsedPath.second)
                if (parsedPath.first.isNotBlank()) {
                    ws.put("earlyDataHeaderName", earlyHeader.ifBlank { "Sec-WebSocket-Protocol" })
                }
                settings.put("wsSettings", ws)
            }
            "grpc" -> {
                val serviceName = firstString(node, "serviceName", "service_name")
                    .ifBlank { node.optString("path").trim().trimStart('/') }
                val grpc = JSONObject()
                if (serviceName.isNotEmpty()) grpc.put("serviceName", serviceName)
                val authority = node.optString("authority").trim()
                if (authority.isNotEmpty()) grpc.put("authority", authority)
                val mode = firstString(node, "mode")
                val multiMode = firstBoolean(node, false, "multiMode", "multi_mode")
                if (mode.isNotEmpty()) grpc.put("multiMode", mode.equals("multi", true))
                else if (multiMode) grpc.put("multiMode", true)
                settings.put("grpcSettings", grpc)
            }
            "http" -> {
                val http = JSONObject().put("path", node.optString("path").ifBlank { "/" })
                val host = node.optString("host").trim()
                if (host.isNotEmpty()) http.put("host", JSONArray().put(host))
                settings.put("httpSettings", http)
            }
            "quic" -> Unit
            "httpupgrade" -> {
                val upgrade = JSONObject()
                val path = node.optString("path").trim()
                if (path.isNotEmpty()) upgrade.put("path", if (path.startsWith("/")) path else "/$path")
                val host = node.optString("host").trim()
                if (host.isNotEmpty()) upgrade.put("host", host)
                settings.put("httpupgradeSettings", upgrade)
            }
            "raw" -> {
                val headerType = firstString(node, "headerType", "header_type").ifBlank { firstString(node, "type") }.lowercase()
                if (headerType.isNotEmpty() && headerType != "none") {
                    throw UnsupportedVmessFeatureException("VMess TCP header type '$headerType' is not supported by sing-box 1.14.9")
                }
            }
            "xhttp", "kcp" -> throw UnsupportedVmessFeatureException(
                "VMess transport '$network' is not supported by sing-box 1.14.9"
            )
        }
        return settings
    }

    private fun parseWebSocketPath(rawPath: String, node: JSONObject): Pair<String, Int> {
        fun parseValue(value: Any?, field: String): Int? {
            if (value == null || value == JSONObject.NULL || value == "") return null
            return value.toString().toIntOrNull()
                ?: throw UnsupportedVmessFeatureException("Invalid VMess WebSocket $field")
        }
        val explicitValues = listOf(node.opt("ed"), node.opt("maxEarlyData"))
            .mapNotNull { parseValue(it, "early-data") }.distinct()
        if (explicitValues.size > 1)
            throw UnsupportedVmessFeatureException("Conflicting VMess WebSocket early-data values")
        val explicitEarlyData = explicitValues.firstOrNull()
        if (rawPath.isBlank()) return "" to (explicitEarlyData ?: 0)
        val parsed = try { URI(rawPath) } catch (error: Exception) {
            throw UnsupportedVmessFeatureException("Invalid VMess WebSocket path")
        }
        val pathQuery = parsed.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }
        val pathEdEntries = pathQuery.filter { it.substringBefore('=').equals("ed", true) }
        if (pathEdEntries.size > 1)
            throw UnsupportedVmessFeatureException("Duplicate VMess WebSocket early-data parameter")
        val pathEarlyData = pathEdEntries.firstOrNull()?.substringAfter('=', "")?.toIntOrNull()
            ?: if (pathEdEntries.isNotEmpty()) throw UnsupportedVmessFeatureException("Invalid VMess WebSocket early-data parameter") else null
        if (explicitEarlyData != null && pathEarlyData != null && explicitEarlyData != pathEarlyData)
            throw UnsupportedVmessFeatureException("Conflicting VMess WebSocket early-data values")
        val earlyData = explicitEarlyData ?: pathEarlyData ?: 0
        val remaining = pathQuery.filterNot { it.substringBefore('=').equals("ed", true) }
        val normalized = buildString {
            append(parsed.rawPath.ifBlank { "/" })
            if (remaining.isNotEmpty()) append("?").append(remaining.joinToString("&"))
        }
        return normalized to earlyData
    }

    private fun Int?.orZero(): Int = this ?: 0

    private fun mapNetwork(raw: String, node: JSONObject): String {
        var network = raw
        if (network in setOf("tcp", "raw", "none")) {
            val type = firstString(node, "type").lowercase()
            val headerType = firstString(node, "headerType", "header_type").lowercase()
            if (type == "http" || headerType == "http") network = "http"
        }
        return when (network) {
            "tcp", "none" -> "raw"
            "websocket" -> "ws"
            "h2" -> "http"
            "raw", "ws", "grpc", "http", "httpupgrade", "quic" -> network
            "xhttp", "splithttp", "kcp", "mkcp" -> throw UnsupportedVmessFeatureException(
                "VMess transport '$network' is not supported by sing-box 1.14.9"
            )
            else -> throw UnsupportedVmessFeatureException("Unsupported legacy VMess transport: $network")
        }
    }

    private fun normalizeServer(value: String): String = value.trim().trimEnd('.').lowercase()

    private fun splitAlpn(value: Any?): JSONArray {
        val items = when (value) {
            null, JSONObject.NULL -> emptyList()
            is JSONArray -> (0 until value.length())
                .mapNotNull { value.optString(it).trim().takeIf { item -> item.isNotEmpty() } }
            else -> value.toString().split(',').map(String::trim).filter(String::isNotEmpty)
        }
        val result = JSONArray()
        items.forEach { result.put(it) }
        return result
    }

    private fun decodeLegacyPayload(payload: String): String {
        val normalized = payload.trim().trimEnd('=').replace('-', '+').replace('_', '/')
        require(normalized.length % 4 != 1 && normalized.all { it in BASE64_ALPHABET }) {
            "Invalid legacy VMess Base64 payload"
        }
        val output = ByteArray((normalized.length * 3) / 4 + 3)
        var accumulator = 0
        var bitCount = 0
        var outputSize = 0
        for (character in normalized) {
            accumulator = (accumulator shl 6) or BASE64_ALPHABET.indexOf(character)
            bitCount += 6
            if (bitCount >= 8) {
                bitCount -= 8
                output[outputSize++] = (accumulator shr bitCount).toByte()
                accumulator = accumulator and ((1 shl bitCount) - 1)
            }
        }
        return String(output.copyOf(outputSize), StandardCharsets.UTF_8).trim()
    }

    private const val BASE64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
}

internal class UnsupportedVmessFeatureException(message: String) : IllegalStateException(message)
