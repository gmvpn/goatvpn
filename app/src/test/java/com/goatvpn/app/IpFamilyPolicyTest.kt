package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class IpFamilyPolicyTest {
    private fun outbound() = JSONObject()
        .put("protocol", "vless")
        .put("settings", JSONObject().put("vnext", JSONArray().put(
            JSONObject().put("address", "node.example.com").put("port", 443)
        )))

    private val bothFamilies = listOf(
        InetAddress.getByName("198.51.100.10"),
        InetAddress.getByName("2001:db8::10")
    )

    @Test
    fun autoKeepsAAndAaaaAndEnablesHappyEyeballsPreferringIpv4() {
        val outbounds = JSONArray().put(outbound())

        val result = IpFamilyPolicy.apply(outbounds, IpFamilyPolicy.AUTO) { _, _ -> bothFamilies }

        assertEquals(1, result.resolvedHostCount)
        assertEquals(2, result.selectedAddressCount)
        val mapped = result.dnsHosts.getJSONArray("node.example.com")
        assertEquals("198.51.100.10", mapped.getString(0))
        assertEquals("2001:db8:0:0:0:0:0:10", mapped.getString(1))
        val sockopt = outbounds.getJSONObject(0).getJSONObject("streamSettings").getJSONObject("sockopt")
        assertEquals("UseIP", sockopt.getString("domainStrategy"))
        assertTrue(!sockopt.getJSONObject("happyEyeballs").getBoolean("prioritizeIPv6"))
        assertEquals(4, sockopt.getJSONObject("happyEyeballs").getInt("maxConcurrentTry"))
        assertEquals(250, sockopt.getJSONObject("happyEyeballs").getInt("tryDelayMs"))
        assertEquals(2, sockopt.getJSONObject("happyEyeballs").getInt("interleave"))
    }

    @Test
    fun autoPreservesResolverOrderingWhenPhysicalNetworkPrefersIpv6() {
        val outbounds = JSONArray().put(outbound())
        val ipv6First = listOf(
            InetAddress.getByName("2001:db8::10"),
            InetAddress.getByName("198.51.100.10")
        )

        val result = IpFamilyPolicy.apply(outbounds, IpFamilyPolicy.AUTO) { _, _ -> ipv6First }

        val mapped = result.dnsHosts.getJSONArray("node.example.com")
        assertEquals("2001:db8:0:0:0:0:0:10", mapped.getString(0))
        assertEquals("198.51.100.10", mapped.getString(1))
    }

    @Test
    fun ipv4OnlyApplicationDnsNeverUsesIpv6RegardlessOfBootstrapInput() {
        assertEquals(IpFamilyPolicy.IPV4, IpFamilyPolicy.applicationDnsFamily(IpFamilyPolicy.IPV4))
        assertEquals(IpFamilyPolicy.IPV4, IpFamilyPolicy.applicationDnsFamily(IpFamilyPolicy.IPV6))
        assertEquals(IpFamilyPolicy.IPV4, IpFamilyPolicy.applicationDnsFamily(IpFamilyPolicy.AUTO))
    }

    @Test
    fun ipv6RemainsDisabledUntilPhysicalProbeConfirmsItIsReachable() {
        assertEquals(IpFamilyPolicy.AUTO, IpFamilyPolicy.preferredFamily(true, true))
        assertEquals(IpFamilyPolicy.IPV4, IpFamilyPolicy.preferredFamily(true, false))
        assertEquals(IpFamilyPolicy.IPV6, IpFamilyPolicy.preferredFamily(false, true))
        assertEquals(IpFamilyPolicy.IPV4, IpFamilyPolicy.preferredFamily(false, false))
    }

    @Test
    fun ipv4ModeFiltersAndIpv6ModePrefersWithoutDroppingFallback() {
        val ipv4Outbound = JSONArray().put(outbound())
        val ipv4 = IpFamilyPolicy.apply(ipv4Outbound, IpFamilyPolicy.IPV4) { _, _ -> bothFamilies }
        assertEquals("198.51.100.10", ipv4.dnsHosts.getString("node.example.com"))
        assertEquals("UseIPv4", ipv4Outbound.getJSONObject(0).getJSONObject("streamSettings").getJSONObject("sockopt").getString("domainStrategy"))

        val ipv6Outbound = JSONArray().put(outbound())
        val ipv6 = IpFamilyPolicy.apply(ipv6Outbound, IpFamilyPolicy.IPV6) { _, _ -> bothFamilies }
        val ipv6Mapped = ipv6.dnsHosts.getJSONArray("node.example.com")
        assertEquals("2001:db8:0:0:0:0:0:10", ipv6Mapped.getString(0))
        assertEquals("198.51.100.10", ipv6Mapped.getString(1))
        assertEquals(1, ipv6.ipv4AddressCount)
        assertEquals(1, ipv6.ipv6AddressCount)
        assertTrue(ipv6Outbound.getJSONObject(0).getJSONObject("streamSettings")
            .getJSONObject("sockopt").getJSONObject("happyEyeballs").getBoolean("prioritizeIPv6"))
        assertEquals("UseIP", IpFamilyPolicy.dnsQueryStrategy(IpFamilyPolicy.IPV6))
    }

    @Test
    fun resolvesWireGuardPeerEndpointWithoutAddingStreamSettings() {
        val outbound = JSONObject()
            .put("protocol", "wireguard")
            .put("settings", JSONObject().put("peers", JSONArray().put(
                JSONObject().put("endpoint", "wg.example.com:51820")
            )))
        val outbounds = JSONArray().put(outbound)

        val result = IpFamilyPolicy.apply(outbounds, IpFamilyPolicy.IPV4) { _, _ -> bothFamilies }

        assertEquals("198.51.100.10", result.dnsHosts.getString("wg.example.com"))
        assertTrue(!outbound.has("streamSettings"))
    }

    @Test
    fun familyAwareResolverCanReturnPrivateLanProxyAddresses() {
        val outbounds = JSONArray().put(outbound())
        var requestedFamily = ""

        val result = IpFamilyPolicy.apply(
            outbounds,
            IpFamilyPolicy.IPV4
        ) { hostname, family ->
            requestedFamily = family
            assertEquals("node.example.com", hostname)
            listOf(InetAddress.getByName("192.168.1.10"))
        }

        assertEquals(IpFamilyPolicy.IPV4, requestedFamily)
        assertEquals("192.168.1.10", result.dnsHosts.getString("node.example.com"))
    }

    @Test
    fun bestEffortModeKeepsXrayFamilyPolicyWhenPhysicalDnsCannotResolveAHost() {
        val outbound = outbound()

        val result = IpFamilyPolicy.apply(
            JSONArray().put(outbound),
            IpFamilyPolicy.IPV4,
            strict = false
        ) { _, _ -> throw java.net.UnknownHostException("physical DNS unavailable") }

        assertEquals(1, result.unresolvedHostCount)
        assertEquals(0, result.resolvedHostCount)
        assertEquals("UseIPv4", outbound.getJSONObject("streamSettings")
            .getJSONObject("sockopt").getString("domainStrategy"))
        assertEquals(2, outbound.getJSONObject("streamSettings")
            .getJSONObject("sockopt").getJSONObject("happyEyeballs").getInt("interleave"))
    }

    @Test(expected = IllegalStateException::class)
    fun bestEffortModeStillRejectsAnIncompatibleIpLiteral() {
        val raw = JSONArray().put(JSONObject()
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(
                JSONObject().put("address", "2001:db8::10").put("port", 443)
            ))))
        IpFamilyPolicy.apply(raw, IpFamilyPolicy.IPV4, strict = false) { _, _ -> emptyList() }
    }

    @Test
    fun rejectsKnownCarrierDnsInjectionRangesButKeepsPrivateLanAddresses() {
        assertTrue(!IpFamilyPolicy.isUsableResolvedAddress(InetAddress.getByName("10.10.34.36")))
        assertTrue(!IpFamilyPolicy.isUsableResolvedAddress(
            InetAddress.getByName("2001:4188:2:600:10:10:34:36")
        ))
        assertTrue(IpFamilyPolicy.isUsableResolvedAddress(InetAddress.getByName("192.168.1.10")))
    }

    @Test
    fun ipv6PreferredModeRetainsIpv4WhenAaaaIsUnavailable() {
        val result = IpFamilyPolicy.apply(JSONArray().put(outbound()), IpFamilyPolicy.IPV6) { _, _ ->
            listOf(InetAddress.getByName("198.51.100.10"))
        }
        assertEquals("198.51.100.10", result.dnsHosts.getString("node.example.com"))
    }

    @Test(expected = IllegalStateException::class)
    fun forcedIpv4RejectsIpv6LiteralServer() {
        val raw = JSONArray().put(JSONObject()
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", JSONArray().put(
                JSONObject().put("address", "2001:db8::10").put("port", 443)
            ))))
        IpFamilyPolicy.apply(raw, IpFamilyPolicy.IPV4) { _, _ -> emptyList() }
    }

    @Test
    fun ipv6PreferredModeKeepsIpv4LiteralAsFallback() {
        val literalOutbound = JSONArray().put(
            JSONObject()
                .put("protocol", "vless")
                .put("settings", JSONObject().put("vnext", JSONArray().put(
                    JSONObject().put("address", "198.51.100.44").put("port", 443)
                )))
        )

        val result = IpFamilyPolicy.apply(literalOutbound, IpFamilyPolicy.IPV6) { _, _ ->
            throw AssertionError("IP literal must not be resolved")
        }

        assertEquals(0, result.resolvedHostCount)
        assertEquals(0, result.selectedAddressCount)
        assertTrue(!literalOutbound.getJSONObject(0).has("streamSettings"))
    }
}
