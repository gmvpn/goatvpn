package com.gmvpn.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ExtendedXrayUriParserTest {
    @Test
    fun parsesV2rayNgMasqueUriIntoXrayOutbound() {
        val uri = "masque://my-secret-key@masque.example.com:443/?publickey=my-public-key&address=172.16.0.2%2F32&dns=1.1.1.1&alpn=h3&host=masque.example.com&path=%2Fmasque-path&headers=%7B%22HeaderKey%22%3A%22HeaderVal%22%7D"
        val raw = ExtendedXrayUriParser.parse(uri)
        assertNotNull(raw)
        val config = JSONObject(raw!!)
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("masque", outbound.getString("protocol"))
        assertEquals("masque", outbound.getJSONObject("streamSettings").getString("network"))
        val masque = outbound.getJSONObject("streamSettings").getJSONObject("masqueSettings")
        assertEquals("/masque-path", masque.getString("path"))
        assertEquals("my-secret-key", masque.getJSONObject("warp").getString("privateKey"))
        assertEquals("HeaderVal", masque.getJSONObject("headers").getString("HeaderKey"))
        assertEquals(NativeConfigClassifier.Kind.XRAY, NativeConfigClassifier.classify(raw)!!.kind)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedMasqueAlpn() {
        ExtendedXrayUriParser.parse("masque://secret@example.com:443/?publickey=pub&alpn=h1")
    }
}
