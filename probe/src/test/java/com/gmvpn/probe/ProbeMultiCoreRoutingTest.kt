package com.gmvpn.probe

import com.gmvpn.engine.ConversionException
import com.gmvpn.engine.ShareLinkParser
import com.gmvpn.engine.SingBoxRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProbeMultiCoreRoutingTest {
    @Test fun hysteria2ShareLinkProducesNoTunSingBoxSocksConfig() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "hysteria2://synthetic-secret@hy.example:443?sni=cdn.example" +
                "&obfs=salamander&obfs-password=synthetic-obfs&up=20&down=100"
        )
        assertEquals("hysteria2", descriptor["protocol"])
        val config = SingBoxRenderer.renderConfig(descriptor)
        val inbounds = config["inbounds"] as List<*>
        val inbound = inbounds.first() as Map<*, *>
        assertEquals("socks", inbound["type"])
        assertEquals("127.0.0.1", inbound["listen"])
        assertNotNull(inbound["listen_port"])
        assertEquals("proxy", (config["route"] as Map<*, *>)["final"])
        assertEquals("hysteria2", (config["outbounds"] as List<*>).first().let { (it as Map<*, *>)["type"] })
    }

    @Test fun unsupportedShareProtocolIsNotSilentlyDowngraded() {
        val error = assertThrows(ConversionException::class.java) {
            ShareLinkParser.parseDescriptor("ssr://YWJj")
        }
        assertEquals("UNSUPPORTED_PROTOCOL", error.code)
    }

    @Test fun xhttpDescriptorIsNotRenderedBySingBox() {
        val descriptor = ShareLinkParser.parseDescriptor(
            "vless://00000000-0000-0000-0000-000000000001@edge.example:443" +
                "?security=reality&pbk=public&sid=abcd&type=xhttp&path=%2Fedge&mode=packet-up"
        )
        val error = assertThrows(ConversionException::class.java) {
            SingBoxRenderer.renderOutbound(descriptor)
        }
        assertEquals("UNSUPPORTED_FEATURE", error.code)
    }
}
