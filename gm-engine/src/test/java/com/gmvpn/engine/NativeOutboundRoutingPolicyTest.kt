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
    fun selectorDefaultIsMovedOffDirectButDirectRemainsSelectable() {
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "selector").put("tag", "proxy-group")
                .put("outbounds", JSONArray().put("direct").put("proxy")).put("default", "direct"))
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
            .put(JSONObject().put("type", "vless").put("tag", "proxy"))

        val selected = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds)

        assertEquals("proxy-group", selected)
        assertEquals("proxy", outbounds.getJSONObject(0).getString("default"))
        assertEquals(2, outbounds.getJSONObject(0).getJSONArray("outbounds").length())
    }

    @Test
    fun urltestGroupCannotChooseDirectAsAHealthyProxy() {
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "urltest").put("tag", "auto")
                .put("outbounds", JSONArray().put("direct").put("proxy")))
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
            .put(JSONObject().put("type", "vless").put("tag", "proxy"))

        val selected = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds)

        assertEquals("auto", selected)
        val members = outbounds.getJSONObject(0).getJSONArray("outbounds")
        assertEquals(1, members.length())
        assertEquals("proxy", members.getString(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsSelectorWithMissingOutboundMember() {
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "selector").put("tag", "auto")
                .put("outbounds", JSONArray().put("missing")).put("default", "missing"))
            .put(JSONObject().put("type", "vless").put("tag", "proxy"))

        NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(outbounds)
    }

    @Test
    fun endpointBackedSelectorIsConsideredProxyCapable() {
        val outbounds = JSONArray().put(JSONObject()
            .put("type", "selector").put("tag", "wg-selector")
            .put("outbounds", JSONArray().put("wg-endpoint")).put("default", "wg-endpoint"))

        val selected = NativeOutboundRoutingPolicy.selectSingBoxProxyOutbound(
            outbounds,
            setOf("wg-endpoint")
        )

        assertEquals("wg-selector", selected)
        assertEquals(true, NativeOutboundRoutingPolicy.isSingBoxProxyTag(
            outbounds, "wg-selector", setOf("wg-endpoint")
        ))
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
    fun xrayBalancerSelectorCannotIncludeDirectOutbound() {
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct"))
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(JSONObject()
                    .put("tag", "auto")
                    .put("selector", JSONArray().put(".*"))
                    .put("fallbackTag", "direct")))
                .put("rules", JSONArray().put(JSONObject().put("type", "field").put("balancerTag", "auto"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        val balancer = root.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals("^(proxy)$", balancer.getJSONArray("selector").getString(0))
        assertEquals("proxy", balancer.getString("fallbackTag"))
    }

    @Test
    fun xrayBalancerWithoutMatchingProxyFallsBackToSelectedOutbound() {
        val root = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject().put("balancers", JSONArray().put(JSONObject()
                .put("tag", "auto")
                .put("selector", JSONArray().put("^missing$")))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        val balancer = root.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals("^(proxy)$", balancer.getJSONArray("selector").getString(0))
        assertEquals("proxy", balancer.getString("fallbackTag"))
    }

    @Test
    fun preservesExplicitDnsInboundDirectRoute() {
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject()
                .put("type", "field")
                .put("inboundTag", "dns-module")
                .put("outboundTag", "direct"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        assertEquals("direct", root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).getString("outboundTag"))
    }

    @Test
    fun rewritesTunOnlyDirectRouteToProxy() {
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy"))
                .put(JSONObject().put("protocol", "freedom").put("tag", "direct")))
            .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject()
                .put("type", "field")
                .put("inboundTag", "tun-in")
                .put("outboundTag", "direct"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        assertEquals("proxy", root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).getString("outboundTag"))
    }

    @Test
    fun repairsCatchAllRuleWithUnknownOutboundTag() {
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject()
                .put("type", "field").put("outboundTag", "missing"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        assertEquals("proxy", root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).getString("outboundTag"))
    }

    @Test
    fun rejectsExplicitXrayRuleWithUnknownOutboundTag() {
        val root = JSONObject()
            .put("outbounds", JSONArray()
                .put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject().put("rules", JSONArray().put(JSONObject()
                .put("type", "field")
                .put("domain", JSONArray().put("domain:internal.example"))
                .put("outboundTag", "missing"))))

        try {
            NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")
            throw AssertionError("Expected explicit invalid outbound to be rejected")
        } catch (expected: IllegalArgumentException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun repairsCatchAllRuleWithUnknownBalancerTag() {
        val root = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray())
                .put("rules", JSONArray().put(JSONObject().put("type", "field").put("balancerTag", "missing"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        assertEquals("proxy", root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).getString("outboundTag"))
        assertEquals(false, root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).has("balancerTag"))
    }

    @Test
    fun preservesValidCatchAllBalancerRoute() {
        val root = JSONObject()
            .put("outbounds", JSONArray().put(JSONObject().put("protocol", "vless").put("tag", "proxy")))
            .put("routing", JSONObject()
                .put("balancers", JSONArray().put(JSONObject().put("tag", "auto")))
                .put("rules", JSONArray().put(JSONObject().put("type", "field").put("balancerTag", "auto"))))

        NativeOutboundRoutingPolicy.ensureXrayFallback(root, "tun-in")

        assertEquals("auto", root.getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(0).getString("balancerTag"))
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
