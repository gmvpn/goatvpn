package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PhysicalDnsResolverTest {
    @Test
    fun filtersCarrierInjectionRangesFromSystemAndDohAnswers() {
        val answers = listOf(
            InetAddress.getByName("10.10.34.7"),
            InetAddress.getByName("203.0.113.7"),
            InetAddress.getByName("2001:4188:2:600:10:10:34:1"),
            InetAddress.getByName("2001:4860:4860::8888")
        )

        val filtered = PhysicalDnsResolver.filterUsable(answers, "AUTO")

        assertEquals(2, filtered.size)
        assertTrue(filtered.any { it.hostAddress?.startsWith("203.0.113.7") == true })
        assertTrue(filtered.any { it.hostAddress?.startsWith("2001:4860:4860") == true })
        assertFalse(filtered.any { it.hostAddress?.startsWith("10.10.34.") == true })
        assertFalse(filtered.any { it.hostAddress?.startsWith("2001:4188:2:600") == true })
    }

    @Test
    fun pinsAllSelectedSelectorMembersAndFiltersInjectedProxyAddresses() {
        val config = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "selector").put("tag", "proxy")
                    .put("outbounds", JSONArray().put("node-a").put("direct").put("node-b"))
                    .put("default", "node-a"))
                .put(JSONObject().put("type", "vless").put("tag", "node-a").put("server", "a.example"))
                .put(JSONObject().put("type", "direct").put("tag", "direct"))
                .put(JSONObject().put("type", "trojan").put("tag", "node-b").put("server", "b.example")))

        val result = SingBoxDnsNormalizer.pinProxyHostnames(
            config,
            selectedTag = "proxy",
            ipFamily = "AUTO"
        ) { hostname, _ ->
            when (hostname) {
                "a.example" -> listOf(
                    InetAddress.getByName("203.0.113.10"),
                    InetAddress.getByName("10.10.34.10")
                )
                "b.example" -> listOf(
                    InetAddress.getByName("2001:4860:4860::8888"),
                    InetAddress.getByName("2001:4188:2:600:10:10:34:1")
                )
                else -> emptyList()
            }
        }

        val hosts = config.getJSONObject("dns").getJSONObject("hosts")
        assertEquals(2, result.resolvedHostCount)
        assertEquals(2, result.pinnedAddressCount)
        assertEquals("203.0.113.10", hosts.getJSONArray("a.example").getString(0))
        assertTrue(hosts.getJSONArray("b.example").getString(0).startsWith("2001:4860:4860"))
        assertFalse(hosts.has("direct"))
    }

    @Test
    fun ipLiteralProxyDoesNotRequireBootstrapDnsLookup() {
        val config = JSONObject()
            .put("outbounds", JSONArray().put(
                JSONObject().put("type", "vless").put("tag", "proxy").put("server", "203.0.113.20")
            ))

        val result = SingBoxDnsNormalizer.pinProxyHostnames(config, "proxy", "AUTO") { _, _ ->
            throw AssertionError("IP literal must not be resolved")
        }

        assertEquals(0, result.resolvedHostCount)
        assertEquals(0, result.pinnedAddressCount)
    }

    @Test
    fun ipv6PreferenceRetainsBothAAndAaaaAnswers() {
        val answers = listOf(
            InetAddress.getByName("198.51.100.25"),
            InetAddress.getByName("2001:db8::25")
        )

        val filtered = PhysicalDnsResolver.filterUsable(answers, "IPV6")

        assertEquals(2, filtered.size)
        assertTrue(filtered.any { it is java.net.Inet4Address })
        assertTrue(filtered.any { it is java.net.Inet6Address })
    }
    @Test
    fun completesSystemIpv4OnlyAnswerWithDohIpv6Answer() {
        val system = listOf(InetAddress.getByName("198.51.100.10"))
        val doh = listOf(InetAddress.getByName("2001:db8::10"))

        assertTrue(PhysicalDnsResolver.needsDohCompletion(system, "AUTO"))
        val merged = PhysicalDnsResolver.mergeAndOrder(system, doh, "AUTO")
        assertEquals(2, merged.size)
        assertTrue(merged[0] is java.net.Inet4Address)
        assertTrue(merged[1] is java.net.Inet6Address)
        assertFalse(PhysicalDnsResolver.needsDohCompletion(merged, "AUTO"))
    }

    @Test
    fun completesSystemIpv6OnlyAnswerWithDohIpv4AnswerAndKeepsIpv6Preference() {
        val system = listOf(InetAddress.getByName("2001:db8::20"))
        val doh = listOf(InetAddress.getByName("198.51.100.20"))

        val merged = PhysicalDnsResolver.mergeAndOrder(system, doh, "IPV6")
        assertEquals(2, merged.size)
        assertTrue(merged[0] is java.net.Inet6Address)
        assertTrue(merged[1] is java.net.Inet4Address)
    }

    @Test
    fun doesNotNeedDohWhenSystemAlreadyHasBothFamilies() {
        val system = listOf(
            InetAddress.getByName("198.51.100.30"),
            InetAddress.getByName("2001:db8::30")
        )
        val merged = PhysicalDnsResolver.mergeAndOrder(system, emptyList(), "AUTO")

        assertEquals(2, merged.size)
        assertFalse(PhysicalDnsResolver.needsDohCompletion(merged, "AUTO"))
    }

    @Test
    fun keepsValidSystemAnswerWhenDohFailsOrReturnsNoAnswer() {
        val system = listOf(InetAddress.getByName("198.51.100.40"))
        val merged = PhysicalDnsResolver.mergeAndOrder(system, emptyList(), "IPV6")

        assertEquals(1, merged.size)
        assertTrue(merged.single() is java.net.Inet4Address)
        assertTrue(PhysicalDnsResolver.needsDohCompletion(merged, "IPV6"))
    }

    @Test
    fun ipv4ModeNeverRequestsIpv6Completion() {
        val system = listOf(InetAddress.getByName("198.51.100.50"))
        val merged = PhysicalDnsResolver.mergeAndOrder(system, emptyList(), "IPV4")

        assertEquals(1, merged.size)
        assertFalse(PhysicalDnsResolver.needsDohCompletion(merged, "IPV4"))
    }

    @Test
    fun ipv4PolicyExcludesEveryIpv6Answer() {
        val answers = listOf(
            InetAddress.getByName("203.0.113.8"),
            InetAddress.getByName("2001:4860:4860::8888")
        )
        val filtered = PhysicalDnsResolver.filterUsable(answers, "IPV4")
        assertEquals(1, filtered.size)
        assertTrue(filtered.single().address.size == 4)
        assertFalse(filtered.any { it.hostAddress?.contains(":") == true })
    }

}
