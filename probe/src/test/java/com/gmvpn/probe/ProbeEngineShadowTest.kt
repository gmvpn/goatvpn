package com.gmvpn.probe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotNull
import org.junit.Test

class ProbeEngineShadowTest {
    @Test fun vlessRealityOutboundIsRenderedByPinnedEngine() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"00000000-0000-0000-0000-000000000001","flow":"xtls-rprx-vision"}]}]},"streamSettings":{"network":"raw","security":"reality","realitySettings":{"serverName":"www.example","publicKey":"synthetic-key","shortId":"0123456789abcdef","fingerprint":"chrome"}}}""")
        val audit = ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("RENDERED", audit.status)
        assertEquals("vless", audit.protocol)
        assertEquals("1.14.9", audit.engineVersion)
    }

    @Test fun unsupportedTransportIsRejectedAtDescriptorStage() {
        val outbound = JSONObject("""{"protocol":"vmess","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id","alterId":0,"security":"auto"}]}]},"streamSettings":{"network":"xhttp","security":"none"}}""")
        val audit = ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("REJECTED", audit.status)
        assertEquals("UNSUPPORTED_FEATURE", audit.errorCode)
        assertEquals("transport", audit.errorField)
        assertEquals("descriptor", audit.errorStage)
    }

    @Test fun missingVnextHasStableStructuralCode() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{}}""")
        val audit = ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("INCONCLUSIVE", audit.status)
        assertEquals("MISSING_VNEXT", audit.errorCode)
        assertEquals("settings.vnext", audit.errorField)
        assertEquals("descriptor", audit.errorStage)
        assertEquals("DescriptorFailure", audit.errorType)
    }

    @Test fun missingUserAndInvalidEndpointAreDistinguished() {
        val missingUser = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[]}]}}""")
        val invalidEndpoint = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"","port":443,"users":[{"id":"id"}]}]}}""")
        assertEquals("MISSING_USER", ProbeEngineShadow.auditXrayOutbound(missingUser).errorCode)
        assertEquals("MISSING_ENDPOINT_HOST", ProbeEngineShadow.auditXrayOutbound(invalidEndpoint).errorCode)
    }


    @Test fun structureDiagnosticsExposeShapeButNeverConfigurationValues() {
        val secret = "synthetic-secret-credential"
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"$secret"}]}]},"streamSettings":{"network":"raw"}}""")
        val audit = ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("RENDERED", audit.status)
        assertTrue(audit.structure.orEmpty().contains("settingsKeys=[vnext]"))
        assertTrue(audit.structure.orEmpty().contains("vnext=array(1)"))
        assertFalse(audit.structure.orEmpty().contains(secret))
        assertFalse(audit.structure.orEmpty().contains("edge.example"))
    }

    @Test fun flattenedVlessOutboundFromShareConverterIsAccepted() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"address":"edge.example","port":443,"id":"00000000-0000-0000-0000-000000000001","encryption":"none"},"streamSettings":{"network":"raw","security":"tls","tlsSettings":{"serverName":"www.example"}}}""")
        val descriptor = ProbeEngineShadow.descriptorFromXrayOutbound(outbound)
        assertEquals("vless", descriptor["protocol"])
        assertEquals("edge.example", descriptor["server"])
        assertEquals(443, descriptor["port"])
        assertEquals("00000000-0000-0000-0000-000000000001", descriptor["uuid"])
    }

    @Test fun nullTlsFingerprintIsOmittedFromCanonicalDescriptor() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"address":"edge.example","port":443,"id":"00000000-0000-0000-0000-000000000001"},"streamSettings":{"network":"raw","security":"tls","tlsSettings":{"serverName":"www.example","fingerprint":null}}}""")
        val descriptor = ProbeEngineShadow.descriptorFromXrayOutbound(outbound)
        assertFalse(descriptor.containsKey("fingerprint"))
    }

    @Test fun rendererValidationFailureIsDistinguishedFromDescriptorFailure() {
        val outbound = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id","flow":"unsupported-flow"}]}]}}""")
        val audit = ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("REJECTED", audit.status)
        assertEquals("renderer", audit.errorStage)
        assertNotNull(audit.errorType)
    }
}
