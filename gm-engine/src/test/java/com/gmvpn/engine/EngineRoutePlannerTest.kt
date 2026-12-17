package com.gmvpn.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRoutePlannerTest {
    @Test fun vlessUsesSingBoxPrimary() {
        val plan = EngineRoutePlanner.plan("vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("vless", plan.protocol)
        assertFalse(plan.singBoxFallbackEligible)
    }

    @Test fun hysteria2UsesSingBoxPrimary() {
        val plan = EngineRoutePlanner.plan("hysteria2://secret@example.com:443?sni=example.com")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
    }

    @Test fun unsupportedXrayTransportUsesAuxiliaryCandidate() {
        val plan = EngineRoutePlanner.plan("vless://11111111-1111-4111-8111-111111111111@example.com:443?type=xhttp&encryption=none")
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertTrue(plan.singBoxFallbackEligible)
    }

    @Test fun xrayNativeJsonUsesXray() {
        val plan = EngineRoutePlanner.plan("""{"outbounds":[{"protocol":"vless","settings":{}}]}""")
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertEquals(EngineRoutePlanner.InputFormat.XRAY_JSON, plan.format)
    }

    @Test fun singBoxNativeJsonUsesSingBox() {
        val plan = EngineRoutePlanner.plan("""{"outbounds":[{"type":"vless","server":"example.com","server_port":443}]}""")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
    }

    @Test fun mixedNativeSchemasAreRejected() {
        try {
            EngineRoutePlanner.plan("""{"outbounds":[{"type":"vless"},{"protocol":"vmess"}]}""")
            throw AssertionError("Expected mixed schema rejection")
        } catch (error: EngineRoutePlanner.RouteException) {
            assertEquals("MIXED_NATIVE_SCHEMA", error.code)
        }
    }

    @Test fun legacyVmessBase64IsDelegatedToXrayAdapter() {
        val plan = EngineRoutePlanner.plan("vmess://eyJhZGQiOiJleGFtcGxlLmNvbSIsInBvcnQiOiI0NDMiLCJpZCI6IjExMTExMTExLTExMTEtNDExMS04MTExLTExMTExMTExMTExMSIsImFpZCI6MCwibmV0IjoidGNwIn0=")
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertTrue(plan.singBoxFallbackEligible)
    }
}
