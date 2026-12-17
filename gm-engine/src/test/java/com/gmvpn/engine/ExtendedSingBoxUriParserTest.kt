package com.gmvpn.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ExtendedSingBoxUriParserTest {
    private fun outbound(uri: String): JSONObject {
        val raw = ExtendedSingBoxUriParser.parse(uri)
        assertNotNull(raw)
        return JSONObject(raw!!).getJSONArray("outbounds").getJSONObject(0)
    }

    @Test
    fun parsesTuicWithTlsAndCongestionControl() {
        val node = outbound("tuic://11111111-1111-1111-1111-111111111111:secret@example.com:443?congestion_control=bbr&udp_relay_mode=native&sni=cdn.example.com&alpn=h3")
        assertEquals("tuic", node.getString("type"))
        assertEquals("bbr", node.getString("congestion_control"))
        assertEquals("cdn.example.com", node.getJSONObject("tls").getString("server_name"))
    }

    @Test
    fun parsesAnyTlsAndShadowTls() {
        assertEquals("anytls", outbound("anytls://secret@example.com:443?sni=example.com").getString("type"))
        val shadow = outbound("shadowtls://secret@example.com:443?version=3&sni=example.com")
        assertEquals("shadowtls", shadow.getString("type"))
        assertEquals(3, shadow.getInt("version"))
    }

    @Test
    fun parsesHysteriaV1() {
        val node = outbound("hysteria://auth@example.com:443?upmbps=50&downmbps=100&obfs=secret&sni=example.com")
        assertEquals("hysteria", node.getString("type"))
        assertEquals("auth", node.getString("auth_str"))
        assertEquals(50, node.getInt("up_mbps"))
    }

    @Test
    fun parsesSocksHttpSshAndNaive() {
        assertEquals("socks", outbound("socks5://user:pass@example.com:1080").getString("type"))
        assertEquals("http", outbound("https://user:pass@example.com:443?sni=example.com").getString("type"))
        assertEquals("ssh", outbound("ssh://user:pass@example.com:22").getString("type"))
        assertEquals("naive", outbound("naive+https://user:pass@example.com:443").getString("type"))
    }

    @Test
    fun parsesWireGuardEndpointLinks() {
        val raw = ExtendedSingBoxUriParser.parse(
            "wg://198.51.100.10:51820/?pk=privateKey&local_address=10.0.0.2/32&peer_public_key=publicKey&reserved=1,2,3"
        )
        assertNotNull(raw)
        val config = JSONObject(raw!!)
        val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("wireguard", endpoint.getString("type"))
        assertEquals("privateKey", endpoint.getString("private_key"))
        assertEquals(1, endpoint.getJSONArray("peers").getJSONObject(0).getJSONArray("reserved").getInt(0))
    }

    @Test
    fun rejectsUnknownParametersInsteadOfDroppingThem() {
        assertThrows(IllegalArgumentException::class.java) {
            ExtendedSingBoxUriParser.parse("tuic://11111111-1111-1111-1111-111111111111:secret@example.com:443?unknown_feature=1")
        }
    }

    @Test
    fun parsesStandardShareLinksThroughTheSharedDescriptor() {
        val node = outbound("vless://11111111-1111-1111-1111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com")
        assertEquals("vless", node.getString("type"))
    }

    @Test
    fun combinesStandardAndExtendedProtocolsInOneSubscription() {
        val raw = ExtendedSingBoxUriParser.parse(
            "vless://11111111-1111-1111-1111-111111111111@example.com:443?encryption=none\n" +
                "tuic://22222222-2222-2222-2222-222222222222:secret@example.net:443\n" +
                "hysteria2://secret@example.org:443"
        )
        assertNotNull(raw)
        val config = JSONObject(raw!!)
        val outbounds = config.getJSONArray("outbounds")
        assertEquals("selector", outbounds.getJSONObject(0).getString("type"))
        val types = (1 until outbounds.length()).map { outbounds.getJSONObject(it).getString("type") }
        assertEquals(listOf("vless", "tuic", "hysteria2"), types)
        assertEquals("gm-probe-subscription-selector", config.getJSONObject("route").getString("final"))
    }
}
