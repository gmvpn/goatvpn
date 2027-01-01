package com.goatvpn.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionPayloadParserTest {
    @Test
    fun keepsCompleteMultilineClashYamlAsOneEntry() {
        val yaml = """
            proxies:
              - name: node-a
                type: vless
                server: edge.example
                port: 443
            proxy-groups:
              - name: select
                type: select
                proxies:
                  - node-a
            rules:
              - MATCH,select
        """.trimIndent()

        val entries = SubscriptionPayloadParser.split(yaml)
        assertEquals(1, entries.size)
        assertTrue(entries.single().value.contains("proxy-groups:"))
        assertTrue(entries.single().value.contains("MATCH,select"))
        assertEquals("clash", SubscriptionConfigClassifier.protocol(entries.single().value))
    }

    @Test
    fun keepsClashYamlPreambleBeforeTheProxiesSection() {
        val yaml = """
            port: 7890
            socks-port: 7891
            allow-lan: true
            proxies:
              - name: node-a
                type: vless
                server: edge.example
                port: 443
            proxy-groups:
              - name: select
                type: select
                proxies:
                  - node-a
            rules:
              - MATCH,select
        """.trimIndent()
        val entries = SubscriptionPayloadParser.split(yaml)
        assertEquals(1, entries.size)
        assertTrue(entries.single().value.startsWith("port: 7890"))
        assertTrue(entries.single().value.contains("proxy-groups:"))
    }

    @Test
    fun preservesMultilineJsonAsOneEntryAndContinuesWithNextUri() {
        val json = """
            {
              "outbounds": [
                {"type": "vless", "server": "edge.example", "server_port": 443}
              ]
            }
        """.trimIndent()
        val feed = json + "\n" + "vless://id@example.invalid:443"
        val entries = SubscriptionPayloadParser.split(feed)
        assertEquals(2, entries.size)
        assertEquals(json, entries[0].value)
        assertTrue(entries[1].value.startsWith("vless://"))
    }

    @Test
    fun keepsWireGuardInterfaceAndPeersTogether() {
        val wireGuard = """
            [Interface]
            PrivateKey = private-key
            Address = 10.0.0.2/32
            [Peer]
            PublicKey = public-key
            Endpoint = edge.example:51820
            AllowedIPs = 0.0.0.0/0
        """.trimIndent()
        val entries = SubscriptionPayloadParser.split(wireGuard)
        assertEquals(1, entries.size)
        assertTrue(entries.single().value.contains("[Peer]"))
        assertEquals("wireguard", SubscriptionConfigClassifier.protocol(entries.single().value))
    }

    @Test
    fun keepsPlainShareLinksAsSeparateEntries() {
        val entries = SubscriptionPayloadParser.split(
            "vless://a@example.invalid:443\n\ntrojan://b@example.invalid:443"
        )
        assertEquals(2, entries.size)
    }
}
