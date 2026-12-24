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
 * The family argument describes application DNS. Core/bootstrap DNS endpoint
 * resolution is independently dual-stack (IPv4 preferred), while Hiddify's
 * default client DNS policy remains IPv4-only.
 */
internal object XrayDnsPolicy {
    const val OUTBOUND_TAG = "goat-dns-out"
    const val DEFAULT_DNS_TAG = "dns-module"
    // Keep the same protected profile fallback order as Hiddify core.
    // The DNS outbound itself is routed through the selected proxy.
    private val upstreams = listOf(
        "tcp://1.1.1.1",
        "tcp://8.8.8.8",
        "1.1.1.1",
        "8.8.8.8",
        "https://dns.google/dns-query",
        "https://sky.rethinkdns.com/dns-query",
        "https://cloudflare-dns.com/dns-query"
    )

    fun apply(
        config: JSONObject,
        ipFamily: String = XrayIpFamilyPolicy.AUTO,
        includeTunDnsRoute: Boolean = true,
        proxyOutboundTag: String? = null,
        mainInboundTag: String? = null,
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

        // Client DNS follows the selected app policy (IPv4-only by default).
        // Proxy-server and DNS-upstream bootstrap above remain dual-stack.
        val perServerStrategy = XrayIpFamilyPolicy.perServerDnsQueryStrategy(ipFamily)
        for (index in 0 until servers.length()) {
            when (val server = servers.opt(index)) {
                is String -> servers.put(
                    index,
                    JSONObject().put("address", server).put("queryStrategy", perServerStrategy)
                )
                is JSONObject -> {
                    // The app-level family policy is authoritative. AUTO must return
                    // both families so applications/CDNs can fall back when one path fails.
                    server.put("queryStrategy", perServerStrategy)
                }
                else -> throw IllegalArgumentException("Xray dns.servers[$index] must be a string or object")
            }
        }

        // Pin DoH bootstrap names to their documented anycast addresses.
        // Existing user host overrides take precedence.
        val hosts = dns.optJSONObject("hosts")?.let { JSONObject(it.toString()) } ?: JSONObject()
        // In IPv6-preferred mode keep the IPv4 resolver address as a real
        // bootstrap fallback. A single IPv6 literal would defeat Happy Eyeballs.
        val bootstrapFamily = if (ipFamily == XrayIpFamilyPolicy.IPV4) XrayIpFamilyPolicy.AUTO else ipFamily
        val cloudflareBootstrap: Any = when (bootstrapFamily) {
            XrayIpFamilyPolicy.IPV4 -> "1.1.1.1"
            XrayIpFamilyPolicy.IPV6 -> JSONArray().put("2606:4700:4700::1111").put("1.1.1.1")
            else -> JSONArray().put("1.1.1.1").put("2606:4700:4700::1111")
        }
        val googleBootstrap: Any = when (bootstrapFamily) {
            XrayIpFamilyPolicy.IPV4 -> "8.8.8.8"
            XrayIpFamilyPolicy.IPV6 -> JSONArray().put("2001:4860:4860::8888").put("8.8.8.8")
            else -> JSONArray().put("8.8.8.8").put("2001:4860:4860::8888")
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
                val resolved = runCatching { resolveDnsHost(hostname, bootstrapFamily) }.getOrDefault(emptyList())
                    .distinctBy { it.hostAddress }
                    .filter { address ->
                        XrayIpFamilyPolicy.isUsableResolvedAddress(address) && when (bootstrapFamily) {
                            XrayIpFamilyPolicy.IPV4 -> address is Inet4Address
                            XrayIpFamilyPolicy.IPV6, XrayIpFamilyPolicy.AUTO -> true
                            else -> false
                        }
                    }
                    .mapNotNull { it.hostAddress?.substringBefore('%') }
                    .distinct()
                    .let { addresses ->
                        when (bootstrapFamily) {
                            XrayIpFamilyPolicy.IPV6 -> addresses.sortedBy {
                                if (it.contains(":")) 0 else 1
                            }
                            else -> addresses.sortedBy {
                                if (it.contains(":")) 1 else 0
                            }
                        }
                    }
                if (resolved.isNotEmpty()) {
                    hosts.put(hostname, if (resolved.size == 1) resolved.first() else JSONArray(resolved))
                }
            }
        }

        // Keep explicit split-DNS servers first, then make the app's secure
        // DoH resolvers the default before any unscoped plain UDP/TCP resolver.
        // Parallel queries could let a carrier-injected plaintext answer win
        // before the protected DoH response, so DNS upstream selection is
        // deliberately sequential.
        val normalizedServers = (0 until servers.length())
            .mapNotNull { servers.optJSONObject(it) }
        val domainSpecificServers = normalizedServers.filter { server ->
            (server.optJSONArray("domains")?.length() ?: 0) > 0 ||
                server.optBoolean("skipFallback", false)
        }
        val protectedDohServers = upstreams.mapNotNull { address ->
            normalizedServers.firstOrNull { it.optString("address") == address }
        }
        val orderedServers = JSONArray()
        (domainSpecificServers + protectedDohServers +
            normalizedServers.filter { it !in domainSpecificServers && it !in protectedDohServers }
        ).distinct().forEach { orderedServers.put(it) }

        dns.put("hosts", hosts)
        dns.put("servers", orderedServers)
        // UseIP preserves dual-stack answers for application DNS and static
        // host mappings in AUTO; IPV4 remains explicitly strict.
        dns.put("queryStrategy", XrayIpFamilyPolicy.dnsQueryStrategy(ipFamily))
        dns.put("enableParallelQuery", false)
        config.put("dns", dns)

        if (config.has("routing") && config.optJSONObject("routing") == null) {
            throw IllegalArgumentException("Xray routing must be an object")
        }
        val routing = config.optJSONObject("routing") ?: JSONObject()
        if (routing.has("rules") && routing.optJSONArray("rules") == null) {
            throw IllegalArgumentException("Xray routing.rules must be an array")
        }
        val existingRules = routing.optJSONArray("rules") ?: JSONArray()
        val actualInboundTags = (0 until (config.optJSONArray("inbounds")?.length() ?: 0))
            .mapNotNull { config.optJSONArray("inbounds")?.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        require(dnsInboundTag !in actualInboundTags) {
            "Xray DNS inbound tag '$dnsInboundTag' conflicts with a configured inbound tag"
        }
        // Older GoatVPN/Xray profiles may carry one of the historical DNS
        // inbound aliases even when dns.tag now names a custom module. Keep
        // real imported inbounds intact, but point stale aliases at the
        // actual internal DNS inbound tag.
        for (index in 0 until existingRules.length()) {
            val rule = existingRules.optJSONObject(index) ?: continue
            when (val raw = rule.opt("inboundTag")) {
                is String -> if (
                    raw in setOf("dns", "dns-module") &&
                    raw != dnsInboundTag && raw !in actualInboundTags
                ) rule.put("inboundTag", dnsInboundTag)
                is JSONArray -> {
                    val mapped = JSONArray()
                    for (tagIndex in 0 until raw.length()) {
                        val tag = raw.optString(tagIndex)
                        val replacement = if (
                            tag in setOf("dns", "dns-module") &&
                            tag != dnsInboundTag && tag !in actualInboundTags
                        ) dnsInboundTag else tag
                        if ((0 until mapped.length()).none { mapped.optString(it) == replacement }) {
                            mapped.put(replacement)
                        }
                    }
                    rule.put("inboundTag", mapped)
                }
                null -> Unit
                else -> throw IllegalArgumentException("Invalid Xray inboundTag routing rule")
            }
        }

        val rules = JSONArray()
        // The Android TUN path must intercept port 53 first. Probe uses a
        // SOCKS inlet instead, so it deliberately omits this TUN-only rule.
        val existingTunDnsRule = if (includeTunDnsRoute) {
            (0 until existingRules.length())
                .mapNotNull { existingRules.optJSONObject(it) }
                .firstOrNull { rule ->
                    val tags = inboundTags(rule)
                    "tun-in" in tags && rule.optString("port") == "53" &&
                        rule.optString("outboundTag") == dnsOutboundTag
                }
        } else null
        if (includeTunDnsRoute) {
            val tunDnsRule = existingTunDnsRule ?: JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put("tun-in"))
                .put("port", "53")
                .put("outboundTag", dnsOutboundTag)
            rules.put(tunDnsRule)
        }

        val proxyRoute = primaryProxyRoute(config, outbounds, proxyOutboundTag, mainInboundTag)
        val outboundProtocols = (0 until outbounds.length()).mapNotNull { index ->
            outbounds.optJSONObject(index)?.let { outbound ->
                outbound.optString("tag").takeIf(String::isNotBlank)
                    ?.let { it to outbound.optString("protocol").lowercase() }
            }
        }.toMap()
        val validBalancerTags = (0 until (routing.optJSONArray("balancers")?.length() ?: 0))
            .mapNotNull { routing.optJSONArray("balancers")?.optJSONObject(it) }
            .filter { isValidProxyBalancer(it, outbounds) }
            .mapNotNull { it.optString("tag").takeIf(String::isNotBlank) }
            .toSet()

        val managedProtectionRules = mutableListOf<JSONObject>()
        if (proxyRoute != null) {
            val (routeField, routeTag) = proxyRoute
            // Carrier DNS injection ranges must not fall through user direct rules.
            val carrierRule = findOrCreateRouteRule(
                existingRules, "ip",
                listOf("10.10.34.0/24", "2001:4188:2:600:10:10:34:0/120"),
                routeField, routeTag
            )
            rules.put(carrierRule)
            managedProtectionRules += carrierRule

            // Protect app-level DoH/DoT connections as well as Xray's own DNS
            // module; these rules cover apps opening their own resolver sockets.
            val secureDnsTargets = collectSecureDnsRouteTargets(dns)
            val protectedDnsDomains = (
                listOf("full:cloudflare-dns.com", "full:dns.google") + secureDnsTargets.domains
            ).distinct()
            val protectedDnsIps = (
                listOf(
                    "1.1.1.1/32", "1.0.0.1/32", "8.8.8.8/32", "8.8.4.4/32",
                    "2606:4700:4700::1111/128", "2606:4700:4700::1001/128",
                    "2001:4860:4860::8888/128", "2001:4860:4860::8844/128"
                ) + secureDnsTargets.ips
            ).distinct()
            val dohDomainRule = findOrCreateRouteRule(
                existingRules, "domain",
                protectedDnsDomains,
                routeField, routeTag
            )
            rules.put(dohDomainRule)
            managedProtectionRules += dohDomainRule

            val dohIpRule = findOrCreateRouteRule(
                existingRules, "ip",
                protectedDnsIps,
                routeField, routeTag
            )
            rules.put(dohIpRule)
            managedProtectionRules += dohIpRule
        }

        val dnsInboundRules = mutableListOf<JSONObject>()
        val otherRules = JSONArray()
        var hasDnsCatchAll = false
        for (index in 0 until existingRules.length()) {
            val existingRule = existingRules.optJSONObject(index) ?: continue
            if (existingRule === existingTunDnsRule) continue
            val inboundTags = inboundTags(existingRule)
            if (includeTunDnsRoute && "tun-in" in inboundTags &&
                existingRule.optString("port") == "53" &&
                existingRule.optString("outboundTag") == dnsOutboundTag
            ) continue
            if (managedProtectionRules.any { managed ->
                    managed === existingRule || isSameManagedProtectionRule(existingRule, managed)
                }) continue
            if (dnsInboundTag in inboundTags) {
                val outboundTag = existingRule.optString("outboundTag")
                val balancerTag = existingRule.optString("balancerTag")
                val validOutbound = outboundTag.isNotBlank() &&
                    outboundProtocols[outboundTag]?.let {
                        it !in setOf("dns", "blackhole", "loopback")
                    } == true
                val validBalancer = balancerTag.isNotBlank() && balancerTag in validBalancerTags
                if (!validOutbound && !validBalancer) {
                    if (proxyRoute == null) continue
                    existingRule.remove("outboundTag")
                    existingRule.remove("balancerTag")
                    existingRule.put(proxyRoute.first, proxyRoute.second)
                } else if (validOutbound && !validBalancer) {
                    existingRule.remove("balancerTag")
                } else if (!validOutbound && validBalancer) {
                    existingRule.remove("outboundTag")
                }
                dnsInboundRules += existingRule
                if (isDnsCatchAllRule(existingRule)) hasDnsCatchAll = true
            } else {
                otherRules.put(existingRule)
            }
        }
        dnsInboundRules.forEach { rules.put(it) }
        if (proxyRoute != null && !hasDnsCatchAll) {
            rules.put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put(dnsInboundTag))
                    .put(proxyRoute.first, proxyRoute.second)
            )
        }
        for (index in 0 until otherRules.length()) rules.put(otherRules.get(index))

        routing.put("rules", rules)
        config.put("routing", routing)
    }

    private fun isSameManagedProtectionRule(rule: JSONObject, managed: JSONObject): Boolean {
        val matchField = when {
            managed.has("ip") -> "ip"
            managed.has("domain") -> "domain"
            else -> return false
        }
        val routeField = when {
            managed.has("outboundTag") -> "outboundTag"
            managed.has("balancerTag") -> "balancerTag"
            else -> return false
        }
        if (rule.optString(routeField) != managed.optString(routeField)) return false
        if (rule.keys().asSequence().any { it !in setOf("type", matchField, routeField) }) return false
        val expected = managed.optJSONArray(matchField) ?: return false
        val actual = rule.optJSONArray(matchField) ?: return false
        if (expected.length() != actual.length()) return false
        return (0 until expected.length()).all { expected.optString(it) == actual.optString(it) }
    }

    private fun inboundTags(rule: JSONObject): List<String> = when (val raw = rule.opt("inboundTag")) {
        is String -> listOf(raw)
        is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
        else -> emptyList()
    }

    private fun isDnsCatchAllRule(rule: JSONObject): Boolean {
        val allowed = setOf("type", "inboundTag", "outboundTag", "balancerTag")
        return rule.keys().asSequence().all { it in allowed }
    }

    private fun findOrCreateRouteRule(
        existingRules: JSONArray,
        matchField: String,
        values: List<String>,
        routeField: String,
        routeTag: String
    ): JSONObject {
        val existing = (0 until existingRules.length())
            .mapNotNull { existingRules.optJSONObject(it) }
            .firstOrNull { rule ->
                if (rule.optString(routeField) != routeTag) return@firstOrNull false
                if (rule.keys().asSequence().any { it !in setOf("type", matchField, routeField) }) {
                    return@firstOrNull false
                }
                val actual = rule.optJSONArray(matchField) ?: return@firstOrNull false
                values.all { expected ->
                    (0 until actual.length()).any { actual.optString(it) == expected }
                }
            }
        return existing ?: JSONObject()
            .put("type", "field")
            .put(matchField, JSONArray(values))
            .put(routeField, routeTag)
    }

    private fun isValidProxyBalancer(balancer: JSONObject, outbounds: JSONArray): Boolean {
        val selectors = balancer.optJSONArray("selector") ?: JSONArray()
        val protocols = (0 until outbounds.length()).mapNotNull { index ->
            outbounds.optJSONObject(index)?.let { outbound ->
                outbound.optString("tag").takeIf(String::isNotBlank)
                    ?.let { it to outbound.optString("protocol").lowercase() }
            }
        }.toMap()
        val matched = protocols.keys.filter { tag ->
            (0 until selectors.length()).any { index ->
                val pattern = selectors.optString(index)
                pattern.isNotBlank() && runCatching { Regex(pattern).containsMatchIn(tag) }.getOrDefault(false)
            }
        }
        if (matched.isNotEmpty()) {
            return matched.all { protocols[it] !in setOf("freedom", "blackhole", "dns", "loopback") }
        }
        val fallback = balancer.optString("fallbackTag")
        return fallback.isNotBlank() &&
            protocols[fallback]?.let { it !in setOf("freedom", "blackhole", "dns", "loopback") } == true
    }

    private data class SecureDnsRouteTargets(
        val domains: List<String>,
        val ips: List<String>
    )

    /**
     * Protect app-originated DoH/DoT/DoQ connections too, not only the two
     * built-in resolvers. Otherwise an imported custom secure resolver can be
     * routed by a user's direct/IP rules and leak outside the selected proxy.
     */
    private fun collectSecureDnsRouteTargets(dns: JSONObject): SecureDnsRouteTargets {
        val domains = linkedSetOf<String>()
        val ips = linkedSetOf<String>()
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        for (index in 0 until servers.length()) {
            val address = when (val server = servers.opt(index)) {
                is String -> server
                is JSONObject -> server.optString("address")
                else -> ""
            }.trim()
            if (address.isBlank()) continue
            val uri = runCatching { URI(address) }.getOrNull() ?: continue
            if (uri.scheme?.lowercase() !in setOf("https", "tls", "quic", "h3")) continue
            val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.substringBefore('%')
                ?.trim()?.lowercase().orEmpty()
            if (host.isBlank()) continue
            val looksLikeIp = host.contains(":") ||
                host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
            if (looksLikeIp) {
                val parsed = runCatching { InetAddress.getByName(host) }.getOrNull() ?: continue
                val isUniqueLocalIpv6 = parsed is Inet6Address &&
                    (parsed.address[0].toInt() and 0xfe) == 0xfc
                if (parsed.isAnyLocalAddress || parsed.isLoopbackAddress ||
                    parsed.isLinkLocalAddress || parsed.isSiteLocalAddress ||
                    parsed.isMulticastAddress || isUniqueLocalIpv6
                ) continue
                when (parsed) {
                    is Inet4Address -> ips += parsed.hostAddress + "/32"
                    is Inet6Address -> ips += parsed.hostAddress.substringBefore('%') + "/128"
                }
            } else {
                domains += "full:" + host
            }
        }
        return SecureDnsRouteTargets(domains.toList(), ips.toList())
    }

    private fun extractDnsServerHostname(rawAddress: String): String? {
        val value = rawAddress.trim()
        if (value.isBlank()) return null
        val host = (if (value.contains("://")) {
            // URI.host can be null for resolver authorities that are valid
            // to Android's URL stack but not accepted by java.net.URI's
            // strict host parser. Fall back to URL parsing before giving up.
            val parsed = runCatching { URI(value).host }.getOrNull()
                ?: runCatching { java.net.URL(value).host }.getOrNull()
            parsed?.removePrefix("[")?.removeSuffix("]")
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

    private fun primaryProxyRoute(
        config: JSONObject,
        outbounds: JSONArray,
        preferredProxyTag: String?,
        mainInboundTag: String?
    ): Pair<String, String>? {
        val protocols = (0 until outbounds.length()).mapNotNull { index ->
            outbounds.optJSONObject(index)?.let { outbound ->
                outbound.optString("tag").takeIf(String::isNotBlank)
                    ?.let { it to outbound.optString("protocol").lowercase() }
            }
        }.toMap()
        // If the profile declares a catch-all route for the actual TUN/SOCKS
        // inbound, honor its balancer/outbound. This preserves policy groups
        // instead of sending DNS through an unrelated first outbound.
        val routingRules = config.optJSONObject("routing")?.optJSONArray("rules") ?: JSONArray()
        val allowedCatchAllKeys = setOf("type", "inboundTag", "outboundTag", "balancerTag", "ruleTag")
        for (index in 0 until routingRules.length()) {
            val rule = routingRules.optJSONObject(index) ?: continue
            val hasOtherMatchCriteria = rule.keys().asSequence().any { it !in allowedCatchAllKeys }
            if (hasOtherMatchCriteria) continue
            val rawInbound = rule.opt("inboundTag")
            val inboundTags = when (rawInbound) {
                is JSONArray -> (0 until rawInbound.length()).map { rawInbound.optString(it) }
                is String -> listOf(rawInbound)
                else -> emptyList()
            }
            if (mainInboundTag.isNullOrBlank()) {
                if (inboundTags.isNotEmpty()) continue
            } else {
                val expectedInboundTags = if (mainInboundTag in setOf("tun", "tun-in")) {
                    setOf(mainInboundTag, "tun", "tun-in")
                } else {
                    setOf(mainInboundTag)
                }
                if (inboundTags.isNotEmpty() && inboundTags.none { it in expectedInboundTags }) continue
            }
            val balancerTag = rule.optString("balancerTag")
            if (balancerTag.isNotBlank()) {
                val balancer = config.optJSONObject("routing")?.optJSONArray("balancers")
                    ?.let { balancers ->
                        (0 until balancers.length()).mapNotNull { balancers.optJSONObject(it) }
                            .firstOrNull {
                                it.optString("tag") == balancerTag && isValidProxyBalancer(it, outbounds)
                            }
                    }
                if (balancer != null) return "balancerTag" to balancerTag
            }
            val outboundTag = rule.optString("outboundTag")
            val protocol = protocols[outboundTag]
            if (protocol != null && protocol !in setOf("freedom", "blackhole", "dns", "loopback")) {
                return "outboundTag" to outboundTag
            }
        }
        if (!preferredProxyTag.isNullOrBlank()) {
            val protocol = protocols[preferredProxyTag]
            if (protocol != null && protocol !in setOf("freedom", "blackhole", "dns", "loopback")) {
                return "outboundTag" to preferredProxyTag
            }
            val preferredBalancer = config.optJSONObject("routing")?.optJSONArray("balancers")
                ?.let { balancers ->
                    (0 until balancers.length()).mapNotNull { balancers.optJSONObject(it) }
                        .firstOrNull { it.optString("tag") == preferredProxyTag && isValidProxyBalancer(it, outbounds) }
                }
            if (preferredBalancer != null) return "balancerTag" to preferredProxyTag
        }
        val balancers = config.optJSONObject("routing")?.optJSONArray("balancers")
        if (balancers != null) {
            for (index in 0 until balancers.length()) {
                val balancer = balancers.optJSONObject(index) ?: continue
                val tag = balancer.optString("tag")
                if (tag.isNotBlank() && isValidProxyBalancer(balancer, outbounds)) {
                    return "balancerTag" to tag
                }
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
