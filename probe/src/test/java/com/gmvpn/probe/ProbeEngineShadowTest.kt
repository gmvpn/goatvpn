package com.gmvpn.probe

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ProbeEngineShadowTest {
    @Test fun vlessRealityOutboundIsRenderedByPinnedEngine() {
        val outbound=JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"00000000-0000-0000-0000-000000000001","flow":"xtls-rprx-vision"}]}]},"streamSettings":{"network":"raw","security":"reality","realitySettings":{"serverName":"www.example","publicKey":"synthetic-key","shortId":"0123456789abcdef","fingerprint":"chrome"}}}""")
        val audit=ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("RENDERED",audit.status)
        assertEquals("vless",audit.protocol)
        assertEquals("1.14.9",audit.engineVersion)
    }

    @Test fun unsupportedTransportIsRejectedAsShadowOnly() {
        val outbound=JSONObject("""{"protocol":"vmess","settings":{"vnext":[{"address":"edge.example","port":443,"users":[{"id":"id","alterId":0,"security":"auto"}]}]},"streamSettings":{"network":"xhttp","security":"none"}}""")
        val audit=ProbeEngineShadow.auditXrayOutbound(outbound)
        assertEquals("REJECTED",audit.status)
        assertEquals("UNSUPPORTED_FEATURE",audit.errorCode)
        assertEquals("transport",audit.errorField)
    }
}
