package com.gmvpn.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class WireGuardConfigParserTest {
    @Test
    fun parsesWgQuickInterfaceAndPeer() {
        val raw = """
            [Interface]
            PrivateKey = private-key
            Address = 10.0.0.2/32, fd00::2/128
            DNS = 1.1.1.1, 8.8.8.8
            MTU = 1280

            [Peer]
            PublicKey = peer-public-key
            PresharedKey = psk
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = [2001:db8::1]:51820
            PersistentKeepalive = 25
        """.trimIndent()
        val configText = WireGuardConfigParser.parse(raw)
        assertNotNull(configText)
        val config = JSONObject(configText!!)
        val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("wireguard", endpoint.getString("type"))
        assertEquals(2, endpoint.getJSONArray("address").length())
        val peer = endpoint.getJSONArray("peers").getJSONObject(0)
        assertEquals("2001:db8::1", peer.getString("address"))
        assertEquals(51820, peer.getInt("port"))
        assertEquals(25, peer.getInt("persistent_keepalive_interval"))
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, NativeConfigClassifier.classify(configText)!!.kind)
    }

    @Test
    fun parsesMultipleWireGuardPeers() {
        val raw = """
            [Interface]
            PrivateKey = private-key
            Address = 10.0.0.2/32
            [Peer]
            PublicKey = peer-one
            AllowedIPs = 0.0.0.0/0
            Endpoint = one.example.com:51820
            [Peer]
            PublicKey = peer-two
            AllowedIPs = ::/0
            Endpoint = two.example.com:51821
        """.trimIndent()
        val config = JSONObject(WireGuardConfigParser.parse(raw)!!)
        assertEquals(2, config.getJSONArray("endpoints").getJSONObject(0).getJSONArray("peers").length())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWireGuardConfigWithoutPrivateKey() {
        WireGuardConfigParser.parse(
            """
                [Interface]
                Address = 10.0.0.2/32
                [Peer]
                PublicKey = peer
                AllowedIPs = 0.0.0.0/0
                Endpoint = example.com:51820
            """.trimIndent()
        )
    }
}
