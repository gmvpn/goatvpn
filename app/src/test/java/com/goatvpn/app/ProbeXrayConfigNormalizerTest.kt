package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class ProbeXrayConfigNormalizerTest {
    private fun resolve(hostname: String, family: String): List<InetAddress> {
        assertTrue(hostname.isNotBlank())
        assertTrue(family == XrayIpFamilyPolicy.AUTO)
        return listOf(
            InetAddress.getByName("203.0.113.53"),
            InetAddress.getByName("2001:db8::53")
        )
    }

    @Test
    fun prependsProbeRouteWithoutDroppingUserOrDnsRules() {
        val domainRule = JSONObject()
            .put("type", "field")
            .put("domain", JSONArray().put("domain:example.org"))
            .put("outboundTag", "direct")
        val dnsRule = JSONObject()
            .put("type", "field")
            .put("inboundTag", "dns-module")
            .put("outboundTag", "direct")
        val tunRule = JSONObject()
            .put("type", "field")
            .put("inboundTag", JSONArray().put("tun-in"))
            .put("outboundTag", "direct")
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy")
                    .put("settings", JSONObject().put("vnext", JSONArray().put(
                        JSONObject().put("address", "node.example.com").put("port", 443)
                    ))))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("dns", JSONObject().put("tag", "dns-module")
                .put("servers", JSONArray().put(JSONObject()
                    .put("address", "https://resolver.example/dns-query"))))
            .put("routing", JSONObject().put("rules", JSONArray()
                .put(domainRule).put(dnsRule).put(tunRule)))
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "tun-in")))

        val result = ProbeXrayConfigNormalizer.prepare(config, ::resolve)

        assertEquals("proxy", result.selectedOutboundTag)
        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val probeRule = rules.getJSONObject(0)
        assertEquals("probe-socks-in", probeRule.getJSONArray("inboundTag").getString(0))
        assertEquals("proxy", probeRule.getString("outboundTag"))
        assertTrue((0 until rules.length()).none {
            val rule = rules.optJSONObject(it) ?: return@none false
            val tags = rule.optJSONArray("inboundTag")
            tags != null && tags.optString(0) == "tun-in" && rule.optString("port") == "53"
        })
        assertTrue((0 until rules.length()).any {
            rules.optJSONObject(it)?.optJSONArray("domain")?.optString(0) == "domain:example.org"
        })
        assertTrue((0 until rules.length()).any {
            val rule = rules.optJSONObject(it) ?: return@any false
            val inboundTags = when (val raw = rule.opt("inboundTag")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                else -> emptyList()
            }
            "dns-module" in inboundTags && rule.optString("outboundTag") == "direct"
        })
        assertEquals("node.example.com", config.getJSONArray("outbounds")
            .getJSONObject(0).getJSONObject("settings").getJSONArray("vnext")
            .getJSONObject(0).getString("address"))
        val hosts = config.getJSONObject("dns").getJSONObject("hosts")
        // AUTO intentionally retains both A and AAAA bootstrap records so
        // Xray can apply Happy Eyeballs to proxy and DNS upstream connections.
        for (hostname in listOf("node.example.com", "resolver.example")) {
            val value = hosts.get(hostname)
            val addresses = when (value) {
                is JSONArray -> (0 until value.length()).map { value.getString(it) }
                is String -> listOf(value)
                else -> emptyList()
            }
            assertTrue("$hostname must retain its IPv4 bootstrap address", "203.0.113.53" in addresses)
            assertTrue("$hostname must retain its IPv6 bootstrap address", "2001:db8:0:0:0:0:0:53" in addresses ||
                "2001:db8::53" in addresses)
        }
        assertTrue(result.dnsServerCount >= 3)
    }

    @Test
    fun preservesMainPolicyBalancerForProbeTrafficAndDns() {
        val config = JSONObject()
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "tun-in")))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "unused-first"))
                .put(JSONObject().put("protocol", "vmess").put("tag", "policy-node"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(
                    JSONObject().put("tag", "main-policy")
                        .put("selector", JSONArray().put("^policy-node$"))
                        .put("fallbackTag", "policy-node")
                ))
                .put("rules", JSONArray().put(
                    JSONObject().put("type", "field")
                        .put("inboundTag", JSONArray().put("tun-in"))
                        .put("balancerTag", "main-policy")
                )))

        ProbeXrayConfigNormalizer.prepare(config) { _, _ ->
            listOf(InetAddress.getByName("203.0.113.53"))
        }

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertEquals("main-policy", rules.getJSONObject(0).getString("balancerTag"))
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            val inbound = rule.optJSONArray("inboundTag")
            inbound != null && inbound.optString(0) == XrayDnsPolicy.DEFAULT_DNS_TAG &&
                rule.optString("balancerTag") == "main-policy"
        })
    }

    @Test
    fun createsProxyDnsInboundRouteWhenNoExplicitDnsRouteExists() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "proxy")
            ))

        ProbeXrayConfigNormalizer.prepare(config) { _, _ ->
            listOf(InetAddress.getByName("203.0.113.53"))
        }

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertTrue((0 until rules.length()).any {
            val rule = rules.optJSONObject(it) ?: return@any false
            val inbound = rule.optJSONArray("inboundTag")
            inbound != null && inbound.optString(0) == XrayDnsPolicy.DEFAULT_DNS_TAG &&
                rule.optString("outboundTag") == "proxy"
        })
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDirectOnlyXrayConfigInsteadOfTestingPhysicalInternet() {
        val config = JSONObject().put("outbounds", JSONArray().put(
            JSONObject().put("protocol", "freedom").put("tag", "direct")
        ))
        ProbeXrayConfigNormalizer.prepare(config) { _, _ -> emptyList() }
    }

    @Test
    fun keepsDnsInboundTagWhenItCollidesWithProbeSocksTag() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "proxy")
            ))
            .put("dns", JSONObject().put("tag", "probe-socks-in"))
        ProbeXrayConfigNormalizer.prepare(config) { _, _ ->
            listOf(InetAddress.getByName("203.0.113.53"))
        }
        assertEquals("probe-xray-dns-module", config.getJSONObject("dns").getString("tag"))
    }
}
