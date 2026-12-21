package com.gmvpn.probe

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeProtocolMatrixTest {
    @Test
    fun probeFacadesUseTheSameProtocolMatrixAsGoatVpn() {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("extended-protocol-matrix.json"))
        val fixtures = JSONArray(stream.bufferedReader().use { it.readText() })
        assertEquals(24, fixtures.length())

        for (index in 0 until fixtures.length()) {
            val fixture = fixtures.getJSONObject(index)
            val id = fixture.getString("id")
            val input = fixture.getString("input")
            val expectedType = fixture.getString("type")
            System.err.println("Probe protocol matrix fixture: $id")
            when {
                id == "masque-xray" -> {
                    val config = JSONObject(requireNotNull(ExtendedXrayUriParser.parse(input)))
                    assertEquals(expectedType, config.getJSONArray("outbounds").getJSONObject(0).getString("protocol"))
                }
                id == "vless-xhttp-xray" || id == "vless-kcp-xray" || id == "vless-reality-vision" -> {
                    val plan = com.gmvpn.engine.EngineRoutePlanner.plan(input)
                    assertEquals(com.gmvpn.engine.EngineRoutePlanner.Engine.XRAY, plan.engine)
                    assertTrue(plan.singBoxFallbackEligible)
                    assertEquals(expectedType, plan.protocol)
                }
                id.startsWith("native-") -> {
                    val classified = requireNotNull(NativeConfigClassifier.classify(input))
                    val expectedKind = if (fixture.getString("engine") == "sing-box") {
                        NativeConfigClassifier.Kind.SING_BOX
                    } else NativeConfigClassifier.Kind.XRAY
                    assertEquals(expectedKind, classified.kind)
                    if (id == "native-singbox-policy-json") {
                        assertNotNull(classified.config.optJSONObject("dns"))
                        assertEquals("proxy", classified.config.getJSONObject("route").getString("final"))
                    }
                }
                id.startsWith("clash-") -> {
                    val config = JSONObject(requireNotNull(ClashYamlParser.parse(input)))
                    assertEquals(expectedType, config.getJSONArray("outbounds").getJSONObject(0).getString("type"))
                }
                else -> {
                    val config = JSONObject(requireNotNull(ExtendedSingBoxUriParser.parse(input)))
                    if (fixture.getString("kind") == "endpoint") {
                        assertEquals(expectedType, config.getJSONArray("endpoints").getJSONObject(0).getString("type"))
                    } else {
                        val outbounds = config.getJSONArray("outbounds")
                        val matching = (0 until outbounds.length())
                            .map { outbounds.getJSONObject(it) }
                            .firstOrNull { it.optString("type") == expectedType }
                        assertNotNull("$id did not produce $expectedType", matching)
                        if (id == "vmess-ws-tls") {
                            val vmess = requireNotNull(matching)
                            assertEquals("11111111-1111-4111-8111-111111111111", vmess.getString("uuid"))
                            assertEquals(0, vmess.getInt("alter_id"))
                            assertEquals("example.com", vmess.getJSONObject("tls").getString("server_name"))
                            val transport = vmess.getJSONObject("transport")
                            assertEquals("ws", transport.getString("type"))
                            assertEquals("/ws", transport.getString("path"))
                            assertEquals("cdn.example.com", transport.getJSONObject("headers").getString("Host"))
                        }
                    }
                }
            }
        }
    }
}
