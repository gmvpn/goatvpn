package com.gmvpn.probe

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Builds Xray-native MASQUE JSON from the MASQUE URI dialect used by v2rayNG. */
internal object ExtendedXrayUriParser {
    fun parse(raw: String): String? {
        val normalized = SubscriptionTextNormalizer.decode(raw)
        val lines = normalized.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }.toList()
        if (lines.size != 1) return null
        val uri = runCatching { URI(lines.single()) }.getOrNull() ?: return null
        if (!uri.scheme.equals("masque", true)) return null
        require(!uri.rawQuery.isNullOrBlank()) { "MASQUE URI requires query parameters" }

        val query = linkedMapOf<String, String>()
        uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.forEach { pair ->
            val index = pair.indexOf('=')
            val key = decode(if (index < 0) pair else pair.substring(0, index)).lowercase()
            val value = decode(if (index < 0) "" else pair.substring(index + 1))
            val old = query.putIfAbsent(key, value)
            require(old == null || old == value) { "Conflicting MASQUE parameter '$key'" }
        }
        val allowed = setOf("publickey", "address", "dns", "alpn", "host", "path", "headers",
            "sni", "privatekey", "private_key", "key", "transport", "insecure", "mtu", "keepalive")
        val unknown = query.keys.firstOrNull { it !in allowed }
        require(unknown == null) { "Unsupported MASQUE parameter '$unknown'" }

        val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("MASQUE URI has no server host")
        val port = if (uri.port == -1) 443 else uri.port
        require(port in 1..65535) { "MASQUE URI has invalid server port" }
        val alpn = query["alpn"]?.trim()?.lowercase()
            ?: query["transport"]?.trim()?.lowercase()
            ?: "h3"
        require(alpn == "h2" || alpn == "h3") { "MASQUE supports only h2 or h3 ALPN" }

        val privateKey = uri.rawUserInfo?.let(::decode)
            ?: query["privatekey"] ?: query["private_key"] ?: query["key"]
        val publicKey = query["publickey"]
        val addresses = query["address"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: listOf("172.16.0.2/32")
        val remoteDns = query["dns"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: listOf("1.1.1.1", "8.8.8.8")
        val masqueSettings = JSONObject()
        query["host"]?.let { masqueSettings.put("host", it) }
        query["path"]?.let { masqueSettings.put("path", it) }
        if (!privateKey.isNullOrBlank() || !publicKey.isNullOrBlank()) {
            val warp = JSONObject()
            if (!privateKey.isNullOrBlank()) warp.put("privateKey", privateKey)
            if (!publicKey.isNullOrBlank()) warp.put("publicKey", publicKey)
            warp.put("address", JSONArray(addresses))
            masqueSettings.put("warp", warp)
        }
        query["headers"]?.let { rawHeaders ->
            val headers = JSONObject(rawHeaders)
            val keys = headers.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                require(headers.get(key) is String) { "MASQUE headers must contain string values" }
            }
            masqueSettings.put("headers", headers)
        }

        val tls = JSONObject()
            .put("allowInsecure", query["insecure"]?.let(::parseBoolean) ?: false)
            .put("serverName", query["sni"] ?: host)
            .put("alpn", JSONArray().put(alpn))
        val outbound = JSONObject()
            .put("protocol", "masque")
            .put("tag", "gm-probe-masque")
            .put("settings", JSONObject()
                .put("address", host)
                .put("port", port)
                .put("remoteDNS", JSONArray(remoteDns)))
            .put("streamSettings", JSONObject()
                .put("network", "masque")
                .put("security", "tls")
                .put("masqueSettings", masqueSettings)
                .put("tlsSettings", tls))
        query["mtu"]?.toIntOrNull()?.let { outbound.getJSONObject("streamSettings").put("mtu", it) }
        query["keepalive"]?.toIntOrNull()?.let { outbound.getJSONObject("streamSettings").put("keepalive", it) }

        return JSONObject()
            .put("log", JSONObject().put("loglevel", "warning"))
            .put("outbounds", JSONArray().put(outbound))
            .toString()
    }

    private fun parseBoolean(value: String): Boolean = when (value.lowercase()) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> throw IllegalArgumentException("Invalid MASQUE boolean parameter")
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    } catch (_: Exception) { value }
}
