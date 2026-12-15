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

    fun apply(config: JSONObject) {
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

        val servers = JSONArray()
        upstreams.forEach { upstream -> servers.put(upstream) }

        // Pin DoH bootstrap names to their documented anycast addresses.
        // This keeps TLS hostname verification/SNI intact without requiring
        // a DNS lookup to resolve the DNS provider itself.
        val hosts = JSONObject()
            .put("cloudflare-dns.com", "1.1.1.1")
            .put("dns.google", "8.8.8.8")

        config.put(
            "dns",
            JSONObject()
                .put("hosts", hosts)
                .put("servers", servers)
                .put("queryStrategy", QUERY_STRATEGY)
                .put("enableParallelQuery", true)
        )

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
