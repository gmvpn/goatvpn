package com.gmvpn.probe

import com.gmvpn.engine.SingBoxDnsNormalizer

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Converts imported sing-box documents into an isolated Probe-only SOCKS path.
 * Probe itself is already bound to the verified cellular Network, so native
 * outbound sockets must use that process-bound default route rather than
 * trying to discover or bind an interface independently.
 */
internal object ProbeSingBoxConfigNormalizer {
    fun prepare(config: JSONObject, finalTag: String, socksPort: Int, cellularDnsServers: List<String> = emptyList()) {
        require(finalTag.isNotBlank()) { "Probe proxy outbound tag is empty" }
        require(socksPort in 1..65535) { "Invalid Probe SOCKS port" }

        config.put("inbounds", JSONArray().put(
            JSONObject()
                .put("type", "socks")
                .put("tag", "gm-probe-socks")
                .put("listen", "127.0.0.1")
                .put("listen_port", socksPort)
        ))

        val route = config.optJSONObject("route") ?: JSONObject()
        val originalRules = route.optJSONArray("rules") ?: JSONArray()
        val probeRule = JSONObject()
            .put("inbound", JSONArray().put("gm-probe-socks"))
            .put("action", "route")
            .put("outbound", finalTag)

        // JSONArray.put(index, value) replaces an existing element on Android;
        // it does not insert. Build a new array to truly prepend the Probe rule
        // without silently deleting the user's first route rule.
        val rules = JSONArray().put(probeRule)
        for (index in 0 until originalRules.length()) {
            val rule = originalRules.opt(index)
            if (rule != null && rule !== JSONObject.NULL) rules.put(rule)
        }
        route.put("rules", rules)
        if (route.optString("final").isBlank()) route.put("final", finalTag)

        // Probe's process is already bound to the verified IranCell Network.
        // sing-box interface auto-detection is unnecessary here and can select
        // a different interface or fail in the isolated test environment.
        route.put("auto_detect_interface", false)
        config.put("route", route)

        migrateLegacyHttpsDns(config)
        configureCellularDns(config, cellularDnsServers)

        val bootstrapHost = cellularDnsServers.firstOrNull { !it.contains(":") }
            ?: cellularDnsServers.firstOrNull()
        val bootstrapEndpoint = bootstrapHost?.let {
            if (it.contains(":")) "[$it]:53" else "$it:53"
        }
        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = finalTag,
            bootstrapDnsEndpoint = bootstrapEndpoint,
            ensureDnsHijack = false
        )
    }

    /**
     * Native Go DNS on Android can inherit a loopback resolver (for example
     * [::1]:53) which is not listening inside the Probe process. Pin sing-box
     * bootstrap DNS to the DNS server advertised by the already-selected
     * cellular Network. sing-box uses its implicit direct dialer for DNS
     * bootstrap here; an explicit detour to an empty direct outbound is invalid.
     */
    private fun configureCellularDns(config: JSONObject, cellularDnsServers: List<String>) {
        // Prefer IPv4 where the cellular network advertises both families; it
        // avoids a dead IPv6-only resolver on IPv4-only mobile APNs.
        val dnsAddress = cellularDnsServers.firstOrNull { !it.contains(":") }
            ?: cellularDnsServers.firstOrNull { it.isNotBlank() }
            ?: return
        val dns = config.optJSONObject("dns") ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()

        fun isLoopback(hostValue: String): Boolean {
            val host = hostValue.trim().removePrefix("[").removeSuffix("]").lowercase()
            return host == "localhost" || host == "::1" ||
                host == "0:0:0:0:0:0:0:1" || host.startsWith("127.") ||
                host == "0.0.0.0"
        }

        // Rewrite local/loopback entries in place so any existing DNS rules
        // that reference their tags continue to work.
        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            if (server.optString("type").equals("local", ignoreCase = true) ||
                isLoopback(server.optString("server"))) {
                server.put("type", "udp")
                server.put("server", dnsAddress)
                server.put("server_port", 53)
                server.remove("tls")
                server.remove("path")
                server.remove("headers")
                server.remove("client_subnet")
            }
        }

        val finalTag = dns.optString("final")
        val finalServer = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == finalTag }
        if (finalTag.isBlank() || finalServer == null) {
            val tag = "gm-probe-cellular-dns"
            val existing = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
                .firstOrNull { it.optString("tag") == tag }
            val server = existing ?: JSONObject().also { servers.put(it) }
            server.put("type", "udp")
            server.put("tag", tag)
            server.put("server", dnsAddress)
            server.put("server_port", 53)
            server.remove("tls")
            server.remove("path")
            server.remove("headers")
            server.remove("client_subnet")
            dns.put("final", tag)
        }
        dns.put("servers", servers)
        config.put("dns", dns)
    }

    private fun migrateLegacyHttpsDns(config: JSONObject) {
        val servers = config.optJSONObject("dns")?.optJSONArray("servers") ?: return
        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            val address = server.optString("address")
            if (!address.startsWith("https://", ignoreCase = true)) continue
            val uri = runCatching { URI(address) }.getOrNull() ?: continue
            val host = uri.host ?: continue

            val tls = server.optJSONObject("tls") ?: JSONObject()
            tls.put("enabled", true)
            if (tls.optString("server_name").isBlank()) {
                val serverName = when (host.lowercase()) {
                    "1.1.1.1", "1.0.0.1" -> "cloudflare-dns.com"
                    "8.8.8.8", "8.8.4.4" -> "dns.google"
                    else -> if (host.any { it.isLetter() }) host else ""
                }
                if (serverName.isNotBlank()) tls.put("server_name", serverName)
            }

            val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/dns-query"
            val fullPath = path + (uri.rawQuery?.let { "?$it" } ?: "")
            server.remove("address")
            server.put("type", "https")
            server.put("server", host)
            server.put("server_port", uri.port.takeIf { it in 1..65535 } ?: 443)
            server.put("path", fullPath)
            server.put("tls", tls)
        }
    }
}
