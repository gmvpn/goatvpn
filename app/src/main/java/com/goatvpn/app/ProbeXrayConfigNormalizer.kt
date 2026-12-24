package com.goatvpn.app

import com.gmvpn.engine.NativeOutboundRoutingPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress

/**
 * Builds the isolated Xray configuration used by Probe.
 *
 * It reuses GoatVPN's DNS and IP-family policies while retaining explicit
 * DNS-specific routing and every imported user rule.
 */
internal object ProbeXrayConfigNormalizer {
    data class Result(
        val selectedOutboundTag: String,
        val resolvedProxyHostCount: Int,
        val unresolvedProxyHostCount: Int,
        val dnsServerCount: Int
    )

    fun prepare(
        config: JSONObject,
        resolveHost: (String, String) -> List<InetAddress>
    ): Result {
        val outbounds = config.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray config has no outbounds array")
        require(outbounds.length() > 0) { "Xray config has no outbounds" }

        val dns = config.optJSONObject("dns") ?: JSONObject()
        if (dns.optString("tag") == "probe-socks-in") {
            dns.put("tag", "probe-xray-dns-module")
        }
        val dnsInboundTag = dns.optString("tag").ifBlank { XrayDnsPolicy.DEFAULT_DNS_TAG }
        if (config.has("dns")) config.put("dns", dns)
        val originalInboundTags = (0 until (config.optJSONArray("inbounds")?.length() ?: 0))
            .mapNotNull { config.optJSONArray("inbounds")?.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        require(dnsInboundTag !in originalInboundTags) {
            "Xray DNS inbound tag conflicts with imported Probe inbound: " + dnsInboundTag
        }

        val routing = config.optJSONObject("routing") ?: JSONObject()
        if (routing.has("rules") && routing.optJSONArray("rules") == null) {
            throw IllegalArgumentException("Xray routing.rules must be an array")
        }
        val originalRules = routing.optJSONArray("rules") ?: JSONArray()
        // The helper service replaces imported inbounds with one SOCKS inlet.
        // Remap their routing references to that inlet, while retaining the
        // internal DNS inbound tag for DNS-specific/split-DNS rules.
        for (index in 0 until originalRules.length()) {
            val rule = originalRules.optJSONObject(index) ?: continue
            when (val rawTags = rule.opt("inboundTag")) {
                is String -> {
                    val replacement = when {
                        rawTags == dnsInboundTag -> dnsInboundTag
                        rawTags in originalInboundTags -> "probe-socks-in"
                        rawTags == "dns" || rawTags == "dns-module" -> dnsInboundTag
                        else -> "probe-socks-in"
                    }
                    rule.put("inboundTag", JSONArray().put(replacement))
                }
                is JSONArray -> {
                    val mapped = JSONArray()
                    for (tagIndex in 0 until rawTags.length()) {
                        val tag = rawTags.optString(tagIndex)
                        val replacement = when {
                            tag == dnsInboundTag -> dnsInboundTag
                            tag in originalInboundTags -> "probe-socks-in"
                            tag == "dns" || tag == "dns-module" -> dnsInboundTag
                            else -> "probe-socks-in"
                        }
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
        routing.put("rules", originalRules)
        config.put("routing", routing)

        val selectedTag = NativeOutboundRoutingPolicy.ensureXrayFallback(config, "probe-socks-in")
        val selectedRoute = NativeOutboundRoutingPolicy.selectXrayRouteForInbound(
            config, "probe-socks-in", selectedTag
        )
        val familyResult = XrayIpFamilyPolicy.apply(
            outbounds,
            XrayIpFamilyPolicy.IPV4,
            strict = true,
            resolveHost = resolveHost
        )
        val resolvedDns = config.optJSONObject("dns") ?: JSONObject()
        val hosts = resolvedDns.optJSONObject("hosts") ?: JSONObject()
        val resolvedKeys = familyResult.dnsHosts.keys()
        while (resolvedKeys.hasNext()) {
            val hostname = resolvedKeys.next()
            if (!hosts.has(hostname)) hosts.put(hostname, familyResult.dnsHosts.get(hostname))
        }
        resolvedDns.put("hosts", hosts)
        config.put("dns", resolvedDns)

        XrayDnsPolicy.apply(
            config,
            XrayIpFamilyPolicy.IPV4,
            includeTunDnsRoute = false,
            proxyOutboundTag = selectedTag,
            mainInboundTag = "probe-socks-in",
            // Probe remains IPv4-only until its own IPv6 reachability has
            // been measured. Do not inherit XrayDnsPolicy's dual-stack
            // bootstrap default for the main app.
            resolveDnsHost = { hostname, _ ->
                resolveHost(hostname, XrayIpFamilyPolicy.IPV4)
                    .filterIsInstance<java.net.Inet4Address>()
            }
        )

        // XrayDnsPolicy normalizes imported DNS settings and may rebuild the
        // hosts object. Re-apply the physical-network proxy bootstrap pins
        // after that normalization so every proxy hostname remains resolvable
        // without relying on the DNS module to preserve an intermediate map.
        val finalDns = config.optJSONObject("dns") ?: JSONObject()
        val finalHosts = finalDns.optJSONObject("hosts") ?: JSONObject()
        val proxyHostKeys = familyResult.dnsHosts.keys()
        while (proxyHostKeys.hasNext()) {
            val hostname = proxyHostKeys.next()
            if (!finalHosts.has(hostname)) {
                finalHosts.put(hostname, familyResult.dnsHosts.get(hostname))
            }
        }
        finalDns.put("hosts", finalHosts)
        config.put("dns", finalDns)

        // JSONArray.put(index, value) replaces an existing item on Android.
        // Construct a fresh array so the forced Probe route never deletes the
        // user's first rule or any DNS/split-routing rule.
        val finalRouting = config.optJSONObject("routing") ?: JSONObject()
        val rules = finalRouting.optJSONArray("rules") ?: JSONArray()
        val prepended = JSONArray().put(
            JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put("probe-socks-in"))
                .put(selectedRoute.first, selectedRoute.second)
        )
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            val inboundTags = when (val raw = rule.opt("inboundTag")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                else -> emptyList()
            }
            val isDuplicateProbeFallback = rule.optString("outboundTag") == selectedTag &&
                inboundTags.size == 1 && inboundTags[0] == "probe-socks-in" &&
                rule.keys().asSequence().all { it in setOf("type", "inboundTag", "outboundTag") }
            if (!isDuplicateProbeFallback) prepended.put(rule)
        }
        finalRouting.put("rules", prepended)
        config.put("routing", finalRouting)

        return Result(
            selectedOutboundTag = selectedTag,
            resolvedProxyHostCount = familyResult.resolvedHostCount,
            unresolvedProxyHostCount = familyResult.unresolvedHostCount,
            dnsServerCount = config.optJSONObject("dns")?.optJSONArray("servers")?.length() ?: 0
        )
    }
}
