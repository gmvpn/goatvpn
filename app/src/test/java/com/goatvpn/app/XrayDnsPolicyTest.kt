package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayDnsPolicyTest {
    private fun inboundTagValues(rule: JSONObject): List<String> = when (val raw = rule.opt("inboundTag")) {
        is String -> listOf(raw)
        is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
        else -> emptyList()
    }

    @Test
    fun preservesImportedDnsHostsServersAndOtherDnsOptions() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("dns", JSONObject()
                .put("hosts", JSONObject().put("internal.example", "192.0.2.10"))
                .put("servers", JSONArray().put("https://resolver.example/dns-query"))
                .put("clientIp", "192.0.2.25")
                .put("disableCache", true))
            .put("routing", JSONObject().put("rules", JSONArray()))

        XrayDnsPolicy.apply(config)

        val dns = config.getJSONObject("dns")
        val hosts = dns.getJSONObject("hosts")
        assertEquals("192.0.2.10", hosts.getString("internal.example"))
        assertEquals("1.1.1.1", hosts.getJSONArray("cloudflare-dns.com").getString(0))
        assertEquals("2606:4700:4700::1111", hosts.getJSONArray("cloudflare-dns.com").getString(1))
        assertEquals("8.8.8.8", hosts.getJSONArray("dns.google").getString(0))
        assertEquals("2001:4860:4860::8888", hosts.getJSONArray("dns.google").getString(1))
        assertEquals("192.0.2.25", dns.getString("clientIp"))
        assertTrue(dns.getBoolean("disableCache"))
        val servers = dns.getJSONArray("servers")
        assertEquals("tcp://1.1.1.1", servers.getJSONObject(0).getString("address"))
        assertEquals("tcp://8.8.8.8", servers.getJSONObject(1).getString("address"))
        assertEquals("1.1.1.1", servers.getJSONObject(2).getString("address"))
        assertEquals("8.8.8.8", servers.getJSONObject(3).getString("address"))
        assertEquals("https://dns.google/dns-query", servers.getJSONObject(4).getString("address"))
        assertEquals("UseIP", servers.getJSONObject(0).getString("queryStrategy"))
        assertTrue((0 until servers.length()).any {
            servers.optJSONObject(it)?.optString("address") == "https://resolver.example/dns-query"
        })
        assertEquals("UseIP", dns.getString("queryStrategy"))
    }

    @Test
    fun prioritizesProtectedDohAfterSplitDnsAndBeforePlainDns() {
        val split = JSONObject()
            .put("address", "https://internal.example/dns-query")
            .put("domains", JSONArray().put("internal.example"))
        val plain = JSONObject().put("address", "10.0.0.1")
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))
            .put("dns", JSONObject().put("servers", JSONArray().put(plain).put(split)))
            .put("routing", JSONObject().put("rules", JSONArray()))

        XrayDnsPolicy.apply(config)

        val servers = config.getJSONObject("dns").getJSONArray("servers")
        assertEquals("https://internal.example/dns-query", servers.getJSONObject(0).getString("address"))
        assertEquals("tcp://1.1.1.1", servers.getJSONObject(1).getString("address"))
        assertEquals("tcp://8.8.8.8", servers.getJSONObject(2).getString("address"))
        assertEquals("1.1.1.1", servers.getJSONObject(3).getString("address"))
        assertEquals("8.8.8.8", servers.getJSONObject(4).getString("address"))
        assertEquals("https://dns.google/dns-query", servers.getJSONObject(5).getString("address"))
        assertEquals("https://sky.rethinkdns.com/dns-query", servers.getJSONObject(6).getString("address"))
        assertEquals("https://cloudflare-dns.com/dns-query", servers.getJSONObject(7).getString("address"))
        assertEquals("10.0.0.1", servers.getJSONObject(8).getString("address"))
        assertFalse(config.getJSONObject("dns").getBoolean("enableParallelQuery"))
    }

    @Test
    fun autoModeOverridesImportedIpv6OnlyDnsPreferenceButPreservesServerRules() {
        val server = JSONObject()
            .put("address", "https://resolver.example/dns-query")
            .put("queryStrategy", "UseIPv6")
            .put("domains", JSONArray().put("internal.example"))
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))
            .put("dns", JSONObject().put("servers", JSONArray().put(server)))
            .put("routing", JSONObject().put("rules", JSONArray()))

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.AUTO)

        val normalized = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("UseIP", normalized.getString("queryStrategy"))
        assertEquals("internal.example", normalized.getJSONArray("domains").getString(0))
    }

    @Test
    fun routesInternalDnsUpstreamTransportThroughSelectedProxyOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray()))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val upstreamRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("node-proxy", upstreamRule.getString("outboundTag"))
    }

    @Test
    fun usesSelectedMainOutboundInsteadOfFirstUnrelatedBalancerForDns() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "main-proxy"))
                .put(JSONObject().put("protocol", "vmess").put("tag", "other-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(
                    JSONObject().put("tag", "unrelated-group")
                        .put("selector", JSONArray().put("^other-proxy$"))
                        .put("fallbackTag", "other-proxy")
                ))
                .put("rules", JSONArray()))

        XrayDnsPolicy.apply(config, proxyOutboundTag = "main-proxy")

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            XrayDnsPolicy.DEFAULT_DNS_TAG in inboundTagValues(it)
        }
        assertEquals("main-proxy", dnsRule.getString("outboundTag"))
        assertFalse(dnsRule.has("balancerTag"))
    }

    @Test
    fun doesNotForcePrivateCustomSecureDnsEndpointThroughProxy() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "main-proxy")))
            .put("dns", JSONObject().put("servers", JSONArray()
                .put("https://192.168.1.1/dns-query")))
            .put("routing", JSONObject().put("rules", JSONArray()))

        XrayDnsPolicy.apply(config, proxyOutboundTag = "main-proxy")

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertFalse((0 until rules.length()).any { ruleIndex ->
            val rule = rules.getJSONObject(ruleIndex)
            val ips = rule.optJSONArray("ip") ?: return@any false
            (0 until ips.length()).any { ips.optString(it) == "192.168.1.1/32" }
        })
    }

    @Test
    fun followsMainInboundCatchAllBalancerForDnsInsteadOfFirstOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "main-proxy"))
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

        XrayDnsPolicy.apply(
            config,
            proxyOutboundTag = "main-proxy",
            mainInboundTag = "tun-in"
        )

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            inboundTagValues(it).contains(XrayDnsPolicy.DEFAULT_DNS_TAG)
        }
        assertEquals("main-policy", dnsRule.getString("balancerTag"))
        assertFalse(dnsRule.has("outboundTag"))
    }

    @Test
    fun recognizesLegacyTunInboundAliasWhenSelectingDnsBalancer() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "unused-first"))
                .put(JSONObject().put("protocol", "vmess").put("tag", "policy-node")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(
                    JSONObject().put("tag", "main-policy")
                        .put("selector", JSONArray().put("^policy-node$"))
                        .put("fallbackTag", "policy-node")
                ))
                .put("rules", JSONArray().put(
                    JSONObject().put("type", "field")
                        .put("inboundTag", JSONArray().put("tun"))
                        .put("balancerTag", "main-policy")
                )))

        XrayDnsPolicy.apply(
            config,
            proxyOutboundTag = "unused-first",
            mainInboundTag = "tun-in"
        )

        val dnsRule = (0 until config.getJSONObject("routing").getJSONArray("rules").length())
            .map { config.getJSONObject("routing").getJSONArray("rules").getJSONObject(it) }
            .first { inboundTagValues(it).contains(XrayDnsPolicy.DEFAULT_DNS_TAG) }
        assertEquals("main-policy", dnsRule.getString("balancerTag"))
    }

    @Test
    fun routesCustomSecureDnsEndpointsThroughSelectedProxy() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "main-proxy")))
            .put("dns", JSONObject().put("servers", JSONArray()
                .put("https://resolver.example/dns-query")
                .put("tls://9.9.9.9:853")))
            .put("routing", JSONObject().put("rules", JSONArray()))

        XrayDnsPolicy.apply(config, proxyOutboundTag = "main-proxy")

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val protectedDomains = (0 until rules.length()).map { rules.getJSONObject(it) }
            .first { it.has("domain") && it.optString("outboundTag") == "main-proxy" }
            .getJSONArray("domain")
        assertTrue((0 until protectedDomains.length()).any {
            protectedDomains.optString(it) == "full:resolver.example"
        })
        assertTrue((0 until rules.length()).any { ruleIndex ->
            val rule = rules.getJSONObject(ruleIndex)
            val ips = rule.optJSONArray("ip") ?: return@any false
            rule.optString("outboundTag") == "main-proxy" &&
                (0 until ips.length()).any { ips.optString(it) == "9.9.9.9/32" }
        })
    }

    @Test
    fun preservesExplicitNativeDnsInboundRouting() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put(XrayDnsPolicy.DEFAULT_DNS_TAG))
                    .put("outboundTag", "direct")
            )))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("direct", dnsRule.getString("outboundTag"))
    }

    @Test
    fun avoidsCollisionWithImportedOutboundUsingReservedDnsTag() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "vless").put("tag", XrayDnsPolicy.OUTBOUND_TAG)))

        XrayDnsPolicy.apply(config)

        val outbounds = config.getJSONArray("outbounds")
        assertEquals(XrayDnsPolicy.OUTBOUND_TAG, outbounds.getJSONObject(1).getString("tag"))
        assertEquals(XrayDnsPolicy.OUTBOUND_TAG + "-2", outbounds.getJSONObject(2).getString("tag"))
        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertEquals(XrayDnsPolicy.OUTBOUND_TAG + "-2", rules.getJSONObject(0).getString("outboundTag"))
    }

    @Test
    fun applyingDnsPolicyTwiceDoesNotDuplicateOutboundsOrRoutes() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))

        XrayDnsPolicy.apply(config)
        val outboundCount = config.getJSONArray("outbounds").length()
        val ruleCount = config.getJSONObject("routing").getJSONArray("rules").length()

        XrayDnsPolicy.apply(config)

        assertEquals(outboundCount, config.getJSONArray("outbounds").length())
        assertEquals(ruleCount, config.getJSONObject("routing").getJSONArray("rules").length())
    }

    @Test
    fun ipv4ClientDnsKeepsDualStackDohBootstrapForCoreResolvers() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))
        var requestedBootstrapFamily = ""

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.IPV4) { hostname, family ->
            requestedBootstrapFamily = family
            listOf(java.net.InetAddress.getByName("203.0.113.10"), java.net.InetAddress.getByName("2001:db8::10"))
        }

        val dns = config.getJSONObject("dns")
        assertEquals("UseIPv4", dns.getString("queryStrategy"))
        assertEquals("AUTO", requestedBootstrapFamily)
        assertEquals("1.1.1.1", dns.getJSONObject("hosts").getJSONArray("cloudflare-dns.com").getString(0))
        assertEquals("2606:4700:4700::1111", dns.getJSONObject("hosts").getJSONArray("cloudflare-dns.com").getString(1))
    }

    @Test
    fun autoModeKeepsBothIpv4AndIpv6DohBootstrapAddresses() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.AUTO)

        val hosts = config.getJSONObject("dns").getJSONObject("hosts")
        val cloudflare = hosts.getJSONArray("cloudflare-dns.com")
        assertEquals("1.1.1.1", cloudflare.getString(0))
        assertEquals("2606:4700:4700::1111", cloudflare.getString(1))
        val google = hosts.getJSONArray("dns.google")
        assertEquals("8.8.8.8", google.getString(0))
        assertEquals("2001:4860:4860::8888", google.getString(1))
        assertEquals("UseIP", config.getJSONObject("dns").getString("queryStrategy"))
    }

    @Test
    fun usesIpv6BootstrapAddressesForDohInIpv6Mode() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.IPV6)

        val hosts = config.getJSONObject("dns").getJSONObject("hosts")
        assertEquals("2606:4700:4700::1111", hosts.getJSONArray("cloudflare-dns.com").getString(0))
        assertEquals("1.1.1.1", hosts.getJSONArray("cloudflare-dns.com").getString(1))
        assertEquals("2001:4860:4860::8888", hosts.getJSONArray("dns.google").getString(0))
        assertEquals("8.8.8.8", hosts.getJSONArray("dns.google").getString(1))
    }

    @Test
    fun resolvesCustomDohHostnameOnPhysicalNetworkBeforeXrayDnsStarts() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))
            .put("dns", JSONObject().put("servers", JSONArray().put(
                "https://resolver.example/dns-query?name=example.org"
            )))
        val resolvedHosts = mutableListOf<String>()

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.AUTO) { hostname, family ->
            resolvedHosts += hostname
            assertEquals(XrayIpFamilyPolicy.AUTO, family)
            listOf(java.net.InetAddress.getByName("203.0.113.53"))
        }

        // XrayDnsPolicy resolves every custom secure upstream, not only the
        // imported resolver. Assert the requested host was included instead
        // of assuming it is the final callback in iteration order.
        assertTrue("resolver.example must be bootstrapped on the physical network",
            "resolver.example" in resolvedHosts)
        assertEquals("203.0.113.53", config.getJSONObject("dns")
            .getJSONObject("hosts").getString("resolver.example"))
    }

    @Test
    fun replacesDnsInboundRouteThatWouldUseBlackholeOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "blackhole").put("tag", "block")))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", XrayDnsPolicy.DEFAULT_DNS_TAG)
                    .put("outboundTag", "block")
            )))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = when (val raw = it.opt("inboundTag")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map { index -> raw.optString(index) }
                else -> emptyList()
            }
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("node-proxy", dnsRule.getString("outboundTag"))
    }

    @Test
    fun usesProxyOutboundEvenWhenItsTagMatchesReservedDnsName() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", XrayDnsPolicy.OUTBOUND_TAG)
            ))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals(XrayDnsPolicy.OUTBOUND_TAG, dnsRule.getString("outboundTag"))
    }

    @Test
    fun replacesDnsInboundRouteThatWouldLoopIntoDnsOutbound() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "dns").put("tag", XrayDnsPolicy.OUTBOUND_TAG)))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", XrayDnsPolicy.DEFAULT_DNS_TAG)
                    .put("outboundTag", XrayDnsPolicy.OUTBOUND_TAG)
            )))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("node-proxy", dnsRule.getString("outboundTag"))
    }

    @Test
    fun preservesExplicitDnsRouteWhenInboundTagIsAString() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", XrayDnsPolicy.DEFAULT_DNS_TAG)
                    .put("outboundTag", "direct")
            )))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            it.optString("inboundTag") == XrayDnsPolicy.DEFAULT_DNS_TAG
        }
        assertEquals("direct", dnsRule.getString("outboundTag"))
    }

    @Test
    fun replacesDnsRouteThatReferencesMissingOutboundOrBalancer() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(JSONObject().put("tag", "actual-pool")))
                .put("rules", JSONArray().put(
                    JSONObject()
                        .put("type", "field")
                        .put("inboundTag", XrayDnsPolicy.DEFAULT_DNS_TAG)
                        .put("balancerTag", "missing-pool")
                )))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("node-proxy", dnsRule.getString("outboundTag"))
        assertTrue(!dnsRule.has("balancerTag"))
    }

    @Test
    fun preservesCustomDnsModuleTagAndItsExplicitRoute() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("dns", JSONObject().put("tag", "custom-dns"))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", JSONArray().put("custom-dns"))
                    .put("outboundTag", "direct")
            )))

        XrayDnsPolicy.apply(config)

        assertEquals("custom-dns", config.getJSONObject("dns").getString("tag"))
        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            "custom-dns" in tags
        }
        assertEquals("direct", dnsRule.getString("outboundTag"))
    }

    @Test
    fun routesInternalDnsThroughConfiguredProxyBalancerWhenPresent() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-a"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(JSONObject()
                    .put("tag", "proxy-pool")
                    .put("selector", JSONArray().put("node-"))))
                .put("rules", JSONArray()))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("proxy-pool", dnsRule.getString("balancerTag"))
        assertTrue(!dnsRule.has("outboundTag"))
    }

    @Test
    fun protectsCarrierInjectionAndPublicDohDestinationsBeforeUserRoutes() {
        val userRule = JSONObject()
            .put("type", "field")
            .put("domain", JSONArray().put("domain:example.org"))
            .put("outboundTag", "direct")
        val config = JSONObject()
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "tun-in")))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray().put(userRule)))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertEquals("53", rules.getJSONObject(0).getString("port"))
        assertEquals("10.10.34.0/24", rules.getJSONObject(1).getJSONArray("ip").getString(0))
        assertEquals("full:cloudflare-dns.com", rules.getJSONObject(2).getJSONArray("domain").getString(0))
        assertEquals("1.1.1.1/32", rules.getJSONObject(3).getJSONArray("ip").getString(0))
        assertEquals("node-proxy", rules.getJSONObject(1).getString("outboundTag"))
        assertEquals("node-proxy", rules.getJSONObject(2).getString("outboundTag"))
        assertEquals("node-proxy", rules.getJSONObject(3).getString("outboundTag"))
        assertEquals("domain:example.org", rules.getJSONObject(rules.length() - 1)
            .getJSONArray("domain").getString(0))
    }

    @Test
    fun addsProxyCatchAllAfterDomainSpecificDnsRules() {
        val directDnsRule = JSONObject()
            .put("type", "field")
            .put("inboundTag", "dns-module")
            .put("domain", JSONArray().put("domain:internal.example"))
            .put("outboundTag", "direct")
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray().put(directDnsRule)))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val directIndex = (0 until rules.length()).first {
            rules.getJSONObject(it).optString("inboundTag") == "dns-module" &&
                rules.getJSONObject(it).optString("outboundTag") == "direct"
        }
        val fallbackIndex = (0 until rules.length()).first {
            val rule = rules.getJSONObject(it)
            val tags = rule.optJSONArray("inboundTag")
            tags != null && tags.optString(0) == "dns-module" &&
                rule.optString("outboundTag") == "node-proxy" &&
                rule.keys().asSequence().all { key ->
                    key in setOf("type", "inboundTag", "outboundTag", "balancerTag")
                }
        }
        assertTrue(fallbackIndex > directIndex)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDnsInboundTagThatCollidesWithTunInbound() {
        val config = JSONObject()
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "dns-module")))
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))
        XrayDnsPolicy.apply(config)
    }

    @Test
    fun remapsStaleDefaultDnsInboundAliasToCustomDnsTag() {
        val config = JSONObject()
            .put("inbounds", JSONArray().put(JSONObject().put("tag", "tun-in")))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("dns", JSONObject().put("tag", "custom-dns"))
            .put("routing", JSONObject().put("rules", JSONArray().put(
                JSONObject()
                    .put("type", "field")
                    .put("inboundTag", "dns-module")
                    .put("outboundTag", "direct")
            )))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            rule.optString("inboundTag") == "custom-dns" &&
                rule.optString("outboundTag") == "direct"
        })
    }

    @Test
    fun ignoresInvalidFirstBalancerAndUsesAValidatedProxyBalancer() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "node-a"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray()
                    .put(JSONObject().put("tag", "invalid-pool"))
                    .put(JSONObject().put("tag", "proxy-pool").put("selector", JSONArray().put("node-"))))
                .put("rules", JSONArray()))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        val dnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            val tags = inboundTagValues(it)
            XrayDnsPolicy.DEFAULT_DNS_TAG in tags
        }
        assertEquals("proxy-pool", dnsRule.getString("balancerTag"))
    }

    @Test
    fun selectedIpv6ModeUsesIpv6DnsQueryStrategy() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "freedom").put("tag", "direct")))

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.IPV6)

        assertEquals("UseIP", config.getJSONObject("dns").getString("queryStrategy"))
        assertTrue((0 until config.getJSONObject("dns").getJSONArray("servers").length()).all {
            config.getJSONObject("dns").getJSONArray("servers").getJSONObject(it).getString("queryStrategy") == "UseIP"
        })
    }

    @Test
    fun routesTunDnsBeforeUserRules() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray()
                .put(JSONObject().put("type", "field").put("domain", JSONArray().put("example.com")).put("outboundTag", "direct"))))

        XrayDnsPolicy.apply(config)

        val rules = config.getJSONObject("routing").getJSONArray("rules")
        assertEquals(XrayDnsPolicy.OUTBOUND_TAG, rules.getJSONObject(0).getString("outboundTag"))
        assertEquals("53", rules.getJSONObject(0).getString("port"))
        assertEquals("direct", rules.getJSONObject(1).getString("outboundTag"))
    }

    @Test
    fun ipv6PreferredCustomDnsBootstrapKeepsBothFamiliesInPreferenceOrder() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("protocol", "vless").put("tag", "node-proxy")
            ))
            .put("dns", JSONObject().put("servers", JSONArray().put(
                "https://resolver.example/dns-query"
            )))

        XrayDnsPolicy.apply(config, XrayIpFamilyPolicy.IPV6) { hostname, family ->
            assertEquals("resolver.example", hostname)
            assertEquals(XrayIpFamilyPolicy.IPV6, family)
            listOf(
                java.net.InetAddress.getByName("203.0.113.53"),
                java.net.InetAddress.getByName("2001:db8::53")
            )
        }

        val mapped = config.getJSONObject("dns").getJSONObject("hosts")
            .getJSONArray("resolver.example")
        assertEquals("2001:db8:0:0:0:0:0:53", mapped.getString(0))
        assertEquals("203.0.113.53", mapped.getString(1))
    }
}
