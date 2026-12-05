package com.gmvpn.probe

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class LegacyVmessDecoderTest {
    private fun legacy(json: String): String =
        "vmess://" + Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

    @Test
    fun decodesLegacyWebSocketTlsWithStringAndNumericFields() {
        val input = legacy(
            """{"v":"2","ps":"legacy node","add":"edge.example.com","port":"443","id":"123e4567-e89b-12d3-a456-426614174000","aid":"0","scy":"auto","net":"ws","type":"none","host":"cdn.example.com","path":"/vmess","tls":"tls","sni":"origin.example.com","alpn":"h2,http/1.1","fp":"chrome"}"""
        )
        assertEquals(
            "vmess://123e4567-e89b-12d3-a456-426614174000@edge.example.com:443?encryption=auto&type=ws&host=cdn.example.com&path=%2Fvmess&security=tls&sni=origin.example.com&alpn=h2%2Chttp%2F1.1&fp=chrome#legacy%20node",
            LegacyVmessDecoder.normalizeVmessLink(input)
        )
    }

    @Test
    fun decodesUrlSafeBase64AndNumericPort() {
        // U+0BFF makes the UTF-8 Base64 fixture contain both '+' and '/'.
        val legacyLink = legacy(
            """{"add":"2001:db8::1","port":8443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0,"net":"tcp","type":"http","host":"cdn.example.com","path":"/","ps":"௿"}"""
        )
        val payload = legacyLink.removePrefix("vmess://")
        assertTrue("Fixture must exercise standard Base64 '+'", payload.contains('+'))
        assertTrue("Fixture must exercise standard Base64 '/'", payload.contains('/'))
        // Transform only the Base64 payload; never mutate the vmess:// scheme.
        val input = "vmess://" + payload.replace('+', '-').replace('/', '_').trimEnd('=')

        val actual = LegacyVmessDecoder.normalizeVmessLink(input)
        assertEquals(
            "vmess://123e4567-e89b-12d3-a456-426614174000@[2001:db8::1]:8443?encryption=auto&type=tcp&headerType=http&host=cdn.example.com&path=%2F#%E0%AF%BF",
            actual
        )
    }

    @Test
    fun decodesGrpcServiceName() {
        val input = legacy(
            """{"add":"grpc.example.com","port":"443","id":"123e4567-e89b-12d3-a456-426614174000","aid":"0","net":"grpc","path":"/my-service","host":"authority.example.com","tls":"tls"}"""
        )
        assertEquals(
            "vmess://123e4567-e89b-12d3-a456-426614174000@grpc.example.com:443?encryption=auto&type=grpc&serviceName=my-service&authority=authority.example.com&security=tls&sni=authority.example.com",
            LegacyVmessDecoder.normalizeVmessLink(input)
        )
    }

    @Test
    fun leavesModernUriUnchangedAndNormalizesMultilineInput() {
        val modern = "vmess://123e4567-e89b-12d3-a456-426614174000@edge.example:443?encryption=auto&type=ws"
        assertEquals(modern, LegacyVmessDecoder.normalizeVmessLink(modern))
        val legacyLink = legacy(
            """{"add":"edge.example","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0}"""
        )
        assertEquals(
            "header\n" + LegacyVmessDecoder.normalizeVmessLink(legacyLink),
            LegacyVmessDecoder.normalizeShareText("header\r\n$legacyLink")
        )
    }

    @Test
    fun rejectsNonZeroAlterIdAndInvalidPort() {
        val nonZeroAid = legacy(
            """{"add":"edge.example","port":443,"id":"123e4567-e89b-12d3-a456-426614174000","aid":1}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyVmessDecoder.normalizeVmessLink(nonZeroAid)
        }

        val badPort = legacy(
            """{"add":"edge.example","port":70000,"id":"123e4567-e89b-12d3-a456-426614174000","aid":0}"""
        )
        assertThrows(IllegalArgumentException::class.java) {
            LegacyVmessDecoder.normalizeVmessLink(badPort)
        }
    }
}
