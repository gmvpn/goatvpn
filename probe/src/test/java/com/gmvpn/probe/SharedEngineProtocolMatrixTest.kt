package com.gmvpn.probe

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedEngineProtocolMatrixTest {
    @Test
    fun probeEngineSelectionMatchesCanonicalCrossProjectMatrix() {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("extended-protocol-matrix.json"))
        val fixtures = JSONArray(stream.bufferedReader().use { it.readText() })
        for (index in 0 until fixtures.length()) {
            val fixture = fixtures.getJSONObject(index)
            val plan = com.gmvpn.engine.EngineRoutePlanner.plan(fixture.getString("input"))
            System.err.println("Probe route matrix fixture ${fixture.getString("id")}: expected=${fixture.getString("engine")} actual=${plan.engine} protocol=${plan.protocol} reason=${plan.reason}")
            val expectedEngine = when (fixture.getString("engine")) {
                "sing-box" -> com.gmvpn.engine.EngineRoutePlanner.Engine.SING_BOX
                "xray" -> com.gmvpn.engine.EngineRoutePlanner.Engine.XRAY
                else -> throw AssertionError("Unknown fixture engine")
            }
            assertEquals("Probe engine mismatch for ${fixture.getString("id")}", expectedEngine, plan.engine)
            when (fixture.getString("kind")) {
                "endpoint" -> {
                    val config = org.json.JSONObject(requireNotNull(ExtendedSingBoxUriParser.parse(fixture.getString("input"))))
                    assertEquals(fixture.getString("type"), config.getJSONArray("endpoints").getJSONObject(0).getString("type"))
                }
                else -> if (fixture.getString("type") != "selector") {
                    assertEquals("Probe protocol mismatch for ${fixture.getString("id")}", fixture.getString("type"), plan.protocol)
                } else {
                    assertEquals("CLASH_YAML_TO_SING_BOX", plan.reason)
                }
            }
        }
    }
}
