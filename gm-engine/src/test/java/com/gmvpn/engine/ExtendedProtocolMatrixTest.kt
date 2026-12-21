package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtendedProtocolMatrixTest {
    @Test
    fun sharedProtocolFixturesAreRecognizedByTheExpectedNativeEngine() {
        val stream = requireNotNull(javaClass.classLoader.getResourceAsStream("extended-protocol-matrix.json"))
        val fixtures = JSONArray(stream.bufferedReader().use { it.readText() })
        assertEquals("Fixture count changed; update all three consumers together", 24, fixtures.length())

        for (index in 0 until fixtures.length()) {
            val fixture = fixtures.getJSONObject(index)
            val id = fixture.getString("id")
            val input = fixture.getString("input")
            val expectedEngine = fixture.getString("engine")
            val expectedType = fixture.getString("type")

            System.err.println("Extended protocol matrix fixture: $id")
            when {
                id == "masque-xray" -> {
                    val parsed = JSONObject(requireNotNull(ExtendedXrayUriParser.parse(input)))
                    assertEquals("xray", expectedEngine)
                    assertEquals(expectedType, parsed.getJSONArray("outbounds").getJSONObject(0).getString("protocol"))
                }
                id == "vless-xhttp-xray" || id == "vless-kcp-xray" || id == "vless-reality-vision" -> {
                    val plan = EngineRoutePlanner.plan(input)
                    assertEquals(EngineRoutePlanner.Engine.XRAY, plan.engine)
                    assertTrue(plan.singBoxFallbackEligible)
                    assertEquals(expectedType, plan.protocol)
                }
                id.startsWith("native-") -> {
                    val classified = requireNotNull(NativeConfigClassifier.classify(input))
                    assertEquals(expectedEngine, if (classified.kind == NativeConfigClassifier.Kind.SING_BOX) "sing-box" else "xray")
                    if (id == "native-singbox-policy-json") {
                        assertNotNull(classified.config.optJSONObject("dns"))
                        assertEquals("proxy", classified.config.getJSONObject("route").getString("final"))
                    }
                    val outbound = classified.config.getJSONArray("outbounds").getJSONObject(0)
                    val actualType = if (expectedEngine == "sing-box") outbound.getString("type") else outbound.getString("protocol")
                    assertEquals(expectedType, actualType)
                }
                id.startsWith("clash-") -> {
                    val parsed = JSONObject(requireNotNull(ClashYamlParser.parse(input)))
                    assertEquals("sing-box", expectedEngine)
                    assertEquals(expectedType, parsed.getJSONArray("outbounds").getJSONObject(0).getString("type"))
                }
                else -> {
                    val parsedText = SingBoxSubscriptionAdapter.parse(input)
                    assertNotNull("$id adapter returned null", parsedText)
                    val parsed = JSONObject(parsedText!!)
                    assertEquals("sing-box", expectedEngine)
                    if (fixture.getString("kind") == "endpoint") {
                        assertEquals(expectedType, parsed.getJSONArray("endpoints").getJSONObject(0).getString("type"))
                    } else {
                        val outbounds = parsed.getJSONArray("outbounds")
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
