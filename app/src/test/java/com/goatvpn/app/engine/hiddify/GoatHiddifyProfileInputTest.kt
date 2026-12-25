package com.goatvpn.app.engine.hiddify

import com.goatvpn.app.data.ConfigEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoatHiddifyProfileInputTest {
    @Test
    fun preservesShareLinkWithoutLegacyRendering() {
        val raw = "vless://uuid@example.com:443?security=tls&type=ws#node"
        val input = GoatHiddifyProfileInput.from(
            ConfigEntity(id = "cfg-share", config = raw, protocol = "vless")
        )

        assertEquals(raw, input.content)
        assertEquals("cfg-share", input.configId)
        assertEquals("vless", input.protocol)
        assertEquals(raw.toByteArray(Charsets.UTF_8).size, input.contentBytes)
    }

    @Test
    fun preservesXrayJsonByteForByteAtStringLevel() {
        val raw = """{"inbounds":[{"protocol":"socks","port":1080}],"outbounds":[{"protocol":"vless","settings":{"vnext":[]}}]}"""
        val input = GoatHiddifyProfileInput.from(
            ConfigEntity(id = "cfg-xray", config = raw, protocol = "vless")
        )

        assertEquals(raw, input.content)
    }

    @Test
    fun preservesClashYamlWithoutConvertingItToSingBox() {
        val raw = "proxies:\n  - name: node\n    type: vmess\n    server: example.com\n"
        val input = GoatHiddifyProfileInput.from(
            ConfigEntity(id = "cfg-clash", config = raw, protocol = "vmess")
        )

        assertEquals(raw, input.content)
    }

    @Test
    fun stringRepresentationNeverContainsProfileSecrets() {
        val secret = "vless://super-secret-uuid@example.com:443"
        val input = GoatHiddifyProfileInput.from(
            ConfigEntity(id = "cfg-secret", config = secret, protocol = "vless")
        )

        assertFalse(input.toString().contains(secret))
        assertTrue(input.toString().contains("contentBytes="))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankProfileContentBeforeCallingCore() {
        GoatHiddifyProfileInput.from(
            ConfigEntity(id = "cfg-empty", config = "  \n", protocol = "vless")
        )
    }
}
