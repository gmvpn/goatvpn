package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps test and production routing on a real proxy outbound instead of
 * silently inheriting an earlier "direct" outbound as the default.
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
     * Existing domain/IP/network rules keep precedence. A catch-all direct
     * rule is changed to the selected proxy; a final fallback handles traffic
     * not matched by any explicit rule.
     */
    fun ensureXrayFallback(root: JSONObject, inboundTag: String): String {
        require(inboundTag.isNotBlank()) { "Xray inbound tag must not be blank" }
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("Xray config has no outbounds array")
        val selectedTag = selectXrayProxyOutbound(outbounds)
        val protocolByTag = mutableMapOf<String, String>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            protocolByTag[outbound.optString("tag")] = outbound.optString("protocol").lowercase()
        }
        val routing = root.optJSONObject("routing") ?: JSONObject()
        val rules = routing.optJSONArray("rules") ?: JSONArray()
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            val outboundTag = rule.optString("outboundTag")
            val hasMatchCriteria = rule.keys().asSequence().any {
                it !in setOf("type", "inboundTag", "outboundTag", "balancerTag")
            }
            if (!hasMatchCriteria && protocolByTag[outboundTag]?.let { it in nonProxyXrayProtocols } == true) {
                rule.put("outboundTag", selectedTag)
            }
        }
        rules.put(JSONObject()
            .put("type", "field")
            .put("inboundTag", JSONArray().put(inboundTag))
            .put("outboundTag", selectedTag))
        routing.put("rules", rules)
        root.put("routing", routing)
        root.put("outbounds", outbounds)
        return selectedTag
    }

    fun setSingBoxFinal(route: JSONObject, selectedTag: String, outbounds: JSONArray) {
        require(selectedTag.isNotBlank()) { "sing-box final outbound tag must not be blank" }
        val selectedExists = (0 until outbounds.length()).any { index ->
            outbounds.optJSONObject(index)?.optString("tag") == selectedTag
        }
        require(selectedExists) { "sing-box final outbound tag does not exist: $selectedTag" }
        val directTags = mutableSetOf<String>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            if (outbound.optString("type").lowercase() == "direct") {
                directTags += outbound.optString("tag")
            }
        }
        val rules = route.optJSONArray("rules") ?: JSONArray()
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            if (rule.optString("action").isNotBlank() && rule.optString("action") != "route") continue
            val outboundTag = rule.optString("outbound")
            val hasMatchCriteria = rule.keys().asSequence().any {
                it !in setOf("action", "outbound", "outbound_tag", "inbound")
            }
            if (!hasMatchCriteria && outboundTag in directTags) {
                rule.put("outbound", selectedTag)
            }
        }
        route.put("rules", rules)
        route.put("final", selectedTag)
    }
}
