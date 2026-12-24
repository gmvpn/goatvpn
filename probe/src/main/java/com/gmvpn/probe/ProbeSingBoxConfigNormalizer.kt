package com.gmvpn.probe

import android.net.Network
import com.gmvpn.engine.SingBoxDnsNormalizer
import com.gmvpn.engine.PhysicalDnsResolver
import com.gmvpn.engine.NativeOutboundRoutingPolicy

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

/**
 * Converts imported sing-box documents into an isolated Probe-only SOCKS path.
 * Probe itself is already bound to the verified cellular Network, so native
 * outbound sockets must use that process-bound default route rather than
 * trying to discover or bind an interface independently.
 */
internal object ProbeSingBoxConfigNormalizer {
    /** Prefer the profile's declared route.final before falling back to outbound order. */
    internal fun preferredFinalTag(config: JSONObject): String? =
        config.optJSONObject("route")?.optString("final")?.trim()?.takeIf { it.isNotEmpty() }

    fun prepare(
        config: JSONObject,
        finalTag: String,
        socksPort: Int,
        cellularDnsServers: List<String> = emptyList(),
        network: Network? = null
    ): SingBoxDnsNormalizer.ProxyHostPinResult? {
        require(finalTag.isNotBlank()) { "Probe proxy outbound tag is empty" }
        require(socksPort in 1..65535) { "Invalid Probe SOCKS port" }
        val originalInbounds = config.optJSONArray("inbounds") ?: JSONArray()
        require(!config.has("inbounds") || config.optJSONArray("inbounds") != null) {
            "Probe sing-box inbounds must be an array"
        }
        val originalInboundTags = buildSet {
            for (index in 0 until originalInbounds.length()) {
                originalInbounds.optJSONObject(index)?.optString("tag")
                    ?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
        val endpoints = config.optJSONArray("endpoints") ?: JSONArray()
        val outboundTags = mutableSetOf<String>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Invalid Probe sing-box outbound at index $index")
            val type = outbound.optString("type").lowercase()
            require(type.isNotBlank()) { "Probe sing-box outbound has no type at index $index" }
            var tag = outbound.optString("tag")
            if (tag.isBlank()) {
                val preferred = if (type in setOf("direct", "block", "dns")) type
                else "gm-probe-outbound-$index"
                tag = preferred
                var suffix = 2
                while (tag in outboundTags) {
                    tag = "$preferred-$suffix"
                    suffix++
                }
                outbound.put("tag", tag)
            }
            require(outboundTags.add(tag)) { "Duplicate Probe sing-box outbound tag: $tag" }
        }
        val endpointTags = mutableSetOf<String>()
        for (index in 0 until endpoints.length()) {
            val endpoint = endpoints.optJSONObject(index)
                ?: throw IllegalArgumentException("Invalid Probe sing-box endpoint at index $index")
            require(endpoint.optString("type").isNotBlank()) {
                "Probe sing-box endpoint has no type at index $index"
            }
            val tag = endpoint.optString("tag").ifBlank { "gm-probe-endpoint-$index" }
            endpoint.put("tag", tag)
            require(tag !in outboundTags) { "Probe endpoint tag collides with outbound tag: $tag" }
            require(endpointTags.add(tag)) { "Duplicate Probe sing-box endpoint tag: $tag" }
        }
        NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds, endpointTags)
        val requestedFinalIsOutbound = (0 until outbounds.length()).any {
            outbounds.optJSONObject(it)?.optString("tag") == finalTag
        }
        val requestedFinalIsProxy = requestedFinalIsOutbound &&
            NativeOutboundRoutingPolicy.isSingBoxProxyTag(outbounds, finalTag, endpointTags)
        var effectiveFinalTag = if (requestedFinalIsProxy) finalTag else runCatching {
            NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTags)
        }.getOrNull()
        if (effectiveFinalTag == null && endpointTags.isNotEmpty()) {
            val hasDirect = (0 until outbounds.length()).any {
                outbounds.optJSONObject(it)?.optString("type")?.equals("direct", true) == true
            }
            if (!hasDirect) {
                var directTag = "gm-probe-direct"
                var directSuffix = 2
                while (directTag in outboundTags || directTag in endpointTags) {
                    directTag = "gm-probe-direct-$directSuffix"
                    directSuffix++
                }
                outbounds.put(JSONObject().put("type", "direct").put("tag", directTag))
                outboundTags.add(directTag)
            }
            var selectorTag = "gm-probe-endpoint-selector"
            var suffix = 2
            while ((0 until outbounds.length()).any {
                    outbounds.optJSONObject(it)?.optString("tag") == selectorTag
                }
            ) {
                selectorTag = "gm-probe-endpoint-selector-$suffix"
                suffix++
            }
            outbounds.put(JSONObject()
                .put("type", "selector")
                .put("tag", selectorTag)
                .put("outbounds", JSONArray().also { tags -> endpointTags.forEach { tags.put(it) } })
                .put("default", endpointTags.first()))
            NativeOutboundRoutingPolicy.normalizeSingBoxProxyGroups(outbounds, endpointTags)
            effectiveFinalTag = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds, endpointTags)
        }
        val selectedFinalTag = effectiveFinalTag?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException(
                "Probe selected outbound tag does not exist or is not proxy-capable: $finalTag"
            )
        config.put("outbounds", outbounds)
        if (endpoints.length() > 0) config.put("endpoints", endpoints)

        val pinResult = network?.let { physicalNetwork ->
            SingBoxDnsNormalizer.pinProxyHostnames(
                config,
                selectedTag = selectedFinalTag,
                ipFamily = "IPV4"
            ) { hostname, family ->
                PhysicalDnsResolver.resolve(hostname, family, physicalNetwork).addresses
            }
        }

        var probeInboundTag = "gm-probe-socks"
        var inboundSuffix = 2
        while (probeInboundTag in outboundTags || probeInboundTag in endpointTags) {
            probeInboundTag = "gm-probe-socks-$inboundSuffix"
            inboundSuffix++
        }
        config.put("inbounds", JSONArray().put(
            JSONObject()
                .put("type", "socks")
                .put("tag", probeInboundTag)
                .put("listen", "127.0.0.1")
                .put("listen_port", socksPort)
        ))

        val route = config.optJSONObject("route") ?: JSONObject()
        remapInboundMatchers(route.optJSONArray("rules"), originalInboundTags, probeInboundTag)
        remapInboundMatchers(
            config.optJSONObject("dns")?.optJSONArray("rules"),
            originalInboundTags,
            probeInboundTag
        )
        val originalRules = route.optJSONArray("rules") ?: JSONArray()
        val probeRule = JSONObject()
            .put("inbound", JSONArray().put(probeInboundTag))
            .put("action", "route")
            .put("outbound", selectedFinalTag)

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
        val currentFinalIsOutbound = (0 until outbounds.length()).any {
            outbounds.optJSONObject(it)?.optString("tag") == currentFinal
        }
        val currentFinalIsProxy = currentFinalIsOutbound &&
            NativeOutboundRoutingPolicy.isSingBoxProxyTag(outbounds, currentFinal, endpointTags)
        if (!currentFinalIsProxy) route.put("final", selectedFinalTag)

        // Probe's process is already bound to the verified direct Network.
        // sing-box interface auto-detection is unnecessary here and can select
        // a different interface or fail in the isolated test environment.
        route.put("auto_detect_interface", false)
        config.put("route", route)

        SingBoxDnsNormalizer.migrateLegacyDnsServers(config)
        configureCellularDns(config, cellularDnsServers, selectedFinalTag)

        // Preserve explicit direct DNS detours from the imported profile.
        val explicitDnsDetours = buildMap {
            val importedServers = config.optJSONObject("dns")?.optJSONArray("servers") ?: JSONArray()
            val directOutboundTags = buildSet {
                for (index in 0 until outbounds.length()) {
                    val outbound = outbounds.optJSONObject(index) ?: continue
                    if (outbound.optString("type").equals("direct", true)) {
                        outbound.optString("tag").takeIf(String::isNotBlank)?.let(::add)
                    }
                }
            }
            for (index in 0 until importedServers.length()) {
                val server = importedServers.optJSONObject(index) ?: continue
                val tag = server.optString("tag")
                val detour = server.optString("detour")
                if (tag.isNotBlank() && detour in directOutboundTags) put(tag, detour)
            }
        }

        val bootstrapHost = selectUsableCellularDnsAddress(cellularDnsServers)
        val bootstrapEndpoint = bootstrapHost?.let {
            if (it.contains(":")) "[$it]:53" else "$it:53"
        }
        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = selectedFinalTag,
            addRemoteDnsWhenMissing = true,
            bootstrapDnsEndpoint = bootstrapEndpoint,
            ensureDnsHijack = false,
            ipFamily = "IPV4",
            dnsInboundTag = probeInboundTag
        )
        val normalizedServers = config.optJSONObject("dns")?.optJSONArray("servers") ?: JSONArray()
        for (index in 0 until normalizedServers.length()) {
            val server = normalizedServers.optJSONObject(index) ?: continue
            explicitDnsDetours[server.optString("tag")]?.let { server.put("detour", it) }
        }
        return pinResult
    }

    private fun remapInboundMatchers(
        rules: JSONArray?,
        originalInboundTags: Set<String>,
        replacementTag: String
    ) {
        if (rules == null || originalInboundTags.isEmpty()) return
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index)
                ?: throw IllegalArgumentException("Invalid Probe sing-box rule at index $index")
            when (val raw = rule.opt("inbound")) {
                is String -> if (raw in originalInboundTags) rule.put("inbound", replacementTag)
                is JSONArray -> {
                    val mapped = JSONArray()
                    for (tagIndex in 0 until raw.length()) {
                        val tag = raw.optString(tagIndex)
                        val replacement = if (tag in originalInboundTags) replacementTag else tag
                        if ((0 until mapped.length()).none { mapped.optString(it) == replacement }) {
                            mapped.put(replacement)
                        }
                    }
                    rule.put("inbound", mapped)
                }
                null, JSONObject.NULL -> Unit
                else -> throw IllegalArgumentException("Invalid Probe sing-box inbound matcher")
            }
        }
    }

    /**
     * Native Go DNS on Android can inherit a loopback resolver (for example
     * [::1]:53) which is not listening inside the Probe process. Pin sing-box
     * bootstrap DNS to the DNS server advertised by the already-selected
     * cellular Network. sing-box uses its implicit direct dialer for DNS
     * bootstrap here; an explicit detour to an empty direct outbound is invalid.
     */
    private fun configureCellularDns(
        config: JSONObject,
        cellularDnsServers: List<String>,
        remoteDnsDetour: String
    ) {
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
            val wasDefault = dns.optString("final") == server.optString("tag")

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
            // The replacement is the physical cellular bootstrap resolver. A
            // profile's previous detour/domain_resolver may point back through the
            // proxy (or to a now-invalid tag), creating a bootstrap loop or startup
            // validation failure. Physical bootstrap DNS must use the process-bound
            // cellular route directly.
            server.remove("detour")
            server.remove("domain_resolver")
            server.remove("tls")
            server.remove("path")
            server.remove("headers")
            server.remove("client_subnet")
            if (wasDefault) dns.remove("final")
        }

        // The cellular resolver is bootstrap-only. Probe's remote default is
        // encrypted DoH routed through the selected proxy.
        val hasProxyRoutedDns = (0 until servers.length()).any { index ->
            val server = servers.optJSONObject(index) ?: return@any false
            server.optString("type") in setOf("udp", "tcp", "tls", "https", "quic", "h3") &&
                server.optString("detour") == remoteDnsDetour
        }
        if (dnsAddress != null && !hasProxyRoutedDns) {
            val existingTags = buildSet {
                for (index in 0 until servers.length()) {
                    servers.optJSONObject(index)?.optString("tag")
                        ?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
            var tag = SingBoxDnsNormalizer.REMOTE_TAG
            var suffix = 2
            while (tag in existingTags) {
                tag = "${SingBoxDnsNormalizer.REMOTE_TAG}-$suffix"
                suffix++
            }
            servers.put(JSONObject()
                .put("type", "https")
                .put("tag", tag)
                .put("server", "1.1.1.1")
                .put("server_port", 443)
                .put("path", "/dns-query")
                .put("tls", JSONObject().put("enabled", true).put("server_name", "cloudflare-dns.com"))
                .put("detour", remoteDnsDetour))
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
        if (host.equals("localhost", ignoreCase = true)) return true
        val ipv4Parts = host.split(".")
        val looksLikeIpv4 = ipv4Parts.size == 4 && ipv4Parts.all { it.toIntOrNull()?.let { part -> part in 0..255 } == true }
        if (!looksLikeIpv4 && !host.contains(":")) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isMulticastAddress || address.isLinkLocalAddress
    }

}
