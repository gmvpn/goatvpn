package com.goatvpn.app.engine.hiddify

import com.gmvpn.engine.hiddify.HiddifySettingsPayload
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifySettingsPayloadTest {
    @Test
    fun vpnSettingsCarryDnsAndIpFamilyOptionsIntoCorePayload() {
        val payload = JSONObject(
            HiddifySettingsPayload.vpn(
                clashApiPort = 16756,
                debug = false,
                systemProxyEnabled = false,
                ipv6Mode = "prefer_ipv6",
                remoteDnsAddress = "https://dns.google/dns-query",
                remoteDnsOnly = true,
                remoteDnsDomainStrategy = "prefer_ipv6",
                directDnsAddress = "udp://1.1.1.1",
                directDnsDomainStrategy = "prefer_ipv4",
                enableFakeDns = true
            )
        ).getJSONObject("settings")

        assertEquals("prefer_ipv6", payload.getString("ipv6-mode"))
        assertEquals("https://dns.google/dns-query", payload.getString("remote-dns-address"))
        assertTrue(payload.getBoolean("remote-dns-only"))
        assertEquals("prefer_ipv6", payload.getString("remote-dns-domain-strategy"))
        assertEquals("udp://1.1.1.1", payload.getString("direct-dns-address"))
        assertEquals("prefer_ipv4", payload.getString("direct-dns-domain-strategy"))
        assertTrue(payload.getBoolean("enable-fake-dns"))
    }
}
