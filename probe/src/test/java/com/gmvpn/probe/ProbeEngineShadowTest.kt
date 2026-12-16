package com.gmvpn.probe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test

class ProbeEngineShadowTest {
    @Test fun vlessRealityOutboundIsRenderedByPinnedEngine() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"00000000-0000-0000-0000-000000000001","flow":"xtls-rprx-vision"}]}]},"streamSettings":{"network":"raw","security":"reality","realitySettings":{"serverName":"www.example","publicKey":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","shortId":"0123456789abcdef","fingerprint":"chrome"}}}""")
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("RENDERED", audit.status)
        assertEquals("vless", audit.protocol)
        assertEquals("1.14.9", audit.engineVersion)
    }

    @Test fun unsupportedTransportIsRejectedAtDescriptorStage() {
        val outbound = JSONObject("""{"protocol":"vmess","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id","alterId":0,"security":"auto"}]}]},"streamSettings":{"network":"xhttp","security":"none"}}""")
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("REJECTED", audit.status)
        assertEquals("UNSUPPORTED_FEATURE", audit.errorCode)
        assertEquals("transport", audit.errorField)
        assertEquals("descriptor", audit.errorStage)
    }

    @Test fun xrayWebsocketAliasAndSettingsPathArePreserved() {
        val outbound = JSONObject("""{"protocol":"vmess","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id","alterId":0,"security":"auto"}]}]},"streamSettings":{"network":"websocket","security":"tls","wsSettings":{"path":"/socket","headers":{"Host":"cdn.example"}}}}""")
        val descriptor = ProbeEngineShadow.descriptorFromParserOutbound(outbound)
        assertEquals("ws", descriptor["transport"])
        assertEquals("/socket", descriptor["path"])
        assertEquals("cdn.example", descriptor["host"])
    }

    @Test fun missingNetworkIsInferredOnlyFromSpecificSettingsObject() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id"}]}]},"streamSettings":{"security":"tls","httpupgradeSettings":{"path":"/upgrade","host":"cdn.example"}}}""")
        val descriptor = ProbeEngineShadow.descriptorFromParserOutbound(outbound)
        assertEquals("httpupgrade", descriptor["transport"])
        assertEquals("/upgrade", descriptor["path"])
    }

    @Test fun missingNestedEndpointHasStableStructuralCode() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{}}""")
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("INCONCLUSIVE", audit.status)
        assertEquals("MISSING_VNEXT", audit.errorCode)
        assertEquals("settings.vnext", audit.errorField)
        assertEquals("descriptor", audit.errorStage)
        assertEquals("DescriptorFailure", audit.errorType)
    }

    @Test fun missingUserAndInvalidEndpointAreDistinguished() {
        val missingUser = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[]}]}}""")
        val invalidEndpoint = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"","port":443,"users":[{"id":"id"}]}]}}""")
        assertEquals("MISSING_USER", ProbeEngineShadow.auditOutbound(missingUser).errorCode)
        assertEquals("MISSING_ENDPOINT_HOST", ProbeEngineShadow.auditOutbound(invalidEndpoint).errorCode)
    }


    @Test fun structureDiagnosticsExposeShapeButNeverConfigurationValues() {
        val secret = "synthetic-secret-credential"
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"$secret"}]}]},"streamSettings":{"network":"raw"}}""")
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("RENDERED", audit.status)
        assertTrue(audit.structure.orEmpty().contains("settingsKeys=[vnext]"))
        assertTrue(audit.structure.orEmpty().contains("vnext=array(1)"))
        assertFalse(audit.structure.orEmpty().contains(secret))
        assertFalse(audit.structure.orEmpty().contains("edge.example"))
    }

    @Test fun flattenedVlessOutboundFromShareConverterIsAccepted() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"address":"edge.example","port":443,"id":"00000000-0000-0000-0000-000000000001","encryption":"none"},"streamSettings":{"network":"raw","security":"tls","tlsSettings":{"serverName":"www.example"}}}""")
        val descriptor = ProbeEngineShadow.descriptorFromParserOutbound(outbound)
        assertEquals("vless", descriptor["protocol"])
        assertEquals("edge.example", descriptor["server"])
        assertEquals(443, descriptor["port"])
        assertEquals("00000000-0000-0000-0000-000000000001", descriptor["uuid"])
    }

    @Test fun nullTlsFingerprintIsOmittedFromCanonicalDescriptor() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"address":"edge.example","port":443,"id":"00000000-0000-0000-0000-000000000001"},"streamSettings":{"network":"raw","security":"tls","tlsSettings":{"serverName":"www.example","fingerprint":null}}}""")
        val descriptor = ProbeEngineShadow.descriptorFromParserOutbound(outbound)
        assertFalse(descriptor.containsKey("fingerprint"))
    }

    @Test fun realityParametersAreValidatedBeforeRuntimeStart() {
        val base = mapOf<String, Any?>(
            "schemaVersion" to 1, "protocol" to "vless", "server" to "edge.example",
            "port" to 443, "uuid" to "00000000-0000-0000-0000-000000000001",
            "security" to "reality", "publicKey" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "shortId" to "0123456789abcdef", "flow" to "xtls-rprx-vision"
        )
        assertEquals("RENDERED", ProbeEngineShadow.auditDescriptor(base).status)
        assertEquals("INVALID_CONFIG", ProbeEngineShadow.auditDescriptor(base + ("shortId" to "abc")).errorCode)
        assertEquals("reality_public_key",
            ProbeEngineShadow.auditDescriptor(base + ("publicKey" to "not-a-public-key")).errorField)
        assertEquals("reality_requires_sni",
            ProbeEngineShadow.auditDescriptor(base + ("disableSni" to true)).errorField)
    }

    @Test fun rendererValidationFailureIsDistinguishedFromDescriptorFailure() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id","flow":"unsupported-flow"}]}]}}""")
        val audit = ProbeEngineShadow.auditOutbound(outbound)
        assertEquals("REJECTED", audit.status)
        assertEquals("renderer", audit.errorStage)
        assertNotNull(audit.errorType)
    }
}
