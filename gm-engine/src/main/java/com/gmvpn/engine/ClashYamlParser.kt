package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * Converts the common Clash / Clash.Meta proxy subset to a native sing-box
 * config. libbox remains the authoritative schema validator and executor.
 * Unsupported proxy types fail explicitly instead of being silently dropped.
 */
object ClashYamlParser {
    fun parse(raw: String): String? {
        val parsed = runCatching { safeYaml().load<Any?>(raw) }.getOrNull() ?: return null
        if (parsed is Map<*, *>) {
            if (parsed["proxies"] == null &&
                (parsed["outbounds"] != null || parsed["endpoints"] != null)) {
                return JSONObject(parsed).toString()
            }
            if (parsed["proxies"] == null && parsed["type"]?.toString()?.isNotBlank() == true) {
                return JSONObject().put("outbounds", JSONArray().put(JSONObject(parsed))).toString()
            }
            if (parsed["proxies"] == null && parsed["protocol"]?.toString()?.isNotBlank() == true) {
                return JSONObject().put("outbounds", JSONArray().put(JSONObject(parsed))).toString()
            }
        } else if (parsed is List<*>) {
            if (parsed.isNotEmpty() && parsed.all { it is Map<*, *> && it["type"]?.toString()?.isNotBlank() == true }) {
                return JSONObject().put("outbounds", JSONArray(parsed.map { JSONObject(it as Map<*, *>) })).toString()
            }
            if (parsed.isNotEmpty() && parsed.all { it is Map<*, *> && it["protocol"]?.toString()?.isNotBlank() == true }) {
                return JSONObject().put("outbounds", JSONArray(parsed.map { JSONObject(it as Map<*, *>) })).toString()
            }
            return null
        } else return null
        val root = parsed as Map<*, *>
        val unsupportedSections = setOf(
            "rules", "rule-providers", "proxy-providers", "dns", "tun",
            "listeners", "script", "sub-rules"
        ).filter { key ->
            when (val value = root[key]) {
                null -> false
                is Collection<*> -> value.isNotEmpty()
                is Map<*, *> -> value.isNotEmpty()
                else -> true
            }
        }
        if (unsupportedSections.isNotEmpty()) {
            throw IllegalArgumentException(
                "Clash sections require a lossless policy converter: " + unsupportedSections.joinToString(", ")
            )
        }
        val proxies = root["proxies"] as? List<*> ?: return null
        require(proxies.isNotEmpty()) { "Clash config contains no proxies" }

        val outbounds = JSONArray()
        val endpoints = JSONArray()
        val nameToTag = linkedMapOf<String, String>()
        proxies.forEachIndexed { index, value ->
            val proxy = value as? Map<*, *> ?: throw IllegalArgumentException("Invalid Clash proxy at index $index")
            val name = text(proxy, "name") ?: "proxy-$index"
            val type = text(proxy, "type")?.lowercase()
                ?: throw IllegalArgumentException("Clash proxy '$name' has no type")
            val tag = "clash-$index"
            val built = buildProxy(proxy, type, tag)
            if (built.first == "endpoint") endpoints.put(built.second) else outbounds.put(built.second)
            nameToTag[name] = tag
        }

        val groups = (root["proxy-groups"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.filter { (it["proxies"] as? List<*>)?.isNotEmpty() == true }
            .orEmpty()
        require(groups.size <= 1) { "Multiple Clash proxy-groups require lossless native conversion" }
        val group = groups.firstOrNull()
        val groupType = group?.get("type")?.toString()?.lowercase()
        if (groupType != null && groupType !in setOf("select", "selector")) {
            throw IllegalArgumentException("Unsupported Clash proxy-group type: " + groupType)
        }
        val groupNames = (group?.get("proxies") as? List<*>)
            ?.map { it?.toString() ?: throw IllegalArgumentException("Null Clash proxy-group member") }
            ?.map { name ->
                nameToTag[name] ?: when (name.uppercase()) {
                    "DIRECT" -> "clash-direct"
                    "REJECT", "REJECT-DROP", "BLOCK" -> "clash-block"
                    else -> throw IllegalArgumentException("Unsupported or unresolved Clash group member: " + name)
                }
            }
            ?.distinct()
            .orEmpty()
        if ("clash-direct" in groupNames) outbounds.put(JSONObject().put("type", "direct").put("tag", "clash-direct"))
        if ("clash-block" in groupNames) outbounds.put(JSONObject().put("type", "block").put("tag", "clash-block"))
        val members = if (groupNames.isNotEmpty()) groupNames else nameToTag.values.toList()
        require(members.isNotEmpty()) { "Clash config has no supported proxy entries" }

        val selectorTag = "gm-probe-clash-selector"
        val selector = JSONObject()
            .put("type", "selector")
            .put("tag", selectorTag)
            .put("outbounds", JSONArray(members))
            .put("default", members.first())
        val orderedOutbounds = JSONArray().put(selector)
        for (index in 0 until outbounds.length()) orderedOutbounds.put(outbounds.get(index))

        val config = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
            .put("outbounds", orderedOutbounds)
            .put("route", JSONObject().put("final", selectorTag))
        if (endpoints.length() > 0) config.put("endpoints", endpoints)
        return config.toString()
    }

    private fun buildProxy(proxy: Map<*, *>, type: String, tag: String): Pair<String, JSONObject> {
        val server = text(proxy, "server") ?: throw IllegalArgumentException("Clash $type proxy has no server")
        val port = number(proxy, "port") ?: throw IllegalArgumentException("Clash $type proxy has no port")
        require(port in 1..65535) { "Clash $type proxy has invalid port" }
        val out = JSONObject().put("tag", tag).put("server", server).put("server_port", port)

        when (type) {
            "vless" -> {
                out.put("type", "vless")
                out.put("uuid", requiredText(proxy, "uuid"))
                text(proxy, "flow")?.let { out.put("flow", it) }
                text(proxy, "encryption")?.let { if (it != "none") throw IllegalArgumentException("Unsupported VLESS encryption") }
                addTls(out, proxy, allowReality = true)
                addTransport(out, proxy)
            }
            "vmess" -> {
                out.put("type", "vmess")
                    .put("uuid", requiredText(proxy, "uuid"))
                    .put("security", text(proxy, "cipher", "security") ?: "auto")
                    .put("alter_id", number(proxy, "alterId", "alter-id") ?: 0)
                addTls(out, proxy)
                addTransport(out, proxy)
            }
            "trojan" -> {
                out.put("type", "trojan").put("password", requiredText(proxy, "password"))
                addTls(out, proxy, required = true)
                addTransport(out, proxy)
            }
            "ss", "shadowsocks" -> {
                out.put("type", "shadowsocks")
                    .put("method", requiredText(proxy, "cipher", "method"))
                    .put("password", requiredText(proxy, "password"))
                text(proxy, "plugin")?.let { plugin ->
                    out.put("plugin", plugin)
                    val opts = proxy["plugin-opts"] as? Map<*, *>
                    val options = opts?.entries?.joinToString(";") { "${it.key}=${it.value}" }.orEmpty()
                    if (options.isNotBlank()) out.put("plugin_opts", options)
                }
            }
            "socks5", "socks" -> {
                out.put("type", "socks").put("version", "5")
                text(proxy, "username")?.let { out.put("username", it) }
                text(proxy, "password")?.let { out.put("password", it) }
            }
            "http" -> {
                out.put("type", "http")
                text(proxy, "username")?.let { out.put("username", it) }
                text(proxy, "password")?.let { out.put("password", it) }
                addTls(out, proxy)
            }
            "hysteria2", "hy2" -> {
                out.put("type", "hysteria2").put("password", requiredText(proxy, "password"))
                val obfs = text(proxy, "obfs")
                if (!obfs.isNullOrBlank()) {
                    val obfsObj = JSONObject().put("type", obfs)
                    text(proxy, "obfs-password", "obfsPassword")?.let { obfsObj.put("password", it) }
                    out.put("obfs", obfsObj)
                }
                text(proxy, "ports", "server-ports")?.let {
                    out.remove("server_port")
                    out.put("server_ports", JSONArray(it.split(',').map(String::trim)))
                }
                text(proxy, "hop-interval")?.let { out.put("hop_interval", it) }
                text(proxy, "up")?.let { out.put("up_mbps", parseMbps(it, "up")) }
                text(proxy, "down")?.let { out.put("down_mbps", parseMbps(it, "down")) }
                addTls(out, proxy, required = true)
            }
            "tuic" -> {
                out.put("type", "tuic")
                    .put("uuid", requiredText(proxy, "uuid"))
                    .put("password", requiredText(proxy, "password"))
                text(proxy, "congestion-controller", "congestion_control")?.let { out.put("congestion_control", it) }
                text(proxy, "udp-relay-mode", "udp_relay_mode")?.let { out.put("udp_relay_mode", it) }
                bool(proxy, "reduce-rtt", "zero-rtt-handshake")?.let { out.put("zero_rtt_handshake", it) }
                addTls(out, proxy, required = true)
            }
            "hysteria" -> {
                out.put("type", "hysteria")
                text(proxy, "auth", "auth-str", "auth_str")?.let { out.put("auth_str", it) }
                text(proxy, "up", "up-mbps")?.let { out.put("up_mbps", parseMbps(it, "up")) }
                text(proxy, "down", "down-mbps")?.let { out.put("down_mbps", parseMbps(it, "down")) }
                text(proxy, "obfs")?.let { out.put("obfs", it) }
                addTls(out, proxy, required = true)
            }
            "ssh" -> {
                out.put("type", "ssh")
                text(proxy, "user", "username")?.let { out.put("user", it) }
                text(proxy, "password")?.let { out.put("password", it) }
                text(proxy, "private-key", "private_key")?.let { out.put("private_key", it) }
                text(proxy, "private-key-passphrase")?.let { out.put("private_key_passphrase", it) }
                text(proxy, "host-key")?.let { out.put("host_key", JSONArray().put(it)) }
            }
            "wireguard" -> {
                val privateKey = requiredText(proxy, "private-key", "private_key")
                val publicKey = requiredText(proxy, "public-key", "public_key")
                val addresses = listOfNotNull(text(proxy, "ip"), text(proxy, "ipv6"))
                require(addresses.isNotEmpty()) { "Clash WireGuard proxy has no interface address" }
                val peer = JSONObject()
                    .put("address", server).put("port", port).put("public_key", publicKey)
                    .put("allowed_ips", JSONArray(listOf("0.0.0.0/0", "::/0")))
                text(proxy, "pre-shared-key", "pre_shared_key")?.let { peer.put("pre_shared_key", it) }
                number(proxy, "persistent-keepalive", "persistent_keepalive")?.let {
                    peer.put("persistent_keepalive_interval", it)
                }
                val reservedValue = proxy.entries.firstOrNull { it.key?.toString()?.equals("reserved", true) == true }?.value
                if (reservedValue != null) {
                    val bytes = when (reservedValue) {
                        is List<*> -> reservedValue.map { it?.toString()?.toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid WireGuard reserved byte") }
                        else -> reservedValue.toString().split(',').map { it.trim().toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid WireGuard reserved byte") }
                    }
                    require(bytes.size == 3 && bytes.all { it in 0..255 }) { "WireGuard reserved must contain three bytes" }
                    peer.put("reserved", JSONArray(bytes))
                }
                val endpoint = JSONObject()
                    .put("type", "wireguard").put("tag", tag)
                    .put("address", JSONArray(addresses))
                    .put("private_key", privateKey)
                    .put("peers", JSONArray().put(peer))
                number(proxy, "mtu")?.let { endpoint.put("mtu", it) }
                return "endpoint" to endpoint
            }
            else -> throw IllegalArgumentException("Unsupported Clash proxy type '$type'")
        }
        return "outbound" to out
    }

    private fun addTls(out: JSONObject, proxy: Map<*, *>, required: Boolean = false, allowReality: Boolean = false) {
        val reality = proxy["reality-opts"] as? Map<*, *>
        val enabled = required || bool(proxy, "tls") == true || reality != null
        if (!enabled) return
        val tls = JSONObject().put("enabled", true)
        text(proxy, "servername", "server-name", "sni")?.let { tls.put("server_name", it) }
            ?: out.optString("server").takeIf { it.isNotBlank() }?.let { tls.put("server_name", it) }
        if (bool(proxy, "skip-cert-verify", "allow-insecure") == true) tls.put("insecure", true)
        stringList(proxy, "alpn")?.let { tls.put("alpn", JSONArray(it)) }
        text(proxy, "client-fingerprint")?.let { tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it)) }
        if (reality != null) {
            require(allowReality) { "Reality is only mapped for VLESS" }
            val publicKey = text(reality, "public-key", "public_key")
                ?: throw IllegalArgumentException("VLESS Reality config has no public key")
            val shortId = text(reality, "short-id", "short_id").orEmpty()
            tls.put("reality", JSONObject().put("enabled", true).put("public_key", publicKey).put("short_id", shortId))
        }
        out.put("tls", tls)
    }

    private fun addTransport(out: JSONObject, proxy: Map<*, *>) {
        val network = text(proxy, "network")?.lowercase() ?: return
        when (network) {
            "tcp", "raw" -> Unit
            "ws", "websocket" -> {
                val opts = proxy["ws-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val transport = JSONObject().put("type", "ws")
                text(opts, "path")?.let { transport.put("path", it) }
                val headers = opts["headers"] as? Map<*, *>
                text(headers ?: emptyMap<Any, Any>(), "Host", "host")?.let {
                    transport.put("headers", JSONObject().put("Host", it))
                }
                out.put("transport", transport)
            }
            "grpc" -> {
                val opts = proxy["grpc-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val transport = JSONObject().put("type", "grpc")
                text(opts, "grpc-service-name", "service-name", "service_name")?.let {
                    transport.put("service_name", it)
                }
                text(opts, "authority")?.let { transport.put("authority", it) }
                out.put("transport", transport)
            }
            "h2", "http" -> {
                val opts = proxy["h2-opts"] as? Map<*, *> ?: proxy["http-opts"] as? Map<*, *>
                    ?: emptyMap<Any, Any>()
                val transport = JSONObject().put("type", "http")
                text(opts, "path")?.let { raw ->
                    val path = if (raw.startsWith("[")) {
                        runCatching { (safeYaml().load<Any?>(raw) as? List<*>)?.firstOrNull()?.toString() }.getOrNull() ?: raw
                    } else raw
                    transport.put("path", path)
                }
                val hosts = opts["host"] as? List<*> ?: emptyList<Any>()
                if (hosts.isNotEmpty()) transport.put("host", JSONArray(hosts))
                out.put("transport", transport)
            }
            "httpupgrade" -> {
                val opts = proxy["http-upgrade-opts"] as? Map<*, *> ?: emptyMap<Any, Any>()
                val transport = JSONObject().put("type", "httpupgrade")
                text(opts, "path")?.let { transport.put("path", it) }
                text(opts, "host")?.let { transport.put("headers", JSONObject().put("Host", it)) }
                out.put("transport", transport)
            }
            else -> throw IllegalArgumentException("Unsupported Clash transport '$network'")
        }
    }

    private fun stringList(map: Map<*, *>, key: String): List<String>? {
        val value = map.entries.firstOrNull { it.key?.toString()?.equals(key, true) == true }?.value ?: return null
        val items = when (value) {
            is List<*> -> value.mapNotNull { it?.toString() }
            else -> value.toString().split(',')
        }.map { it.trim() }.filter { it.isNotEmpty() }
        return items.ifEmpty { null }
    }

    private fun parseMbps(value: String, field: String): Int {
        val normalized = value.trim().lowercase()
            .removeSuffix("mbps").removeSuffix("mbit").removeSuffix("m")
            .trim()
        return normalized.toIntOrNull()?.takeIf { it > 0 }
            ?: throw IllegalArgumentException("Invalid Hysteria $field rate")
    }

    private fun safeYaml(): Yaml = Yaml(SafeConstructor(LoaderOptions()))

    private fun requiredText(map: Map<*, *>, vararg keys: String): String =
        text(map, *keys)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing required Clash field ${keys.first()}")

    private fun text(map: Map<*, *>, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> map.entries.firstOrNull { it.key?.toString()?.equals(key, true) == true }?.value?.toString() }

    private fun number(map: Map<*, *>, vararg keys: String): Int? =
        text(map, *keys)?.toIntOrNull()

    private fun bool(map: Map<*, *>, vararg keys: String): Boolean? =
        text(map, *keys)?.let {
            when (it.lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> throw IllegalArgumentException("Invalid Clash boolean field ${keys.first()}")
            }
        }
}
