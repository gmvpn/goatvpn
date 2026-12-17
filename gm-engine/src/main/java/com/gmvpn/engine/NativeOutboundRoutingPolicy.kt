package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps test and production routing on a real proxy outbound instead of
 * silently inheriting an earlier "direct" outbound as Xray's default.
 */
object NativeOutboundRoutingPolicy {
    private val nonProxyXrayProtocols = setOf("freedom", "blackhole", "dns", "loopback")

    fun selectXrayProxyOutbound(outbounds: JSONArray): String {
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Xray outbound[$index] is not an object")
            val protocol = outbound.optString("protocol").trim().lowercase()
            require(protocol.isNotEmpty()) { "Xray outbound[$index] has no protocol" }
            if (protocol in nonProxyXrayProtocols) continue
            val tag = outbound.optString("tag").ifBlank { "gm-native-outbound-$index" }
            outbound.put("tag", tag)
            return tag
        }
        throw IllegalArgumentException("Xray config has no usable proxy outbound")
    }

    /**
     * Adds a last-match fallback for the supplied inbound. Existing explicit
     * domain/network routing rules retain precedence; unmatched traffic uses
     * the first usable proxy outbound, never an implicit direct outbound.
     */
    fun ensureXrayFallback(root: JSONObject, inboundTag: String): String {
        require(inboundTag.isNotBlank()) { "Xray inbound tag must not be blank" }
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray config has no outbounds array")
        val selectedTag = selectXrayProxyOutbound(outbounds)
        val routing = root.optJSONObject("routing") ?: JSONObject()
        val rules = routing.optJSONArray("rules") ?: JSONArray()
        val alreadyPresent = (0 until rules.length()).any { index ->
            val rule = rules.optJSONObject(index) ?: return@any false
            val inbound = rule.opt("inboundTag")
            val matchesInbound = when (inbound) {
                is String -> inbound == inboundTag
                is JSONArray -> (0 until inbound.length()).any { inbound.optString(it) == inboundTag }
                else -> false
            }
            matchesInbound && rule.optString("outboundTag") == selectedTag
        }
        if (!alreadyPresent) {
            rules.put(JSONObject()
                .put("type", "field")
                .put("inboundTag", JSONArray().put(inboundTag))
                .put("outboundTag", selectedTag))
        }
        routing.put("rules", rules)
        root.put("routing", routing)
        root.put("outbounds", outbounds)
        return selectedTag
    }

    fun setSingBoxFinal(route: JSONObject, selectedTag: String) {
        require(selectedTag.isNotBlank()) { "sing-box final outbound tag must not be blank" }
        route.put("final", selectedTag)
    }
}
