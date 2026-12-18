package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * Routes classic DNS requests from the Android TUN into Xray's built-in DNS
 * engine. Upstream resolution uses DoH over the already-selected proxy
 * outbound, avoiding dependence on UDP/53 support on the remote proxy.
 *
 * Address family: AAAA answers are withheld (QUERY_STRATEGY = "UseIPv4")
 * until IPv6 egress through the proxy is verified. Diagnostics showed that
 * with "UseIP" nearly all Google traffic (28 of 30 TCP flows) went over IPv6
 * while the app's own IPv6 probes never succeeded for any config, so Google
 * pages hung although every IPv4-based health test passed. Switch the
 * constant back to "UseIP" once a config is known to support IPv6.
 */
internal object XrayDnsPolicy {
    const val OUTBOUND_TAG = "goat-dns-out"
    const val QUERY_STRATEGY = "UseIPv4"

    private val upstreams = listOf(
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/dns-query"
    )

    fun apply(config: JSONObject, ipFamily: String = XrayIpFamilyPolicy.AUTO) {
        val outbounds = config.optJSONArray("outbounds")
            ?: throw IllegalStateException("Xray config has no outbounds")

        require((0 until outbounds.length()).none { index ->
            outbounds.optJSONObject(index)?.optString("tag") == OUTBOUND_TAG
        }) {
            "Xray config already contains reserved outbound tag $OUTBOUND_TAG"
        }

        outbounds.put(
            JSONObject()
                .put("tag", OUTBOUND_TAG)
                .put("protocol", "dns")
        )

        // Preserve imported DNS hosts, servers, and resolver options. The
        // app's DoH upstreams are appended as fallback rather than replacing
        // user-supplied records and split-DNS servers.
        val dns = config.optJSONObject("dns")?.let { JSONObject(it.toString()) } ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        val existingServerStrings = (0 until servers.length()).mapNotNull { index ->
            servers.optString(index).takeIf { it.isNotBlank() }
        }.toSet()
        upstreams.filterNot { it in existingServerStrings }.forEach { servers.put(it) }

        // Pin DoH bootstrap names to their documented anycast addresses.
        // Existing user host overrides take precedence.
        val hosts = dns.optJSONObject("hosts")?.let { JSONObject(it.toString()) } ?: JSONObject()
        if (!hosts.has("cloudflare-dns.com")) hosts.put("cloudflare-dns.com", "1.1.1.1")
        if (!hosts.has("dns.google")) hosts.put("dns.google", "8.8.8.8")

        dns.put("hosts", hosts)
        dns.put("servers", servers)
        // Keep the conservative IPv4 policy until outbound IPv6 is verified
        // for the active profile; this is intentionally not an IPv6 guarantee.
        dns.put("queryStrategy", XrayIpFamilyPolicy.dnsQueryStrategy(ipFamily))
        dns.put("enableParallelQuery", true)
        config.put("dns", dns)

        val routing = config.optJSONObject("routing") ?: JSONObject()
        val existingRules = routing.optJSONArray("rules") ?: JSONArray()
        val rules = JSONArray()

        // Must precede any user/default routing rules so DNS from TUN is
        // handled by Xray's DNS outbound instead of being sent as raw UDP/53.
        rules.put(
            JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put("tun-in"))
                .put("port", "53")
                .put("outboundTag", OUTBOUND_TAG)
        )

        for (index in 0 until existingRules.length()) {
            rules.put(existingRules.get(index))
        }

        routing.put("rules", rules)
        config.put("routing", routing)
    }
}
