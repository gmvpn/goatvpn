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
            "rule-providers", "proxy-providers", "dns", "tun",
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
            require(name !in nameToTag) { "Duplicate Clash proxy name: $name" }
            val type = text(proxy, "type")?.lowercase()
                ?: throw IllegalArgumentException("Clash proxy '$name' has no type")
            val tag = "clash-$index"
            val built = buildProxy(proxy, type, tag)
            if (built.first == "endpoint") endpoints.put(built.second) else outbounds.put(built.second)
            nameToTag[name] = tag
        }

        data class GroupDefinition(
            val name: String,
            val tag: String,
            val source: Map<*, *>,
            val members: List<*>
        )
        val rawGroups = when (val value = root["proxy-groups"]) {
            null -> emptyList<Any>()
            is List<*> -> value
            else -> throw IllegalArgumentException("Clash proxy-groups must be a list")
        }
        val groupTags = linkedMapOf<String, String>()
        val groupDefinitions = mutableListOf<GroupDefinition>()
        rawGroups.forEachIndexed { index, value ->
            val group = value as? Map<*, *> ?: throw IllegalArgumentException("Invalid Clash proxy-group entry")
            val name = text(group, "name") ?: "group-$index"
            require(name !in nameToTag && name !in groupTags) { "Duplicate Clash proxy-group name: $name" }
            val groupType = text(group, "type")?.lowercase()
            if (groupType !in setOf("select", "selector")) {
                throw IllegalArgumentException("Unsupported Clash proxy-group type: " + (groupType ?: "missing"))
            }
            val members = group["proxies"] as? List<*>
                ?: throw IllegalArgumentException("Clash proxy-group '${name}' has no members")
            require(members.isNotEmpty()) { "Clash proxy-group '${name}' has no members" }
            val tag = "gm-probe-clash-group-$index"
            groupTags[name] = tag
            groupDefinitions += GroupDefinition(name, tag, group, members)
        }

        val directTag = "clash-direct"
        val blockTag = "clash-block"
        var directNeeded = false
        var blockNeeded = false
        fun resolveMember(rawName: Any?): String {
            val name = rawName?.toString() ?: throw IllegalArgumentException("Null Clash group member")
            nameToTag[name]?.let { return it }
            groupTags[name]?.let { return it }
            return when (name.uppercase()) {
                "DIRECT" -> { directNeeded = true; directTag }
                "REJECT", "REJECT-DROP", "BLOCK" -> { blockNeeded = true; blockTag }
                else -> throw IllegalArgumentException("Unsupported or unresolved Clash group/rule member: $name")
            }
        }

        val groupOutbounds = JSONArray()
        val referencedGroups = linkedSetOf<String>()
        groupDefinitions.forEach { group ->
            val members = group.members.map(::resolveMember).distinct()
            group.members.mapNotNull { it?.toString() }.filter { it in groupTags }.forEach { referencedGroups.add(it) }
            val selectedName = text(group.source, "selected")
            val defaultTag = if (selectedName != null) resolveMember(selectedName) else members.first()
            require(defaultTag in members) {
                "Clash proxy-group '${group.name}' selected member is not in its member list"
            }
            groupOutbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", group.tag)
                    .put("outbounds", JSONArray(members))
                    .put("default", defaultTag)
            )
        }

        val selectedTag: String
        if (groupDefinitions.isNotEmpty()) {
            val membersByName = groupDefinitions.associate { it.name to it.members }
            val visiting = linkedSetOf<String>()
            val visited = linkedSetOf<String>()
            fun visitGroup(name: String) {
                require(name !in visiting) { "Clash proxy-group cycle detected at: $name" }
                if (name in visited) return
                visiting.add(name)
                membersByName[name].orEmpty().forEach { member ->
                    val nested = member?.toString()
                    if (nested != null && nested in membersByName) visitGroup(nested)
                }
                visiting.remove(name)
                visited.add(name)
            }
            membersByName.keys.forEach(::visitGroup)

            val roots = groupDefinitions.filter { it.name !in referencedGroups }
            require(roots.size == 1) {
                "Clash proxy-groups must form one rooted selector graph"
            }
            selectedTag = roots.single().tag
        } else {
            val members = nameToTag.values.toList()
            require(members.isNotEmpty()) { "Clash config has no supported proxy entries" }
            selectedTag = "gm-probe-clash-selector"
            groupOutbounds.put(
                JSONObject()
                    .put("type", "selector")
                    .put("tag", selectedTag)
                    .put("outbounds", JSONArray(members))
                    .put("default", members.first())
            )
        }

        val routeRules = JSONArray()
        var finalRouteOverride: String? = null
        val rawRules = when (val value = root["rules"]) {
            null -> emptyList<Any>()
            is List<*> -> value
            else -> throw IllegalArgumentException("Clash rules must be a list")
        }
        rawRules.forEachIndexed { ruleIndex, rawRule ->
            val ruleText = rawRule?.toString() ?: throw IllegalArgumentException("Invalid Clash rule at index $ruleIndex")
            val parts = ruleText.split(',').map { it.trim() }
            val kind = parts.firstOrNull()?.uppercase().orEmpty()
            if (kind in setOf("MATCH", "FINAL")) {
                require(parts.size == 2 && ruleIndex == rawRules.lastIndex) {
                    "Clash MATCH/FINAL must be the final two-field rule"
                }
                finalRouteOverride = resolveMember(parts[1])
                return@forEachIndexed
            }
            require(parts.size >= 3) { "Invalid Clash rule at index $ruleIndex" }
            val ipRule = kind in setOf("IP-CIDR", "IP-CIDR6", "SRC-IP-CIDR")
            if (!ipRule) require(parts.size == 3) { "Unsupported Clash rule option: $ruleText" }
            val targetIndex = if (ipRule) 2 else parts.lastIndex
            val target = resolveMember(parts[targetIndex])
            val value = parts[1]
            val field = when (kind) {
                "DOMAIN" -> "domain"
                "DOMAIN-SUFFIX" -> "domain_suffix"
                "DOMAIN-KEYWORD" -> "domain_keyword"
                "IP-CIDR", "IP-CIDR6" -> "ip_cidr"
                "SRC-IP-CIDR" -> "source_ip_cidr"
                "NETWORK" -> "network"
                "DST-PORT" -> "port"
                "SRC-PORT" -> "source_port"
                else -> throw IllegalArgumentException("Unsupported Clash rule type: $kind")
            }
            val values: JSONArray
            if (field == "port" || field == "source_port") {
                val port = value.toIntOrNull()?.takeIf { it in 1..65535 }
                    ?: throw IllegalArgumentException("Unsupported Clash port rule: $ruleText")
                values = JSONArray().put(port)
            } else {
                if (ipRule) {
                    val flags = parts.drop(3)
                    require(flags.all { it.equals("no-resolve", true) }) {
                        "Unsupported Clash IP rule option: $ruleText"
                    }
                }
                values = JSONArray().put(value)
            }
            routeRules.put(
                JSONObject()
                    .put("action", "route")
                    .put("outbound", target)
                    .put(field, values)
            )
        }

        val finalTag = finalRouteOverride ?: selectedTag
        if (directNeeded) outbounds.put(JSONObject().put("type", "direct").put("tag", directTag))
        if (blockNeeded) outbounds.put(JSONObject().put("type", "block").put("tag", blockTag))

        val orderedOutbounds = groupOutbounds
        for (index in 0 until outbounds.length()) orderedOutbounds.put(outbounds.get(index))
        val route = JSONObject().put("final", finalTag)
        if (routeRules.length() > 0) route.put("rules", routeRules)
        val config = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
            .put("outbounds", orderedOutbounds)
            .put("route", route)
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
