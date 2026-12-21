package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class SharedProtocolUriFixtureTest {
    @Test
    fun everySharedExtendedUriProducesTheExpectedSingBoxOutbound() {
        val stream = requireNotNull(javaClass.classLoader?.getResourceAsStream("protocol-uris.json"))
        val fixtures = JSONArray(stream.bufferedReader().use { it.readText() })
        for (index in 0 until fixtures.length()) {
            val fixture = fixtures.getJSONObject(index)
            val raw = ExtendedSingBoxUriParser.parse(fixture.getString("uri"))
            assertNotNull("Parser rejected fixture ${fixture.getString("id")}", raw)
            val config = JSONObject(raw!!)
            val outbounds = config.getJSONArray("outbounds")
            assertEquals(1, outbounds.length())
            assertEquals(
                fixture.getString("type"),
                outbounds.getJSONObject(0).getString("type"),
            )
        }
    }
}
