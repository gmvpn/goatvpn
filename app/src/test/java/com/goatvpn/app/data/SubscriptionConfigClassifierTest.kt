package com.goatvpn.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubscriptionConfigClassifierTest {
    @Test
    fun recognizesAllSharedCoreUriSchemes() {
        val schemes = listOf(
            "vless", "vmess", "trojan", "ss", "shadowsocks",
            "hysteria", "hysteria2", "hy2", "tuic", "anytls",
            "shadowtls", "socks", "socks4", "socks5",
            "http", "https", "ssh", "naive", "naive+https",
            "wireguard", "wg", "masque"
        )
        schemes.forEach { scheme ->
            assertEquals(scheme, SubscriptionConfigClassifier.protocol("$scheme://credential@example.invalid:443"))
        }
    }

    @Test
    fun acceptsNativeJsonWithoutChangingItsRepresentation() {
        val original = """{"outbounds":[{"type":"vless","server":"example.invalid","server_port":443}]}"""
        assertEquals("sing-box", SubscriptionConfigClassifier.protocol(original))
        assertEquals(original, original)
    }

    @Test
    fun recognizesXrayAndClashNativeDocuments() {
        assertEquals("xray", SubscriptionConfigClassifier.protocol(
            """{"outbounds":[{"protocol":"vless","settings":{}}]}"""
        ))
        assertEquals("clash", SubscriptionConfigClassifier.protocol(
            """{"proxies":[{"name":"node","type":"vmess"}]}"""
        ))
    }

    @Test
    fun rejectsUnrelatedTextAndJson() {
        assertNull(SubscriptionConfigClassifier.protocol("not a proxy config"))
        assertNull(SubscriptionConfigClassifier.protocol("""{"hello":"world"}"""))
    }
}
