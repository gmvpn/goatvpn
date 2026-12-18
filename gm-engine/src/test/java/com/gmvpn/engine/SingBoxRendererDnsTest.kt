package com.gmvpn.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxRendererDnsTest {
    private fun descriptor(): Map<String, Any?> = ShareLinkParser.parseDescriptor(
        "vless://00000000-0000-0000-0000-000000000001@example.com:443?security=tls&sni=cdn.example.com&type=tcp"
    )

    @Test
    fun vpnConfigUsesSingBox114DnsServerSchemaAndSeparateBootstrap() {
        val config = JSONObject(SingBoxRenderer.renderVpnConfig(listOf(descriptor())))
        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val bootstrap = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "goat-bootstrap-dns" }
        val remote = (0 until servers.length()).map { servers.getJSONObject(it) }
            .first { it.getString("tag") == "goat-remote-dns" }

        assertEquals("local", bootstrap.getString("type"))
        assertTrue(bootstrap.getBoolean("prefer_go"))
        assertEquals("https", remote.getString("type"))
        assertEquals("1.1.1.1", remote.getString("server"))
        assertEquals("/dns-query", remote.getString("path"))
        assertEquals("proxy", remote.getString("detour"))
        assertFalse(remote.has("address"))
        assertEquals("goat-bootstrap-dns", config.getJSONObject("route").getString("default_domain_resolver"))
    }

    @Test
    fun socksProbeConfigAlsoHasBootstrapAndProxyRoutedDns() {
        val config = JSONObject(SingBoxRenderer.renderConfig(descriptor()))
        val dns = config.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        assertTrue((0 until servers.length()).any { servers.getJSONObject(it).optString("type") == "local" })
        assertTrue((0 until servers.length()).any { servers.getJSONObject(it).optString("type") == "https" })
        assertEquals("goat-remote-dns", dns.getString("final"))
        assertEquals("goat-bootstrap-dns", config.getJSONObject("route").getString("default_domain_resolver"))
    }
}
