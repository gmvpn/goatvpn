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
        val outboundTags = protocolByTag.keys
        val balancers = routing.optJSONArray("balancers") ?: JSONArray()
        val balancerTags = (0 until balancers.length())
            .mapNotNull { balancers.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            val outboundTag = rule.optString("outboundTag")
            val balancerTag = rule.optString("balancerTag")
            val hasMatchCriteria = rule.keys().asSequence().any {
                it !in setOf("type", "inboundTag", "outboundTag", "balancerTag")
            }
            val invalidOutbound = outboundTag.isNotBlank() && outboundTag !in outboundTags
            val invalidBalancer = balancerTag.isNotBlank() && balancerTag !in balancerTags
            if (hasMatchCriteria && (invalidOutbound || invalidBalancer)) {
                throw IllegalArgumentException(
                    "Xray routing rule at index $index references an unknown outbound/balancer"
                )
            }
            if (!hasMatchCriteria && (
                    invalidOutbound || invalidBalancer ||
                    protocolByTag[outboundTag]?.let { it in nonProxyXrayProtocols } == true
                )
            ) {
                rule.remove("balancerTag")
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

    /**
     * Prevent automatic proxy groups from selecting a direct/block outbound.
     * Selector groups keep direct members as an explicit manual option, but
     * their default is moved to the first proxy-capable member. URL-test groups
     * exclude direct members so a health probe cannot accidentally measure the
     * physical network and report it as a working proxy.
     */
    fun normalizeSingBoxProxyGroups(outbounds: JSONArray, endpointTags: Set<String> = emptySet()) {
        val byTag = mutableMapOf<String, JSONObject>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            outbound.optString("tag").takeIf(String::isNotBlank)?.let { byTag[it] = outbound }
        }

        fun isProxyTag(tag: String, visiting: MutableSet<String>): Boolean {
            if (tag in endpointTags) return true
            val outbound = byTag[tag] ?: return false
            val type = outbound.optString("type").lowercase()
            if (type in setOf("direct", "block", "dns")) return false
            if (type !in setOf("selector", "urltest")) return true
            if (!visiting.add(tag)) return false

            val members = outbound.optJSONArray("outbounds") ?: JSONArray()
            val proxyMembers = (0 until members.length())
                .map { members.optString(it) }
                .filter { it.isNotBlank() && isProxyTag(it, visiting) }
            if (type == "selector") {
                val currentDefault = outbound.optString("default")
                if (proxyMembers.isNotEmpty() && currentDefault !in proxyMembers) {
                    outbound.put("default", proxyMembers.first())
                }
            } else {
                require(proxyMembers.isNotEmpty()) {
                    "sing-box urltest group $tag has no proxy-capable members"
                }
                // URL-test is automatic: a direct member would make the
                // benchmark choose the physical network and produce a false PASS.
                outbound.put("outbounds", JSONArray().also { filtered ->
                    proxyMembers.forEach { filtered.put(it) }
                })
            }
            visiting.remove(tag)
            return proxyMembers.isNotEmpty()
        }

        for (tag in byTag.keys) isProxyTag(tag, mutableSetOf())
    }

    fun isSingBoxProxyTag(
        outbounds: JSONArray,
        tag: String,
        endpointTags: Set<String> = emptySet()
    ): Boolean {
        if (tag.isBlank()) return false
        normalizeSingBoxProxyGroups(outbounds, endpointTags)
        val byTag = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it) }
            .associateBy { it.optString("tag") }
        fun isProxy(current: String, visiting: MutableSet<String>): Boolean {
            if (current in endpointTags) return true
            val outbound = byTag[current] ?: return false
            val type = outbound.optString("type").lowercase()
            if (type in setOf("direct", "block", "dns")) return false
            if (type !in setOf("selector", "urltest")) return true
            if (!visiting.add(current)) return false
            val members = outbound.optJSONArray("outbounds") ?: JSONArray()
            val result = (0 until members.length()).any { isProxy(members.optString(it), visiting) }
            visiting.remove(current)
            return result
        }
        return isProxy(tag, mutableSetOf())
    }

    fun selectSingBoxProxyOutbound(outbounds: JSONArray, endpointTags: Set<String> = emptySet()): String {
        normalizeSingBoxProxyGroups(outbounds, endpointTags)
        val byTag = (0 until outbounds.length()).mapNotNull { outbounds.optJSONObject(it) }
            .associateBy { it.optString("tag") }
        fun isProxy(tag: String, visiting: MutableSet<String>): Boolean {
            if (tag in endpointTags) return true
            val outbound = byTag[tag] ?: return false
            val type = outbound.optString("type").lowercase()
            if (type in setOf("direct", "block", "dns")) return false
            if (type !in setOf("selector", "urltest")) return true
            if (!visiting.add(tag)) return false
            val members = outbound.optJSONArray("outbounds") ?: JSONArray()
            val result = (0 until members.length()).any { isProxy(members.optString(it), visiting) }
            visiting.remove(tag)
            return result
        }
        for (index in 0 until outbounds.length()) {
            val tag = outbounds.optJSONObject(index)?.optString("tag").orEmpty()
            if (tag.isNotBlank() && isProxy(tag, mutableSetOf())) return tag
        }
        throw IllegalArgumentException("sing-box config has no proxy-capable outbound or endpoint")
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
