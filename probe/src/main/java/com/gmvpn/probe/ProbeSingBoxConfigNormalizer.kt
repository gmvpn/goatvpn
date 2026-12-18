package com.gmvpn.probe

import com.gmvpn.engine.SingBoxDnsNormalizer

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.Inet4Address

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
        val availableTags = buildSet {
            val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
            for (index in 0 until outbounds.length()) {
                outbounds.optJSONObject(index)?.optString("tag")?.takeIf(String::isNotBlank)?.let(::add)
            }
            val endpoints = config.optJSONArray("endpoints") ?: JSONArray()
            for (index in 0 until endpoints.length()) {
                endpoints.optJSONObject(index)?.optString("tag")?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        require(finalTag in availableTags) { "Probe selected outbound tag does not exist: $finalTag" }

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
        val currentFinal = route.optString("final")
        if (currentFinal.isBlank() || currentFinal !in availableTags) route.put("final", finalTag)

        // Probe's process is already bound to the verified IranCell Network.
        // sing-box interface auto-detection is unnecessary here and can select
        // a different interface or fail in the isolated test environment.
        route.put("auto_detect_interface", false)
        config.put("route", route)

        SingBoxDnsNormalizer.migrateLegacyDnsServers(config)
        configureCellularDns(config, cellularDnsServers)

        val bootstrapHost = selectUsableCellularDnsAddress(cellularDnsServers)
        val bootstrapEndpoint = bootstrapHost?.let {
            if (it.contains(":")) "[$it]:53" else "$it:53"
        }
        val dnsServerCount = config.optJSONObject("dns")?.optJSONArray("servers")?.length() ?: 0
        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = finalTag,
            addRemoteDnsWhenMissing = dnsServerCount == 0,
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
        // Never feed loopback, wildcard, multicast or link-local addresses back
        // into the isolated Go resolver. Some Android ROMs advertise 127.0.0.1
        // or ::1 in LinkProperties even though no resolver listens in this process.
        val dnsAddress = selectUsableCellularDnsAddress(cellularDnsServers)
        val dns = config.optJSONObject("dns") ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()

        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            val type = server.optString("type")
            val host = server.optString("server")
            val replace = type.equals("local", ignoreCase = true) || isUnusableDnsAddress(host)
            if (!replace) continue

            if (dnsAddress != null) {
                server.put("type", "udp")
                server.put("server", dnsAddress)
                server.put("server_port", 53)
            } else {
                // Fall back to the Android resolver instead of retaining a
                // known-dead loopback address when no physical DNS is exposed.
                server.put("type", "local")
                server.put("prefer_go", true)
                server.remove("server")
                server.remove("server_port")
            }
            server.remove("tls")
            server.remove("path")
            server.remove("headers")
            server.remove("client_subnet")
        }

        val finalTag = dns.optString("final")
        val finalServer = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == finalTag }
        if ((finalTag.isBlank() || finalServer == null) && dnsAddress != null) {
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

    private fun selectUsableCellularDnsAddress(values: List<String>): String? {
        val usable = values.mapNotNull { raw ->
            val host = raw.trim().removePrefix("[").substringBefore("]").substringBefore("%")
            if (host.isBlank()) return@mapNotNull null
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return@mapNotNull null
            if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isMulticastAddress || address.isLinkLocalAddress
            ) return@mapNotNull null
            address.hostAddress?.substringBefore("%")
        }.distinct()
        return usable.firstOrNull { it.contains(".") } ?: usable.firstOrNull()
    }

    private fun isUnusableDnsAddress(value: String): Boolean {
        val host = value.trim().removePrefix("[").substringBefore("]").substringBefore("%")
        if (host.isBlank()) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isMulticastAddress || address.isLinkLocalAddress
    }

}
