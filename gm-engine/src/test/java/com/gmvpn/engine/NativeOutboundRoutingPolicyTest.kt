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
        assertEquals(selected, root.getJSONObject("outbounds").optJSONObject(1)?.optString("tag"))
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
        val route = JSONObject().put("final", "direct")
        NativeOutboundRoutingPolicy.setSingBoxFinal(route, "proxy")
        assertEquals("proxy", route.optString("final"))
    }
}
