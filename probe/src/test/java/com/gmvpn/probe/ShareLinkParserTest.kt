package com.gmvpn.probe

import com.gmvpn.engine.ShareLinkParser
import com.gmvpn.engine.SingBoxRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLinkParserTest {
    @Test fun parsesVlessRealityWebSocketAndRendersIt() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?encryption=none&security=reality&sni=www.example&fp=chrome" +
                "&pbk=public-key&sid=0123456789abcdef&type=ws&host=cdn.example&path=%2Fgate"
        )
        assertEquals("vless", descriptor["protocol"])
        assertEquals("edge.example", descriptor["server"])
        assertEquals("reality", descriptor["security"])
        assertEquals("public-key", descriptor["publicKey"])
        assertEquals("ws", descriptor["transport"])
        assertEquals("/gate", descriptor["path"])
        assertEquals("cdn.example", descriptor["host"])
        SingBoxRenderer.renderOutbound(descriptor)
    }

    @Test fun parsesTrojanGrpcTlsAndRendersIt() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "trojan://p%40ss%3Aword@edge.example:443?security=tls&sni=www.example" +
                "&fp=chrome&type=grpc&serviceName=tunnel"
        )
        assertEquals("p@ss:word", descriptor["password"])
        assertEquals("grpc", descriptor["transport"])
        assertEquals("tunnel", descriptor["serviceName"])
        SingBoxRenderer.renderOutbound(descriptor)
    }

    @Test fun parsesSip002ShadowsocksBase64Credentials() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "ss://YWVzLTI1Ni1nY206cGFzcw==@edge.example:8388#test"
        )
        assertEquals("shadowsocks", descriptor["protocol"])
        assertEquals("aes-256-gcm", descriptor["method"])
        assertEquals("pass", descriptor["password"])
        SingBoxRenderer.renderOutbound(descriptor)
    }

    @Test fun parsesHysteria2WithSalamanderObfs() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://secret@edge.example:443?sni=www.example&obfs=salamander" +
                "&obfs-password=obfs-secret&insecure=1&up=20&down=100"
        )
        assertEquals("hysteria2", descriptor["protocol"])
        assertEquals("secret", descriptor["auth"])
        assertEquals("salamander", descriptor["obfs"])
        assertEquals("obfs-secret", descriptor["obfsPassword"])
        assertTrue(descriptor["insecure"] == true)
        SingBoxRenderer.renderOutbound(descriptor)
    }

    @Test fun parsesModernVmessUri() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vmess://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?encryption=auto&security=tls&sni=www.example&type=ws&path=%2F"
        )
        assertEquals("vmess", descriptor["protocol"])
        assertEquals("auto", descriptor["cipher"])
        assertEquals(0, descriptor["alterId"])
        SingBoxRenderer.renderOutbound(descriptor)
    }


    @Test fun realityWithoutFingerprintDefaultsToChromeUtls() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?encryption=none&security=reality&sni=www.example&pbk=public-key&sid=0123456789abcdef"
        )
        val outbound = SingBoxRenderer.renderOutbound(descriptor)
        @Suppress("UNCHECKED_CAST")
        val tls = outbound["tls"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val utls = tls["utls"] as Map<String, Any?>
        assertEquals(true, utls["enabled"])
        assertEquals("chrome", utls["fingerprint"])
    }

    @Test fun rejectsUnsupportedProtocolsExplicitly() {
        try {
            ShareLinkParser.parseDescriptor("ssr://YWJj")
            throw AssertionError("Expected unsupported protocol")
        } catch (error: com.gmvpn.engine.ConversionException) {
            assertEquals("UNSUPPORTED_PROTOCOL", error.code)
        }
    }
}
