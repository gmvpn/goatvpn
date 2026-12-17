package com.gmvpn.probe

import com.gmvpn.engine.ShareLinkParser
import com.gmvpn.engine.SingBoxRenderer
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Additional native sing-box URI adapters. The resulting outbound is still
 * validated by the pinned libbox runtime before any network test is run.
 */
internal object ExtendedSingBoxUriParser {
    fun parse(rawText: String): String? {
        val normalized = SubscriptionTextNormalizer.decode(rawText)
        val lines = normalized.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        if (lines.isEmpty()) return null
        if (lines.size == 1) {
            parseSingle(lines.single())?.let { return it }
            return runCatching {
                val descriptor = ShareLinkParser.parseDescriptor(lines.single())
                val outbound = JSONObject(SingBoxRenderer.renderOutbound(descriptor))
                    .put("tag", "gm-probe-proxy")
                JSONObject()
                    .put("outbounds", JSONArray().put(outbound))
                    .put("route", JSONObject().put("final", "gm-probe-proxy"))
                    .toString()
            }.getOrNull()
        }

        // Parse each entry independently so a subscription can mix the
        // extended sing-box schemes with the standard VLESS/VMess/Trojan/SS
        // and Hysteria2 descriptors without falling back to an incompatible
        // Xray conversion or silently dropping entries.
        val outbounds = JSONArray()
        val endpoints = JSONArray()
        val members = JSONArray()
        lines.forEachIndexed { index, line ->
            val config = parseSingle(line)?.let(::JSONObject) ?: runCatching {
                val descriptor = ShareLinkParser.parseDescriptor(line)
                val outbound = JSONObject(SingBoxRenderer.renderOutbound(descriptor))
                JSONObject().put("outbounds", JSONArray().put(outbound))
            }.getOrNull() ?: return null

            val convertedOutbounds = config.optJSONArray("outbounds") ?: JSONArray()
            for (outIndex in 0 until convertedOutbounds.length()) {
                val outbound = convertedOutbounds.optJSONObject(outIndex) ?: return null
                val tag = "gm-probe-sub-$index-$outIndex"
                outbound.put("tag", tag)
                outbounds.put(outbound)
                members.put(tag)
            }
            val convertedEndpoints = config.optJSONArray("endpoints") ?: JSONArray()
            for (endpointIndex in 0 until convertedEndpoints.length()) {
                val endpoint = convertedEndpoints.optJSONObject(endpointIndex) ?: return null
                val tag = "gm-probe-sub-$index-ep-$endpointIndex"
                endpoint.put("tag", tag)
                endpoints.put(endpoint)
                members.put(tag)
            }
        }
        if (members.length() == 0) return null
        val selectorTag = "gm-probe-subscription-selector"
        val selector = JSONObject()
            .put("type", "selector")
            .put("tag", selectorTag)
            .put("outbounds", members)
            .put("default", members.getString(0))
        val orderedOutbounds = JSONArray().put(selector)
        for (index in 0 until outbounds.length()) orderedOutbounds.put(outbounds.get(index))
        val config = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
            .put("outbounds", orderedOutbounds)
            .put("route", JSONObject().put("final", selectorTag))
        if (endpoints.length() > 0) config.put("endpoints", endpoints)
        return config.toString()
    }
    private fun parseSingle(rawText: String): String? {
        val uri = runCatching { URI(rawText.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in setOf(
                "tuic", "anytls", "shadowtls", "hysteria", "socks", "socks5", "socks4",
                "http", "https", "ssh", "naive", "naive+https", "wg", "wireguard"
            )
        ) return null

        val query = parseQuery(uri.rawQuery)
        val allowedQueryKeys = when (scheme) {
            "tuic" -> setOf("congestion_control", "congestioncontrol", "cc", "udp_relay_mode", "udprelaymode",
                "udp_over_stream", "zero_rtt_handshake", "zerortt", "heartbeat", "sni", "peer", "servername",
                "server_name", "insecure", "allow_insecure", "allowinsecure", "alpn", "fp", "fingerprint", "ech", "detour")
            "anytls" -> setOf("sni", "servername", "server_name", "insecure", "allow_insecure", "allowinsecure",
                "alpn", "fp", "fingerprint", "ech", "idle_session_check_interval", "idle_session_timeout", "min_idle_session")
            "shadowtls" -> setOf("version", "password", "sni", "peer", "servername", "server_name", "insecure",
                "allow_insecure", "allowinsecure", "alpn", "fp", "fingerprint", "ech", "detour")
            "hysteria" -> setOf("auth", "upmbps", "up_mbps", "downmbps", "down_mbps", "obfs", "obfsparam",
                "obfs_password", "server_ports", "mport", "hop_interval", "sni", "peer", "servername", "server_name",
                "insecure", "allow_insecure", "allowinsecure", "alpn", "fp", "fingerprint", "ech")
            "http", "https" -> setOf("path", "host", "sni", "servername", "server_name", "insecure",
                "allow_insecure", "allowinsecure", "alpn", "fp", "fingerprint", "ech", "tls", "security")
            "ssh" -> setOf("private_key", "privatekey", "pk", "private_key_passphrase", "privatekeypassphrase",
                "pkpass", "host_key", "hostkey", "hk", "client_version", "udp_over_tcp")
            "naive", "naive+https" -> setOf("sni", "servername", "server_name", "ech", "quic", "insecure_concurrency")
            "wg", "wireguard" -> setOf("pk", "privatekey", "private_key", "local_address", "localaddress",
                "ip", "address", "peer_public_key", "publickey", "pub", "peerpub", "pre_shared_key",
                "presharedkey", "psk", "mtu", "reserved", "allowed_ips", "allowedips", "persistent_keepalive",
                "persistent_keepalive_interval")
            else -> emptySet()
        }
        query.validate(allowedQueryKeys)
        val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Invalid $scheme server host")
        val port = if (uri.port == -1) {
            when (scheme) {
                "ssh" -> 22
                "https", "anytls", "shadowtls", "tuic", "hysteria", "naive+https", "naive" -> 443
                else -> 80
            }
        } else uri.port
        require(port in 1..65535) { "Invalid $scheme server port" }

        val outbound = JSONObject()
            .put("tag", "gm-probe-proxy")
            .put("server", host)
            .put("server_port", port)

        when (scheme) {
            "tuic" -> {
                val auth = userInfo(uri)
                val separator = auth.indexOf(':')
                require(separator > 0) { "TUIC link must contain UUID:password" }
                outbound.put("type", "tuic")
                    .put("uuid", auth.substring(0, separator))
                    .put("password", auth.substring(separator + 1))
                val congestion = query.value("congestion_control", "congestioncontrol", "cc")
                if (congestion != null) {
                    require(congestion in setOf("cubic", "new_reno", "bbr")) { "Unsupported TUIC congestion_control" }
                    outbound.put("congestion_control", congestion)
                }
                val relayMode = query.value("udp_relay_mode", "udprelaymode")
                if (relayMode != null) {
                    require(relayMode in setOf("native", "quic")) { "Unsupported TUIC udp_relay_mode" }
                    outbound.put("udp_relay_mode", relayMode)
                }
                query.boolean("udp_over_stream")?.let { outbound.put("udp_over_stream", it) }
                query.boolean("zero_rtt_handshake", "zerortt")?.let { outbound.put("zero_rtt_handshake", it) }
                query.value("heartbeat")?.let { outbound.put("heartbeat", it) }
                outbound.put("tls", tls(query, host))
            }
            "anytls" -> {
                outbound.put("type", "anytls")
                    .put("password", userInfo(uri))
                    .put("tls", tls(query, host))
                query.value("idle_session_check_interval")?.let { outbound.put("idle_session_check_interval", it) }
                query.value("idle_session_timeout")?.let { outbound.put("idle_session_timeout", it) }
                query.int("min_idle_session")?.let { outbound.put("min_idle_session", it) }
            }
            "shadowtls" -> {
                outbound.put("type", "shadowtls")
                val version = query.int("version") ?: 3
                require(version in 1..3) { "ShadowTLS version must be 1, 2 or 3" }
                outbound.put("version", version)
                val password = uri.rawUserInfo?.let(::decode)
                    ?: query.value("password")
                if (!password.isNullOrBlank()) outbound.put("password", password)
                if (version > 1 && password.isNullOrBlank()) {
                    throw IllegalArgumentException("ShadowTLS v2/v3 requires a password")
                }
                outbound.put("tls", tls(query, host))
                query.value("detour")?.let { outbound.put("detour", it) }
            }
            "hysteria" -> {
                outbound.put("type", "hysteria")
                val auth = uri.rawUserInfo?.let(::decode) ?: query.value("auth")
                if (!auth.isNullOrBlank()) outbound.put("auth_str", auth)
                query.int("upmbps", "up_mbps")?.let { outbound.put("up_mbps", it) }
                query.int("downmbps", "down_mbps")?.let { outbound.put("down_mbps", it) }
                query.value("obfs", "obfsparam", "obfs_password")?.let { outbound.put("obfs", it) }
                query.value("server_ports", "mport")?.let { raw ->
                    outbound.remove("server_port")
                    outbound.put("server_ports", JSONArray(raw.split(',').map { it.trim() }))
                }
                query.value("hop_interval")?.let { outbound.put("hop_interval", it) }
                outbound.put("tls", tls(query, host))
            }
            "socks", "socks5", "socks4" -> {
                outbound.put("type", "socks")
                outbound.put("version", when (scheme) {
                    "socks4" -> "4"
                    else -> "5"
                })
                val auth = uri.rawUserInfo?.let(::decode)
                if (!auth.isNullOrBlank()) {
                    val separator = auth.indexOf(':')
                    if (separator >= 0) {
                        outbound.put("username", auth.substring(0, separator))
                        outbound.put("password", auth.substring(separator + 1))
                    } else {
                        outbound.put("username", auth)
                    }
                }
            }
            "http", "https" -> {
                outbound.put("type", "http")
                val auth = uri.rawUserInfo?.let(::decode)
                if (!auth.isNullOrBlank()) {
                    val separator = auth.indexOf(':')
                    if (separator >= 0) {
                        outbound.put("username", auth.substring(0, separator))
                        outbound.put("password", auth.substring(separator + 1))
                    } else outbound.put("username", auth)
                }
                query.value("path")?.let { outbound.put("path", it) }
                query.value("host")?.let { outbound.put("headers", JSONObject().put("Host", it)) }
                if (scheme == "https" || query.boolean("tls", "security") == true) {
                    outbound.put("tls", tls(query, host))
                }
            }
            "ssh" -> {
                outbound.put("type", "ssh")
                val auth = userInfo(uri)
                val separator = auth.indexOf(':')
                if (separator >= 0) {
                    outbound.put("user", auth.substring(0, separator))
                    if (auth.length > separator + 1) outbound.put("password", auth.substring(separator + 1))
                } else outbound.put("user", auth)
                query.value("private_key", "privatekey", "pk")?.let { outbound.put("private_key", it) }
                query.value("private_key_passphrase", "privatekeypassphrase", "pkpass")?.let {
                    outbound.put("private_key_passphrase", it)
                }
                query.value("host_key", "hostkey", "hk")?.let { outbound.put("host_key", JSONArray().put(it)) }
                query.value("client_version")?.let { outbound.put("client_version", it) }
                query.boolean("udp_over_tcp")?.let { outbound.put("udp_over_tcp", it) }
            }
            "naive", "naive+https" -> {
                outbound.put("type", "naive")
                val auth = userInfo(uri)
                val separator = auth.indexOf(':')
                require(separator > 0) { "NaiveProxy link must contain username:password" }
                outbound.put("username", auth.substring(0, separator))
                    .put("password", auth.substring(separator + 1))
                    .put("tls", tls(query, host))
                query.int("insecure_concurrency")?.let { outbound.put("insecure_concurrency", it) }
                query.boolean("quic")?.let { outbound.put("quic", it) }
            }
            "wg", "wireguard" -> {
                val privateKey = uri.rawUserInfo?.let(::decode)
                    ?: query.value("pk", "privatekey", "private_key")
                    ?: throw IllegalArgumentException("WireGuard link has no private key")
                val publicKey = query.value("peer_public_key", "publickey", "pub", "peerpub")
                    ?: throw IllegalArgumentException("WireGuard link has no peer public key")
                val localAddresses = query.value("local_address", "localaddress", "ip", "address")
                    ?: throw IllegalArgumentException("WireGuard link has no local address")
                val allowed = query.value("allowed_ips", "allowedips") ?: "0.0.0.0/0,::/0"
                val peer = JSONObject()
                    .put("address", host)
                    .put("port", port)
                    .put("public_key", publicKey)
                    .put("allowed_ips", JSONArray(allowed.split(',').map { it.trim() }))
                query.value("pre_shared_key", "presharedkey", "psk")?.let { peer.put("pre_shared_key", it) }
                query.int("persistent_keepalive", "persistent_keepalive_interval")?.let {
                    peer.put("persistent_keepalive_interval", it)
                }
                query.value("reserved")?.let { raw ->
                    val bytes = raw.split(',').map { it.trim().toIntOrNull()
                        ?: throw IllegalArgumentException("Invalid WireGuard reserved byte") }
                    require(bytes.size == 3 && bytes.all { it in 0..255 }) { "WireGuard reserved must contain three bytes" }
                    peer.put("reserved", JSONArray(bytes))
                }
                val endpoint = JSONObject()
                    .put("type", "wireguard")
                    .put("tag", "gm-probe-wireguard")
                    .put("address", JSONArray(localAddresses.split(',').map { it.trim() }))
                    .put("private_key", privateKey)
                    .put("peers", JSONArray().put(peer))
                query.int("mtu")?.let { endpoint.put("mtu", it) }
                val config = JSONObject()
                    .put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
                    .put("endpoints", JSONArray().put(endpoint))
                    .put("outbounds", JSONArray())
                    .put("route", JSONObject())
                return config.toString()
            }
        }

        val config = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
            .put("outbounds", JSONArray().put(outbound))
            .put("route", JSONObject().put("final", "gm-probe-proxy"))
        return config.toString()
    }

    private class Query(raw: String?) {
        private val values = linkedMapOf<String, MutableList<String>>()
        init {
            raw.orEmpty().split('&').filter { it.isNotEmpty() }.forEach { item ->
                val at = item.indexOf('=')
                val key = decode(if (at < 0) item else item.substring(0, at))
                    .lowercase().replace("-", "").replace("_", "")
                val value = decode(if (at < 0) "" else item.substring(at + 1))
                values.getOrPut(key) { mutableListOf() }.add(value)
            }
        }
        fun value(vararg names: String): String? {
            val matches = names.mapNotNull { values[it.lowercase().replace("-", "").replace("_", "")] }
                .flatten().filter { it.isNotBlank() }.distinct()
            require(matches.size <= 1) { "Conflicting query parameters: ${names.joinToString("/")}" }
            return matches.firstOrNull()
        }
        fun boolean(vararg names: String): Boolean? = value(*names)?.let {
            when (it.lowercase()) {
                "1", "true", "yes", "on", "tls" -> true
                "0", "false", "no", "off", "none" -> false
                else -> throw IllegalArgumentException("Invalid boolean query parameter")
            }
        }
        fun int(vararg names: String): Int? = value(*names)?.toIntOrNull()
            ?: if (value(*names) == null) null else throw IllegalArgumentException("Invalid integer query parameter")
        fun validate(allowed: Set<String>) {
            val normalized = allowed.map { it.lowercase().replace("-", "").replace("_", "") }.toSet()
            val unknown = values.keys.firstOrNull { it !in normalized }
            require(unknown == null) { "Unsupported $unknown query parameter for this sing-box URI scheme" }
        }
    }

    private fun parseQuery(raw: String?) = Query(raw)

    private fun userInfo(uri: URI): String =
        uri.rawUserInfo?.let(::decode)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing credentials in ${uri.scheme} URI")

    private fun tls(query: Query, host: String): JSONObject {
        val tls = JSONObject().put("enabled", true)
        query.value("sni", "peer", "servername", "server_name")?.let { tls.put("server_name", it) }
            ?: tls.put("server_name", host)
        query.boolean("insecure", "allow_insecure", "allowinsecure")?.let { tls.put("insecure", it) }
        query.value("alpn")?.let { raw ->
            tls.put("alpn", JSONArray(raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }))
        }
        query.value("fp", "fingerprint")?.let { tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it)) }
        query.value("ech")?.takeIf { it !in setOf("0", "false", "off") }?.let {
            tls.put("ech", if (it in setOf("1", "true", "on")) JSONObject().put("enabled", true)
                else JSONObject().put("enabled", true).put("config", JSONArray().put(it)))
        }
        return tls
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    } catch (_: Exception) { value }
}
