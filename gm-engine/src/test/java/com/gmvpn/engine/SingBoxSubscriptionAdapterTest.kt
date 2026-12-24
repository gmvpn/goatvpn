package com.gmvpn.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxSubscriptionAdapterTest {
    @Test fun mergesCommonAndExtendedProtocolNodes() {
        val raw = """
            vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com
            tuic://11111111-1111-1111-1111-111111111111:secret@example.net:443?congestion_control=bbr&udp_relay_mode=native&sni=example.net&alpn=h3
        """.trimIndent()
        val config = JSONObject(SingBoxSubscriptionAdapter.parse(raw)!!)
        val outbounds = config.getJSONArray("outbounds")
        assertEquals("selector", outbounds.getJSONObject(0).getString("type"))
        assertEquals("gm-sub-node-0-0", outbounds.getJSONObject(1).getString("tag"))
        assertEquals("gm-sub-node-1-0", outbounds.getJSONObject(2).getString("tag"))
        assertEquals("gm-subscription-selector", config.getJSONObject("route").getString("final"))
        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", tun.getString("type"))
        assertEquals("gm-goatvpn-tun", tun.getString("tag"))
        assertEquals(9000, tun.getInt("mtu"))
        assertFalse(tun.getBoolean("auto_route"))
        assertTrue(tun.getBoolean("strict_route"))
        assertEquals("system", tun.getString("stack"))
        assertEquals(2, tun.getJSONArray("address").length())
        assertEquals(
            listOf("10.0.0.1/30", "fdfe:dcba:9876::1/126"),
            (0 until tun.getJSONArray("address").length()).map { tun.getJSONArray("address").getString(it) }
        )
    }


    @Test fun canDisableIpv6TunAddressWhenKernelHasNoIpv6() {
        val raw = "vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com"
        val config = JSONObject(SingBoxSubscriptionAdapter.parse(raw, enableIpv6Tun = false)!!)
        val tun = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals(listOf("10.0.0.1/30"),
            (0 until tun.getJSONArray("address").length()).map { tun.getJSONArray("address").getString(it) })
    }

    @Test fun keepsWireGuardEndpointInSelector() {
        val raw = "wg://198.51.100.10:51820/?pk=privateKey&local_address=10.0.0.2/32&peer_public_key=publicKey"
        val configText = SingBoxSubscriptionAdapter.parse(raw)
        assertNotNull(configText)
        val config = JSONObject(configText!!)
        assertEquals("wireguard", config.getJSONArray("endpoints").getJSONObject(0).getString("type"))
        assertEquals("gm-sub-endpoint-0-0", config.getJSONArray("outbounds").getJSONObject(0).getJSONArray("outbounds").getString(0))
        assertEquals("tun", config.getJSONArray("inbounds").getJSONObject(0).getString("type"))
    }

    @Test fun rejectsMixedSingBoxAndXraySubscriptionInsteadOfDroppingXrayNode() {
        val raw = """
            vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com
            masque://my-secret-key@masque.example.com:443/?publickey=my-public-key&address=172.16.0.2%2F32&alpn=h3
        """.trimIndent()
        assertEquals(null, SingBoxSubscriptionAdapter.parse(raw))
    }
}
