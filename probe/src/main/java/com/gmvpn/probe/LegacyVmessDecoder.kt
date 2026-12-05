package com.gmvpn.probe

import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Restores compatibility with the legacy vmess://Base64(JSON) share format.
 *
 * The pinned libXray converter intentionally accepts only URI-style VMess links.
 * This adapter converts the legacy representation into that supported URI
 * without changing the bundled Xray/libXray version.
 */
internal object LegacyVmessDecoder {
    fun normalizeShareText(rawText: String): String {
        val text = rawText.replace("\r\n", "\n").trim()
        if (text.isEmpty()) return text

        return text.split('\n').joinToString("\n") { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("vmess://", ignoreCase = true)) {
                rawLine
            } else {
                normalizeVmessLink(line)
            }
        }
    }

    fun normalizeVmessLink(link: String): String {
        require(link.startsWith("vmess://", ignoreCase = true)) {
            "Not a VMess share link"
        }
        val payload = link.substringAfter("://").trim()
        require(payload.isNotEmpty()) { "Empty VMess payload" }

        // New URI-style links are already supported by the pinned libXray.
        if (payload.contains('@')) return link

        val jsonText = decodeLegacyPayload(payload)
        val config = try {
            JSONObject(jsonText)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid legacy VMess Base64 JSON payload")
        }

        val address = config.optString("add").trim()
        require(address.isNotEmpty()) { "Legacy VMess link is missing server address (add)" }
        require(!address.contains("/") && !address.contains("@")) {
            "Invalid legacy VMess server address"
        }

        // optString() behavior differs between Android's platform JSON and the
        // standalone org.json test dependency for numeric JSON values. Read the
        // raw value and stringify it so both string and numeric ports/aid work.
        val port = config.opt("port")?.toString()?.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy VMess port")
        require(port in 1..65535) { "Legacy VMess port is out of range" }

        val id = config.optString("id").trim()
        val uuid = try {
            UUID.fromString(id)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid legacy VMess UUID")
        }

        val alterId = (config.opt("aid")?.toString() ?: "0").toIntOrNull()
            ?: throw IllegalArgumentException("Invalid legacy VMess alterId")
        require(alterId == 0) {
            "Legacy VMess alterId=$alterId is not supported by the pinned Xray 26.10.31 core; regenerate this node with alterId 0"
        }

        val query = mutableListOf<Pair<String, String>>()
        val rawNetwork = config.optString("net", "tcp").trim().lowercase()
            .ifBlank { "tcp" }
        // Older v2rayNG exports use "http" for the HTTP/2 transport.
        val network = if (rawNetwork == "http") "h2" else rawNetwork
        val allowedNetworks = setOf("tcp", "ws", "grpc", "h2", "httpupgrade", "kcp")
        require(network in allowedNetworks) {
            "Legacy VMess transport '$network' is not supported by this Probe adapter"
        }
        query += "type" to network

        val security = config.optString("tls").trim().lowercase()
        require(security.isEmpty() || security == "tls" || security == "true" ||
            security == "1" || security == "none" || security == "false" || security == "0") {
            "Unsupported legacy VMess security mode: $security"
        }

        val host = config.optString("host").trim()
        val path = config.optString("path").trim()
        when (network) {
            "ws", "httpupgrade" -> {
                if (host.isNotEmpty()) query += "host" to host
                if (path.isNotEmpty()) query += "path" to path
            }
            "grpc" -> {
                val serviceName = path.trimStart('/')
                if (serviceName.isNotEmpty()) query += "serviceName" to serviceName
                val authority = host
                if (authority.isNotEmpty()) query += "authority" to authority
                if (config.optString("mode").equals("multi", true)) query += "mode" to "multi"
            }
            "h2" -> {
                if (host.isNotEmpty()) query += "host" to host
                if (path.isNotEmpty()) query += "path" to path
            }
            "tcp" -> {
                val headerType = config.optString("type").trim()
                if (headerType.isNotEmpty() && !headerType.equals("none", true)) {
                    query += "headerType" to headerType
                }
                if (host.isNotEmpty()) query += "host" to host
                if (path.isNotEmpty()) query += "path" to path
            }
        }

        if (security == "tls" || security == "true" || security == "1") {
            query += "security" to "tls"
        }

        val sni = config.optString("sni").trim().ifBlank {
            if (security == "tls" || security == "true" || security == "1") host else ""
        }
        if (sni.isNotEmpty()) query += "sni" to sni

        val alpn = config.optString("alpn").trim()
        if (alpn.isNotEmpty()) query += "alpn" to alpn

        val fingerprint = config.optString("fp").trim()
        if (fingerprint.isNotEmpty()) query += "fp" to fingerprint

        val encryption = config.optString("scy").trim().ifBlank { "auto" }
        require(encryption in setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305")) {
            "Unsupported legacy VMess encryption: $encryption"
        }

        val authority = if (address.contains(':') && !address.startsWith("[")) "[$address]" else address
        val queryString = (listOf("encryption" to encryption) + query)
            .joinToString("&") { (key, value) ->
                "${key}=${encode(value)}"
            }
        val remark = config.optString("ps").trim()
        val fragment = if (remark.isEmpty()) "" else "#${encode(remark)}"
        return "vmess://${uuid}@${authority}:${port}?${queryString}${fragment}"
    }

    private fun decodeLegacyPayload(payload: String): String {
        val normalized = payload.trimEnd('=').replace('-', '+').replace('_', '/')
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

    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
}
