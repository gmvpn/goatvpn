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

    fun remapXrayInboundRules(routing: JSONObject, inboundTag: String) {
        require(inboundTag.isNotBlank()) { "Xray inbound tag must not be blank" }
        val rules = routing.optJSONArray("rules") ?: return
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            val original = rule.opt("inboundTag") ?: continue
            when (original) {
                is String -> rule.put("inboundTag", JSONArray().put(inboundTag))
                is JSONArray -> {
                    val mapped = JSONArray()
                    if (original.length() > 0) mapped.put(inboundTag)
                    rule.put("inboundTag", mapped)
                }
                else -> throw IllegalArgumentException("Invalid Xray inboundTag routing rule")
            }
        }
        routing.put("rules", rules)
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
        rules.put(JSONObject()
            .put("type", "field")
            .put("inboundTag", JSONArray().put(inboundTag))
            .put("outboundTag", selectedTag))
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
