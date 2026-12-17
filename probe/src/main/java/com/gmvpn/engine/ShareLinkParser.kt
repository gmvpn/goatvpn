package com.gmvpn.engine

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Parses common proxy share URIs directly into the canonical GM Engine descriptor.
 * No Xray/libXray runtime or parser is involved.
 */
object ShareLinkParser {
    fun parseDescriptor(rawText: String): Map<String, Any?> {
        val lines = rawText.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.size != 1) throw ConversionException("INVALID_SHARE_LINK", "linkCount")
        val link = lines.single()
        val uri = try {
            URI(link)
        } catch (_: Exception) {
            throw ConversionException("INVALID_SHARE_LINK", "uri")
        }
        val scheme = uri.scheme?.lowercase() ?: throw ConversionException("INVALID_SHARE_LINK", "scheme")
        val query = parseQuery(uri.rawQuery)

        return when (scheme) {
            "vless" -> parseVless(uri, query)
            "vmess" -> parseVmess(uri, query)
            "trojan" -> parseTrojan(uri, query)
            "ss" -> parseShadowsocks(uri, query)
            "hy2", "hysteria2" -> parseHysteria2(uri, query)
            else -> throw ConversionException("UNSUPPORTED_PROTOCOL", scheme)
        }
    }

    private fun parseVless(uri: URI, q: Map<String, String>): Map<String, Any?> {
        val endpoint = endpoint(uri)
        val uuid = requiredUserInfo(uri)
        val encryption = q["encryption"]?.lowercase().orEmpty()
        if (encryption.isNotEmpty() && encryption != "none") {
            throw ConversionException("UNSUPPORTED_FEATURE", "encryption")
        }
        val d = base("vless", endpoint.first, endpoint.second)
        d["uuid"] = uuid
        q["flow"]?.takeIf { it.isNotBlank() }?.let { d["flow"] = it }
        addTls(d, q, "none")
        addTransport(d, q)
        return d
    }

    private fun parseVmess(uri: URI, q: Map<String, String>): Map<String, Any?> {
        val endpoint = endpoint(uri)
        val d = base("vmess", endpoint.first, endpoint.second)
        d["uuid"] = requiredUserInfo(uri)
        val alterId = (q["aid"] ?: q["alterId"] ?: "0").toIntOrNull()
            ?: throw ConversionException("INVALID_CONFIG", "alterId")
        d["alterId"] = alterId
        val rawSecurity = q["security"]?.lowercase()
        val cipher = q["encryption"] ?: q["scy"] ?:
            if (rawSecurity !in setOf("tls", "reality", "none", null)) rawSecurity else "auto"
        d["cipher"] = cipher
        val tlsSecurity = when {
            rawSecurity in setOf("tls", "reality", "none") -> rawSecurity ?: "none"
            isTrue(q["tls"]) || q["tls"]?.lowercase() == "tls" -> "tls"
            else -> "none"
        }
        addTls(d, q + ("security" to tlsSecurity), "none")
        addTransport(d, q)
        return d
    }

    private fun parseTrojan(uri: URI, q: Map<String, String>): Map<String, Any?> {
        val endpoint = endpoint(uri)
        val d = base("trojan", endpoint.first, endpoint.second)
        d["password"] = requiredUserInfo(uri)
        addTls(d, q, "tls")
        addTransport(d, q)
        return d
    }

    private fun parseHysteria2(uri: URI, q: Map<String, String>): Map<String, Any?> {
        val endpoint = endpoint(uri)
        val d = base("hysteria2", endpoint.first, endpoint.second)
        d["auth"] = requiredUserInfo(uri)
        d["security"] = "tls"
        q["sni"]?.takeIf { it.isNotBlank() }?.let { d["sni"] = it }
        q["fp"]?.takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
        q["alpn"]?.let { splitList(it).takeIf { values -> values.isNotEmpty() }?.let { values -> d["alpn"] = values } }
        if (isTrue(q["insecure"] ?: q["allowInsecure"])) d["insecure"] = true
        q["obfs"]?.takeIf { it.isNotBlank() }?.let { d["obfs"] = it }
        q["obfs-password"]?.takeIf { it.isNotBlank() }?.let { d["obfsPassword"] = it }
        q["up"]?.takeIf { it.isNotBlank() }?.let { d["up"] = it }
        q["down"]?.takeIf { it.isNotBlank() }?.let { d["down"] = it }
        return d
    }

    private fun parseShadowsocks(uri: URI, q: Map<String, String>): Map<String, Any?> {
        var host: String? = uri.host?.removeSurrounding("[", "]")
        var port = uri.port
        var auth: String? = uri.rawUserInfo?.let { percentDecode(it, plusAsSpace = false) }

        if (host.isNullOrBlank() || port !in 1..65535 || auth.isNullOrBlank()) {
            val encoded = uri.rawSchemeSpecificPart.substringBefore("#").substringBefore("?")
            val decoded = decodeBase64(encoded)
                ?: throw ConversionException("INVALID_SHARE_LINK", "shadowsocks")
            val at = decoded.lastIndexOf('@')
            if (at <= 0) throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.userinfo")
            auth = decoded.substring(0, at)
            val endpointUri = try { URI("ss://" + decoded.substring(at + 1)) }
                catch (_: Exception) { throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.endpoint") }
            host = endpointUri.host?.removeSurrounding("[", "]")
            port = endpointUri.port
        }

        val credentials = decodeBase64(auth!!) ?: auth!!
        val separator = credentials.indexOf(':')
        if (separator <= 0 || separator == credentials.lastIndex) {
            throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.credentials")
        }
        val d = base("shadowsocks", host ?: throw ConversionException("INVALID_CONFIG", "server"), port)
        d["method"] = credentials.substring(0, separator)
        d["password"] = credentials.substring(separator + 1)

        q["plugin"]?.takeIf { it.isNotBlank() }?.let { plugin ->
            val parts = plugin.split(';', limit = 2)
            d["plugin"] = parts[0]
            val options = parts.getOrNull(1) ?: q["plugin_opts"].orEmpty()
            if (options.isNotBlank()) d["pluginOptions"] = options
        }
        return d
    }

    private fun addTls(d: MutableMap<String, Any?>, q: Map<String, String>, defaultSecurity: String) {
        val security = (q["security"] ?: defaultSecurity).lowercase()
        when (security) {
            "", "none" -> return
            "tls" -> d["security"] = "tls"
            "reality" -> d["security"] = "reality"
            else -> throw ConversionException("UNSUPPORTED_FEATURE", "security")
        }
        (q["sni"] ?: q["serverName"])?.takeIf { it.isNotBlank() }?.let { d["sni"] = it }
        q["fp"]?.takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
        q["alpn"]?.let { splitList(it).takeIf { values -> values.isNotEmpty() }?.let { values -> d["alpn"] = values } }
        if (isTrue(q["insecure"] ?: q["allowInsecure"])) d["insecure"] = true
        if (security == "reality") {
            q["pbk"]?.takeIf { it.isNotBlank() }?.let { d["publicKey"] = it }
            q["sid"]?.takeIf { it.isNotBlank() }?.let { d["shortId"] = it }
        }
    }

    private fun addTransport(d: MutableMap<String, Any?>, q: Map<String, String>) {
        val raw = (q["type"] ?: q["network"] ?: "tcp").lowercase()
        val transport = when (raw) {
            "", "tcp", "raw", "none" -> "tcp"
            "ws", "grpc", "http", "httpupgrade", "xhttp" -> raw
            else -> throw ConversionException("UNSUPPORTED_FEATURE", "transport")
        }
        d["transport"] = transport
        when (transport) {
            "ws" -> {
                q["path"]?.takeIf { it.isNotBlank() }?.let { d["path"] = it }
                q["host"]?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
            }
            "http" -> {
                q["path"]?.takeIf { it.isNotBlank() }?.let { d["path"] = it }
                q["host"]?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
            }
            "httpupgrade" -> {
                q["path"]?.takeIf { it.isNotBlank() }?.let { d["path"] = it }
                q["host"]?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
            }
            "xhttp" -> {
                q["path"]?.takeIf { it.isNotBlank() }?.let { d["path"] = it }
                q["host"]?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
                q["mode"]?.takeIf { it.isNotBlank() }?.let { d["mode"] = it }
            }
            "grpc" -> {
                (q["serviceName"] ?: q["service_name"])?.takeIf { it.isNotBlank() }
                    ?.let { d["serviceName"] = it }
                q["authority"]?.takeIf { it.isNotBlank() }?.let { d["authority"] = it }
                q["mode"]?.takeIf { it.isNotBlank() }?.let { d["mode"] = it }
            }
            "tcp" -> {
                if (!q["headerType"].isNullOrBlank() && q["headerType"] != "none") {
                    throw ConversionException("UNSUPPORTED_FEATURE", "headerType")
                }
            }
        }
    }

    private fun endpoint(uri: URI): Pair<String, Int> {
        val host = uri.host?.removeSurrounding("[", "]")
        val port = uri.port
        if (!host.isNullOrBlank() && port in 1..65535) return host to port

        val authority = uri.rawAuthority?.substringAfterLast('@')
            ?: throw ConversionException("INVALID_SHARE_LINK", "authority")
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end <= 1 || end + 2 >= authority.length || authority[end + 1] != ':') {
                throw ConversionException("INVALID_SHARE_LINK", "authority")
            }
            val parsedPort = authority.substring(end + 2).toIntOrNull()
                ?: throw ConversionException("INVALID_CONFIG", "port")
            return authority.substring(1, end) to parsedPort
        }
        val separator = authority.lastIndexOf(':')
        if (separator <= 0) throw ConversionException("INVALID_SHARE_LINK", "authority")
        val parsedPort = authority.substring(separator + 1).toIntOrNull()
            ?: throw ConversionException("INVALID_CONFIG", "port")
        return authority.substring(0, separator) to parsedPort
    }

    private fun requiredUserInfo(uri: URI): String {
        val value = uri.rawUserInfo?.let { percentDecode(it, plusAsSpace = false) }?.takeIf { it.isNotBlank() }
            ?: throw ConversionException("INVALID_SHARE_LINK", "userinfo")
        return value
    }

    private fun base(protocol: String, host: String, port: Int): MutableMap<String, Any?> {
        if (host.isBlank()) throw ConversionException("INVALID_CONFIG", "server")
        if (port !in 1..65535) throw ConversionException("INVALID_CONFIG", "port")
        return linkedMapOf("schemaVersion" to 1, "protocol" to protocol, "server" to host, "port" to port)
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        raw.split('&').forEach { item ->
            if (item.isEmpty()) return@forEach
            val split = item.indexOf('=')
            val key = percentDecode(if (split < 0) item else item.substring(0, split))
            val value = percentDecode(if (split < 0) "" else item.substring(split + 1))
            result[key] = value
        }
        return result
    }

    private fun percentDecode(value: String, plusAsSpace: Boolean = true): String =
        try {
            val encoded = if (plusAsSpace) value else value.replace("+", "%2B")
            URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
        } catch (_: Exception) { value }

    private fun splitList(value: String): List<String> =
        value.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun isTrue(value: String?): Boolean =
        value?.lowercase() in setOf("1", "true", "yes", "on")

    private fun decodeBase64(value: String): String? {
        val normalized = value.trim().replace('-', '+').replace('_', '/').trimEnd('=')
        if (normalized.isEmpty() || normalized.length % 4 == 1 ||
            normalized.any { it !in BASE64_ALPHABET }) return null
        val output = ByteArray((normalized.length * 3) / 4 + 3)
        var accumulator = 0
        var bits = 0
        var size = 0
        for (char in normalized) {
            accumulator = (accumulator shl 6) or BASE64_ALPHABET.indexOf(char)
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output[size++] = (accumulator shr bits).toByte()
                accumulator = accumulator and ((1 shl bits) - 1)
            }
        }
        return String(output.copyOf(size), StandardCharsets.UTF_8)
    }

    private const val BASE64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
}
