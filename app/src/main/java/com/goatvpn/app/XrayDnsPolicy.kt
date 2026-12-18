package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * Routes classic DNS requests from the Android TUN into Xray's built-in DNS
 * engine. Upstream resolution uses DoH over the already-selected proxy
 * outbound, avoiding dependence on UDP/53 support on the remote proxy.
 *
 * DNS query strategy follows the selected outbound family: AUTO keeps
 * application DNS on IPv4 while proxy-server hostnames are resolved to both
 * families and dialed with Happy Eyeballs; IPV4 and IPV6 force the matching
 * DNS answer family. AUTO remains conservative because previous diagnostics
 * showed Google traffic failing when IPv6 was preferred before egress worked.
 */
internal object XrayDnsPolicy {
    const val OUTBOUND_TAG = "goat-dns-out"
    const val DEFAULT_DNS_TAG = "dns-module"
    private val upstreams = listOf(
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/dns-query"
    )

    fun apply(
        config: JSONObject,
        ipFamily: String = XrayIpFamilyPolicy.AUTO,
        resolveDnsHost: ((String, String) -> List<InetAddress>)? = null
    ) {
        val outbounds = config.optJSONArray("outbounds")
            ?: throw IllegalStateException("Xray config has no outbounds")

        val existingOutboundTags = (0 until outbounds.length())
            .mapNotNull { outbounds.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        val existingDnsOutboundTag = (0 until outbounds.length())
            .mapNotNull { outbounds.optJSONObject(it) }
            .firstOrNull {
                it.optString("protocol").equals("dns", ignoreCase = true) &&
                    it.optString("tag").let { tag -> tag == OUTBOUND_TAG || tag.startsWith("$OUTBOUND_TAG-") }
            }
            ?.optString("tag")
        var dnsOutboundTag = existingDnsOutboundTag ?: OUTBOUND_TAG
        if (existingDnsOutboundTag == null) {
            var suffix = 2
            while (dnsOutboundTag in existingOutboundTags) {
                dnsOutboundTag = "$OUTBOUND_TAG-$suffix"
                suffix++
            }
            outbounds.put(
                JSONObject()
                    .put("tag", dnsOutboundTag)
                    .put("protocol", "dns")
            )
        }

        // Preserve imported DNS hosts, servers, and resolver options. The
        // app's DoH upstreams are appended as fallback rather than replacing
        // user-supplied records and split-DNS servers. The active family policy
        // is applied explicitly to each nameserver below.
        if (config.has("dns") && config.optJSONObject("dns") == null) {
            throw IllegalArgumentException("Xray dns must be an object")
        }
        val originalDns = config.optJSONObject("dns")
        if (originalDns?.has("servers") == true && originalDns.optJSONArray("servers") == null) {
            throw IllegalArgumentException("Xray dns.servers must be an array")
        }
        if (originalDns?.has("hosts") == true && originalDns.optJSONObject("hosts") == null) {
            throw IllegalArgumentException("Xray dns.hosts must be an object")
        }
        val dns = originalDns?.let { JSONObject(it.toString()) } ?: JSONObject()
        val dnsInboundTag = dns.optString("tag").trim().ifBlank { DEFAULT_DNS_TAG }
        dns.put("tag", dnsInboundTag)
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        val existingServerStrings = mutableSetOf<String>()
        for (index in 0 until servers.length()) {
            when (val server = servers.opt(index)) {
                is String -> if (server.isNotBlank()) existingServerStrings += server
                is JSONObject -> {
                    val address = server.optString("address").trim()
                    require(address.isNotBlank()) { "Xray dns.servers[$index] has no address" }
                    existingServerStrings += address
                }
                else -> throw IllegalArgumentException("Xray dns.servers[$index] must be a string or object")
            }
        }
        upstreams.filterNot { it in existingServerStrings }.forEach { servers.put(it) }

        // The global UseIP policy is required so static outbound host mappings
        // can contain both A and AAAA. Per-server policy keeps ordinary app DNS
        // on IPv4 in AUTO unless the user explicitly selected IPv6.
        val perServerStrategy = XrayIpFamilyPolicy.perServerDnsQueryStrategy(ipFamily)
        for (index in 0 until servers.length()) {
            when (val server = servers.opt(index)) {
                is String -> servers.put(
                    index,
                    JSONObject().put("address", server).put("queryStrategy", perServerStrategy)
                )
                is JSONObject -> {
                    val currentStrategy = server.optString("queryStrategy")
                    val validStrategies = setOf("UseIP", "UseIPv4", "UseIPv6", "UseIPv4v6")
                    if (ipFamily != XrayIpFamilyPolicy.AUTO ||
                        !server.has("queryStrategy") ||
                        currentStrategy !in validStrategies
                    ) {
                        server.put("queryStrategy", perServerStrategy)
                    }
                }
                else -> throw IllegalArgumentException("Xray dns.servers[$index] must be a string or object")
            }
        }

        // Pin DoH bootstrap names to their documented anycast addresses.
        // Existing user host overrides take precedence.
        val hosts = dns.optJSONObject("hosts")?.let { JSONObject(it.toString()) } ?: JSONObject()
        val cloudflareBootstrap = if (ipFamily == XrayIpFamilyPolicy.IPV6) {
            "2606:4700:4700::1111"
        } else {
            "1.1.1.1"
        }
        val googleBootstrap = if (ipFamily == XrayIpFamilyPolicy.IPV6) {
            "2001:4860:4860::8888"
        } else {
            "8.8.8.8"
        }
        if (!hosts.has("cloudflare-dns.com")) hosts.put("cloudflare-dns.com", cloudflareBootstrap)
        if (!hosts.has("dns.google")) hosts.put("dns.google", googleBootstrap)

        // Custom DoH/DoT hostnames also need a physical-network bootstrap
        // mapping. Otherwise the DNS client can recursively ask the same
        // unresolved upstream to resolve its own hostname.
        if (resolveDnsHost != null) {
            for (index in 0 until servers.length()) {
                val rawAddress = when (val server = servers.opt(index)) {
                    is String -> server
                    is JSONObject -> server.optString("address")
                    else -> ""
                }
                val hostname = extractDnsServerHostname(rawAddress) ?: continue
                if (hosts.has(hostname)) continue
                val resolved = runCatching { resolveDnsHost(hostname, ipFamily) }.getOrDefault(emptyList())
                    .distinctBy { it.hostAddress }
                    .filter { address ->
                        XrayIpFamilyPolicy.isUsableResolvedAddress(address) && when (ipFamily) {
                            XrayIpFamilyPolicy.IPV4 -> address is Inet4Address
                            XrayIpFamilyPolicy.IPV6 -> address is Inet6Address
                            else -> true
                        }
                    }
                    .mapNotNull { it.hostAddress?.substringBefore('%') }
                    .distinct()
                if (resolved.isNotEmpty()) {
                    hosts.put(hostname, if (resolved.size == 1) resolved.first() else JSONArray(resolved))
                }
            }
        }

        dns.put("hosts", hosts)
        dns.put("servers", servers)
        // Global UseIP preserves dual-stack static host mappings in AUTO;
        // per-server queryStrategy above keeps normal application DNS filtered.
        dns.put("queryStrategy", XrayIpFamilyPolicy.dnsQueryStrategy(ipFamily))
        if (!dns.has("enableParallelQuery")) dns.put("enableParallelQuery", true)
        config.put("dns", dns)

        if (config.has("routing") && config.optJSONObject("routing") == null) {
            throw IllegalArgumentException("Xray routing must be an object")
        }
        val routing = config.optJSONObject("routing") ?: JSONObject()
        if (routing.has("rules") && routing.optJSONArray("rules") == null) {
            throw IllegalArgumentException("Xray routing.rules must be an array")
        }
        val existingRules = routing.optJSONArray("rules") ?: JSONArray()
        val rules = JSONArray()

        // Must precede any user/default routing rules so DNS from TUN is
        // handled by Xray's DNS outbound instead of being sent as raw UDP/53.
        val hasTunDnsRoute = (0 until existingRules.length()).any { index ->
            val rule = existingRules.optJSONObject(index) ?: return@any false
            val inboundTags = when (val raw = rule.opt("inboundTag")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                else -> emptyList()
            }
            "tun-in" in inboundTags &&
                rule.optString("port") == "53" &&
                rule.optString("outboundTag") == dnsOutboundTag
        }
        if (!hasTunDnsRoute) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put("tun-in"))
                    .put("port", "53")
                    .put("outboundTag", dnsOutboundTag)
            )
        }

        // Xray's internal DNS inbound is tagged "dns". Route its DoH
        // transport through the selected proxy outbound; otherwise upstream
        // DNS can silently use the default/direct route and leak queries.
        val proxyRoute = primaryProxyRoute(config, outbounds)
        if (proxyRoute != null) {
            val (routeField, routeTag) = proxyRoute
            val outboundProtocols = (0 until outbounds.length()).mapNotNull { index ->
                outbounds.optJSONObject(index)?.let { outbound ->
                    outbound.optString("tag").takeIf(String::isNotBlank)
                        ?.let { it to outbound.optString("protocol").lowercase() }
                }
            }.toMap()
            val balancerTags = (0 until (routing.optJSONArray("balancers")?.length() ?: 0))
                .mapNotNull { routing.optJSONArray("balancers")?.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
                .toSet()
            val alreadyRouted = (0 until existingRules.length()).any { index ->
                val rule = existingRules.optJSONObject(index) ?: return@any false
                val inboundTags = when (val raw = rule.opt("inboundTag")) {
                    is String -> listOf(raw)
                    is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                    else -> emptyList()
                }
                val outboundTag = rule.optString("outboundTag")
                val balancerTag = rule.optString("balancerTag")
                val validOutbound = outboundTag.isNotBlank() &&
                    outboundProtocols[outboundTag]?.let { it !in setOf("dns", "blackhole", "loopback") } == true
                dnsInboundTag in inboundTags && (validOutbound || balancerTag in balancerTags)
            }
            if (!alreadyRouted) {
                rules.put(
                    JSONObject()
                        .put("type", "field")
                        .put("inboundTag", JSONArray().put(dnsInboundTag))
                        .put(routeField, routeTag)
                )
            }
        }

        // Drop stale DNS-inbound routes. Leaving a rule that references a
        // missing outbound/balancer (or a non-proxy DNS/blackhole outbound)
        // after inserting the replacement would still leave the imported
        // routing table invalid and could shadow the safe route.
        val knownBalancerTags = (0 until (routing.optJSONArray("balancers")?.length() ?: 0))
            .mapNotNull { routing.optJSONArray("balancers")?.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        val knownOutboundProtocols = (0 until outbounds.length()).mapNotNull { index ->
            outbounds.optJSONObject(index)?.let { outbound ->
                outbound.optString("tag").takeIf(String::isNotBlank)
                    ?.let { it to outbound.optString("protocol").lowercase() }
            }
        }.toMap()
        for (index in 0 until existingRules.length()) {
            val existingRule = existingRules.optJSONObject(index)
            if (existingRule != null) {
                val inboundTags = when (val raw = existingRule.opt("inboundTag")) {
                    is String -> listOf(raw)
                    is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                    else -> emptyList()
                }
                if (dnsInboundTag in inboundTags) {
                    val outboundTag = existingRule.optString("outboundTag")
                    val balancerTag = existingRule.optString("balancerTag")
                    val validOutbound = outboundTag.isNotBlank() &&
                        knownOutboundProtocols[outboundTag]?.let {
                            it !in setOf("dns", "blackhole", "loopback")
                        } == true
                    val validBalancer = balancerTag.isNotBlank() && balancerTag in knownBalancerTags
                    if (!validOutbound && !validBalancer) continue
                }
            }
            rules.put(existingRules.get(index))
        }

        routing.put("rules", rules)
        config.put("routing", routing)
    }

    private fun extractDnsServerHostname(rawAddress: String): String? {
        val value = rawAddress.trim()
        if (value.isBlank()) return null
        val host = (if (value.contains("://")) {
            runCatching { URI(value).host }.getOrNull()?.removePrefix("[")?.removeSuffix("]")
        } else if (value.count { it == ':' } == 1 &&
            value.substringAfterLast(':').toIntOrNull() != null
        ) {
            value.substringBeforeLast(':')
        } else {
            value.removePrefix("[").substringBefore("]").substringBefore('%')
        }) ?: return null
        if (host.isBlank()) return null
        val ipv4Parts = host.split(".")
        val looksLikeIpv4 = ipv4Parts.size == 4 &&
            ipv4Parts.all { it.toIntOrNull()?.let { part -> part in 0..255 } == true }
        if (looksLikeIpv4 || host.contains(":")) return null
        return host
    }

    private fun primaryProxyRoute(config: JSONObject, outbounds: JSONArray): Pair<String, String>? {
        val balancers = config.optJSONObject("routing")?.optJSONArray("balancers")
        if (balancers != null) {
            for (index in 0 until balancers.length()) {
                val tag = balancers.optJSONObject(index)?.optString("tag").orEmpty()
                if (tag.isNotBlank()) return "balancerTag" to tag
            }
        }
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val tag = outbound.optString("tag").orEmpty()
            val protocol = outbound.optString("protocol").orEmpty().lowercase()
            if (tag.isBlank()) continue
            if (protocol in setOf("freedom", "blackhole", "dns", "loopback")) continue
            return "outboundTag" to tag
        }
        return null
    }
}
