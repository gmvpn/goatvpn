package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * Normalizes sing-box DNS bootstrap and legacy DNS-server syntax before a
 * config is handed to libbox 1.14.x.
 *
 * The bootstrap resolver is deliberately local/direct: a proxy hostname must
 * be resolvable before the proxy outbound can carry remote DNS traffic.
 */
object SingBoxDnsNormalizer {
    const val BOOTSTRAP_TAG = "gm-bootstrap-dns"
    const val REMOTE_TAG = "gm-remote-dns"

    /**
     * Converts legacy DNS server entries before platform-specific local/loopback
     * DNS rewriting. This phase deliberately does not inject bootstrap servers.
     */
    fun migrateLegacyDnsServers(config: JSONObject) {
        val dns = config.optJSONObject("dns") ?: return
        val servers = dns.optJSONArray("servers") ?: return
        migrateLegacyServers(servers)
        migrateLegacyFakeIp(dns, servers)
        dns.put("servers", servers)
    }

    data class ProxyHostPinResult(
        val resolvedHostCount: Int,
        val pinnedAddressCount: Int,
        val ipv4AddressCount: Int = 0,
        val ipv6AddressCount: Int = 0
    )

    /**
     * Pin only proxy outbounds reachable from the selected route/groups and
     * explicit route rules. This prevents a carrier DNS-injection answer from
     * being used to reach a proxy server before remote DoH can be established.
     */
    fun pinProxyHostnames(
        config: JSONObject,
        selectedTag: String,
        ipFamily: String = "AUTO",
        resolveHost: (String, String) -> List<InetAddress>
    ): ProxyHostPinResult {
        val family = ipFamily.uppercase()
        require(family in setOf("AUTO", "IPV4", "IPV6")) {
            "Unsupported sing-box IP family: $ipFamily"
        }
        val outbounds = config.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Sing-box config has no outbounds")
        val endpoints = config.optJSONArray("endpoints") ?: JSONArray()
        val outboundByTag = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it) }
            .mapNotNull { item -> item.optString("tag").takeIf(String::isNotBlank)?.let { it to item } }
            .toMap()
        val endpointByTag = (0 until endpoints.length()).mapNotNull { endpoints.optJSONObject(it) }
            .mapNotNull { item -> item.optString("tag").takeIf(String::isNotBlank)?.let { it to item } }
            .toMap()
        val hostnames = linkedSetOf<String>()
        val visited = mutableSetOf<String>()

        fun collectServer(item: JSONObject) {
            var hasHostnameEndpoint = false
            val rawServer = item.optString("server").trim()
            if (rawServer.isNotBlank()) {
                val host = runCatching { URI(rawServer).host }.getOrNull()
                    ?.takeIf(String::isNotBlank) ?: extractEndpointHost(rawServer)
                if (host.isNotBlank() && !isIpLiteral(host)) {
                    hostnames.add(host)
                    hasHostnameEndpoint = true
                }
            }
            val peers = item.optJSONArray("peers")
            if (peers != null) {
                for (index in 0 until peers.length()) {
                    val peer = peers.optJSONObject(index) ?: continue
                    val endpoint = peer.optString("server")
                        .ifBlank { peer.optString("endpoint") }
                        .ifBlank { peer.optString("address") }
                    if (endpoint.isBlank()) continue
                    val host = extractEndpointHost(endpoint)
                    if (host.isNotBlank() && !isIpLiteral(host)) {
                        hostnames.add(host)
                        hasHostnameEndpoint = true
                    }
                }
            }

            // sing-box native Happy Eyeballs for the proxy's first hop:
            // IPv4 is preferred and the alternate family starts after 250 ms.
            // Apply only to proxy outbounds/endpoints, never direct or DNS routes.
            if (hasHostnameEndpoint) {
                when (family) {
                    "AUTO", "IPV6" -> item.put("fallback_delay", "250ms")
                }
            }
        }

        fun visit(tag: String) {
            if (tag.isBlank() || !visited.add(tag)) return
            val outbound = outboundByTag[tag]
            if (outbound != null) {
                when (outbound.optString("type").lowercase()) {
                    "selector", "urltest" -> {
                        val members = outbound.optJSONArray("outbounds") ?: JSONArray()
                        for (index in 0 until members.length()) visit(members.optString(index))
                    }
                    "direct", "block", "dns", "loopback" -> Unit
                    else -> collectServer(outbound)
                }
                // A proxy outbound may itself dial through another outbound.
                // Pin every hop in that chain before starting the core; otherwise
                // the first hop is pinned but the detour hostname still needs DNS
                // before the chain can be established.
                outbound.optString("detour").takeIf(String::isNotBlank)?.let(::visit)
                return
            }
            endpointByTag[tag]?.let { endpoint ->
                collectServer(endpoint)
                endpoint.optString("detour").takeIf(String::isNotBlank)?.let(::visit)
            }
        }

        visit(selectedTag)
        val routeRules = config.optJSONObject("route")?.optJSONArray("rules") ?: JSONArray()
        for (index in 0 until routeRules.length()) {
            val rule = routeRules.optJSONObject(index) ?: continue
            when (val raw = rule.opt("outbound")) {
                is String -> visit(raw)
                is JSONArray -> for (memberIndex in 0 until raw.length()) visit(raw.optString(memberIndex))
            }
            rule.optString("outboundTag").takeIf(String::isNotBlank)?.let(::visit)
        }
        val dnsServers = config.optJSONObject("dns")?.optJSONArray("servers") ?: JSONArray()
        for (index in 0 until dnsServers.length()) {
            val server = dnsServers.optJSONObject(index) ?: continue
            val rawServer = server.optString("server").trim()
            if (rawServer.isNotBlank()) {
                val host = runCatching { URI(rawServer).host }.getOrNull()
                    ?.takeIf(String::isNotBlank) ?: extractEndpointHost(rawServer)
                if (host.isNotBlank() && !isIpLiteral(host)) hostnames.add(host)
            }
            server.optString("detour").takeIf(String::isNotBlank)?.let(::visit)
        }
        if (hostnames.isEmpty()) return ProxyHostPinResult(0, 0)

        val dns = config.optJSONObject("dns") ?: JSONObject()
        val hosts = dns.optJSONObject("hosts") ?: JSONObject()
        var pinnedAddressCount = 0
        var ipv4AddressCount = 0
        var ipv6AddressCount = 0
        for (hostname in hostnames) {
            val resolved = resolveHost(hostname, family)
            val usable = resolved.distinctBy { it.hostAddress }
                .filter { address ->
                    val correctFamily = when (family) {
                        "IPV4" -> address is Inet4Address
                        "IPV6", "AUTO" -> address is Inet4Address || address is Inet6Address
                        else -> false
                    }
                    correctFamily && isUsableProxyAddress(address)
                }
                .let { addresses ->
                    when (family) {
                        "AUTO" -> addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
                        "IPV6" -> addresses.sortedBy { if (it is Inet6Address) 0 else 1 }
                        else -> addresses
                    }
                }
            require(usable.isNotEmpty()) {
                "No usable $family address for sing-box proxy hostname: $hostname"
            }
            val values = JSONArray()
            usable.forEach { address ->
                values.put(address.hostAddress?.substringBefore('%') ?: address.hostAddress)
                when (address) {
                    is Inet4Address -> ipv4AddressCount++
                    is Inet6Address -> ipv6AddressCount++
                }
            }
            hosts.put(hostname, values)
            pinnedAddressCount += usable.size
        }
        dns.put("hosts", hosts)
        config.put("dns", dns)
        return ProxyHostPinResult(hostnames.size, pinnedAddressCount, ipv4AddressCount, ipv6AddressCount)
    }

    private fun isUsableProxyAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        if (address is Inet4Address && bytes.size == 4) {
            return !(
                (bytes[0].toInt() and 0xff) == 10 &&
                    (bytes[1].toInt() and 0xff) == 10 &&
                    (bytes[2].toInt() and 0xff) == 34
            )
        }
        if (address is Inet6Address && bytes.size == 16) {
            val prefix = byteArrayOf(
                0x20.toByte(), 0x01.toByte(), 0x41.toByte(), 0x88.toByte(),
                0x00, 0x02, 0x06, 0x00, 0x00, 0x10, 0x00, 0x10, 0x00, 0x34, 0x00
            )
            if (bytes.copyOf(prefix.size).contentEquals(prefix)) return false
        }
        return true
    }

    fun normalize(
        config: JSONObject,
        remoteDnsDetour: String? = null,
        addRemoteDnsWhenMissing: Boolean = false,
        bootstrapDnsEndpoint: String? = null,
        ipFamily: String = "AUTO",
        ensureDnsHijack: Boolean = false,
        dnsInboundTag: String? = null
    ): JSONObject {
        val normalizedIpFamily = ipFamily.uppercase()
        // The core's own lookups (proxy hostnames and DNS upstreams) always
        // retain both A and AAAA, preferring IPv4 by default. Client DNS is a
        // separate policy below: Hiddify defaults clients to IPv4-only unless
        // the user explicitly enables IPv6.
        val domainStrategy = when (normalizedIpFamily) {
            "IPV4", "AUTO" -> "prefer_ipv4"
            "IPV6" -> "prefer_ipv6"
            else -> throw IllegalArgumentException("Unsupported sing-box IP family: $ipFamily")
        }
        if (config.has("outbounds") && config.optJSONArray("outbounds") == null) {
            throw IllegalArgumentException("Invalid sing-box outbounds: expected an array")
        }
        if (config.has("endpoints") && config.optJSONArray("endpoints") == null) {
            throw IllegalArgumentException("Invalid sing-box endpoints: expected an array")
        }
        if (config.has("dns") && config.optJSONObject("dns") == null) {
            throw IllegalArgumentException("Invalid sing-box dns: expected an object")
        }
        if (config.has("route") && config.optJSONObject("route") == null) {
            throw IllegalArgumentException("Invalid sing-box route: expected an object")
        }
        val dns = config.optJSONObject("dns") ?: JSONObject()
        if (dns.has("servers") && dns.optJSONArray("servers") == null) {
            throw IllegalArgumentException("Invalid sing-box dns.servers: expected an array")
        }
        if (dns.has("rules") && dns.optJSONArray("rules") == null) {
            throw IllegalArgumentException("Invalid sing-box dns.rules: expected an array")
        }
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        migrateLegacyServers(servers)
        migrateLegacyFakeIp(dns, servers)
        migrateLegacyRcodeServers(dns, servers)

        val existingTags = mutableSetOf<String>()
        for (i in 0 until servers.length()) {
            val server = servers.optJSONObject(i) ?: continue
            val tag = server.optString("tag")
            if (tag.isBlank()) {
                val generatedTag = uniqueTag("gm-dns-server-${i + 1}", existingTags)
                server.put("tag", generatedTag)
                existingTags.add(generatedTag)
            } else {
                require(existingTags.add(tag)) { "Duplicate sing-box DNS server tag: $tag" }
            }
        }
        val firstUserServerTag = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .firstOrNull()

        val existingLocal = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("type") == "local" && it.optString("tag").isNotBlank() }
        val bootstrapTag = existingLocal?.optString("tag") ?: uniqueTag(BOOTSTRAP_TAG, existingTags)
        if (existingLocal == null) {
            servers.put(
                JSONObject()
                    .put("type", "local")
                    .put("tag", bootstrapTag)
                    .put("prefer_go", true)
            )
        } else if (!existingLocal.has("prefer_go")) {
            existingLocal.put("prefer_go", true)
        }
        existingTags.add(bootstrapTag)

        val directEndpoint = parseDnsEndpoint(bootstrapDnsEndpoint)
        val existingDirect = directEndpoint?.let { endpoint ->
            (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }.firstOrNull { server ->
                server.optString("type") == "udp" &&
                    server.optString("server") == endpoint.first &&
                    server.optInt("server_port", 53) == endpoint.second
            }
        }
        var resolverTag = if (directEndpoint != null) {
            if (existingDirect != null && existingDirect.optString("tag").isNotBlank()) {
                existingDirect.optString("tag")
            } else {
                val directTag = uniqueTag("gm-bootstrap-dns-direct", existingTags)
                servers.put(
                    JSONObject()
                        .put("type", "udp")
                        .put("tag", directTag)
                        .put("server", directEndpoint.first)
                        .put("server_port", directEndpoint.second)
                )
                existingTags.add(directTag)
                directTag
            }
        } else {
            bootstrapTag
        }

        val directEndpointTag = resolverTag.takeIf { directEndpoint != null }

        // If the caller supplies the physical-network bootstrap resolver, replace
        // only resolver references that currently point at an explicitly direct
        // network DNS server. Keep local/custom bootstrap resolvers untouched.
        val configuredResolverReferences = linkedSetOf<String>()
        fun collectResolverReference(value: Any?) {
            when (value) {
                is String -> value.takeIf(String::isNotBlank)?.let(configuredResolverReferences::add)
                is JSONObject -> value.optString("server")
                    .takeIf(String::isNotBlank)?.let(configuredResolverReferences::add)
            }
        }
        for (index in 0 until servers.length()) {
            collectResolverReference(servers.optJSONObject(index)?.opt("domain_resolver"))
        }
        val configuredOutbounds = config.optJSONArray("outbounds") ?: JSONArray()
        for (index in 0 until configuredOutbounds.length()) {
            collectResolverReference(configuredOutbounds.optJSONObject(index)?.opt("domain_resolver"))
        }
        val configuredEndpoints = config.optJSONArray("endpoints") ?: JSONArray()
        for (index in 0 until configuredEndpoints.length()) {
            collectResolverReference(configuredEndpoints.optJSONObject(index)?.opt("domain_resolver"))
        }
        collectResolverReference(config.optJSONObject("route")?.opt("default_domain_resolver"))
        val directConfiguredResolverAliases = if (directEndpoint != null) {
            (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
                .filter {
                    it.optString("tag") in configuredResolverReferences &&
                        it.optString("type") in setOf("udp", "tcp", "tls", "https", "quic", "h3") &&
                        it.optString("detour").isBlank()
                }
                .mapNotNull { it.optString("tag").takeIf(String::isNotBlank) }
                .toSet()
        } else emptySet()
        val bootstrapAliases = setOfNotNull(directEndpointTag) + directConfiguredResolverAliases

        val directDnsGroupMembers = linkedSetOf<String>()

        // Hiddify's default Direct DNS is 1.1.1.1, with the system resolver
        // as a local fallback. Keep the physical Android resolver as an extra
        // bootstrap fallback because carrier networks may block public UDP/53.
        run {
            val existingCloudflareDirect = (0 until servers.length())
                .mapNotNull { servers.optJSONObject(it) }
                .firstOrNull {
                    it.optString("type") == "udp" &&
                        it.optString("server") == "1.1.1.1" &&
                        it.optInt("server_port", 53) == 53
                }
            val cloudflareDirectTag = existingCloudflareDirect?.optString("tag")
                ?.takeIf(String::isNotBlank) ?: uniqueTag("gm-direct-dns-cloudflare", existingTags)
            if (existingCloudflareDirect == null) {
                servers.put(JSONObject()
                    .put("type", "udp")
                    .put("tag", cloudflareDirectTag)
                    .put("server", "1.1.1.1")
                    .put("server_port", 53))
                existingTags.add(cloudflareDirectTag)
            } else {
                existingCloudflareDirect.remove("detour")
            }
            existingDirect?.remove("detour")
            val existingDirectGroup = (0 until servers.length())
                .mapNotNull { servers.optJSONObject(it) }
                .firstOrNull {
                    it.optString("type") == "group" &&
                        it.optString("tag").startsWith("gm-direct-dns-group")
                }
            // Keep the full direct resolver transport fallback chain. The UDP
            // resolver is first, followed by its TCP/TLS/DoH alternatives, then
            // the physical-network resolver and finally Android's local resolver.
            val directTransportMembers = appendDnsTransportVariants(
                servers, cloudflareDirectTag, "gm-direct-dns-transport",
                bootstrapTag, null, tcpFirst = false, existingTags = existingTags
            )
            // Prefer Cloudflare UDP first, then the physical Android resolver,
            // then Android's local resolver. Only after these bootstrap choices
            // should transport variants be attempted.
            directDnsGroupMembers.add(cloudflareDirectTag)
            directEndpointTag?.let(directDnsGroupMembers::add)
            directDnsGroupMembers.add(bootstrapTag)
            directTransportMembers
                .filter { it != cloudflareDirectTag && it != directEndpointTag && it != bootstrapTag }
                .forEach(directDnsGroupMembers::add)
            // Preserve any valid members already present in an imported/previously
            // normalized direct group so normalization remains idempotent.
            existingDirectGroup?.optJSONArray("servers")?.let { previous ->
                for (index in 0 until previous.length()) {
                    val tag = previous.optString(index)
                    if (tag.isNotBlank() && tag in existingTags) directDnsGroupMembers.add(tag)
                }
            }
            val groupTag = existingDirectGroup?.optString("tag")
                ?.takeIf(String::isNotBlank)
                ?: uniqueTag("gm-direct-dns-group", existingTags)
            val group = existingDirectGroup ?: JSONObject()
            group.put("type", "group")
                .put("tag", groupTag)
                .put("servers", JSONArray().apply { directDnsGroupMembers.forEach { put(it) } })
                .put("mode", "sequential")
                .put("error_ttl", "1m")
                .put("ignore_ranges", JSONArray()
                    .put("10.10.34.0/24")
                    .put("2001:4188:2:600:10:10:34:0/120"))
                .put("win_ttl", "10m")
            if (existingDirectGroup == null) servers.put(group)
            existingTags.add(groupTag)
            resolverTag = groupTag
        }

        val outboundsForDns = config.optJSONArray("outbounds") ?: JSONArray()
        val endpointTagsForDns = buildSet {
            val endpoints = config.optJSONArray("endpoints") ?: JSONArray()
            for (index in 0 until endpoints.length()) {
                endpoints.optJSONObject(index)?.optString("tag")
                    ?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val routeFinalForDns = config.optJSONObject("route")?.optString("final")
        val proxyDnsDetour = sequenceOf(remoteDnsDetour, routeFinalForDns, firstProxyTag(outboundsForDns))
            .filterNotNull()
            .firstOrNull { tag ->
                runCatching {
                    NativeOutboundRoutingPolicy.isSingBoxProxyTag(outboundsForDns, tag, endpointTagsForDns)
                }.getOrDefault(false)
            }

        val remoteDnsTypes = setOf("udp", "tcp", "tls", "https", "quic", "h3")
        // Remote DNS may be UDP/TCP as in Hiddify's default (1.1.1.1),
        // because its detour is the selected proxy. The profile DoH resolvers
        // below are always appended as encrypted fallbacks.
        val secureRemoteDnsTypes = setOf("tls", "https", "quic", "h3")
        val configuredFinalDnsTag = dns.optString("final")
        val hasRemoteDnsServer = (0 until servers.length()).any { index ->
            val server = servers.optJSONObject(index) ?: return@any false
            server.optString("type") in remoteDnsTypes &&
                (server.optString("tag") == configuredFinalDnsTag ||
                    (!proxyDnsDetour.isNullOrBlank() && server.optString("detour") == proxyDnsDetour))
        }
        var remoteTag: String? = null
        if (addRemoteDnsWhenMissing && !hasRemoteDnsServer) {
            val tag = uniqueTag(REMOTE_TAG, existingTags)
            val remote = JSONObject()
                .put("type", "udp")
                .put("tag", tag)
                .put("server", "1.1.1.1")
                .put("server_port", 53)
            if (!proxyDnsDetour.isNullOrBlank()) remote.put("detour", proxyDnsDetour)
            servers.put(remote)
            existingTags.add(tag)
            remoteTag = tag
        }

        val secureRemoteTag = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("type") in secureRemoteDnsTypes }
            ?.optString("tag")
            ?.takeIf(String::isNotBlank)
        // Hiddify-compatible remote DNS tail: these resolvers are reached only
        // through the selected proxy. Google is an IP-literal bootstrap for
        // the hostname-based RethinkDNS endpoint; Cloudflare is an independent
        // final fallback. Keep the profile resolver chain even when the imported
        // profile already supplied its own secure DNS server.
        val profileResolverTags = linkedSetOf<String>()
        var profileGoogleResolverTag: String? = null
        if (addRemoteDnsWhenMissing && !proxyDnsDetour.isNullOrBlank()) {
            val profileSpecs = listOf(
                Triple("google", "8.8.8.8", "dns.google"),
                Triple("rethinkdns", "sky.rethinkdns.com", "sky.rethinkdns.com"),
                Triple("cloudflare", "1.1.1.1", "cloudflare-dns.com")
            )
            var googleTag: String? = null
            for ((name, host, serverName) in profileSpecs) {
                val existing = (0 until servers.length())
                    .mapNotNull { servers.optJSONObject(it) }
                    .firstOrNull {
                        it.optString("type") == "https" &&
                            it.optString("server") == host &&
                            it.optInt("server_port", 443) == 443 &&
                            it.optString("detour") == proxyDnsDetour &&
                            it.optString("path").ifBlank { "/dns-query" } == "/dns-query"
                    }
                val tag = existing?.optString("tag")?.takeIf(String::isNotBlank)
                    ?: uniqueTag("gm-profile-dns-$name", existingTags)
                val server = existing ?: JSONObject()
                server.put("type", "https")
                    .put("tag", tag)
                    .put("server", host)
                    .put("server_port", 443)
                    .put("path", "/dns-query")
                    .put("tls", JSONObject().put("enabled", true).put("server_name", serverName))
                    .put("detour", proxyDnsDetour)
                if (name == "rethinkdns") {
                    val resolver = googleTag ?: profileResolverTags.firstOrNull()
                    if (!resolver.isNullOrBlank()) {
                        server.put("domain_resolver", JSONObject()
                            .put("server", resolver)
                            .put("strategy", domainStrategy))
                    }
                }
                if (existing == null) servers.put(server)
                existingTags.add(tag)
                profileResolverTags.add(tag)
                if (name == "google") {
                    googleTag = tag
                    profileGoogleResolverTag = tag
                }
            }
        }

        val currentDnsFinalBeforeFallback = dns.optString("final")
        val currentFinalServerBeforeFallback = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == currentDnsFinalBeforeFallback }
        val currentFinalType = currentFinalServerBeforeFallback?.optString("type").orEmpty()
        val canReplaceUnsafeDefault = addRemoteDnsWhenMissing &&
            !proxyDnsDetour.isNullOrBlank() &&
            (!remoteTag.isNullOrBlank() || !secureRemoteTag.isNullOrBlank()) &&
            currentFinalType == "local"
        if (currentDnsFinalBeforeFallback.isBlank() || currentDnsFinalBeforeFallback !in existingTags) {
            val preferredSecureDefault = secureRemoteTag.takeIf {
                addRemoteDnsWhenMissing && !proxyDnsDetour.isNullOrBlank()
            }
            dns.put("final", remoteTag ?: preferredSecureDefault ?: firstUserServerTag ?: resolverTag)
        } else if (canReplaceUnsafeDefault) {
            // A local default can recurse through the VPN's advertised resolver.
            // Keep explicit split-DNS rules, but move the catch-all to the
            // proxy-routed remote DNS selected by the Hiddify policy.
            dns.put("final", remoteTag ?: secureRemoteTag)
        }
        val finalServerTag = dns.optString("final")
        val finalServer = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == finalServerTag }
        if (finalServer != null &&
            finalServer.optString("type") in remoteDnsTypes &&
            finalServer.optString("detour").isBlank() &&
            !proxyDnsDetour.isNullOrBlank()
        ) {
            finalServer.put("detour", proxyDnsDetour)
        }

        // Bind DNS policy to the actual sing-box TUN inbound. The app's
        // subscription adapter uses "gm-goatvpn-tun"; assuming the historical
        // "tun-in" alias silently leaves the real inbound outside DNS rules.
        val configuredTunTags = (0 until (config.optJSONArray("inbounds")?.length() ?: 0))
            .mapNotNull { index -> config.optJSONArray("inbounds")?.optJSONObject(index) }
            .filter { it.optString("type").equals("tun", ignoreCase = true) }
            .mapNotNull { it.optString("tag").takeIf(String::isNotBlank) }
        val effectiveDnsInboundTag = dnsInboundTag?.takeIf(String::isNotBlank)
            ?: configuredTunTags.firstOrNull()
            ?: if (ensureDnsHijack) "tun-in" else null
        var injectionFallbackTag: String? = null
        if (effectiveDnsInboundTag != null && !proxyDnsDetour.isNullOrBlank()) {
            val existingFallback = (0 until servers.length())
                .mapNotNull { servers.optJSONObject(it) }
                .firstOrNull {
                    it.optString("tag").startsWith("gm-dns-injection-fallback") &&
                        it.optString("type") == "https" &&
                        (it.optString("detour").isBlank() || it.optString("detour") == proxyDnsDetour)
                }
            if (existingFallback != null) {
                if (existingFallback.optString("detour").isBlank()) {
                    existingFallback.put("detour", proxyDnsDetour)
                }
                injectionFallbackTag = existingFallback.optString("tag")
            } else {
                val primaryHost = finalServer?.optString("server").orEmpty().lowercase()
                val primarySni = finalServer?.optJSONObject("tls")?.optString("server_name").orEmpty().lowercase()
                val useGoogle = primaryHost in setOf("1.1.1.1", "1.0.0.1") ||
                    primaryHost.contains("cloudflare-dns.com") ||
                    primaryHost.startsWith("2606:4700:4700:") ||
                    primarySni == "cloudflare-dns.com"
                val fallbackHost = if (useGoogle) "8.8.8.8" else "1.1.1.1"
                val fallbackSni = if (useGoogle) "dns.google" else "cloudflare-dns.com"
                val tag = uniqueTag("gm-dns-injection-fallback", existingTags)
                val fallback = JSONObject()
                    .put("type", "https")
                    .put("tag", tag)
                    .put("server", fallbackHost)
                    .put("server_port", 443)
                    .put("path", "/dns-query")
                    .put("tls", JSONObject().put("enabled", true).put("server_name", fallbackSni))
                    .put("detour", proxyDnsDetour)
                servers.put(fallback)
                existingTags.add(tag)
                injectionFallbackTag = tag
            }
        }

        // Use the custom native DNS group transport for real upstream failover.
        // Preserve explicitly direct DNS choices; only proxy-routed resolvers belong
        // in the Remote DNS group.
        if (addRemoteDnsWhenMissing && !proxyDnsDetour.isNullOrBlank()) {
            val existingManagedGroup = (0 until servers.length())
                .mapNotNull { servers.optJSONObject(it) }
                .firstOrNull {
                    it.optString("type") == "group" &&
                        it.optString("tag").startsWith("gm-remote-dns-group")
                }
            val currentFinalTag = dns.optString("final")
            val currentFinalServer = (0 until servers.length())
                .mapNotNull { servers.optJSONObject(it) }
                .firstOrNull { it.optString("tag") == currentFinalTag }
            val currentFinalType = currentFinalServer?.optString("type").orEmpty()
            val managedPrimaryTag = existingManagedGroup
                ?.optJSONArray("servers")
                ?.optString(0)
                ?.takeIf(String::isNotBlank)
            val importedGroupPrimaryTag = if (currentFinalType == "group") {
                val members = currentFinalServer?.optJSONArray("servers") ?: JSONArray()
                (0 until members.length()).asSequence()
                    .map { members.optString(it) }
                    .mapNotNull { memberTag ->
                        (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
                            .firstOrNull {
                                it.optString("tag") == memberTag &&
                                    it.optString("type") in remoteDnsTypes &&
                                    (it.optString("detour").isBlank() || it.optString("detour") == proxyDnsDetour)
                            }
                    }
                    .firstOrNull()
                    ?.optString("tag")
                    ?.takeIf(String::isNotBlank)
            } else null
            val primaryTag = when {
                currentFinalType in remoteDnsTypes -> currentFinalTag
                currentFinalTag == existingManagedGroup?.optString("tag") -> managedPrimaryTag
                currentFinalType == "group" -> importedGroupPrimaryTag
                    ?.takeUnless { it in directDnsGroupMembers } ?: remoteTag ?: secureRemoteTag
                else -> remoteTag ?: secureRemoteTag
            }
            val primaryServer = primaryTag?.let { tag ->
                (0 until servers.length())
                    .mapNotNull { servers.optJSONObject(it) }
                    .firstOrNull {
                        it.optString("tag") == tag &&
                            it.optString("type") in remoteDnsTypes
                    }
            }
            val primaryDetour = primaryServer?.optString("detour").orEmpty()
            val canUsePrimary = primaryServer != null &&
                (primaryDetour.isBlank() || primaryDetour == proxyDnsDetour)

            if (canUsePrimary && primaryTag != null && primaryServer != null) {
                if (primaryDetour.isBlank()) primaryServer.put("detour", proxyDnsDetour)
                val remoteMembers = linkedSetOf<String>()
                remoteMembers.addAll(appendDnsTransportVariants(
                    servers, primaryTag, "gm-remote-dns-transport",
                    profileGoogleResolverTag ?: resolverTag, proxyDnsDetour,
                    tcpFirst = true, existingTags = existingTags
                ))
                // Add unscoped user resolvers as fallbacks, but keep servers
                // explicitly selected by split-DNS rules out of the global group.
                val dnsRules = dns.optJSONArray("rules") ?: JSONArray()
                val ruleScopedServerTags = buildSet {
                    for (ruleIndex in 0 until dnsRules.length()) {
                        dnsRules.optJSONObject(ruleIndex)?.optString("server")
                            ?.takeIf(String::isNotBlank)?.let(::add)
                    }
                }
                for (serverIndex in 0 until servers.length()) {
                    val candidate = servers.optJSONObject(serverIndex) ?: continue
                    val tag = candidate.optString("tag")
                    if (tag.isBlank() || tag == primaryTag || tag == injectionFallbackTag ||
                        tag in ruleScopedServerTags || tag in directDnsGroupMembers) continue
                    if (candidate.optString("type") !in remoteDnsTypes) continue
                    val candidateDetour = candidate.optString("detour")
                    if (candidateDetour.isNotBlank() && candidateDetour != proxyDnsDetour) continue
                    if (candidateDetour.isBlank()) candidate.put("detour", proxyDnsDetour)
                    remoteMembers += tag
                }
                // Preserve only members of the imported final DNS group. Do not
                // pull unrelated split-DNS servers into the global remote group.
                val importedMembers = currentFinalServer?.optJSONArray("servers") ?: JSONArray()
                for (index in 0 until importedMembers.length()) {
                    val tag = importedMembers.optString(index)
                    val member = (0 until servers.length())
                        .mapNotNull { servers.optJSONObject(it) }
                        .firstOrNull {
                            it.optString("tag") == tag &&
                                it.optString("type") in remoteDnsTypes &&
                                (it.optString("detour").isBlank() || it.optString("detour") == proxyDnsDetour)
                        } ?: continue
                    if (member.optString("detour").isBlank()) member.put("detour", proxyDnsDetour)
                    if (tag !in directDnsGroupMembers) remoteMembers += tag
                }
                profileResolverTags.forEach(remoteMembers::add)
                // The injection fallback is already one of the profile DoH members;
                // keep its separate tag only for the response-poisoning rule.

                if (remoteMembers.size < 2) {
                    val primaryHost = primaryServer.optString("server").lowercase()
                    val primarySni = primaryServer.optJSONObject("tls")
                        ?.optString("server_name").orEmpty().lowercase()
                    val primaryIsCloudflare = primaryHost in setOf("1.1.1.1", "1.0.0.1") ||
                        primaryHost.contains("cloudflare-dns.com") ||
                        primarySni == "cloudflare-dns.com"
                    val backupHost = if (primaryIsCloudflare) "8.8.8.8" else "1.1.1.1"
                    val backupSni = if (primaryIsCloudflare) "dns.google" else "cloudflare-dns.com"
                    val backupTag = uniqueTag("gm-remote-dns-backup", existingTags)
                    val backup = JSONObject()
                        .put("type", "https")
                        .put("tag", backupTag)
                        .put("server", backupHost)
                        .put("server_port", 443)
                        .put("path", "/dns-query")
                        .put("tls", JSONObject().put("enabled", true).put("server_name", backupSni))
                        .put("detour", proxyDnsDetour)
                    servers.put(backup)
                    existingTags.add(backupTag)
                    remoteMembers += backupTag
                    if (injectionFallbackTag == null) injectionFallbackTag = backupTag
                }

                if (remoteMembers.size >= 2) {
                    val members = JSONArray()
                    remoteMembers.forEach { members.put(it) }
                    val groupTag = existingManagedGroup?.optString("tag")
                        ?.takeIf(String::isNotBlank)
                        ?: uniqueTag("gm-remote-dns-group", existingTags)
                    val group = existingManagedGroup ?: JSONObject()
                    group.put("type", "group")
                        .put("tag", groupTag)
                        .put("servers", members)
                        .put("mode", "sequential")
                        // Match Hiddify's group budget: leave member_timeout unset
                        // so the DNS query's remaining deadline is shared fairly.
                        .put("error_ttl", "1m")
                        .put(
                            "ignore_ranges",
                            JSONArray()
                                .put("10.10.34.0/24")
                                .put("2001:4188:2:600:10:10:34:0/120")
                        )
                    if (existingManagedGroup == null) servers.put(group)
                    existingTags.add(groupTag)
                    dns.put("final", groupTag)
                }
            }
        }

        normalizeDnsRules(dns)
        attachDomainResolverToDnsServers(
            servers, bootstrapTag, resolverTag, domainStrategy, existingTags,
            false, false, proxyDnsDetour, profileGoogleResolverTag,
            bootstrapAliases
        )
        val outboundTags = buildSet {
            val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
            for (index in 0 until outbounds.length()) {
                val tag = outbounds.optJSONObject(index)?.optString("tag").orEmpty()
                if (tag.isNotBlank()) add(tag)
            }
        }
        // DNS upstreams may retain an explicitly imported resolver strategy in
        // AUTO mode. Proxy endpoint hostnames are different: pin their resolver
        // to the app's deterministic family policy (IPv4 in AUTO).
        val forceResolverStrategy = normalizedIpFamily != "AUTO"
        val forceProxyResolverStrategy = true
        validateDnsServerReferences(servers, existingTags, outboundTags, resolverTag, domainStrategy, forceResolverStrategy)
        // The app's proxy-server family policy is authoritative in every mode:
        // AUTO must not inherit an imported prefer_ipv6/ipv6_only outbound setting.
        normalizeDomainResolverReferences(
            config.optJSONArray("outbounds"), existingTags, resolverTag, domainStrategy, forceProxyResolverStrategy,
            bootstrapAliases
        )
        normalizeDomainResolverReferences(
            config.optJSONArray("endpoints"), existingTags, resolverTag, domainStrategy, forceProxyResolverStrategy,
            bootstrapAliases
        )
        validateDnsRuleServerReferences(dns, existingTags)
        if (effectiveDnsInboundTag != null) {
            val clientDnsStrategy = when (normalizedIpFamily) {
                "IPV4" -> "ipv4_only"
                "IPV6" -> "prefer_ipv6"
                else -> "prefer_ipv4"
            }
            // sing-box 1.14 moved DNS address strategy to the top-level DNS
            // options; the legacy per-rule action strategy is rejected.
            dns.put("strategy", clientDnsStrategy)
            if (injectionFallbackTag != null) {
                ensureDnsResponseFallbackChain(
                    dns,
                    dns.optString("final"),
                    injectionFallbackTag!!,
                    effectiveDnsInboundTag
                )
            } else {
                ensureTunDnsStrategyRule(
                    dns, dns.optString("final"), effectiveDnsInboundTag
                )
            }
            validateDnsRuleServerReferences(dns, existingTags)
        }
        // Hiddify core keeps DNS answers past their advertised TTL by default.
        // Keep the independent cache opt-in unchanged (Hiddify default: false).
        dns.put("disable_expire", true)
        dns.put("servers", servers)
        config.put("dns", dns)

        val route = config.optJSONObject("route") ?: JSONObject()
        // The Android platform callback binds outbound sockets to the current
        // non-VPN Network and protects them from VPN recursion, matching Hiddify.
        route.put("auto_detect_interface", false)
        if (route.has("rules") && route.optJSONArray("rules") == null) {
            throw IllegalArgumentException("Invalid sing-box route.rules: expected an array")
        }
        normalizeRouteRules(route)
        if (ensureDnsHijack) {
            val originalRules = route.optJSONArray("rules") ?: JSONArray()
            val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
            val endpointTags = buildSet {
                val endpoints = config.optJSONArray("endpoints") ?: JSONArray()
                for (index in 0 until endpoints.length()) {
                    endpoints.optJSONObject(index)?.optString("tag")
                        ?.takeIf(String::isNotBlank)?.let(::add)
                }
            }
            val proxyTag = sequenceOf(
                remoteDnsDetour?.takeIf(String::isNotBlank),
                route.optString("final").takeIf(String::isNotBlank)
            ).filterNotNull().firstOrNull { tag ->
                runCatching { NativeOutboundRoutingPolicy.isSingBoxProxyTag(outbounds, tag, endpointTags) }
                    .getOrDefault(false)
            }

            val sniffRule = (0 until originalRules.length())
                .mapNotNull { originalRules.optJSONObject(it) }
                .firstOrNull {
                    it.optString("action") == "sniff" &&
                        it.keys().asSequence().all { key -> key == "action" }
                } ?: JSONObject().put("action", "sniff")
            val hijackRule = (0 until originalRules.length())
                .mapNotNull { originalRules.optJSONObject(it) }
                .firstOrNull {
                    it.optString("protocol") == "dns" && it.optString("action") == "hijack-dns" &&
                        it.keys().asSequence().all { key -> key in setOf("protocol", "action") }
                } ?: JSONObject().put("protocol", "dns").put("action", "hijack-dns")

            val protectedRules = mutableListOf<JSONObject>()
            if (proxyTag != null) {
                protectedRules += findOrCreateRouteRule(
                    originalRules,
                    "ip_cidr",
                    listOf("10.10.34.0/24", "2001:4188:2:600:10:10:34:0/120"),
                    proxyTag
                )
                for (index in 0 until servers.length()) {
                    val server = servers.optJSONObject(index) ?: continue
                    val routeRule = remoteDnsEndpointRouteRule(server, outbounds, endpointTags)
                    if (routeRule != null) protectedRules += routeRule
                }
            }

            val rules = JSONArray().put(sniffRule).put(hijackRule)
            protectedRules.forEach { rule ->
                if ((0 until rules.length()).none { rules.optJSONObject(it)?.toString() == rule.toString() }) {
                    rules.put(rule)
                }
            }
            for (index in 0 until originalRules.length()) {
                val rule = originalRules.optJSONObject(index) ?: continue
                if (rule === sniffRule || rule === hijackRule) continue
                if (protectedRules.any { it === rule }) continue
                if (isProtectedRouteDuplicate(rule, protectedRules)) continue
                rules.put(rule)
            }
            route.put("rules", rules)
        }
        when (val currentDefaultResolver = route.opt("default_domain_resolver")) {
            is JSONObject -> {
                val currentServer = currentDefaultResolver.optString("server")
                if (currentServer.isBlank() || currentServer !in existingTags ||
                    currentServer in bootstrapAliases
                ) {
                    currentDefaultResolver.put("server", resolverTag)
                }
                if (normalizedIpFamily != "AUTO" || !currentDefaultResolver.has("strategy")) {
                    currentDefaultResolver.put("strategy", domainStrategy)
                }
            }
            is String -> {
                val serverTag = if (
                    currentDefaultResolver.isBlank() || currentDefaultResolver !in existingTags ||
                    currentDefaultResolver in bootstrapAliases
                ) resolverTag else currentDefaultResolver
                route.put("default_domain_resolver", resolver(serverTag, domainStrategy))
            }
            else -> route.put("default_domain_resolver", resolver(resolverTag, domainStrategy))
        }
        config.put("route", route)

        attachDomainResolverToOutbounds(config.optJSONArray("outbounds"), bootstrapTag, resolverTag, domainStrategy, existingTags, false, false, bootstrapAliases)
        attachDomainResolverToEndpoints(config.optJSONArray("endpoints"), bootstrapTag, resolverTag, domainStrategy, existingTags, false, false, bootstrapAliases)
        validateSingBoxOutboundReferences(config, route, outboundTags)
        return config
    }

    private fun migrateLegacyServers(servers: JSONArray) {
        for (index in 0 until servers.length()) {
            val value = servers.opt(index)
            val migrated = when (value) {
                is String -> legacyServer(value, "gm-legacy-dns-$index")
                is JSONObject -> {
                    if (value.has("type")) {
                        val type = value.optString("type")
                        require(type.isNotBlank()) { "Sing-box DNS server at index $index has an empty type" }
                        val legacyAddress = value.optString("address")
                        require(
                            type in setOf(
                                "local", "fakeip", "hosts", "dhcp", "mdns",
                                "tailscale", "openconnect", "openvpn", "ikev2", "group",
                                "sstp", "resolved"
                            ) || value.optString("server").isNotBlank() || legacyAddress.isNotBlank()
                        ) { "Sing-box DNS server at index $index is missing its server address" }
                        if (value.optString("server").isBlank() && legacyAddress.isNotBlank()) {
                            val tag = value.optString("tag").ifBlank { "gm-legacy-dns-$index" }
                            legacyServer(legacyAddress, tag, value).put("type", type)
                        } else {
                            val addressResolver = value.optString("address_resolver")
                            val addressStrategy = value.optString("address_strategy")
                            if (addressResolver.isNotBlank() && !value.has("domain_resolver")) {
                                val resolver = JSONObject().put("server", addressResolver)
                                if (addressStrategy.isNotBlank()) resolver.put("strategy", addressStrategy)
                                value.put("domain_resolver", resolver)
                            }
                            value.remove("address")
                            value.remove("address_resolver")
                            value.remove("address_strategy")
                            null
                        }
                    } else if (value.has("address")) {
                        legacyServer(value.optString("address"), value.optString("tag").ifBlank { "gm-legacy-dns-$index" }, value)
                    } else {
                        throw IllegalArgumentException("Unsupported sing-box DNS server object at index $index")
                    }
                }
                else -> throw IllegalArgumentException("Unsupported sing-box DNS server entry at index $index")
            }
            if (migrated != null) servers.put(index, migrated)
        }
    }

    private fun legacyServer(address: String, tag: String, original: JSONObject? = null): JSONObject {
        val value = address.trim()
        require(value.isNotBlank()) { "Legacy sing-box DNS server has an empty address" }
        val result = original?.let { JSONObject(it.toString()) } ?: JSONObject()
        val legacyResolver = original?.optString("address_resolver").orEmpty()
        val legacyStrategy = original?.optString("address_strategy").orEmpty()
        result.remove("address")
        result.remove("address_resolver")
        result.remove("address_strategy")
        result.put("tag", tag)
        if (legacyResolver.isNotBlank()) {
            val resolver = JSONObject().put("server", legacyResolver)
            if (legacyStrategy.isNotBlank()) resolver.put("strategy", legacyStrategy)
            result.put("domain_resolver", resolver)
        }

        if (value.equals("local", ignoreCase = true)) {
            result.put("type", "local")
            result.put("prefer_go", true)
            return result
        }
        if (value.equals("fakeip", ignoreCase = true)) {
            result.put("type", "fakeip")
            return result
        }

        val uri = runCatching { URI(value) }.getOrNull()
        val scheme = uri?.scheme?.lowercase()
        if (scheme == "dhcp") {
            val iface = uri.host?.takeIf { it.isNotBlank() }
                ?: uri.rawSchemeSpecificPart?.removePrefix("//")?.takeIf { it.isNotBlank() }
            result.put("type", "dhcp")
            if (!iface.isNullOrBlank() && !iface.equals("auto", ignoreCase = true)) {
                result.put("interface", iface)
            }
            return result
        }
        if (scheme == "rcode") {
            val rawCode = uri.rawSchemeSpecificPart?.removePrefix("//")?.substringBefore('?').orEmpty()
            val code = legacyRcode(rawCode)
            return JSONObject().put("tag", tag).put("_gm_legacy_rcode", code)
        }

        // A bare IPv6 literal may look like a URI scheme when it starts with
        // a hexadecimal letter. Detect IP literals before URI parsing.
        val bareIp = value.removePrefix("[").substringBefore("]").substringBefore('%')
        val bareIpv6 = bareIp.contains(':') && isIpLiteral(bareIp)
        val type = when (scheme) {
            "udp", "tcp", "tls", "https", "quic", "h3" -> scheme
            null, "" -> "udp"
            else -> if (bareIpv6) "udp" else throw IllegalArgumentException("Unsupported legacy sing-box DNS scheme: $scheme")
        }
        val host = if (bareIpv6) bareIp else if (scheme == null) value else uri?.host
        require(!host.isNullOrBlank()) { "Legacy sing-box DNS address has no server host: $value" }
        result.put("type", type)
        result.put("server", host)
        val port = uri?.port?.takeIf { it > 0 } ?: when (type) {
            "tls", "quic" -> 853
            "https", "h3" -> 443
            else -> 53
        }
        if (port !in 1..65535) throw IllegalArgumentException("Invalid legacy DNS server port: $port")
        if (uri?.port != null || type in setOf("tls", "https", "h3")) result.put("server_port", port)
        if (type in setOf("https", "h3")) {
            val rawPath = uri?.rawPath?.takeIf { it.isNotBlank() } ?: "/dns-query"
            // Preserve DoH query parameters; dropping rawQuery changes the endpoint.
            val rawQuery = uri?.rawQuery?.takeIf { it.isNotBlank() }
            result.put("path", if (rawQuery == null) rawPath else "$rawPath?$rawQuery")
            if (!result.has("tls")) {
                val tls = JSONObject().put("enabled", true)
                if (!isIpLiteral(host)) tls.put("server_name", host)
                result.put("tls", tls)
            }
        } else if (type == "tls" && !result.has("tls")) {
            val tls = JSONObject().put("enabled", true)
            if (!isIpLiteral(host)) tls.put("server_name", host)
            result.put("tls", tls)
        }
        return result
    }

    private fun legacyRcode(value: String): String = when (value.trim().lowercase()) {
        "success" -> "NOERROR"
        "format_error" -> "FORMERR"
        "server_failure" -> "SERVFAIL"
        "name_error" -> "NXDOMAIN"
        "not_implemented" -> "NOTIMP"
        "refused" -> "REFUSED"
        else -> throw IllegalArgumentException("Unsupported legacy sing-box DNS rcode: $value")
    }

    private fun migrateLegacyRcodeServers(dns: JSONObject, servers: JSONArray) {
        val codes = linkedMapOf<String, String>()
        var firstCode: String? = null
        val retained = JSONArray()
        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            val code = server.optString("_gm_legacy_rcode")
            if (code.isNotBlank()) {
                val tag = server.optString("tag")
                if (tag.isNotBlank()) codes[tag] = code
                if (index == 0) firstCode = code
            } else {
                retained.put(server)
            }
        }
        if (codes.isEmpty()) return

        val originalFinal = dns.optString("final")
        val defaultCode = codes[originalFinal] ?: if (originalFinal.isBlank()) firstCode else null
        val rules = dns.optJSONArray("rules") ?: JSONArray()
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            val code = codes[rule.optString("server")] ?: continue
            rule.remove("server")
            rule.put("action", "predefined")
            rule.put("rcode", code)
        }
        if (defaultCode != null) {
            rules.put(JSONObject().put("action", "predefined").put("rcode", defaultCode))
            dns.put("rules", rules)
        }
        if (originalFinal in codes) dns.remove("final")
        while (servers.length() > 0) servers.remove(servers.length() - 1)
        for (index in 0 until retained.length()) servers.put(retained.get(index))
    }

    private fun migrateLegacyFakeIp(dns: JSONObject, servers: JSONArray) {
        val legacy = dns.optJSONObject("fakeip") ?: return
        val fakeServer = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("type") == "fakeip" }
        if (fakeServer != null) {
            listOf("inet4_range", "inet6_range").forEach { key ->
                if (!fakeServer.has(key) && legacy.has(key)) fakeServer.put(key, legacy.get(key))
            }
        }
        dns.remove("fakeip")
    }

    private fun extractEndpointHost(address: String): String {
        val value = address.trim()
        if (value.startsWith("[") && "]" in value) return value.substring(1, value.indexOf(']'))
        if (value.count { it == ':' } == 1 && value.substringAfterLast(':').toIntOrNull() != null) {
            return value.substringBeforeLast(':')
        }
        return value
    }

    private fun normalizeDnsRules(dns: JSONObject) {
        val rules = dns.optJSONArray("rules") ?: return
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            // sing-box 1.14 moved DNS address strategy to the top-level DNS
            // options. Remove the rejected legacy per-rule field even when an
            // imported rule already has an explicit action.
            rule.remove("strategy")
            if (rule.has("action")) continue
            when {
                rule.has("rcode") -> rule.put("action", "predefined")
                rule.has("server") -> rule.put("action", "route")
                rule.has("disable_cache") || rule.has("rewrite_ttl") || rule.has("client_subnet") ->
                    rule.put("action", "route-options")
                else -> rule.put("action", "route")
            }
        }
    }

    private fun ensureTunDnsStrategyRule(
        dns: JSONObject,
        finalServerTag: String,
        inboundTag: String
    ) {
        require(finalServerTag.isNotBlank()) { "Sing-box DNS final server tag is empty" }
        val rules = dns.optJSONArray("rules") ?: JSONArray()
        val catchAll = findDnsCatchAllRule(rules, inboundTag)
        if (catchAll != null) return
        rules.put(
            JSONObject()
                .put("inbound", JSONArray().put(inboundTag))
                .put("action", "route")
                .put("server", finalServerTag)
        )
        dns.put("rules", rules)
    }

    private fun ensureDnsResponseFallbackChain(
        dns: JSONObject,
        primaryServerTag: String,
        fallbackServerTag: String,
        inboundTag: String
    ) {
        require(primaryServerTag.isNotBlank()) { "Sing-box DNS primary server tag is empty" }
        require(fallbackServerTag.isNotBlank()) { "Sing-box DNS fallback server tag is empty" }
        var rules = dns.optJSONArray("rules") ?: JSONArray()

        // This method can run repeatedly during config normalization. Once the
        // managed response chain exists, do not append duplicate evaluate/reject
        // rules even when the primary catch-all has been converted to evaluate.
        var hasPrimaryResponseCheck = false
        var hasFallbackResponseCheck = false
        for (index in 0 until rules.length()) {
            val responseTag = rules.optJSONObject(index)?.optString("match_response").orEmpty()
            if (responseTag.startsWith("gm-primary-dns")) hasPrimaryResponseCheck = true
            if (responseTag.startsWith("gm-fallback-dns")) hasFallbackResponseCheck = true
        }
        if (hasPrimaryResponseCheck && hasFallbackResponseCheck) {
            // Repair previously normalized configs whose secure catch-all still
            // bypasses the managed DNS group.
            val existingCatchAll = findDnsCatchAllRule(rules, inboundTag)
            if (existingCatchAll != null &&
                existingCatchAll.optString("action") in setOf("route", "evaluate")
            ) {
                existingCatchAll.put("server", primaryServerTag)
            }
            dns.put("rules", rules)
            return
        }

        val catchAll = findDnsCatchAllRule(rules, inboundTag)
        val usedTags = buildSet {
            for (index in 0 until rules.length()) {
                rules.optJSONObject(index)?.optString("tag")
                    ?.takeIf(String::isNotBlank)?.let(::add)
            }
        }
        val primaryResponseTag = uniqueTag("gm-primary-dns", usedTags)
        val fallbackResponseTag = uniqueTag("gm-fallback-dns", usedTags + primaryResponseTag)
        val injectionCidrs = JSONArray()
            .put("10.10.34.0/24")
            .put("2001:4188:2:600:10:10:34:0/120")

        if (catchAll != null && catchAll.optString("action") == "route") {
            // Preserve the imported catch-all's match scope, but always route
            // it through the normalized DNS final. That final is the managed
            // sequential group when proxy-routed DoH failover is available.
            // Explicit domain/suffix split-DNS rules are separate rules and
            // remain untouched. A secure imported catch-all must not bypass
            // the group and silently disable its failover behavior.
            val catchAllIndex = (0 until rules.length()).firstOrNull {
                rules.optJSONObject(it) === catchAll
            } ?: -1
            catchAll.remove("strategy")
            catchAll.put("action", "evaluate")
            catchAll.put("server", primaryServerTag)
            catchAll.put("tag", primaryResponseTag)
            if (catchAllIndex >= 0) {
                val reordered = JSONArray()
                for (index in 0 until rules.length()) {
                    if (index != catchAllIndex) reordered.put(rules.get(index))
                }
                reordered.put(catchAll)
                rules = reordered
            }
        } else {
            // No reusable route catch-all exists. Add one scoped to the
            // intercepted TUN DNS inbound and use the normalized DNS final.
            rules.put(
                JSONObject()
                    .put("inbound", JSONArray().put(inboundTag))
                    .put("action", "evaluate")
                    .put("server", primaryServerTag)
                    .put("tag", primaryResponseTag)
            )
        }

        rules.put(
            JSONObject()
                .put("match_response", primaryResponseTag)
                .put("ip_cidr", injectionCidrs)
                .put("action", "evaluate")
                .put("server", fallbackServerTag)
                .put("tag", fallbackResponseTag)
        )
        rules.put(
            JSONObject()
                .put("match_response", fallbackResponseTag)
                .put("ip_cidr", JSONArray(injectionCidrs.toString()))
                .put("action", "reject")
                .put("method", "drop")
        )
        rules.put(
            JSONObject()
                .put("match_response", fallbackResponseTag)
                .put("action", "respond")
        )
        // If the fallback resolver is unreachable, fail closed rather than
        // returning the injected primary response.
        rules.put(
            JSONObject()
                .put("match_response", primaryResponseTag)
                .put("ip_cidr", JSONArray(injectionCidrs.toString()))
                .put("action", "reject")
                .put("method", "drop")
        )
        rules.put(
            JSONObject()
                .put("match_response", primaryResponseTag)
                .put("action", "respond")
        )
        dns.put("rules", rules)
    }

    private fun findDnsCatchAllRule(rules: JSONArray, inboundTag: String): JSONObject? {
        val matchKeys = setOf(
            "inbound", "action", "server", "strategy", "tag",
            "disable_cache", "rewrite_ttl", "client_subnet"
        )
        return (0 until rules.length())
            .mapNotNull { rules.optJSONObject(it) }
            .firstOrNull { rule ->
                val inboundTags = when (val raw = rule.opt("inbound")) {
                    is String -> listOf(raw)
                    is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                    else -> emptyList()
                }
                val matchesInbound = !rule.has("inbound") || inboundTags.isEmpty() || inboundTag in inboundTags
                matchesInbound && rule.keys().asSequence().all { it in matchKeys }
            }
    }

    private fun findOrCreateRouteRule(
        existingRules: JSONArray,
        matchField: String,
        values: List<String>,
        outboundTag: String
    ): JSONObject {
        val existing = (0 until existingRules.length())
            .mapNotNull { existingRules.optJSONObject(it) }
            .firstOrNull { rule ->
                if (rule.optString("action") != "route" || rule.optString("outbound") != outboundTag) {
                    return@firstOrNull false
                }
                if (rule.keys().asSequence().any { it !in setOf(matchField, "action", "outbound") }) {
                    return@firstOrNull false
                }
                val actual = rule.optJSONArray(matchField) ?: return@firstOrNull false
                values.all { expected ->
                    (0 until actual.length()).any { actual.optString(it) == expected }
                }
            }
        return existing ?: JSONObject()
            .put(matchField, JSONArray(values))
            .put("action", "route")
            .put("outbound", outboundTag)
    }

    private fun remoteDnsEndpointRouteRule(
        server: JSONObject,
        outbounds: JSONArray,
        endpointTags: Set<String>
    ): JSONObject? {
        val detour = server.optString("detour").trim()
        if (detour.isBlank() || !runCatching {
                NativeOutboundRoutingPolicy.isSingBoxProxyTag(outbounds, detour, endpointTags)
            }.getOrDefault(false)
        ) return null
        val host = server.optString("server").trim()
        if (host.isBlank()) return null
        return if (isIpLiteral(host)) {
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
            val prefix = if (address is Inet4Address) 32 else 128
            JSONObject()
                .put("ip_cidr", JSONArray().put("$host/$prefix"))
                .put("action", "route")
                .put("outbound", detour)
        } else {
            JSONObject()
                .put("domain", JSONArray().put("full:$host"))
                .put("action", "route")
                .put("outbound", detour)
        }
    }

    private fun isProtectedRouteDuplicate(rule: JSONObject, protectedRules: List<JSONObject>): Boolean {
        return protectedRules.any { protected ->
            val field = when {
                protected.has("ip_cidr") -> "ip_cidr"
                protected.has("domain") -> "domain"
                else -> return@any false
            }
            if (rule.optString("action") != "route" ||
                rule.optString("outbound") != protected.optString("outbound")
            ) return@any false
            val actual = rule.optJSONArray(field) ?: return@any false
            val expected = protected.optJSONArray(field) ?: return@any false
            (0 until expected.length()).all { index ->
                (0 until actual.length()).any { actual.optString(it) == expected.optString(index) }
            } && rule.keys().asSequence().all { it in setOf(field, "action", "outbound") }
        }
    }

    private fun normalizeRouteRules(route: JSONObject) {
        val rules = route.optJSONArray("rules") ?: return
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            if (rule.has("action")) continue
            if (rule.has("outbound")) {
                rule.put("action", "route")
            }
        }
    }

    private fun validateDnsServerReferences(
        servers: JSONArray,
        dnsTags: Set<String>,
        outboundTags: Set<String>,
        resolverTag: String,
        strategy: String,
        forceStrategy: Boolean
    ) {
        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            val detour = server.optString("detour")
            if (detour.isNotBlank() && detour !in outboundTags) {
                throw IllegalArgumentException(
                    "Sing-box DNS server at index $index references missing outbound detour '$detour'"
                )
            }
            normalizeOneDomainResolver(server, dnsTags, resolverTag, strategy, forceStrategy)
        }
    }

    private fun normalizeDomainResolverReferences(
        items: JSONArray?,
        dnsTags: Set<String>,
        resolverTag: String,
        strategy: String,
        forceStrategy: Boolean,
        bootstrapAliases: Set<String> = emptySet()
    ) {
        if (items == null) return
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            normalizeOneDomainResolver(item, dnsTags, resolverTag, strategy, forceStrategy, bootstrapAliases)
        }
    }

    private fun normalizeOneDomainResolver(
        item: JSONObject,
        dnsTags: Set<String>,
        resolverTag: String,
        strategy: String,
        forceStrategy: Boolean,
        bootstrapAliases: Set<String> = emptySet()
    ) {
        when (val rawResolver = item.opt("domain_resolver")) {
            is JSONObject -> {
                val tag = rawResolver.optString("server")
                if (tag.isBlank() || tag !in dnsTags || tag in bootstrapAliases) rawResolver.put("server", resolverTag)
                if (forceStrategy || !rawResolver.has("strategy")) rawResolver.put("strategy", strategy)
            }
            is String -> {
                val tag = rawResolver.takeIf { it in dnsTags && it !in bootstrapAliases } ?: resolverTag
                item.put("domain_resolver", resolver(tag, strategy))
            }
        }
    }

    private fun validateDnsRuleServerReferences(dns: JSONObject, serverTags: Set<String>) {
        val rules = dns.optJSONArray("rules") ?: return
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            if (rule.optString("action") !in setOf("route", "evaluate")) continue
            val serverTag = rule.optString("server")
            if (serverTag.isNotBlank() && serverTag !in serverTags) {
                throw IllegalArgumentException(
                    "Sing-box DNS rule at index $index references missing server tag '$serverTag'"
                )
            }
        }
    }

    private fun validateSingBoxOutboundReferences(
        config: JSONObject,
        route: JSONObject,
        outboundTags: Set<String>
    ) {
        val endpointTags = buildSet {
            val endpoints = config.optJSONArray("endpoints") ?: JSONArray()
            for (index in 0 until endpoints.length()) {
                endpoints.optJSONObject(index)?.optString("tag")
                    ?.takeIf(String::isNotBlank)?.let { add(it) }
            }
        }
        val outbounds = config.optJSONArray("outbounds") ?: JSONArray()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val detour = outbound.optString("detour")
            if (detour.isNotBlank() && detour !in outboundTags) {
                throw IllegalArgumentException(
                    "Sing-box outbound at index $index references missing detour '$detour'"
                )
            }
        }
        val finalTag = route.optString("final")
        if (finalTag.isNotBlank() && finalTag !in outboundTags) {
            throw IllegalArgumentException("Sing-box route.final references missing outbound '$finalTag'")
        }
        val rules = route.optJSONArray("rules") ?: return
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            if (rule.optString("action") != "route") continue
            val outboundTag = rule.optString("outbound")
            if (outboundTag.isNotBlank() && outboundTag !in outboundTags && outboundTag !in endpointTags) {
                throw IllegalArgumentException(
                    "Sing-box route rule at index $index references missing outbound '$outboundTag'"
                )
            }
        }
    }

    private fun attachDomainResolverToDnsServers(
        servers: JSONArray,
        bootstrapTag: String,
        resolverTag: String,
        strategy: String,
        validTags: Set<String>,
        forceBootstrap: Boolean,
        forceStrategy: Boolean,
        proxyDnsDetour: String?,
        proxyResolverTag: String?,
        bootstrapAliases: Set<String>
    ) {
        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            val host = server.optString("server")
            if (host.isBlank() || isIpLiteral(host)) continue
            // Match Hiddify's DNS roles:
            // - A proxy-routed DNS upstream hostname is resolved through the
            //   IP-literal Google DoH fallback, itself reached through the proxy.
            //   This avoids leaking the selected remote resolver's hostname to
            //   the physical network and avoids hostname-to-itself recursion.
            // - If that remote fallback is not part of this config, use the
            //   bootstrap resolver rather than the DNS group being normalized.
            // - Direct DNS upstream hostnames use the local/bootstrap resolver.
            val proxyRoutedDns = !proxyDnsDetour.isNullOrBlank() &&
                server.optString("detour") == proxyDnsDetour
            val targetResolverTag = if (proxyRoutedDns && !proxyResolverTag.isNullOrBlank()) {
                proxyResolverTag
            } else {
                bootstrapTag
            }
            val forceProxyBootstrap = proxyRoutedDns && !proxyResolverTag.isNullOrBlank()
            if (!server.has("domain_resolver")) {
                server.put("domain_resolver", resolver(targetResolverTag, strategy))
            } else {
                when (val rawResolver = server.opt("domain_resolver")) {
                    is JSONObject -> {
                        val serverTag = rawResolver.optString("server")
                        if (forceBootstrap || forceProxyBootstrap || serverTag.isBlank() || serverTag !in validTags ||
                            (serverTag in bootstrapAliases && targetResolverTag !in bootstrapAliases)
                        ) rawResolver.put("server", targetResolverTag)
                        if (forceStrategy || !rawResolver.has("strategy")) rawResolver.put("strategy", strategy)
                    }
                    is String -> {
                        val tag = if (forceBootstrap || forceProxyBootstrap || rawResolver in bootstrapAliases || rawResolver !in validTags) {
                            targetResolverTag
                        } else {
                            rawResolver
                        }
                        server.put("domain_resolver", resolver(tag, strategy))
                    }
                }
            }
        }
    }

    private fun attachDomainResolverToOutbounds(
        outbounds: JSONArray?,
        bootstrapTag: String,
        resolverTag: String,
        strategy: String,
        validTags: Set<String>,
        forceBootstrap: Boolean,
        forceStrategy: Boolean,
        bootstrapAliases: Set<String> = emptySet()
    ) {
        if (outbounds == null) return
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            val host = outbound.optString("server")
            if (host.isNotBlank() && !isIpLiteral(host) && !outbound.has("domain_resolver")) {
                outbound.put("domain_resolver", resolver(resolverTag, strategy))
            } else if (outbound.has("domain_resolver")) {
                val rawResolver = outbound.opt("domain_resolver")
                when (rawResolver) {
                    is JSONObject -> {
                        val serverTag = rawResolver.optString("server")
                        if (forceBootstrap || serverTag.isBlank() || serverTag !in validTags ||
                            (serverTag in bootstrapAliases)
                        ) rawResolver.put("server", resolverTag)
                        if (forceStrategy || !rawResolver.has("strategy")) rawResolver.put("strategy", strategy)
                    }
                    is String -> {
                        val tag = if (forceBootstrap || rawResolver in bootstrapAliases || rawResolver !in validTags) resolverTag else rawResolver
                        outbound.put("domain_resolver", resolver(tag, strategy))
                    }
                }
            }
        }
    }

    private fun attachDomainResolverToEndpoints(
        endpoints: JSONArray?,
        bootstrapTag: String,
        resolverTag: String,
        strategy: String,
        validTags: Set<String>,
        forceBootstrap: Boolean,
        forceStrategy: Boolean,
        bootstrapAliases: Set<String> = emptySet()
    ) {
        if (endpoints == null) return
        for (i in 0 until endpoints.length()) {
            val endpoint = endpoints.optJSONObject(i) ?: continue
            val peers = endpoint.optJSONArray("peers") ?: continue
            val hasDomainPeer = (0 until peers.length()).any { index ->
                val address = peers.optJSONObject(index)?.optString("address").orEmpty()
                val host = extractEndpointHost(address)
                host.isNotBlank() && !isIpLiteral(host)
            }
            if (hasDomainPeer && !endpoint.has("domain_resolver")) {
                endpoint.put("domain_resolver", resolver(resolverTag, strategy))
            } else if (endpoint.has("domain_resolver")) {
                val rawResolver = endpoint.opt("domain_resolver")
                when (rawResolver) {
                    is JSONObject -> {
                        val serverTag = rawResolver.optString("server")
                        if (forceBootstrap || serverTag.isBlank() || serverTag !in validTags ||
                            (serverTag in bootstrapAliases)
                        ) rawResolver.put("server", resolverTag)
                        if (forceStrategy || !rawResolver.has("strategy")) rawResolver.put("strategy", strategy)
                    }
                    is String -> {
                        val tag = if (forceBootstrap || rawResolver in bootstrapAliases || rawResolver !in validTags) resolverTag else rawResolver
                        endpoint.put("domain_resolver", resolver(tag, strategy))
                    }
                }
            }
        }
    }

    private fun appendDnsTransportVariants(
        servers: JSONArray,
        selectedTag: String,
        tagPrefix: String,
        domainResolverTag: String,
        detour: String?,
        tcpFirst: Boolean,
        existingTags: MutableSet<String>
    ): List<String> {
        val selected = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
            .firstOrNull { it.optString("tag") == selectedTag } ?: return listOf(selectedTag)
        val selectedType = selected.optString("type").lowercase()
        val host = selected.optString("server").trim().removePrefix("[").removeSuffix("]")
        if (selectedType !in setOf("udp", "tcp", "tls", "https") || host.isBlank()) return listOf(selectedTag)
        val selectedPort = selected.optInt("server_port", when (selectedType) {
            "https" -> 443
            "tls" -> 853
            else -> 53
        })
        val fallbackHost = if (host == "8.8.8.8") "1.1.1.1" else "8.8.8.8"
        val candidates = linkedMapOf<Triple<String, String, Int>, Boolean>()
        fun add(type: String, address: String, port: Int, isSelected: Boolean = false) {
            val key = Triple(type, address, port)
            candidates[key] = (candidates[key] == true) || isSelected
        }
        add(selectedType, host, selectedPort, true)
        add("udp", host, 53)
        add("tcp", host, 53)
        add("tls", host, 853)
        add("udp", fallbackHost, 53)
        add("tcp", fallbackHost, 53)
        add("tls", fallbackHost, 853)
        val indexed = candidates.entries.withIndex()
        val ordered = if (!tcpFirst) indexed.toList() else indexed.sortedWith(
            compareBy<IndexedValue<Map.Entry<Triple<String, String, Int>, Boolean>>> {
                when (it.value.key.first) { "tcp", "https" -> 0; "udp" -> 1; "tls" -> 2; else -> 3 }
            }.thenBy { it.index }
        )
        val result = linkedSetOf<String>()
        for (entry in ordered) {
            val (type, address, port) = entry.value.key
            if (entry.value.value) {
                result += selectedTag
                continue
            }
            val existing = (0 until servers.length()).mapNotNull { servers.optJSONObject(it) }
                .firstOrNull { candidate ->
                    // Reuse an equivalent existing server even when it is the
                    // original selected resolver rather than a generated variant.
                    // This is essential when a second normalization selects a
                    // different first group member (for example TCP before UDP).
                    candidate.optString("type") == type &&
                        candidate.optString("server") == address &&
                        candidate.optInt("server_port", port) == port &&
                        candidate.optString("detour") == detour.orEmpty()
                }
            if (existing != null) {
                result += existing.getString("tag")
                continue
            }
            val safeHost = address.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').ifBlank { "resolver" }
            val tag = uniqueTag("$tagPrefix-$type-$safeHost", existingTags)
            val server = JSONObject()
                .put("type", type)
                .put("tag", tag)
                .put("server", address)
                .put("server_port", port)
            if (type == "udp") server.put("connect_timeout", "5s")
            if (type == "tls") {
                val serverName = when (address) {
                    "1.1.1.1" -> "cloudflare-dns.com"
                    "8.8.8.8" -> "dns.google"
                    else -> address.takeUnless(::isIpLiteral)
                }
                val tls = JSONObject().put("enabled", true)
                if (!serverName.isNullOrBlank()) tls.put("server_name", serverName)
                server.put("tls", tls)
            }
            if (!detour.isNullOrBlank()) server.put("detour", detour)
            if (!isIpLiteral(address) && domainResolverTag.isNotBlank()) {
                server.put("domain_resolver", JSONObject().put("server", domainResolverTag).put("strategy", "prefer_ipv4"))
            }
            servers.put(server)
            existingTags += tag
            result += tag
        }
        return result.toList()
    }

    private fun parseDnsEndpoint(value: String?): Pair<String, Int>? {
        val endpoint = value?.trim().orEmpty()
        if (endpoint.isBlank()) return null
        val host: String
        val port: Int
        if (endpoint.startsWith("[")) {
            val close = endpoint.indexOf(']')
            if (close <= 1) return null
            host = endpoint.substring(1, close)
            port = endpoint.substring(close + 1).removePrefix(":").toIntOrNull() ?: 53
        } else if (endpoint.count { it == ':' } == 1 && endpoint.substringAfterLast(':').toIntOrNull() != null) {
            host = endpoint.substringBeforeLast(':')
            port = endpoint.substringAfterLast(':').toIntOrNull() ?: 53
        } else {
            host = endpoint
            port = 53
        }
        if (!isIpLiteral(host) || port !in 1..65535) return null
        return host to port
    }

    private fun resolver(tag: String, strategy: String) = JSONObject()
        .put("server", tag)
        .put("strategy", strategy)

    private fun firstProxyTag(outbounds: JSONArray?): String? {
        if (outbounds == null) return null
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            if (outbound.optString("type") !in setOf("direct", "block", "dns")) {
                outbound.optString("tag").takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return null
    }

    private fun uniqueTag(base: String, existing: Set<String>): String {
        if (base !in existing) return base
        var index = 2
        while ("$base-$index" in existing) index++
        return "$base-$index"
    }

    private fun isIpLiteral(value: String): Boolean {
        val host = value.trim().removePrefix("[").substringBefore("]").substringBefore('%')
        if (host.contains(':')) {
            return runCatching { InetAddress.getByName(host) is Inet6Address }.getOrDefault(false)
        }
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }
}
