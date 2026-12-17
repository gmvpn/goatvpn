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

    @Test fun mixedSingBoxSubscriptionRemainsOnSingBox() {
        val raw = """
            vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com
            ss://YWVzLTI1Ni1nY206cGFzcw@example.net:8388
        """.trimIndent()
        val plan = EngineRoutePlanner.plan(raw)
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("vless,ss", plan.protocol)
    }

    @Test fun singBoxEndpointOnlyJsonUsesSingBox() {
        val plan = EngineRoutePlanner.plan("""{"endpoints":[{"type":"wireguard","tag":"wg","address":["10.0.0.2/32"]}]}""")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("wireguard", plan.protocol)
    }

    @Test fun productionRendererCreatesTunInboundAndDnsHijack() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com"
        )
        val config = SingBoxRenderer.renderVpnConfig(listOf(descriptor))
        val inbounds = config["inbounds"] as List<*>
        val tun = inbounds.single() as Map<*, *>
        assertEquals("tun", tun["type"])
        assertEquals(false, tun["auto_route"])
        val route = config["route"] as Map<*, *>
        assertEquals("proxy", route["final"])
        assertTrue((route["rules"] as List<*>).isNotEmpty())
    }

    @Test fun productionRendererBuildsSelectorForMultipleNodes() {
        val descriptors = ShareLinkParser.parseSubscriptionDescriptors(
            """
            vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com
            trojan://password@example.net:443?sni=example.net
            """.trimIndent()
        )
        val config = SingBoxRenderer.renderVpnConfig(descriptors)
        val outbounds = config["outbounds"] as List<*>
        val selector = outbounds.first() as Map<*, *>
        assertEquals("selector", selector["type"])
        assertEquals(listOf("gm-node-0", "gm-node-1"), selector["outbounds"])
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
