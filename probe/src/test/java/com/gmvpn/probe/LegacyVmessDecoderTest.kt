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
    fun rejectsXhttpBecausePinnedSingBoxHasNoXhttpTransport() {
        val input = legacy(
            """{"add":"xhttp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"xhttp","path":"/xhttp","mode":"stream-up"}"""
        )
        assertThrows(UnsupportedVmessFeatureException::class.java) {
            LegacyVmessDecoder.buildLegacyVmessOutbound(input)
        }
    }

    @Test
    fun rejectsKcpBecausePinnedSingBoxHasNoKcpTransport() {
        val input = legacy(
            """{"add":"kcp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"kcp","seed":"kcp-seed","headerType":"wechat-video"}"""
        )
        assertThrows(UnsupportedVmessFeatureException::class.java) {
            LegacyVmessDecoder.buildLegacyVmessOutbound(input)
        }
    }

    @Test
    fun mapsTcpHttpHeaderToSingBoxHttpTransport() {
        val input = legacy(
            """{"add":"tcp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","headerType":"http"}"""
        )
        val stream = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!.getJSONObject("streamSettings")
        assertEquals("http", stream.getString("network"))
        assertEquals("/", stream.getJSONObject("httpSettings").getString("path"))
    }

    @Test
    fun supportsHttpTransportFromLegacyVmess() {
        val input = legacy(
            """{"add":"edge.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"http","host":"cdn.example","path":"/rpc"}"""
        )
        val stream = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!.getJSONObject("streamSettings")
        assertEquals("http", stream.getString("network"))
        assertEquals("/rpc", stream.getJSONObject("httpSettings").getString("path"))
        assertEquals("cdn.example", stream.getJSONObject("httpSettings").getJSONArray("host").getString(0))
    }

    @Test
    fun preservesNonZeroAlterIdSupportedBySingBox() {
        val input = legacy(
            """{"add":"edge.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":1}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        val user = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals(1, user.getInt("alterId"))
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
        assertEquals("http", outbound.getJSONObject("streamSettings").getString("network"))
    }

    @Test
    fun modernUriPassesThroughAndMultilineLegacyNormalizationStillWorks() {
        val modern = "vmess://123e4567-e89b-12d3-a456-426614174000@edge.example:443?encryption=auto&type=ws"
        assertNull(LegacyVmessDecoder.buildLegacyVmessOutbound(modern))
        assertEquals(modern, LegacyVmessDecoder.normalizeVmessLink(modern))
        val legacyLink = legacy(
            """{"add":"edge.example","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp"}"""
        )
        assertTrue(LegacyVmessDecoder.normalizeShareText("header\r\n$legacyLink").contains("type=raw"))
    }


    @Test
    fun legacyVmessHttpTransportPassesThroughCanonicalRenderer() {
        val input = legacy(
            """{"add":"tcp.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","type":"http","host":"cdn.example","path":"/rpc"}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("RENDERED", audit.status)
        assertEquals("vmess", audit.protocol)
    }

    @Test
    fun legacyVmessQuicTransportPassesThroughCanonicalRenderer() {
        val input = legacy(
            """{"add":"quic.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"quic","tls":"tls"}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        assertEquals("RENDERED", ProbeEngineShadow.auditOutbound(outbound).status)
    }

    @Test
    fun grpcAuthorityIsNotSilentlyDiscardedWhenSingBoxCannotRepresentIt() {
        val input = legacy(
            """{"add":"grpc.example.com","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"grpc","serviceName":"svc","authority":"grpc.example.com"}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("REJECTED", audit.status)
        assertEquals("authority", audit.errorField)
        assertEquals("renderer", audit.errorStage)
    }


    @Test
    fun supportsLegacyVmessFieldAliasesWithoutDroppingSettings() {
        val input = legacy(
            """{"v":"2","ps":"alias-test","address":"alias.example","serverPort":443,"uuid":"123e4567-e89b-12d3-a456-426614174000","alterId":1,"encryption":"aes-128-gcm","network":"ws","host":"cdn.example","path":"/ws?ed=128","tls":"tls","serverName":"sni.example","alpn":["h2","http/1.1"],"fingerprint":"chrome","allow_insecure":true,"packet_encoding":"xudp","global_padding":true,"authenticated_length":false}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals("alias.example", server.getString("address"))
        assertEquals(443, server.getInt("port"))
        val user = server.getJSONArray("users").getJSONObject(0)
        assertEquals(1, user.getInt("alterId"))
        assertEquals("aes-128-gcm", user.getString("security"))
        val stream = outbound.getJSONObject("streamSettings")
        assertEquals("ws", stream.getString("network"))
        val tls = stream.getJSONObject("tlsSettings")
        assertEquals("sni.example", tls.getString("serverName"))
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals(true, tls.getBoolean("allowInsecure"))
        val ws = stream.getJSONObject("wsSettings")
        assertEquals("/ws", ws.getString("path"))
        assertEquals(128, ws.getInt("maxEarlyData"))
        assertEquals("Sec-WebSocket-Protocol", ws.getString("earlyDataHeaderName"))
        assertEquals("xudp", outbound.getString("packetEncoding"))
        assertEquals(true, outbound.getBoolean("globalPadding"))
        assertEquals(false, outbound.getBoolean("authenticatedLength"))
    }

    @Test
    fun supportsSkipCertVerifyAliasAsAllowInsecure() {
        val input = legacy(
            """{"add":"edge.example","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","tls":"tls","skip-cert-verify":true}"""
        )
        val tls = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertTrue(tls.getBoolean("allowInsecure"))
    }

    @Test
    fun prefersCanonicalPortWhenLegacyAliasAlsoExists() {
        val input = legacy(
            """{"add":"edge.example","port":443,"serverPort":8443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0}"""
        )
        val outbound = LegacyVmessDecoder.buildLegacyVmessOutbound(input)!!
        val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
        assertEquals(443, server.getInt("port"))
    }

    @Test
    fun rejectsUnknownLegacyVmessFieldsInsteadOfSilentlyDroppingThem() {
        val input = legacy(
            """{"add":"edge.example","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","unknownTransportOption":"value"}"""
        )
        assertThrows(UnsupportedVmessFeatureException::class.java) {
            LegacyVmessDecoder.buildLegacyVmessOutbound(input)
        }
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
