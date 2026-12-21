package com.gmvpn.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class NativeConfigClassifierTest {
    @Test
    fun classifiesFullSingBoxConfig() {
        val result = NativeConfigClassifier.classify(
            """{"outbounds":[{"type":"tuic","tag":"node","server":"example.com","server_port":443}]}"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, result!!.kind)
    }

    @Test
    fun wrapsSingleSingBoxOutbound() {
        val result = NativeConfigClassifier.classify(
            """{"type":"anytls","server":"example.com","server_port":443,"password":"secret"}"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, result!!.kind)
        assertEquals("anytls", result.config.getJSONArray("outbounds").getJSONObject(0).getString("type"))
    }

    @Test
    fun wrapsSingBoxOutboundArray() {
        val result = NativeConfigClassifier.classify(
            """[{"type":"wireguard","tag":"wg","server":"example.com","server_port":51820}]"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, result!!.kind)
    }

    @Test
    fun classifiesXrayConfigByProtocolField() {
        val result = NativeConfigClassifier.classify(
            """{"inbounds":[],"outbounds":[{"protocol":"vless","tag":"proxy","settings":{}}]}"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.XRAY, result!!.kind)
    }

    @Test
    fun wrapsStandaloneXrayOutbound() {
        val result = NativeConfigClassifier.classify(
            """{"protocol":"vless","tag":"proxy","settings":{}}"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.XRAY, result!!.kind)
    }

    @Test
    fun classifiesSingBoxEndpointOnlyConfig() {
        val result = NativeConfigClassifier.classify(
            """{"endpoints":[{"type":"wireguard","tag":"wg","address":["10.0.0.2/32"],"private_key":"key","peers":[]}]}"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, result!!.kind)
    }

    @Test
    fun outboundArrayCanStartWithDirectOutbound() {
        val result = NativeConfigClassifier.classify(
            """[{"type":"direct","tag":"direct"},{"type":"tuic","tag":"proxy","server":"example.com","server_port":443}]"""
        )
        assertNotNull(result)
        assertEquals(NativeConfigClassifier.Kind.SING_BOX, result!!.kind)
    }

    @Test
    fun rejectsMixedSingBoxAndXrayOutboundArrays() {
        assertNull(
            NativeConfigClassifier.classify(
                """{"outbounds":[{"type":"vless","tag":"singbox"},{"protocol":"vless","tag":"xray"}]}"""
            )
        )
        assertNull(
            NativeConfigClassifier.classify(
                """[{"type":"direct"},{"type":"socks"},{"protocol":"freedom"}]"""
            )
        )
    }

    @Test
    fun rejectsUnrecognizedJson() {
        assertNull(NativeConfigClassifier.classify("""{"hello":"world"}"""))
        assertNull(NativeConfigClassifier.classify("""not json"""))
    }
}
