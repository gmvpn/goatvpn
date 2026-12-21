package com.gmvpn.probe

import com.gmvpn.engine.ConversionException
import com.gmvpn.engine.ShareLinkParser
import com.gmvpn.engine.SingBoxRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLinkParserTest {
    private fun nested(map: Map<String, Any?>, key: String): Map<String, Any?> =
        map[key] as Map<String, Any?>

    @Test fun parsesVlessRealityWebSocketAndRendersIt() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?encryption=none&security=reality&sni=www.example&fp=chrome" +
                "&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=0123456789abcdef&type=ws&host=cdn.example&path=%2Fgate"
        )
        assertEquals("vless", descriptor["protocol"])
        assertEquals("edge.example", descriptor["server"])
        assertEquals("reality", descriptor["security"])
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", descriptor["publicKey"])
        assertEquals("ws", descriptor["transport"])
        assertEquals("/gate", descriptor["path"])
        assertEquals("cdn.example", descriptor["host"])
        val outbound = SingBoxRenderer.renderOutbound(descriptor)
        assertEquals("xudp", outbound["packet_encoding"])
        assertEquals(true, nested(outbound, "tls")["enabled"])
    }

    @Test fun parsesTrojanGrpcTlsAndRendersIt() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "trojan://p%40ss%3Aword@edge.example:443?security=tls&sni=www.example" +
                "&fp=chrome&type=grpc&serviceName=tunnel"
        )
        assertEquals("p@ss:word", descriptor["password"])
        assertEquals("grpc", descriptor["transport"])
        assertEquals("tunnel", descriptor["serviceName"])
        val grpc = nested(SingBoxRenderer.renderOutbound(descriptor), "transport")
        assertEquals("grpc", grpc["type"])
        assertEquals("15s", grpc["idle_timeout"])
        assertEquals("15s", grpc["ping_timeout"])
    }

    @Test fun parsesSip002ShadowsocksBase64CredentialsAndPlugin() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "ss://YWVzLTI1Ni1nY206cGFzcw==@edge.example:8388?plugin=obfs-local%3Bobfs%3Dhttp#test"
        )
        assertEquals("shadowsocks", descriptor["protocol"])
        assertEquals("aes-256-gcm", descriptor["method"])
        assertEquals("pass", descriptor["password"])
        val outbound = SingBoxRenderer.renderOutbound(descriptor)
        assertEquals("obfs-local", outbound["plugin"])
        assertEquals("obfs=http", outbound["plugin_opts"])
    }

    @Test fun parsesLegacyBase64ShadowsocksAuthorityWithPaddingAndWhitespace() {
        val payload = java.util.Base64.getEncoder().encodeToString(
            "aes-128-gcm:secret-pass@legacy.example:8388".toByteArray(Charsets.UTF_8)
        )
        val descriptor = ShareLinkParser.parseDescriptor("ss://$payload#legacy")
        assertEquals("legacy.example", descriptor["server"])
        assertEquals(8388, descriptor["port"])
        assertEquals("aes-128-gcm", descriptor["method"])
        assertEquals("secret-pass", descriptor["password"])
        SingBoxRenderer.renderOutbound(descriptor)
    }

    @Test fun parsesPercentEscapedBase64ShadowsocksAuthority() {
        val payload = java.net.URLEncoder.encode(
            java.util.Base64.getEncoder().encodeToString(
                "chacha20-ietf-poly1305:secret@legacy.example:443".toByteArray(Charsets.UTF_8)
            ), "UTF-8"
        )
        val descriptor = ShareLinkParser.parseDescriptor("ss://$payload")
        assertEquals("legacy.example", descriptor["server"])
        assertEquals("chacha20-ietf-poly1305", descriptor["method"])
    }

    @Test fun parsesHysteria2UserPassAndSalamanderObfs() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://user:secret@edge.example:443?hostname=cdn.example&obfs=salamander" +
                "&obfs_password=obfs-secret&allow_insecure=1&up=20&down=100"
        )
        assertEquals("hysteria2", descriptor["protocol"])
        assertEquals("user:secret", descriptor["auth"])
        assertEquals("salamander", descriptor["obfs"])
        assertEquals("obfs-secret", descriptor["obfsPassword"])
        assertTrue(descriptor["insecure"] == true)
        val outbound = SingBoxRenderer.renderOutbound(descriptor)
        assertEquals("user:secret", outbound["password"])
        assertEquals(20, outbound["up_mbps"])
        assertEquals("cdn.example", nested(outbound, "tls")["server_name"])
    }

    @Test fun parsesModernVmessCipherAndTlsIndependently() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vmess://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?security=aes-128-cfb&tls=1&sni=www.example&type=ws"
        )
        assertEquals("aes-128-cfb", descriptor["cipher"])
        assertEquals("tls", descriptor["security"])
        val outbound = SingBoxRenderer.renderOutbound(descriptor)
        assertEquals("aes-128-cfb", outbound["security"])
        assertEquals(true, nested(outbound, "tls")["enabled"])
        assertEquals(true, outbound["authenticated_length"])
        assertEquals(false, outbound["global_padding"])
    }

    @Test fun realityWithoutFingerprintDefaultsToChromeUtls() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?encryption=none&security=reality&sni=www.example&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=0123456789abcdef"
        )
        val tls = nested(SingBoxRenderer.renderOutbound(descriptor), "tls")
        val utls = nested(tls, "utls")
        assertEquals(true, utls["enabled"])
        assertEquals("chrome", utls["fingerprint"])
    }

    @Test fun preservesRepeatedAlpnAndNormalizesQueryNames() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "trojan://secret@edge.example?security=tls&allow_insecure=1&alpn=h2&alpn=http%2F1.1"
        )
        assertEquals(443, descriptor["port"])
        assertEquals("edge.example", descriptor["sni"])
        assertEquals(listOf("h2", "http/1.1"), descriptor["alpn"])
        assertEquals(true, descriptor["insecure"])
        assertEquals(listOf("h2", "http/1.1"), nested(SingBoxRenderer.renderOutbound(descriptor), "tls")["alpn"])
    }

    @Test fun supportsQuicTransportAndWebsocketEarlyData() {
        val quic = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?type=quic"
        )
        assertEquals("quic", nested(SingBoxRenderer.renderOutbound(quic), "transport")["type"])

        val ws = ShareLinkParser.parseDescriptor(
            "trojan://secret@edge.example?type=ws&path=%2Fgate&ed=2048&eh=Sec-WebSocket-Protocol"
        )
        val transport = nested(SingBoxRenderer.renderOutbound(ws), "transport")
        assertEquals(2048, transport["max_early_data"])
        assertEquals("Sec-WebSocket-Protocol", transport["early_data_header_name"])
    }

    @Test fun rejectsConflictingRepeatedScalarValuesInsteadOfDroppingOne() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "trojan://secret@edge.example?security=tls&sni=one.example&sni=two.example"
            )
        }
    }

    @Test fun rejectsUnsupportedXhttpAndUnsupportedGrpcAuthorityExplicitly() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "vless://00000000-0000-0000-0000-000000000001@edge.example?type=xhttp"
            )
        }
        val descriptor = ShareLinkParser.parseDescriptor(
            "trojan://secret@edge.example?type=grpc&serviceName=tunnel&authority=grpc.example"
        )
        val error = assertThrows(ConversionException::class.java) {
            SingBoxRenderer.renderOutbound(descriptor)
        }
        assertEquals("UNSUPPORTED_FEATURE", error.code)
        assertEquals("authority", error.field)
    }

    @Test fun normalizesLegacyIdentityKeysAndPreservesPacketEncoding() {
        val descriptor = SingBoxRenderer.normalizeLegacyIdentity(
            mapOf(
                "protocol" to "vless",
                "server" to "edge.example",
                "port" to 443,
                "uuid" to "00000000-0000-0000-0000-000000000001",
                "type" to "ws",
                "packet_encoding" to "xudp",
                "sni" to "www.example"
            )
        )
        assertEquals("ws", descriptor["transport"])
        assertEquals("xudp", descriptor["packetEncoding"])
        assertFalse(descriptor.containsKey("packet_encoding"))
        assertEquals("www.example", descriptor["sni"])
    }


    @Test fun supportsHiddifyHttpTypeAliasAndDefaultHttpPath() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?net=tcp&type=http&host=cdn.example"
        )
        val transport = nested(SingBoxRenderer.renderOutbound(descriptor), "transport")
        assertEquals("http", transport["type"])
        assertEquals("/", transport["path"])
        assertEquals(listOf("cdn.example"), transport["host"])
        assertEquals("GET", transport["method"])
        assertEquals("15s", transport["idle_timeout"])
        assertEquals("15s", transport["ping_timeout"])
    }

    @Test fun supportsSingBoxMultiplexAndRejectsConflictingLimits() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example" +
                "?muxtype=smux&muxsmax=8&muxpad=1&muxup=50&muxdown=100"
        )
        val mux = nested(SingBoxRenderer.renderOutbound(descriptor), "multiplex")
        assertEquals("smux", mux["protocol"])
        assertEquals(8, mux["max_streams"])
        assertEquals(true, mux["padding"])
        assertEquals(50, nested(mux, "brutal")["up_mbps"])

        val conflicting = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?muxtype=smux&muxmaxc=4&muxsmax=2"
        )
        val error = assertThrows(ConversionException::class.java) {
            SingBoxRenderer.renderOutbound(conflicting)
        }
        assertEquals("multiplex_limits_conflict", error.field)
    }

    @Test fun supportsHysteria2GeckoPortHoppingAndEch() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://secret@edge.example?obfs=gecko&obfsMinPacketSize=512" +
                "&obfsMaxPacketSize=1200&serverPorts=2000%3A3000%2C4000&hopInterval=30s&ech=1"
        )
        val outbound = SingBoxRenderer.renderOutbound(descriptor)
        assertEquals(listOf("2000:3000", "4000"), outbound["server_ports"])
        assertEquals("30s", outbound["hop_interval"])
        assertEquals(512, nested(outbound, "obfs")["min_packet_size"])
        assertEquals(true, nested(nested(outbound, "tls"), "ech")["enabled"])
    }


    @Test fun decodesBase64Hysteria2UserpassAndDoesNotInventSni() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://dXNlcjpwYXNz@edge.example:443"
        )
        assertEquals("user:pass", descriptor["auth"])
        assertFalse(descriptor.containsKey("sni"))
        assertFalse(nested(SingBoxRenderer.renderOutbound(descriptor), "tls").containsKey("server_name"))
    }

    @Test fun disablesHysteria2SniForIpLiteralServerName() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://secret@203.0.113.10:443?sni=203.0.113.10"
        )
        assertEquals(true, descriptor["disableSni"])
        val tls = nested(SingBoxRenderer.renderOutbound(descriptor), "tls")
        assertEquals(true, tls["disable_sni"])
        assertFalse(tls.containsKey("utls"))
    }

    @Test fun supportsTlsFragmentBooleanAndRejectsCustomFragmentSyntax() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "trojan://secret@edge.example?security=tls&fragment=1&fragmentFallbackDelay=1s"
        )
        val tls = nested(SingBoxRenderer.renderOutbound(descriptor), "tls")
        assertEquals(true, tls["fragment"])
        assertEquals("1s", tls["fragment_fallback_delay"])
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "trojan://secret@edge.example?security=tls&fragment=tlshello%2C10%2C5"
            )
        }
    }


    @Test fun supportsPasswordOnlyShadowsocksLinksLikeHiddify() {
        val descriptor = ShareLinkParser.parseDescriptor("ss://plain-secret@edge.example:8388")
        assertEquals("none", descriptor["method"])
        assertEquals("plain-secret", descriptor["password"])
        SingBoxRenderer.renderOutbound(descriptor)
    }

    @Test fun rendersHysteria2CertificatePublicKeyPins() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://secret@edge.example?pcs=YWJjZGVmZ2hpamtsbW5vcA"
        )
        val tls = nested(SingBoxRenderer.renderOutbound(descriptor), "tls")
        assertEquals(listOf("YWJjZGVmZ2hpamtsbW5vcA"), tls["certificate_public_key_sha256"])
    }

    @Test fun acceptsAndValidatesUdpFlagWithoutChangingTcpProbeDescriptor() {
        val enabled = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?security=tls&udp=1"
        )
        val disabled = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?security=tls&udp=0"
        )
        assertFalse(enabled.containsKey("udp"))
        assertFalse(disabled.containsKey("udp"))
        assertEquals("vless", SingBoxRenderer.renderOutbound(enabled)["type"])
        assertEquals("vless", SingBoxRenderer.renderOutbound(disabled)["type"])
    }

    @Test fun rejectsInvalidUdpFlagInsteadOfSilentlyIgnoringIt() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "vless://00000000-0000-0000-0000-000000000001@edge.example?security=tls&udp=sometimes"
            )
        }
    }

    @Test fun rejectsUnknownQueryParametersInsteadOfSilentlyIgnoringThem() {
        val error = assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "vless://00000000-0000-0000-0000-000000000001@edge.example?security=tls&unknown_option=abc"
            )
        }
        assertEquals("UNSUPPORTED_FEATURE", error.code)
        assertEquals("unknownoption", error.field)
    }

    @Test fun appliesHiddifyAlpnOverrideForWebsocketTransport() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "trojan://secret@edge.example?type=ws&alpn=h3"
        )
        assertEquals(listOf("h2", "http/1.1"), descriptor["alpn"])
    }



    @Test fun allowsMultiplexMaxConnectionsTogetherWithMinStreams() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?muxtype=smux&muxmaxc=4&mux=2"
        )
        val mux = nested(SingBoxRenderer.renderOutbound(descriptor), "multiplex")
        assertEquals(4, mux["max_connections"])
        assertEquals(2, mux["min_streams"])
    }

    @Test fun supportsShadowsocksMultiplexWhenRequested() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "ss://YWVzLTI1Ni1nY206cGFzcw==@edge.example:8388?muxtype=yamux&muxmaxc=4"
        )
        val multiplex = nested(SingBoxRenderer.renderOutbound(descriptor), "multiplex")
        assertEquals("yamux", multiplex["protocol"])
        assertEquals(4, multiplex["max_connections"])
    }

    @Test fun rejectsVlessVisionFlowWithoutTls() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example?flow=xtls-rprx-vision"
        )
        val error = assertThrows(ConversionException::class.java) {
            SingBoxRenderer.renderOutbound(descriptor)
        }
        assertEquals("flow_requires_tls", error.field)
    }


    @Test fun rejectsHysteria2LinksThatDisableRequiredTls() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor("hysteria2://secret@edge.example?security=none")
        }
    }

    @Test fun rejectsContradictoryVmessTlsFlags() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "vmess://00000000-0000-0000-0000-000000000001@edge.example?security=none&tls=1"
            )
        }
    }


    @Test fun rejectsConflictingGrpcServiceNameAndPath() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "trojan://secret@edge.example?type=grpc&serviceName=one&path=two"
            )
        }
    }


    @Test fun rejectsConflictingHysteria2AuthSources() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "hysteria2://user:pass@edge.example?auth=other"
            )
        }
    }

    @Test fun rejectsConflictingShadowsocksPluginOptions() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "ss://YWVzLTI1Ni1nY206cGFzcw==@edge.example:8388" +
                    "?plugin=obfs-local%3Bobfs%3Dhttp&plugin_opts=obfs%3Dtls"
            )
        }
    }

    @Test fun rejectsConflictingVmessCipherSources() {
        assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor(
                "vmess://00000000-0000-0000-0000-000000000001@edge.example" +
                    "?security=aes-128-gcm&encryption=chacha20-poly1305"
            )
        }
    }


    @Test fun rejectsTrojanShareLinkWithoutTls() {
        val error = assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor("trojan://secret@edge.example?security=none")
        }
        assertEquals("tls_required", error.field)
    }


    @Test fun normalizesLegacyNetworkAndHttpHeaderPrecedence() {
        val descriptor = SingBoxRenderer.normalizeLegacyIdentity(
            mapOf(
                "protocol" to "vless",
                "server" to "edge.example",
                "port" to "443",
                "network" to "tcp",
                "type" to "http",
                "headerType" to "http",
                "uuid" to "00000000-0000-0000-0000-000000000001"
            )
        )
        assertEquals("http", descriptor["transport"])
        assertEquals("443", descriptor["port"])
    }

    @Test fun normalizesLegacyVmessCipherSeparatelyFromTls() {
        val descriptor = SingBoxRenderer.normalizeLegacyIdentity(
            mapOf(
                "protocol" to "vmess",
                "server" to "edge.example",
                "port" to 443,
                "id" to "00000000-0000-0000-0000-000000000001",
                "security" to "aes-128-gcm",
                "tls" to "tls"
            )
        )
        assertEquals("aes-128-gcm", descriptor["cipher"])
        assertEquals("tls", descriptor["security"])
        assertEquals("RENDERED", run {
            val audit = SingBoxRenderer.renderOutbound(descriptor)
            if (audit["type"] == "vmess") "RENDERED" else "FAILED"
        })
    }

    @Test fun normalizesLegacyShadowsocksMultiplexOptions() {
        val descriptor = SingBoxRenderer.normalizeLegacyIdentity(
            mapOf(
                "protocol" to "ss",
                "server" to "edge.example",
                "port" to 8388,
                "method" to "aes-256-gcm",
                "password" to "pass",
                "muxtype" to "smux",
                "muxmaxc" to "4"
            )
        )
        val multiplex = nested(SingBoxRenderer.renderOutbound(descriptor), "multiplex")
        assertEquals(4, multiplex["max_connections"])
    }


    @Test fun normalizesBooleanLegacyTlsFlag() {
        val descriptor = SingBoxRenderer.normalizeLegacyIdentity(
            mapOf(
                "protocol" to "trojan",
                "server" to "edge.example",
                "port" to 443,
                "password" to "secret",
                "tls" to true
            )
        )
        assertEquals(true, nested(SingBoxRenderer.renderOutbound(descriptor), "tls")["enabled"])
    }

    @Test fun rejectsUnsupportedProtocolsExplicitly() {
        val error = assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor("ssr://YWJj")
        }
        assertEquals("UNSUPPORTED_PROTOCOL", error.code)
    }
}
