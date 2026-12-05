package com.gmvpn.probe

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class LegacyVmessDecoderTest {
    private fun legacy(json: String): String =
        "vmess://" + Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

    @Test
    fun buildsBackendCompatibleWebSocketTlsOutbound() {
        val input = legacy(
            """{"v":"2","ps":"legacy node","add":"EDGE.EXAMPLE.COM.","port":"443","id":"123e4567-e89b-12d3-a456-426614174000","aid":"0","scy":"auto","net":"ws","host":"cdn.example.com","path":"/vmess","tls":"tls","sni":"origin.example.com","alpn":"h2,http/1.1","fp":"chrome"}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        assertEquals("vmess", outbound.getString("protocol"))
        val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals("edge.example.com", server.getString("address"))
        assertEquals(443, server.getInt("port"))
        val user = server.getJSONArray("users").getJSONObject(0)
        assertEquals("123e4567-e89b-12d3-a456-426614174000", user.getString("id"))
        assertEquals(0, user.getInt("alterId"))
        assertEquals("auto", user.getString("security"))
        val stream = outbound.getJSONObject("streamSettings")
        assertEquals("ws", stream.getString("network"))
        assertEquals("tls", stream.getString("security"))
        val tls = stream.getJSONObject("tlsSettings")
        assertEquals("origin.example.com", tls.getString("serverName"))
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals("h2", tls.getJSONArray("alpn").getString(0))
        assertEquals("http/1.1", tls.getJSONArray("alpn").getString(1))
        val ws = stream.getJSONObject("wsSettings")
        assertEquals("/vmess", ws.getString("path"))
        assertEquals("cdn.example.com", ws.getJSONObject("headers").getString("Host"))
    }

    @Test
    fun buildsGrpcAuthorityAndMultiModeLikeBackend() {
        val input = legacy(
            """{"add":"grpc.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"grpc","serviceName":"grpc-service","authority":"authority.example.com","mode":"multi"}"""
        )
        val grpc = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
            .getJSONObject("streamSettings").getJSONObject("grpcSettings")
        assertEquals("grpc-service", grpc.getString("serviceName"))
        assertEquals("authority.example.com", grpc.getString("authority"))
        assertTrue(grpc.getBoolean("multiMode"))
    }

    @Test
    fun buildsXhttpPathAndModeLikeBackend() {
        val input = legacy(
            """{"add":"xhttp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"xhttp","path":"/xhttp","mode":"stream-up"}"""
        )
        val xhttp = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
            .getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals("/xhttp", xhttp.getString("path"))
        assertEquals("stream-up", xhttp.getString("mode"))
    }

    @Test
    fun buildsKcpSeedAndHeaderTypeLikeBackend() {
        val input = legacy(
            """{"add":"kcp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"kcp","seed":"kcp-seed","headerType":"wechat-video"}"""
        )
        val kcp = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
            .getJSONObject("streamSettings").getJSONObject("kcpSettings")
        assertEquals("kcp-seed", kcp.getString("seed"))
        assertEquals("wechat-video", kcp.getJSONObject("header").getString("type"))
        assertEquals(1350, kcp.getInt("mtu"))
        assertEquals(20, kcp.getInt("tti"))
    }

    @Test
    fun buildsTcpHttpHeaderAsRawSettingsLikeBackend() {
        val input = legacy(
            """{"add":"tcp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","headerType":"http"}"""
        )
        val stream = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!.getJSONObject("streamSettings")
        assertEquals("raw", stream.getString("network"))
        assertEquals("http", stream.getJSONObject("rawSettings").getJSONObject("header").getString("type"))
    }

    @Test
    fun rejectsRemovedHttp2TransportLikeBackend() {
        val input = legacy(
            """{"add":"edge.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"http"}"""
        )
        assertThrows(UnsupportedVmessFeatureException::class.java) {
            LegacyVmessDecoder.buildLegacyVmessOutbound(input)
        }
    }

    @Test
    fun rejectsNonZeroAlterIdAsUnsupportedNotMalformed() {
        val input = legacy(
            """{"add":"edge.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":1}"""
        )
        assertThrows(UnsupportedVmessFeatureException::class.java) {
            LegacyVmessDecoder.buildLegacyVmessOutbound(input)
        }
    }

    @Test
    fun decodesUrlSafeBase64AndNumericPort() {
        // U+0BFF makes the UTF-8 Base64 fixture contain both '+' and '/'.
        val legacyLink = legacy(
            """{"add":"2001:db8::1","port":8443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","headerType":"http","ps":"௿"}"""
        )
        val payload = legacyLink.removePrefix("vmess://")
        assertTrue(payload.contains('+'))
        assertTrue(payload.contains('/'))
        val input = "vmess://" + payload.replace('+', '-').replace('/', '_').trimEnd('=')
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals("2001:db8::1", server.getString("address"))
        assertEquals(8443, server.getInt("port"))
        assertEquals("raw", outbound.getJSONObject("streamSettings").getString("network"))
    }

    @Test
    fun modernUriPassesThroughAndMultilineLegacyNormalizationStillWorks() {
        val modern = "vmess://123e4567-e89b-12d3-a456-426614174000@edge.example:443?encryption=auto&type=ws"
        assertNull(LegacyVmessDecoder.buildLegacyVmessOutbound(modern))
        assertEquals(modern, LegacyVmessDecoder.normalizeVmessLink(modern))
        val legacyLink = legacy(
            """{"add":"edge.example","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp"}"""
        )
        assertTrue(LegacyVmessDecoder.normalizeShareText("header\r\n\$legacyLink").contains("type=raw"))
    }

    @Test
    fun rejectsInvalidPort() {
        val badPort = legacy(
            """{"add":"edge.example","port":70000,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyVmessDecoder.buildLegacyVmessOutbound(badPort)
        }
    }
}
