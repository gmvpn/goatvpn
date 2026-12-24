package com.gmvpn.probe

import com.gmvpn.engine.SingBoxDnsNormalizer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeSingBoxConfigNormalizerTest {
    @Test
    fun avoidsProbeSocksInboundTagCollisionWithImportedOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy").put("server", "node.example.com"))
                .put(JSONObject().put("type", "vless").put("tag", "gm-probe-socks").put("server", "other.example.com")))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 2080)

        assertEquals(
            "gm-probe-socks-2",
            config.getJSONArray("inbounds").getJSONObject(0).getString("tag")
        )
        assertEquals(
            "gm-probe-socks-2",
            config.getJSONObject("route").getJSONArray("rules").getJSONObject(0)
                .getJSONArray("inbound").getString(0)
        )
    }

    @Test
    fun remapsImportedRouteAndDnsInboundTagsToProbeSocksInbound() {
        val config = JSONObject()
            .put("inbounds", JSONArray().put(
                JSONObject().put("type", "tun").put("tag", "tun-in")
            ))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy").put("server", "node.example.com"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject().put("final", "proxy").put("rules", JSONArray().put(
                JSONObject().put("inbound", JSONArray().put("tun-in"))
                    .put("action", "route").put("outbound", "direct")
            )))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject()
                    .put("type", "https").put("tag", "remote")
                    .put("server", "1.1.1.1").put("server_port", 443)
                    .put("tls", JSONObject().put("enabled", true))))
                .put("final", "remote")
                .put("rules", JSONArray().put(
                    JSONObject().put("inbound", JSONArray().put("tun-in"))
                        .put("action", "route").put("server", "remote")
                )))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 2080)

        assertEquals(
            "gm-probe-socks",
            config.getJSONObject("route").getJSONArray("rules").getJSONObject(1)
                .getJSONArray("inbound").getString(0)
        )
        assertEquals(
            "gm-probe-socks",
            config.getJSONObject("dns").getJSONArray("rules").getJSONObject(0)
                .getJSONArray("inbound").getString(0)
        )
        // A production VPN TUN profile must be converted to Probe's isolated
        // SOCKS inbound; the Probe runtime must never request Android TUN.
        val inbounds = config.getJSONArray("inbounds")
        assertEquals(1, inbounds.length())
        assertEquals("socks", inbounds.getJSONObject(0).getString("type"))
        assertEquals(2080, inbounds.getJSONObject(0).getInt("listen_port"))
    }

    @Test
    fun rawConfigPrefersDeclaredRouteFinalOverFirstProxyOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "unused-first"))
                .put(JSONObject().put("type", "urltest").put("tag", "selected-group")
                    .put("outbounds", JSONArray().put("unused-first").put("second-node"))))
            .put("route", JSONObject().put("final", "selected-group"))

        assertEquals("selected-group", ProbeSingBoxConfigNormalizer.preferredFinalTag(config))
    }

    @Test
    fun prependsProbeRuleWithoutReplacingExistingRules() {
        val first = JSONObject().put("domain_suffix", JSONArray().put("example.org"))
            .put("action", "route").put("outbound", "direct")
        val second = JSONObject().put("protocol", "dns").put("action", "hijack-dns")
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy-node").put("server", "node.example.com"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject()
                .put("rules", JSONArray().put(first).put(second))
                .put("final", "existing-final"))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy-node", 23456)

        val route = config.getJSONObject("route")
        val rules = route.getJSONArray("rules")
        assertEquals(3, rules.length())
        assertEquals("gm-probe-socks", rules.getJSONObject(0).getJSONArray("inbound").getString(0))
        assertEquals("proxy-node", rules.getJSONObject(0).getString("outbound"))
        assertEquals(first.toString(), rules.getJSONObject(1).toString())
        assertEquals(second.toString(), rules.getJSONObject(2).toString())
        assertEquals("proxy-node", route.getString("final"))
        assertFalse(route.getBoolean("auto_detect_interface"))
        assertEquals(23456, config.getJSONArray("inbounds").getJSONObject(0).getInt("listen_port"))
    }

    @Test
    fun migratesLegacyHttpsDnsAddressToSingBox114Schema() {
        val dnsServer = JSONObject()
            .put("tag", "remote")
            .put("address", "https://1.1.1.1/dns-query?name=example.org")
            .put("detour", "proxy")
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("dns", JSONObject().put("servers", JSONArray().put(dnsServer)))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 12345)

        val migrated = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertFalse(migrated.has("address"))
        assertEquals("https", migrated.getString("type"))
        assertEquals("1.1.1.1", migrated.getString("server"))
        assertEquals(443, migrated.getInt("server_port"))
        assertEquals("/dns-query?name=example.org", migrated.getString("path"))
        // The legacy URL uses an IP literal, so do not invent a TLS SNI hostname.
        // A provider-specific server_name must only be preserved when explicitly supplied.
        assertFalse(migrated.getJSONObject("tls").has("server_name"))
        assertTrue(migrated.getJSONObject("tls").getBoolean("enabled"))
        assertEquals("proxy", migrated.getString("detour"))
    }

    @Test
    fun routesProxyDnsHostnameBootstrapThroughIpLiteralGoogleDoh() {
        val server = JSONObject().put("type", "https").put("tag", "remote")
            .put("server", "dns.google").put("server_port", 443)
            .put("tls", JSONObject().put("enabled", true))
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("dns", JSONObject().put("servers", JSONArray().put(server)))
        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 12345)

        val dns = config.getJSONObject("dns")
        val normalized = dns.getJSONArray("servers").getJSONObject(0)
        assertEquals("https", normalized.getString("type"))
        assertEquals("dns.google", normalized.getString("server"))
        val resolverTag = normalized.getJSONObject("domain_resolver").getString("server")
        assertEquals("gm-profile-dns-google", resolverTag)
        val bootstrap = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.getString("tag") == resolverTag }
        assertEquals("8.8.8.8", bootstrap.getString("server"))
        assertEquals("proxy", bootstrap.getString("detour"))
    }

    @Test
    fun usesCellularDnsOnlyForBootstrapAndRoutesDefaultDohThroughProxy() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))
        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 23456, listOf("10.20.30.1"))

        val dns = config.getJSONObject("dns")
        assertTrue(dns.getString("final").startsWith("gm-remote-dns-group"))
        val servers = dns.getJSONArray("servers")
        val remote = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == SingBoxDnsNormalizer.REMOTE_TAG }
        val bootstrap = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "gm-bootstrap-dns-direct" }
        assertEquals("https", remote.getString("type"))
        assertEquals("proxy", remote.getString("detour"))
        assertEquals("10.20.30.1", bootstrap.getString("server"))
        assertFalse(bootstrap.has("detour"))
        val dnsRules = dns.getJSONArray("rules")
        val probeDnsRule = (0 until dnsRules.length()).map { dnsRules.getJSONObject(it) }.first {
            it.optString("action") == "evaluate" &&
                it.optJSONArray("inbound")?.optString(0) == "gm-probe-socks"
        }
        assertEquals(dns.getString("final"), probeDnsRule.getString("server"))
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertTrue((0 until dnsRules.length()).any {
            val rule = dnsRules.getJSONObject(it)
            rule.optString("action") == "evaluate" &&
                rule.optString("match_response").isNotBlank() &&
                rule.optString("server").startsWith("gm-dns-injection-fallback")
        })
    }

    @Test
    fun replacesLoopbackDnsFinalWithoutDeletingExistingDnsEntries() {
        val loopback = JSONObject()
            .put("type", "udp").put("tag", "broken-local")
            .put("server", "::1").put("server_port", 53)
            .put("detour", "proxy")
            .put("domain_resolver", JSONObject().put("server", "proxy"))
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(loopback))
                .put("final", "broken-local"))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 23456, listOf("10.20.30.1"))

        val dns = config.getJSONObject("dns")
        // The loopback server remains as a physical bootstrap entry, but it
        // must not remain the default resolver: the default is encrypted DoH
        // routed through the selected proxy.
        assertTrue(dns.getString("final").startsWith("gm-remote-dns-group"))
        val rewritten = dns.getJSONArray("servers").getJSONObject(0)
        assertEquals("broken-local", rewritten.getString("tag"))
        assertEquals("udp", rewritten.getString("type"))
        assertEquals("10.20.30.1", rewritten.getString("server"))
        assertFalse(rewritten.has("detour"))
        assertFalse(rewritten.has("domain_resolver"))
        val servers = dns.getJSONArray("servers")
        assertTrue(servers.length() >= 3)
        val remote = (0 until servers.length())
            .map { servers.getJSONObject(it) }
            .first { it.optString("tag") == "gm-remote-dns" }
        assertEquals("https", remote.getString("type"))
        assertEquals("proxy", remote.getString("detour"))
        assertTrue(routeResolverTag(config).startsWith("gm-direct-dns-group"))
    }

    @Test
    fun preservesExplicitDnsDetourToPlainDirectOutbound() {
        val dnsServer = JSONObject().put("type", "udp").put("tag", "remote")
            .put("server", "1.1.1.1").put("server_port", 53).put("detour", "direct")
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(dnsServer)).put("final", "remote"))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy").put("server", "node.example.com"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 23456, listOf("10.20.30.1"))

        val normalized = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("direct", normalized.getString("detour"))
        assertTrue(routeResolverTag(config).startsWith("gm-direct-dns-group"))
    }

    @Test
    fun doesNotInjectCellularDnsWhenExplicitRemoteDnsIsAlreadyFinal() {
        val remote = JSONObject().put("type", "https").put("tag", "remote")
            .put("server", "1.1.1.1").put("server_port", 443)
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(remote))
                .put("final", "remote"))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 23456, listOf("10.20.30.1"))

        val dns = config.getJSONObject("dns")
        assertTrue(dns.getString("final").startsWith("gm-remote-dns-group"))
        val servers = dns.getJSONArray("servers")
        assertTrue((0 until servers.length()).none { servers.getJSONObject(it).optString("tag") == "gm-probe-cellular-dns" })
        assertTrue((0 until servers.length()).any { servers.getJSONObject(it).optString("tag") == "gm-bootstrap-dns-direct" })
    }

    @Test
    fun ignoresLoopbackCellularDnsAndPrefersUsableIpv4() {
        val local = JSONObject().put("type", "local").put("tag", "local-dns")
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(local)).put("final", "local-dns"))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        ProbeSingBoxConfigNormalizer.prepare(
            config, "proxy", 23456, listOf("127.0.0.1", "::1", "192.168.1.1", "2001:4860:4860::8888")
        )

        val server = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("udp", server.getString("type"))
        assertEquals("192.168.1.1", server.getString("server"))
    }

    @Test
    fun keepsGoLocalResolverWhenOnlyLoopbackCellularDnsIsAdvertised() {
        val local = JSONObject().put("type", "local").put("tag", "local-dns")
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(local)).put("final", "local-dns"))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 23456, listOf("127.0.0.1", "::1"))

        val servers = config.getJSONObject("dns").getJSONArray("servers")
        assertEquals("local", servers.getJSONObject(0).getString("type"))
        assertTrue((0 until servers.length()).none {
            val host = servers.getJSONObject(it).optString("server")
            host == "127.0.0.1" || host == "::1"
        })
    }

    @Test
    fun replacesMissingOrInvalidProbeRouteFinalWithSelectedOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "missing"))

        ProbeSingBoxConfigNormalizer.prepare(config, "proxy", 23456)

        assertEquals("proxy", config.getJSONObject("route").getString("final"))
    }

    private fun routeResolverTag(config: JSONObject): String =
        config.getJSONObject("route")
            .getJSONObject("default_domain_resolver")
            .getString("server")

}
