package com.gmvpn.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRoutePlannerTest {
    @Test fun canonicalSingBoxPayloadAdaptsRawShadowsocksShareLink() {
        val raw = "ss://YWVzLTI1Ni1nY206cGFzcw@example.net:8388"
        val json = EngineRoutePlanner.toSingBoxConfigJson(raw)
        val root = org.json.JSONObject(json)
        val outbounds = root.getJSONArray("outbounds")
        assertTrue(outbounds.length() > 0)
        val hasShadowsocks = (0 until outbounds.length()).any { index ->
            outbounds.getJSONObject(index).optString("type") == "shadowsocks"
        }
        assertTrue("Adapted share-link must contain a Shadowsocks outbound", hasShadowsocks)
    }

    @Test fun canonicalSingBoxPayloadPreservesNativeSingBoxJson() {
        val raw = """{"outbounds":[{"type":"shadowsocks","tag":"proxy","server":"example.net","server_port":8388,"method":"aes-256-gcm","password":"secret"}],"route":{"final":"proxy"}}"""
        val root = org.json.JSONObject(EngineRoutePlanner.toSingBoxConfigJson(raw))
        assertEquals("proxy", root.getJSONObject("route").getString("final"))
        assertEquals("shadowsocks", root.getJSONArray("outbounds").getJSONObject(0).getString("type"))
    }

    @Test fun canonicalSingBoxPayloadRejectsXrayNativeJson() {
        try {
            EngineRoutePlanner.toSingBoxConfigJson("""{"outbounds":[{"protocol":"vmess","settings":{}}]}""")
            throw AssertionError("Expected Xray input rejection")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("not compatible with sing-box"))
        }
    }

    @Test fun vlessUsesSingBoxPrimary() {
        val plan = EngineRoutePlanner.plan("vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("vless", plan.protocol)
        assertEquals(EngineRoutePlanner.InputFormat.SING_BOX_JSON, plan.format)
        assertEquals("SING_BOX_SUBSCRIPTION_ADAPTER", plan.reason)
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
        assertEquals("vless,shadowsocks", plan.protocol)
    }

    @Test fun mixedStandardAndExtendedSubscriptionUsesSingBox() {
        val raw = """
            vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com
            tuic://22222222-2222-2222-2222-222222222222:secret@example.net:443?congestion_control=bbr
            hysteria2://secret@example.org:443?sni=example.org
        """.trimIndent()
        val plan = EngineRoutePlanner.plan(raw)
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("SING_BOX_SUBSCRIPTION_ADAPTER", plan.reason)
    }

    @Test fun shadowsocksAliasIsNormalizedBeforeEngineSelection() {
        val plan = EngineRoutePlanner.plan("shadowsocks://YWVzLTI1Ni1nY206cGFzcw==@example.com:8388")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
    }

    @Test fun plainShadowsocksShareLinkUsesSingBoxPrimary() {
        val plan = EngineRoutePlanner.plan("ss://YWVzLTI1Ni1nY206cGFzcw@example.net:8388")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("SING_BOX_SUBSCRIPTION_ADAPTER", plan.reason)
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

    @Test fun tuicUsesExtendedSingBoxAdapter() {
        val plan = EngineRoutePlanner.plan("tuic://11111111-1111-1111-1111-111111111111:secret@example.com:443?congestion_control=bbr&udp_relay_mode=native&sni=example.com&alpn=h3")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("SING_BOX_SUBSCRIPTION_ADAPTER", plan.reason)
    }

    @Test fun masqueUsesXrayAuxiliaryAdapter() {
        val plan = EngineRoutePlanner.plan("masque://my-secret-key@masque.example.com:443/?publickey=my-public-key&address=172.16.0.2%2F32&dns=1.1.1.1&alpn=h3")
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertEquals("XRAY_MASQUE_AUXILIARY", plan.reason)
    }

    @Test fun mixedMasqueAndVlessSubscriptionUsesXrayAuxiliary() {
        val raw = """
            vless://11111111-1111-4111-8111-111111111111@example.com:443?encryption=none&security=tls&sni=example.com
            masque://my-secret-key@masque.example.com:443/?publickey=my-public-key&address=172.16.0.2%2F32&dns=1.1.1.1&alpn=h3
        """.trimIndent()
        val plan = EngineRoutePlanner.plan(raw)
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertEquals("MIXED_MASQUE_XRAY_AUXILIARY", plan.reason)
    }

    @Test fun clashYamlUsesSingBox() {
        val raw = """
            proxies:
              - name: node-a
                type: tuic
                server: example.com
                port: 443
                uuid: 11111111-1111-1111-1111-111111111111
                password: secret
                congestion-controller: bbr
                udp-relay-mode: native
                sni: example.com
                alpn:
                  - h3
        """.trimIndent()
        val plan = EngineRoutePlanner.plan(raw)
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("CLASH_YAML_TO_SING_BOX", plan.reason)
    }

    @Test fun wireGuardWgQuickUsesSingBoxEndpoint() {
        val raw = """
            [Interface]
            PrivateKey = private-key
            Address = 10.0.0.2/32
            [Peer]
            PublicKey = peer-public-key
            AllowedIPs = 0.0.0.0/0
            Endpoint = example.com:51820
        """.trimIndent()
        val plan = EngineRoutePlanner.plan(raw)
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("WIREGUARD_TO_SING_BOX", plan.reason)
    }

    @Test fun base64SubscriptionIsNormalizedBeforeRouting() {
        val encoded = "dmxlc3M6Ly8xMTExMTExMS0xMTExLTQxMTEtODExMS0xMTExMTExMTExMTFAZXhhbXBsZS5jb206NDQzP2VuY3J5cHRpb249bm9uZSZzZWN1cml0eT10bHMmc25pPWV4YW1wbGUuY29t"
        val plan = EngineRoutePlanner.plan(encoded)
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
    }

    @Test fun xrayNativeJsonUsesXray() {
        val plan = EngineRoutePlanner.plan("""{"outbounds":[{"protocol":"vless","settings":{}}]}""")
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertEquals(EngineRoutePlanner.InputFormat.XRAY_JSON, plan.format)
    }

    @Test fun xrayOutboundYamlUsesXrayRuntime() {
        val raw = """
            - protocol: vless
              tag: proxy
              settings:
                vnext:
                  - address: example.com
                    port: 443
                    users:
                      - id: 11111111-1111-4111-8111-111111111111
        """.trimIndent()
        val plan = EngineRoutePlanner.plan(raw)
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

    @Test fun standardVmessBase64IsHandledBySingBoxAdapter() {
        val plan = EngineRoutePlanner.plan("vmess://eyJhZGQiOiJleGFtcGxlLmNvbSIsInBvcnQiOiI0NDMiLCJpZCI6IjExMTExMTExLTExMTEtNDExMS04MTExLTExMTExMTExMTExMSIsImFpZCI6MCwibmV0IjoidGNwIn0=")
        assertEquals(EngineRoutePlanner.Engine.SING_BOX, plan.engine)
        assertEquals("vmess", plan.protocol)
        assertTrue(!plan.singBoxFallbackEligible)
    }
    @Test fun unconvertibleSingBoxOnlyLinkIsRejectedInsteadOfBecomingXrayCandidate() {
        try {
            EngineRoutePlanner.plan("tuic://not-a-valid-uri")
            throw AssertionError("Expected sing-box adapter rejection")
        } catch (error: EngineRoutePlanner.RouteException) {
            assertEquals("SING_BOX_ADAPTER_REJECTED", error.code)
        }
    }

    @Test fun unsupportedSingBoxTransportExposesExactAdapterRejectionStage() {
        val plan = EngineRoutePlanner.plan(
            "vless://11111111-1111-4111-8111-111111111111@example.com:443?type=xhttp&encryption=none"
        )
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertTrue(plan.adapterRejections.isNotEmpty())
        assertEquals("PARSE", plan.adapterRejections.first().stage)
        assertEquals("UNSUPPORTED_FEATURE", plan.adapterRejections.first().code)
        assertEquals("transport", plan.adapterRejections.first().field)
    }

    @Test fun missingCredentialsExposeParserFailureWithoutLoggingLinkContents() {
        val plan = EngineRoutePlanner.plan("vless://example.com:443?encryption=none")
        assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
        assertEquals("PARSE", plan.adapterRejections.first().stage)
        assertEquals("INVALID_SHARE_LINK", plan.adapterRejections.first().code)
    }

}
