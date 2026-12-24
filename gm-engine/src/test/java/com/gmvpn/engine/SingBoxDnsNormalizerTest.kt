package com.gmvpn.engine
import java.net.InetAddress

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxDnsNormalizerTest {
    @Test
    fun pinsProxyHostnameAndEveryOutboundDetourHop() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "primary")
                    .put("server", "primary.example").put("detour", "relay")
                    .put("domain_resolver", JSONObject()
                        .put("server", "custom-dns").put("strategy", "prefer_ipv6")))
                .put(JSONObject().put("type", "vmess").put("tag", "relay")
                    .put("server", "relay.example"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject().put("final", "primary"))

        val result = SingBoxDnsNormalizer.pinProxyHostnames(
            config, "primary", "AUTO"
        ) { hostname, _ ->
            if (hostname == "primary.example") {
                listOf(
                    InetAddress.getByName("2001:db8::10"),
                    InetAddress.getByName("203.0.113.10")
                )
            } else {
                listOf(InetAddress.getByName("203.0.113.11"))
            }
        }

        val hosts = config.getJSONObject("dns").getJSONObject("hosts")
        assertTrue(hosts.has("primary.example"))
        assertTrue(hosts.has("relay.example"))
        assertEquals(2, result.resolvedHostCount)
        assertEquals(3, result.pinnedAddressCount)
        val primaryAddresses = hosts.getJSONArray("primary.example")
        assertEquals("203.0.113.10", primaryAddresses.getString(0))
        assertEquals("2001:db8:0:0:0:0:0:10", primaryAddresses.getString(1))
        val primary = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("250ms", primary.getString("fallback_delay"))

        SingBoxDnsNormalizer.normalize(config, ipFamily = "AUTO")
        assertEquals(
            "prefer_ipv4",
            config.getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("domain_resolver").getString("strategy")
        )
    }

    @Test
    fun addsLocalBootstrapAndDefaultResolverForProxyHostnames() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "hysteria2")
                .put("tag", "proxy")
                .put("server", "node.example.com")
                .put("server_port", 443)))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config)

        val dns = config.getJSONObject("dns")
        val bootstrap = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.getString("tag") == SingBoxDnsNormalizer.BOOTSTRAP_TAG }
        assertEquals("local", bootstrap.getString("type"))
        assertTrue(bootstrap.getBoolean("prefer_go"))
        assertEquals("gm-direct-dns-group", config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("server"))
        assertEquals(
            "gm-direct-dns-group",
            config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("domain_resolver").getString("server")
        )
    }

    @Test
    fun doesNotOverrideExplicitDomainResolverOrAddResolverToIpOutbound() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray()
                .put(JSONObject().put("type", "local").put("tag", "custom-dns").put("prefer_go", true))))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy").put("server", "203.0.113.8"))
                .put(JSONObject().put("type", "trojan").put("tag", "other").put("server", "node.example.com")
                    .put("domain_resolver", JSONObject().put("server", "custom-dns"))))
            .put("route", JSONObject().put("default_domain_resolver", "custom-dns"))

        SingBoxDnsNormalizer.normalize(config)

        assertFalse(config.getJSONArray("outbounds").getJSONObject(0).has("domain_resolver"))
        assertEquals("custom-dns", config.getJSONArray("outbounds").getJSONObject(1)
            .getJSONObject("domain_resolver").getString("server"))
        assertEquals("custom-dns", config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("server"))
    }

    @Test
    fun migratesLegacyHttpsDnsAndPreservesDetourToPlainDirect() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("tag", "remote")
                .put("address", "https://cloudflare-dns.com/dns-query")
                .put("detour", "direct"))))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "direct").put("tag", "direct").put("options", JSONObject()))
                .put(JSONObject().put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config)

        val remote = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("https", remote.getString("type"))
        assertEquals("remote", config.getJSONObject("dns").getString("final"))
        assertEquals("cloudflare-dns.com", remote.getString("server"))
        assertEquals(
            "cloudflare-dns.com",
            remote.getJSONObject("tls").getString("server_name")
        )
        assertEquals("/dns-query", remote.getString("path"))
        assertFalse(remote.has("address"))
        assertEquals("direct", remote.getString("detour"))
        assertTrue(remote.getJSONObject("tls").getBoolean("enabled"))
    }

    @Test
    fun prefersPhysicalNetworkDnsForBootstrapWithoutDetouringIt() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray()
                .put(JSONObject().put("type", "https").put("tag", "remote")
                    .put("server", "1.1.1.1").put("path", "/dns-query"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, bootstrapDnsEndpoint = "10.10.10.10:53")

        val servers = config.getJSONObject("dns").getJSONArray("servers")
        val direct = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "gm-bootstrap-dns-direct" }
        assertEquals("udp", direct.getString("type"))
        assertEquals("10.10.10.10", direct.getString("server"))
        assertFalse(direct.has("detour"))
        val directGroup = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.optString("tag") == "gm-direct-dns-group" }
        assertEquals("group", directGroup.getString("type"))
        assertEquals("sequential", directGroup.getString("mode"))
        assertEquals("gm-direct-dns-cloudflare", directGroup.getJSONArray("servers").getString(0))
        assertEquals("gm-bootstrap-dns-direct", directGroup.getJSONArray("servers").getString(1))
        assertEquals(SingBoxDnsNormalizer.BOOTSTRAP_TAG, directGroup.getJSONArray("servers").getString(2))
        assertEquals("gm-direct-dns-group", config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("server"))
        assertEquals("gm-direct-dns-group", config.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("domain_resolver").getString("server"))
    }

    @Test
    fun directDnsGroupFailsOverFromPhysicalResolverToLocalBootstrap() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, bootstrapDnsEndpoint = "10.10.10.10:53")
        SingBoxDnsNormalizer.normalize(config, bootstrapDnsEndpoint = "10.10.10.10:53")

        val servers = config.getJSONObject("dns").getJSONArray("servers")
        val groups = (0 until servers.length()).map { servers.getJSONObject(it) }
            .filter { it.optString("type") == "group" }
        val directGroup = groups.first { it.optString("tag") == "gm-direct-dns-group" }
        assertEquals("sequential", directGroup.getString("mode"))
        assertFalse(directGroup.has("member_timeout"))
        assertEquals(8, directGroup.getJSONArray("servers").length())
        val directMemberObjects = (0 until directGroup.getJSONArray("servers").length())
            .map { memberIndex ->
                val memberTag = directGroup.getJSONArray("servers").getString(memberIndex)
                (0 until servers.length()).map { servers.getJSONObject(it) }
                    .first { it.optString("tag") == memberTag }
            }
        assertEquals("udp", directMemberObjects.first().getString("type"))
        assertEquals("1.1.1.1", directMemberObjects.first().getString("server"))
        assertTrue(directMemberObjects.any { it.optString("type") == "tcp" && it.optString("server") == "8.8.8.8" })
        assertTrue(directMemberObjects.any { it.optString("type") == "tls" && it.optString("server") == "1.1.1.1" })
        assertEquals(9, servers.length())
        val direct = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.optString("tag") == "gm-bootstrap-dns-direct" }
        assertFalse(direct.has("detour"))
    }

    @Test
    fun migratesLegacyDnsServersWithoutInjectingBootstrapState() {
        val config = JSONObject().put("dns", JSONObject().put("servers", JSONArray().put(
            JSONObject().put("tag", "legacy-local").put("address", "udp://127.0.0.1:53")
        )))

        SingBoxDnsNormalizer.migrateLegacyDnsServers(config)

        val dns = config.getJSONObject("dns")
        val server = dns.getJSONArray("servers").getJSONObject(0)
        assertEquals("udp", server.getString("type"))
        assertEquals("127.0.0.1", server.getString("server"))
        assertFalse(dns.has("final"))
        assertEquals(1, dns.getJSONArray("servers").length())
    }

    @Test
    fun resolvesDnsServerHostnamesAndIsIdempotentForBootstrapEndpoint() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "https").put("tag", "remote").put("server", "dns.google")
                .put("server_port", 443).put("path", "/dns-query"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config, bootstrapDnsEndpoint = "10.10.10.10:53", addRemoteDnsWhenMissing = true
        )
        val firstPassServerCount = config.getJSONObject("dns").getJSONArray("servers").length()
        SingBoxDnsNormalizer.normalize(
            config, bootstrapDnsEndpoint = "10.10.10.10:53", addRemoteDnsWhenMissing = true
        )

        val servers = config.getJSONObject("dns").getJSONArray("servers")
        assertEquals(firstPassServerCount, servers.length())
        val remote = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "remote" }
        assertEquals("gm-profile-dns-google", remote.getJSONObject("domain_resolver").getString("server"))
        val remoteBootstrap = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "gm-profile-dns-google" }
        assertEquals("8.8.8.8", remoteBootstrap.getString("server"))
        assertEquals("proxy", remoteBootstrap.getString("detour"))
        assertEquals("gm-direct-dns-group", config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("server"))
    }

    @Test
    fun replacesMissingDomainResolverTagsWithValidBootstrapServer() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "https").put("tag", "remote").put("server", "dns.google"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")
                .put("domain_resolver", "missing-dns-tag")))

        SingBoxDnsNormalizer.normalize(config)

        assertEquals(
            "gm-direct-dns-group",
            config.getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("domain_resolver").getString("server")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDuplicateDnsServerTags() {
        val config = JSONObject().put("dns", JSONObject().put("servers", JSONArray()
            .put(JSONObject().put("type", "udp").put("tag", "duplicate").put("server", "1.1.1.1"))
            .put(JSONObject().put("type", "udp").put("tag", "duplicate").put("server", "8.8.8.8"))))

        SingBoxDnsNormalizer.normalize(config)
    }

    @Test
    fun physicalBootstrapResolverOverridesConfiguredBootstrapButPreservesDnsFinal() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("final", "dns-remote")
                .put("servers", JSONArray()
                    .put(JSONObject().put("type", "local").put("tag", "dns-local"))
                    .put(JSONObject().put("type", "udp").put("tag", "dns-direct")
                        .put("server", "1.1.1.1").put("server_port", 53))
                    .put(JSONObject().put("type", "https").put("tag", "dns-remote")
                        .put("server", "dns.cloudflare.com").put("server_port", 443)
                        .put("domain_resolver", JSONObject().put("server", "dns-direct")))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")
                .put("domain_resolver", JSONObject().put("server", "dns-direct"))))
            .put("route", JSONObject().put("final", "proxy")
                .put("default_domain_resolver", "dns-direct"))

        SingBoxDnsNormalizer.normalize(config, bootstrapDnsEndpoint = "10.10.10.10:53")

        val resolverTag = "gm-direct-dns-group"
        assertEquals("dns-remote", config.getJSONObject("dns").getString("final"))
        assertEquals(resolverTag, config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("server"))
        assertEquals(
            resolverTag,
            config.getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("domain_resolver").getString("server")
        )
        val remote = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(2)
        // Without a proxy-routed IP-literal DNS fallback, the remote DNS
        // hostname must bootstrap through the local Android resolver.
        assertEquals("dns-local", remote.getJSONObject("domain_resolver").getString("server"))
    }

    @Test
    fun doesNotTreatBracketedIpv6WireGuardEndpointAsHostname() {
        val config = JSONObject()
            .put("endpoints", JSONArray().put(JSONObject()
                .put("type", "wireguard").put("tag", "wg")
                .put("peers", JSONArray().put(JSONObject().put("address", "[2001:db8::1]:51820")))))

        SingBoxDnsNormalizer.normalize(config)

        assertFalse(config.getJSONArray("endpoints").getJSONObject(0).has("domain_resolver"))
    }

    @Test
    fun migratesLegacyRouteAndDnsRulesToExplicitActions() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject()
                    .put("type", "https").put("tag", "remote").put("server", "dns.example.com")))
                .put("rules", JSONArray()
                    .put(JSONObject().put("domain_suffix", JSONArray().put("example.com")).put("server", "remote"))))
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))
            .put("route", JSONObject().put("rules", JSONArray()
                .put(JSONObject().put("domain", JSONArray().put("example.com")).put("outbound", "proxy"))))

        SingBoxDnsNormalizer.normalize(config)

        assertEquals("route", config.getJSONObject("dns").getJSONArray("rules")
            .getJSONObject(0).getString("action"))
        assertEquals("route", config.getJSONObject("route").getJSONArray("rules")
            .getJSONObject(0).getString("action"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDnsRulesObjectInsteadOfArray() {
        val config = JSONObject()
            .put("dns", JSONObject().put("rules", JSONObject().put("domain_suffix", "example.com")))
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))

        SingBoxDnsNormalizer.normalize(config)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRouteRulesObjectInsteadOfArray() {
        val config = JSONObject()
            .put("dns", JSONObject())
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))
            .put("route", JSONObject().put("rules", JSONObject().put("outbound", "proxy")))

        SingBoxDnsNormalizer.normalize(config)
    }

    @Test
    fun assignsRouteActionToLegacyDnsRuleWithoutExplicitServer() {
        val config = JSONObject()
            .put("dns", JSONObject().put("rules", JSONArray().put(
                JSONObject().put("domain_suffix", JSONArray().put("example.com"))
            )))
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))

        SingBoxDnsNormalizer.normalize(config)

        assertEquals(
            "route",
            config.getJSONObject("dns").getJSONArray("rules").getJSONObject(0).getString("action")
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsDnsRuleThatReferencesMissingServerTag() {
        val config = JSONObject()
            .put("dns", JSONObject().put("rules", JSONArray().put(
                JSONObject().put("domain_suffix", JSONArray().put("example.com")).put("server", "missing")
            )))
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))

        SingBoxDnsNormalizer.normalize(config)
    }

    @Test
    fun ensuresSniffAndDnsHijackPrecedeProtectedAndUserRoutesWithoutDuplicates() {
        val userRule = JSONObject().put("action", "route").put("outbound", "proxy")
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))
            .put("route", JSONObject().put("final", "proxy").put("rules", JSONArray().put(userRule)))

        SingBoxDnsNormalizer.normalize(config, ensureDnsHijack = true)
        SingBoxDnsNormalizer.normalize(config, ensureDnsHijack = true)

        val rules = config.getJSONObject("route").getJSONArray("rules")
        assertEquals(5, rules.length())
        assertEquals("sniff", rules.getJSONObject(0).getString("action"))
        assertEquals("dns", rules.getJSONObject(1).getString("protocol"))
        assertEquals("hijack-dns", rules.getJSONObject(1).getString("action"))
        assertEquals("10.10.34.0/24", rules.getJSONObject(2).getJSONArray("ip_cidr").getString(0))
        assertEquals("proxy", rules.getJSONObject(2).getString("outbound"))
        assertEquals("1.1.1.1/32", rules.getJSONObject(3).getJSONArray("ip_cidr").getString(0))
        assertEquals("proxy", rules.getJSONObject(3).getString("outbound"))
        assertEquals("proxy", rules.getJSONObject(4).getString("outbound"))
    }

    @Test
    fun autoModePrefersIpv4ForAppDnsButRetainsIpv6Fallback() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject()
                    .put("type", "https")
                    .put("tag", "remote")
                    .put("server", "dns.example.com")
                    .put("server_port", 443)
                    .put("path", "/dns-query")
                    .put("detour", "proxy")))
                .put("final", "remote"))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, ipFamily = "AUTO", ensureDnsHijack = true)

        val dns = config.getJSONObject("dns")
        val rules = dns.getJSONArray("rules")
        val appRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            it.optString("action") == "evaluate" &&
                it.optJSONArray("inbound")?.optString(0) == "tun-in"
        }
        assertEquals("prefer_ipv4", dns.getString("strategy"))
        assertEquals("remote", appRule.getString("server"))
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "evaluate" &&
                rule.optString("match_response").isNotBlank() &&
                rule.optString("server").startsWith("gm-dns-injection-fallback")
        })
        val defaultResolver = config.getJSONObject("route").getJSONObject("default_domain_resolver")
        assertEquals("gm-direct-dns-group", defaultResolver.getString("server"))
        assertEquals("prefer_ipv4", defaultResolver.getString("strategy"))
    }

    @Test
    fun appliesCarrierInjectionFallbackToExistingDnsCatchAllWithoutShadowingSplitRules() {
        val splitRule = JSONObject()
            .put("domain_suffix", JSONArray().put("internal.example"))
            .put("action", "route")
            .put("server", "split-dns")
        val catchAll = JSONObject()
            .put("inbound", JSONArray().put("tun-in"))
            .put("action", "route")
            .put("server", "user-primary")
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))
            .put("dns", JSONObject()
                .put("servers", JSONArray()
                    .put(JSONObject().put("type", "https").put("tag", "user-primary")
                        .put("server", "9.9.9.9").put("server_port", 443)
                        .put("path", "/dns-query")
                        .put("tls", JSONObject().put("enabled", true).put("server_name", "dns.quad9.net")))
                    .put(JSONObject().put("type", "udp").put("tag", "split-dns")
                        .put("server", "192.168.1.1").put("server_port", 53))
                    .put(JSONObject().put("type", "https").put("tag", "remote")
                        .put("server", "1.1.1.1").put("server_port", 443)
                        .put("path", "/dns-query")
                        .put("tls", JSONObject().put("enabled", true).put("server_name", "cloudflare-dns.com"))
                        .put("detour", "proxy")))
                .put("final", "remote")
                .put("rules", JSONArray().put(splitRule).put(catchAll)))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )

        val rules = config.getJSONObject("dns").getJSONArray("rules")
        val splitIndex = (0 until rules.length()).first {
            rules.getJSONObject(it).optString("server") == "split-dns"
        }
        val expectedPrimaryTag = config.getJSONObject("dns").getString("final")
        val primaryIndex = (0 until rules.length()).first {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "evaluate" &&
                rule.optString("server") == expectedPrimaryTag &&
                rule.optString("match_response").isBlank()
        }
        assertTrue(splitIndex < primaryIndex)
        val securePrimary = (0 until config.getJSONObject("dns").getJSONArray("servers").length())
            .map { config.getJSONObject("dns").getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == "remote" }
        assertEquals("https", securePrimary.getString("type"))
        assertEquals("proxy", securePrimary.getString("detour"))
        val catchAllRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            it.optString("action") == "evaluate" && it.optString("match_response").isBlank()
        }
        // An imported secure catch-all must still use the managed failover group.
        assertEquals(expectedPrimaryTag, catchAllRule.getString("server"))
        val managedGroup = (0 until config.getJSONObject("dns").getJSONArray("servers").length())
            .map { config.getJSONObject("dns").getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == expectedPrimaryTag }
        assertFalse(managedGroup.has("member_timeout"))
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "evaluate" &&
                rule.optString("server").startsWith("gm-dns-injection-fallback") &&
                rule.optString("match_response").isNotBlank()
        })

        val ruleCount = rules.length()
        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )
        assertEquals(ruleCount, config.getJSONObject("dns").getJSONArray("rules").length())
    }

    @Test
    fun rejectsMissingDnsServerReferenceInEvaluateRule() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject()
                    .put("type", "https").put("tag", "remote")
                    .put("server", "1.1.1.1").put("server_port", 443)))
                .put("rules", JSONArray().put(JSONObject()
                    .put("inbound", JSONArray().put("tun-in"))
                    .put("action", "evaluate")
                    .put("server", "missing-dns-server")
                    .put("tag", "evaluate-rule"))))
            .put("route", JSONObject().put("final", "proxy"))

        val error = runCatching {
            SingBoxDnsNormalizer.normalize(
                config,
                remoteDnsDetour = "proxy",
                addRemoteDnsWhenMissing = true,
                ensureDnsHijack = true
            )
        }.exceptionOrNull()

        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message.orEmpty().contains("missing-dns-server"))
    }

    @Test
    fun removesLegacyPerRuleDnsStrategyForSingBox114() {
        val dnsRule = JSONObject()
            .put("domain_suffix", JSONArray().put("internal.example"))
            .put("server", "remote")
            .put("strategy", "ipv4_only")
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))
            .put("dns", JSONObject()
                .put("servers", JSONArray().put(JSONObject()
                    .put("type", "https").put("tag", "remote")
                    .put("server", "1.1.1.1").put("server_port", 443)
                    .put("tls", JSONObject().put("enabled", true))))
                .put("final", "remote")
                .put("rules", JSONArray().put(dnsRule)))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )

        val normalized = config.getJSONObject("dns").getJSONArray("rules")
        val preserved = (0 until normalized.length()).map { normalized.getJSONObject(it) }
            .first { it.optJSONArray("domain_suffix")?.optString(0) == "internal.example" }
        assertFalse(preserved.has("strategy"))
        assertEquals("route", preserved.getString("action"))
        assertEquals("remote", preserved.getString("server"))
    }

    @Test
    fun ipv6ModeUsesIpv6OnlyForAppDns() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "https").put("tag", "remote")
                .put("server", "dns.example.com").put("server_port", 443)
                .put("path", "/dns-query").put("detour", "proxy")))
                .put("final", "remote"))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, ipFamily = "IPV6", ensureDnsHijack = true)

        val rules = config.getJSONObject("dns").getJSONArray("rules")
        val appRule = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            it.optString("action") == "evaluate" &&
                it.optJSONArray("inbound")?.optString(0) == "tun-in"
        }
        assertEquals("prefer_ipv6", config.getJSONObject("dns").getString("strategy"))
    }

    @Test
    fun usesProxyRoutedDohAsDefaultWhenOnlyPlainUdpDnsIsConfigured() {
        val plainDns = JSONObject()
            .put("type", "udp")
            .put("tag", "carrier-dns")
            .put("server", "10.0.0.1")
            .put("server_port", 53)
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(plainDns)))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )

        val dns = config.getJSONObject("dns")
        assertNotEquals("carrier-dns", dns.getString("final"))
        val primary = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        assertEquals("group", primary.getString("type"))
        assertEquals("sequential", primary.getString("mode"))
        val primaryMemberTag = primary.getJSONArray("servers").getString(0)
        val primaryMember = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == primaryMemberTag }
        // The managed remote-DNS chain deliberately tries TCP before UDP on carrier networks.
        assertEquals("tcp", primaryMember.getString("type"))
        assertEquals("proxy", primaryMember.getString("detour"))
        assertTrue((0 until dns.getJSONArray("servers").length()).any {
            dns.getJSONArray("servers").getJSONObject(it).optString("tag") == "carrier-dns"
        })
    }

    @Test
    fun retriesCarrierInjectedDnsAnswersThroughAlternateDohAndFailsClosed() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )
        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val primaryTag = dns.getString("final")
        val fallback = (0 until servers.length()).map { servers.getJSONObject(it) }.first {
            it.optString("tag").startsWith("gm-dns-injection-fallback")
        }
        assertEquals("proxy", fallback.getString("detour"))
        assertEquals("https", fallback.getString("type"))

        val rules = dns.getJSONArray("rules")
        val primaryEval = (0 until rules.length()).map { rules.getJSONObject(it) }.first {
            it.optString("action") == "evaluate" &&
                it.optJSONArray("inbound")?.optString(0) == "tun-in"
        }
        assertEquals(primaryTag, primaryEval.getString("server"))
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "evaluate" &&
                rule.optString("server") == fallback.getString("tag") &&
                rule.optString("match_response").isNotBlank() &&
                rule.optJSONArray("ip_cidr")?.optString(0) == "10.10.34.0/24"
        })
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "reject" &&
                rule.optString("method") == "drop" &&
                rule.optString("match_response").isNotBlank()
        })
        val serverCount = servers.length()
        val ruleCount = rules.length()
        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )
        assertEquals(serverCount, dns.getJSONArray("servers").length())
        assertEquals(ruleCount, dns.getJSONArray("rules").length())
    }

    @Test
    fun routesRemoteDnsEndpointThroughItsConfiguredProxyDetour() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "https")
                .put("tag", "remote")
                .put("server", "dns.example.com")
                .put("server_port", 443)
                .put("path", "/dns-query")
                .put("detour", "proxy"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, ensureDnsHijack = true)

        val rules = config.getJSONObject("route").getJSONArray("rules")
        assertEquals("sniff", rules.getJSONObject(0).getString("action"))
        assertEquals("hijack-dns", rules.getJSONObject(1).getString("action"))
        assertTrue((0 until rules.length()).any {
            val rule = rules.getJSONObject(it)
            rule.optString("action") == "route" &&
                rule.optString("outbound") == "proxy" &&
                rule.optJSONArray("domain")?.optString(0) == "full:dns.example.com"
        })
    }

    @Test
    fun doesNotForceExplicitDirectDnsServerEndpointThroughProxy() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(JSONObject()
                .put("type", "https")
                .put("tag", "direct-dns")
                .put("server", "direct-dns.example.com")
                .put("server_port", 443)
                .put("path", "/dns-query")
                .put("detour", "direct"))))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, ensureDnsHijack = true)

        val rules = config.getJSONObject("route").getJSONArray("rules")
        assertTrue((0 until rules.length()).none {
            rules.getJSONObject(it).optJSONArray("domain")?.optString(0) == "full:direct-dns.example.com"
        })
    }

    @Test
    fun appliesIpv6OnlyStrategyToProxyDomainResolutionWhenRequested() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, ipFamily = "IPV6")

        assertEquals("prefer_ipv6", config.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("domain_resolver").getString("strategy"))
    }

    @Test
    fun migratesLegacyDhcpFakeIpAndRcodeServersForSingBox114() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("fakeip", JSONObject()
                    .put("enabled", true)
                    .put("inet4_range", "198.18.0.0/15")
                    .put("inet6_range", "2001:2::/48"))
                .put("final", "blocked")
                .put("servers", JSONArray()
                    .put(JSONObject().put("tag", "dhcp").put("address", "dhcp://en0"))
                    .put(JSONObject().put("tag", "fake").put("address", "fakeip"))
                    .put(JSONObject().put("tag", "blocked").put("address", "rcode://refused")))
                .put("rules", JSONArray()
                    .put(JSONObject().put("domain_suffix", JSONArray().put("blocked.example")).put("server", "blocked"))
                    .put(JSONObject().put("domain_suffix", JSONArray().put("fake.example")).put("server", "fake"))))
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))

        SingBoxDnsNormalizer.normalize(config)

        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val dhcp = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "dhcp" }
        val fake = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "fake" }
        assertEquals("dhcp", dhcp.getString("type"))
        assertEquals("en0", dhcp.getString("interface"))
        assertEquals("fakeip", fake.getString("type"))
        assertEquals("198.18.0.0/15", fake.getString("inet4_range"))
        assertEquals("2001:2::/48", fake.getString("inet6_range"))
        assertFalse(dns.has("fakeip"))
        assertTrue((0 until servers.length()).none { servers.getJSONObject(it).has("_gm_legacy_rcode") })
        val rules = dns.getJSONArray("rules")
        assertEquals("predefined", rules.getJSONObject(0).getString("action"))
        assertEquals("REFUSED", rules.getJSONObject(0).getString("rcode"))
        assertEquals("predefined", rules.getJSONObject(rules.length() - 1).getString("action"))
        assertEquals("REFUSED", rules.getJSONObject(rules.length() - 1).getString("rcode"))
        assertEquals("dhcp", dns.getString("final"))
    }

    @Test
    fun detectsBareIpv6DnsAddressesBeforeUriSchemeParsing() {
        val config = JSONObject().put("dns", JSONObject().put("servers", JSONArray().put(
            JSONObject().put("tag", "ipv6").put("address", "abcd::1")
        )))

        SingBoxDnsNormalizer.normalize(config)

        val server = config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("udp", server.getString("type"))
        assertEquals("abcd::1", server.getString("server"))
    }

    @Test
    fun preservesObjectFormDefaultDomainResolverAndItsOptions() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray()
                .put(JSONObject().put("type", "udp").put("tag", "custom").put("server", "1.1.1.1"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy")
                .put("default_domain_resolver", JSONObject()
                    .put("server", "custom")
                    .put("rewrite_ttl", 60)
                    .put("client_subnet", "1.1.1.1")))

        SingBoxDnsNormalizer.normalize(config)

        val resolver = config.getJSONObject("route").getJSONObject("default_domain_resolver")
        assertEquals("custom", resolver.getString("server"))
        assertEquals(60, resolver.getInt("rewrite_ttl"))
        assertEquals("1.1.1.1", resolver.getString("client_subnet"))
    }

    @Test
    fun preservesCustomDnsServerResolverStrategyInAutoMode() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray()
                .put(JSONObject().put("type", "local").put("tag", "bootstrap"))
                .put(JSONObject().put("type", "https").put("tag", "remote")
                    .put("server", "dns.example.com")
                    .put("domain_resolver", JSONObject()
                        .put("server", "bootstrap")
                        .put("strategy", "prefer_ipv6")))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, ipFamily = "AUTO")

        assertEquals(
            "prefer_ipv6",
            config.getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                .getJSONObject("domain_resolver").getString("strategy")
        )
    }

    @Test
    fun forcedIpFamilyOverridesObjectDefaultResolverStrategy() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray()
                .put(JSONObject().put("type", "udp").put("tag", "custom").put("server", "1.1.1.1"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy")
                .put("default_domain_resolver", JSONObject()
                    .put("server", "custom")
                    .put("strategy", "prefer_ipv4")))

        SingBoxDnsNormalizer.normalize(config, ipFamily = "IPV6")

        assertEquals(
            "prefer_ipv6",
            config.getJSONObject("route").getJSONObject("default_domain_resolver").getString("strategy")
        )
    }

    @Test
    fun preservesExplicitDnsDetourToPlainDirectOutbound() {
        val config = JSONObject()
            .put("dns", JSONObject().put("servers", JSONArray().put(
                JSONObject().put("type", "https").put("tag", "remote")
                    .put("server", "dns.example.com").put("detour", "direct")
            )))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))

        SingBoxDnsNormalizer.normalize(config)

        assertEquals(
            "direct",
            config.getJSONObject("dns").getJSONArray("servers").getJSONObject(0).getString("detour")
        )
    }

    @Test
    fun addsRemoteDohOnlyWhenRequestedAndDnsWasMissing() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, remoteDnsDetour = "proxy", addRemoteDnsWhenMissing = true)

        val dns = config.getJSONObject("dns")
        val group = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        assertEquals("group", group.getString("type"))
        assertTrue(group.getJSONArray("servers").toString().contains(SingBoxDnsNormalizer.REMOTE_TAG))
        assertEquals("sequential", group.getString("mode"))
        val remote = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.getString("tag") == SingBoxDnsNormalizer.REMOTE_TAG }
        assertEquals("udp", remote.getString("type"))
        assertEquals("proxy", remote.getString("detour"))
        assertEquals("1.1.1.1", remote.getString("server"))
        val profileTags = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .filter { it.optString("tag").startsWith("gm-profile-dns-") }
            .map { it.getString("tag") }
        assertTrue(profileTags.any { it.contains("google") })
        assertTrue(profileTags.any { it.contains("rethinkdns") })
        assertTrue(profileTags.any { it.contains("cloudflare") })
    }


    @Test
    fun preservesExplicitDirectSecureDnsOutsideRemoteResolverGroup() {
        val config = JSONObject()
            .put(
                "dns",
                JSONObject()
                    .put("final", "private-direct")
                    .put(
                        "servers",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "https")
                                .put("tag", "private-direct")
                                .put("server", "9.9.9.9")
                                .put("server_port", 443)
                                .put("path", "/dns-query")
                                .put("tls", JSONObject().put("enabled", true).put("server_name", "dns.quad9.net"))
                                .put("detour", "direct")
                        )
                    )
            )
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "vless").put("tag", "proxy"))
                .put(JSONObject().put("type", "direct").put("tag", "direct")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true
        )

        val dns = config.getJSONObject("dns")
        assertEquals("private-direct", dns.getString("final"))
        val servers = dns.getJSONArray("servers")
        assertFalse((0 until servers.length()).map { servers.getJSONObject(it) }
            .any { it.optString("type") == "group" && it.optString("tag").startsWith("gm-remote-dns-group") })
        val direct = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.optString("tag") == "private-direct" }
        assertEquals("direct", direct.getString("detour"))
    }

    @Test
    fun createsSequentialRemoteDnsGroupWithTimeoutFailureMemoryAndPoisonRanges() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(config, remoteDnsDetour = "proxy", addRemoteDnsWhenMissing = true)

        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val group = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        assertEquals("group", group.getString("type"))
        assertEquals("sequential", group.getString("mode"))
        assertFalse(group.has("member_timeout"))
        assertEquals("1m", group.getString("error_ttl"))
        assertEquals("10.10.34.0/24", group.getJSONArray("ignore_ranges").getString(0))
        assertEquals("2001:4188:2:600:10:10:34:0/120", group.getJSONArray("ignore_ranges").getString(1))
        assertTrue(group.getJSONArray("servers").length() >= 2)
        for (index in 0 until group.getJSONArray("servers").length()) {
            val memberTag = group.getJSONArray("servers").getString(index)
            val member = (0 until servers.length()).map { servers.getJSONObject(it) }
                .first { it.optString("tag") == memberTag }
            assertTrue(member.optString("type") in setOf("udp", "tcp", "https", "tls", "quic", "h3"))
            assertEquals("proxy", member.getString("detour"))
        }
    }

    @Test
    fun routesTunDnsAwayFromLocalResolverWhenSecureProxyDnsExists() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("final", "local-dns")
                .put("servers", JSONArray()
                    .put(JSONObject().put("type", "local").put("tag", "local-dns").put("prefer_go", true))
                    .put(JSONObject().put("type", "https").put("tag", "remote-dns")
                        .put("server", "1.1.1.1").put("path", "/dns-query")))
                .put("rules", JSONArray().put(JSONObject()
                    .put("domain_suffix", JSONArray().put("internal.example"))
                    .put("server", "local-dns"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "203.0.113.8")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )

        val dns = config.getJSONObject("dns")
        val group = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        assertEquals("group", group.getString("type"))
        assertTrue(group.getJSONArray("servers").toString().contains("remote-dns"))
        val remote = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.getString("tag") == "remote-dns" }
        assertEquals("proxy", remote.getString("detour"))
        val rules = dns.getJSONArray("rules")
        val splitDnsRule = (0 until rules.length()).map { rules.getJSONObject(it) }
            .first { it.optJSONArray("domain_suffix")?.optString(0) == "internal.example" }
        assertEquals("local-dns", splitDnsRule.getString("server"))
    }

    @Test
    fun ipv6PreferredProxyResolutionKeepsIpv4FallbackAndOrdersIpv6First() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("type", "vless").put("tag", "proxy")
                    .put("server", "node.example.com")
            ))
            .put("route", JSONObject().put("final", "proxy"))

        val result = SingBoxDnsNormalizer.pinProxyHostnames(
            config, "proxy", "IPV6"
        ) { _, _ ->
            listOf(
                InetAddress.getByName("198.51.100.20"),
                InetAddress.getByName("2001:db8::20")
            )
        }

        val mapped = config.getJSONObject("dns").getJSONObject("hosts")
            .getJSONArray("node.example.com")
        assertEquals("2001:db8:0:0:0:0:0:20", mapped.getString(0))
        assertEquals("198.51.100.20", mapped.getString(1))
        assertEquals(1, result.ipv4AddressCount)
        assertEquals(1, result.ipv6AddressCount)
        assertEquals("250ms", config.getJSONArray("outbounds")
            .getJSONObject(0).getString("fallback_delay"))
    }
    @Test
    fun ipv4OnlyProxyPinningDropsIpv6Addresses() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("type", "vless").put("tag", "proxy").put("server", "node.example.com")
            ))
            .put("route", JSONObject().put("final", "proxy"))
        val result = SingBoxDnsNormalizer.pinProxyHostnames(config, "proxy", "IPV4") { _, _ ->
            listOf(
                InetAddress.getByName("203.0.113.20"),
                InetAddress.getByName("2001:4860:4860::8888")
            )
        }
        val hosts = config.getJSONObject("dns").getJSONObject("hosts")
        assertEquals("203.0.113.20", hosts.getJSONArray("node.example.com").getString(0))
        assertEquals(1, result.ipv4AddressCount)
        assertEquals(0, result.ipv6AddressCount)
    }


    @Test
    fun bindsDnsHijackRulesToTheActualTunInboundTag() {
        val config = JSONObject()
            .put("inbounds", JSONArray().put(JSONObject()
                .put("type", "tun").put("tag", "gm-goatvpn-tun")))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "203.0.113.8")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true
        )

        val dnsRules = config.getJSONObject("dns").getJSONArray("rules")
        assertTrue((0 until dnsRules.length()).any {
            val rule = dnsRules.getJSONObject(it)
            rule.optString("action") == "evaluate" &&
                rule.optJSONArray("inbound")?.optString(0) == "gm-goatvpn-tun"
        })
        assertTrue((0 until dnsRules.length()).none {
            dnsRules.getJSONObject(it).optJSONArray("inbound")?.optString(0) == "tun-in"
        })
    }

    @Test
    fun ipv4ClientDnsKeepsDualStackCoreDomainResolverStrategy() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("type", "vless").put("tag", "proxy").put("server", "proxy.example").put("server_port", 443)
            ))
            .put("route", JSONObject().put("final", "proxy"))
            .put("dns", JSONObject().put("servers", JSONArray()))

        SingBoxDnsNormalizer.normalize(
            config, remoteDnsDetour = "proxy", ipFamily = "IPV4",
            ensureDnsHijack = true, addRemoteDnsWhenMissing = true
        )

        val dns = config.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        val defaultResolver = config.getJSONObject("route").getJSONObject("default_domain_resolver")
        assertEquals("prefer_ipv4", defaultResolver.getString("strategy"))
        assertFalse(config.getJSONObject("route").getBoolean("auto_detect_interface"))
        val remoteGroup = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        assertEquals("group", remoteGroup.getString("type"))
    }

    fun replacesPlainDefaultDnsWithSecureProxyRoutedDnsButKeepsSplitDns() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("final", "carrier-dns")
                .put("servers", JSONArray()
                    .put(JSONObject().put("type", "udp").put("tag", "carrier-dns")
                        .put("server", "10.0.0.1").put("server_port", 53))
                    .put(JSONObject().put("type", "https").put("tag", "private-secure")
                        .put("server", "9.9.9.9").put("server_port", 443)
                        .put("path", "/dns-query")
                        .put("tls", JSONObject().put("enabled", true).put("server_name", "dns.quad9.net"))))
                .put("rules", JSONArray().put(JSONObject()
                    .put("domain_suffix", JSONArray().put("internal.example"))
                    .put("action", "route").put("server", "carrier-dns"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "203.0.113.8")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ensureDnsHijack = true,
            dnsInboundTag = "gm-goatvpn-tun"
        )

        val dns = config.getJSONObject("dns")
        val group = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        assertEquals("group", group.getString("type"))
        assertTrue(group.getJSONArray("servers").toString().contains("private-secure"))
        val rules = dns.getJSONArray("rules")
        val split = (0 until rules.length()).map { rules.getJSONObject(it) }
            .first { it.optJSONArray("domain_suffix")?.optString(0) == "internal.example" }
        assertEquals("carrier-dns", split.getString("server"))
        val secure = (0 until dns.getJSONArray("servers").length())
            .map { dns.getJSONArray("servers").getJSONObject(it) }
            .first { it.getString("tag") == "private-secure" }
        assertEquals("proxy", secure.getString("detour"))
    }


    @Test
    fun hiddifyRemoteDnsTailUsesGoogleRethinkAndCloudflareThroughProxyAndKeepsIpv4Only() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ipFamily = "IPV4",
            ensureDnsHijack = true
        )

        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val byTag = (0 until servers.length()).map { servers.getJSONObject(it) }
            .associateBy { it.getString("tag") }

        val defaultRemoteUdp = byTag.values.first {
            it.optString("type") == "udp" && it.optString("server") == "1.1.1.1" &&
                it.optString("tag").startsWith("gm-remote-dns")
        }
        assertEquals("proxy", defaultRemoteUdp.getString("detour"))
        val google = byTag.values.first { it.optString("tag").startsWith("gm-profile-dns-google") }
        val rethink = byTag.values.first { it.optString("tag").startsWith("gm-profile-dns-rethink") }
        val cloudflare = byTag.values.first { it.optString("tag").startsWith("gm-profile-dns-cloudflare") }
        assertEquals("proxy", google.getString("detour"))
        assertEquals("proxy", rethink.getString("detour"))
        assertEquals("proxy", cloudflare.getString("detour"))
        assertEquals(
            google.getString("tag"),
            rethink.getJSONObject("domain_resolver").getString("server")
        )
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertTrue(dns.getBoolean("disable_expire"))

        val remoteGroup = byTag.values.first {
            it.optString("type") == "group" &&
                it.optString("tag").startsWith("gm-remote-dns-group")
        }
        val members = remoteGroup.getJSONArray("servers")
        assertEquals(9, members.length())
        val memberTags = (0 until members.length()).map { members.getString(it) }.toSet()
        val injectionFallback = byTag.values.firstOrNull {
            it.optString("tag").startsWith("gm-dns-injection-fallback")
        }
        assertTrue(injectionFallback == null || injectionFallback.optString("tag") !in memberTags)
        val firstRemote = byTag.getValue(members.getString(0))
        val secondRemote = byTag.getValue(members.getString(1))
        assertEquals("tcp", firstRemote.getString("type"))
        assertEquals("1.1.1.1", firstRemote.getString("server"))
        assertEquals("tcp", secondRemote.getString("type"))
        assertEquals("8.8.8.8", secondRemote.getString("server"))
        assertTrue(memberTags.contains(google.getString("tag")))
        assertTrue(memberTags.contains(rethink.getString("tag")))
        assertTrue(memberTags.contains(cloudflare.getString("tag")))
        assertFalse(remoteGroup.has("member_timeout"))
    }

    @Test
    fun wrapsImportedSecureDnsGroupWithHiddifyProfileFallbackMembers() {
        val config = JSONObject()
            .put("dns", JSONObject()
                .put("final", "imported-remote-group")
                .put("servers", JSONArray()
                    .put(JSONObject().put("type", "https").put("tag", "imported-doh")
                        .put("server", "resolver.example").put("server_port", 443)
                        .put("path", "/dns-query"))
                    .put(JSONObject().put("type", "group").put("tag", "imported-remote-group")
                        .put("servers", JSONArray().put("imported-doh")).put("mode", "sequential"))))
            .put("outbounds", JSONArray().put(JSONObject()
                .put("type", "vless").put("tag", "proxy").put("server", "node.example.com")))
            .put("route", JSONObject().put("final", "proxy"))

        SingBoxDnsNormalizer.normalize(
            config,
            remoteDnsDetour = "proxy",
            addRemoteDnsWhenMissing = true,
            ipFamily = "IPV4",
            ensureDnsHijack = true
        )

        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val group = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.optString("tag") == dns.getString("final") }
        val members = (0 until group.getJSONArray("servers").length())
            .map { group.getJSONArray("servers").getString(it) }.toSet()
        assertTrue(group.getString("tag").startsWith("gm-remote-dns-group"))
        assertTrue(members.contains("imported-doh"))
        assertTrue(members.any { it.startsWith("gm-profile-dns-google") })
        assertTrue(members.any { it.startsWith("gm-profile-dns-rethinkdns") })
        assertTrue(members.any { it.startsWith("gm-profile-dns-cloudflare") })
    }
}
