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
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalArgumentException("Xray outbound[$index] is not an object")
            val protocol = outbound.optString("protocol").trim().lowercase()
            require(protocol.isNotBlank()) { "Xray outbound[$index] has no protocol" }
            var tag = outbound.optString("tag")
            if (tag.isBlank()) {
                val preferred = when (protocol) {
                    "freedom" -> "direct"
                    "blackhole" -> "block"
                    "dns" -> "dns"
                    else -> "gm-native-outbound-$index"
                }
                tag = preferred
                var suffix = 2
                while (tag in protocolByTag) {
                    tag = "$preferred-$suffix"
                    suffix++
                }
                outbound.put("tag", tag)
            }
            require(tag !in protocolByTag) { "Duplicate Xray outbound tag: $tag" }
            protocolByTag[tag] = protocol
        }
        if (root.has("routing") && root.optJSONObject("routing") == null) {
            throw IllegalArgumentException("Xray routing must be an object")
        }
        val routing = root.optJSONObject("routing") ?: JSONObject()
        if (routing.has("rules") && routing.optJSONArray("rules") == null) {
            throw IllegalArgumentException("Xray routing.rules must be an array")
        }
        if (routing.has("balancers") && routing.optJSONArray("balancers") == null) {
            throw IllegalArgumentException("Xray routing.balancers must be an array")
        }
        normalizeXrayBalancers(routing, protocolByTag, selectedTag)
        val rules = routing.optJSONArray("rules") ?: JSONArray()
        val outboundTags = protocolByTag.keys
        val balancers = routing.optJSONArray("balancers") ?: JSONArray()
        val balancerTags = (0 until balancers.length())
            .mapNotNull { balancers.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: throw IllegalArgumentException("Xray routing rule[$index] is not an object")
            val outboundTag = rule.optString("outboundTag")
            val balancerTag = rule.optString("balancerTag")
            val inboundTags = when (val raw = rule.opt("inboundTag")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                else -> emptyList()
            }
            val inboundOnlyTun = inboundTags.isNotEmpty() &&
                inboundTags.all { it == inboundTag || it == "tun-in" || it == "tun" }
            val hasOtherMatchCriteria = rule.keys().asSequence().any {
                it !in setOf("type", "inboundTag", "outboundTag", "balancerTag")
            }
            val hasMatchCriteria = hasOtherMatchCriteria || (inboundTags.isNotEmpty() && !inboundOnlyTun)
            val invalidOutbound = outboundTag.isNotBlank() && outboundTag !in outboundTags
            val invalidBalancer = balancerTag.isNotBlank() && balancerTag !in balancerTags
            val validOutbound = outboundTag.isNotBlank() && outboundTag in outboundTags
            val validBalancer = balancerTag.isNotBlank() && balancerTag in balancerTags
            if (invalidOutbound || invalidBalancer) {
                when {
                    validBalancer && !validOutbound -> rule.remove("outboundTag")
                    validOutbound && !validBalancer -> rule.remove("balancerTag")
                    else -> {
                        rule.remove("balancerTag")
                        rule.put("outboundTag", selectedTag)
                    }
                }
            } else if (!hasMatchCriteria &&
                protocolByTag[outboundTag]?.let { it in nonProxyXrayProtocols } == true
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

    fun selectXrayRouteForInbound(
        root: JSONObject,
        inboundTag: String,
        fallbackOutboundTag: String
    ): Pair<String, String> {
        require(inboundTag.isNotBlank()) { "Xray inbound tag must not be blank" }
        require(fallbackOutboundTag.isNotBlank()) { "Xray fallback outbound tag must not be blank" }
        val outbounds = root.optJSONArray("outbounds") ?: JSONArray()
        val protocols = (0 until outbounds.length()).mapNotNull { index ->
            outbounds.optJSONObject(index)?.let { outbound ->
                outbound.optString("tag").takeIf(String::isNotBlank)
                    ?.let { it to outbound.optString("protocol").trim().lowercase() }
            }
        }.toMap()
        val routing = root.optJSONObject("routing") ?: JSONObject()
        val rules = routing.optJSONArray("rules") ?: JSONArray()
        val balancers = routing.optJSONArray("balancers") ?: JSONArray()
        val balancerTags = (0 until balancers.length())
            .mapNotNull { balancers.optJSONObject(it)?.optString("tag")?.takeIf(String::isNotBlank) }
            .toSet()
        val acceptedInboundTags = if (inboundTag in setOf("tun", "tun-in")) {
            setOf(inboundTag, "tun", "tun-in")
        } else {
            setOf(inboundTag)
        }
        val catchAllKeys = setOf("type", "inboundTag", "outboundTag", "balancerTag", "ruleTag")
        for (index in 0 until rules.length()) {
            val rule = rules.optJSONObject(index) ?: continue
            if (rule.keys().asSequence().any { it !in catchAllKeys }) continue
            val inboundTags = when (val raw = rule.opt("inboundTag")) {
                is String -> listOf(raw)
                is JSONArray -> (0 until raw.length()).map { raw.optString(it) }
                else -> emptyList()
            }
            if (inboundTags.isNotEmpty() && inboundTags.none { it in acceptedInboundTags }) continue
            val balancerTag = rule.optString("balancerTag")
            if (balancerTag.isNotBlank() && balancerTag in balancerTags) {
                return "balancerTag" to balancerTag
            }
            val outboundTag = rule.optString("outboundTag")
            val protocol = protocols[outboundTag]
            if (protocol != null && protocol !in nonProxyXrayProtocols) {
                return "outboundTag" to outboundTag
            }
        }
        return "outboundTag" to fallbackOutboundTag
    }

    private fun normalizeXrayBalancers(
        routing: JSONObject,
        protocolByTag: Map<String, String>,
        selectedTag: String
    ) {
        val balancers = routing.optJSONArray("balancers") ?: return
        val proxyTags = protocolByTag.filterValues { it !in nonProxyXrayProtocols }.keys.toList()
        val seenBalancerTags = mutableSetOf<String>()
        for (index in 0 until balancers.length()) {
            val balancer = balancers.optJSONObject(index)
                ?: throw IllegalArgumentException("Xray balancer[$index] is not an object")
            val tag = balancer.optString("tag")
            require(tag.isNotBlank()) { "Xray balancer[$index] has no tag" }
            require(seenBalancerTags.add(tag)) { "Duplicate Xray balancer tag: $tag" }

            val selectors = balancer.optJSONArray("selector") ?: JSONArray()
            val patterns = (0 until selectors.length()).map { selectors.optString(it) }
                .filter { it.isNotBlank() }
            val matchingTags = if (patterns.isEmpty()) {
                emptyList()
            } else {
                protocolByTag.keys.filter { outboundTag ->
                    patterns.any { pattern ->
                        runCatching { Regex(pattern).containsMatchIn(outboundTag) }.getOrDefault(false)
                    }
                }
            }
            val matchingProxyTags = matchingTags.filter { it in proxyTags }
            if (matchingProxyTags.isEmpty() || matchingProxyTags.size != matchingTags.size) {
                val safeTags = matchingProxyTags.ifEmpty { listOf(selectedTag) }
                val expression = "^(" + safeTags.joinToString("|") { escapeGoRegexLiteral(it) } + ")$"
                balancer.put("selector", JSONArray().put(expression))
            }
            val fallbackTag = balancer.optString("fallbackTag")
            val safeFallback = matchingProxyTags.firstOrNull() ?: selectedTag
            if (fallbackTag.isBlank() || fallbackTag !in proxyTags) {
                balancer.put("fallbackTag", safeFallback)
            }
        }
    }

    private fun escapeGoRegexLiteral(value: String): String = buildString {
        for (character in value) {
            if (character in "\\.+*?()|[]{}^$") append('\\')
            append(character)
        }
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
            require(members.length() > 0) { "sing-box $type group $tag has no members" }
            val memberTags = (0 until members.length()).map { members.optString(it) }
            for (memberTag in memberTags) {
                require(memberTag.isNotBlank() && (memberTag in byTag || memberTag in endpointTags)) {
                    "sing-box $type group $tag references missing outbound '$memberTag'"
                }
            }
            val proxyMembers = memberTags.filter { isProxyTag(it, visiting) }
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
