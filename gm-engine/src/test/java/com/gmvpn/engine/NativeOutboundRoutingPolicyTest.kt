package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class NativeOutboundRoutingPolicyTest {
    @Test
    fun selectsFirstProxyRatherThanLeadingDirectOutbound() {
        val outbounds = JSONArray()
            .put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
            .put(JSONObject().put("protocol", "vless").put("settings", JSONObject()))
        val root = JSONObject().put("outbounds", outbounds)

        val selected = NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        assertEquals("gm-native-outbound-1", selected)
        assertEquals(selected, root.getJSONArray("outbounds").optJSONObject(1)?.optString("tag"))
        val rules = root.getJSONObject("routing").getJSONArray("rules")
        assertEquals(selected, rules.getJSONObject(0).optString("outboundTag"))
        assertEquals("tun-in", rules.getJSONObject(0).getJSONArray("inboundTag").getString(0))
    }

    @Test
    fun appendsFallbackWithoutDeletingExistingDomainRules() {
        val existing = JSONObject()
            .put("type", "field")
            .put("domain", JSONArray().put("domain:internal.example"))
            .put("outboundTag", "direct")
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
                .put(JSONObject().put("protocol", "trojan").put("tag", "proxy")))
            .put("routing", JSONObject().put("rules", JSONArray().put(existing)))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        val rules = root.getJSONObject("routing").getJSONArray("rules")
        assertEquals(2, rules.length())
        assertEquals("direct", rules.getJSONObject(0).optString("outboundTag"))
        assertEquals("proxy", rules.getJSONObject(1).optString("outboundTag"))
    }

    @Test
    fun rejectsDirectOnlyXrayConfig() {
        val root = JSONObject().put("outbounds",
            JSONArray().put(JSONObject().put("protocol", "freedom").put("tag", "direct")))

        try {
            NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")
            throw AssertionError("Expected direct-only Xray config to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun singBoxDefaultRouteUsesSelectedProxyEvenWhenConfigSaysDirect() {
        val route = JSONObject()
            .put("final", "direct")
            .put("rules", JSONArray().put(JSONObject()
                .put("action", "route")
                .put("outbound", "direct")))
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
            .put(JSONObject().put("type", "vless").put("tag", "proxy"))

        NativeOutboundRoutingPolicy.setSingBoxFinal(route, "proxy", outbounds)

        assertEquals("proxy", route.optString("final"))
        assertEquals("proxy", route.getJSONArray("rules").getJSONObject(0).optString("outbound"))
    }

    @Test
    fun rejectsMissingSingBoxFinalOutboundTag() {
        val route = JSONObject()
        val outbounds = JSONArray().put(JSONObject().put("type", "vless").put("tag", "proxy"))

        try {
            NativeOutboundRoutingPolicy.setSingBoxFinal(route, "missing", outbounds)
            throw AssertionError("Expected missing final outbound to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun xrayCatchAllDirectRuleIsReplacedWithProxyFallback() {
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject()
                .put("type", "field")
                .put("outboundTag", "direct"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        val rules = root.getJSONObject("routing").getJSONArray("rules")
        assertEquals("proxy", rules.getJSONObject(0).optString("outboundTag"))
        assertEquals("proxy", rules.getJSONObject(1).optString("outboundTag"))
    }
}
