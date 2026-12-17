package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Combines common and extended sing-box share links into one native config.
 * Each input node is retained; unsupported entries make the whole adapter
 * return null rather than silently producing a partial subscription.
 */
object SingBoxSubscriptionAdapter {
    fun parse(rawText: String): String? {
        val normalized = SubscriptionTextNormalizer.decode(rawText)
        val lines = normalized.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        if (lines.isEmpty()) return null

        val outbounds = JSONArray()
        val endpoints = JSONArray()
        val members = JSONArray()

        lines.forEachIndexed { lineIndex, line ->
            val configText = runCatching {
                val descriptor = ShareLinkParser.parseDescriptor(line)
                JSONObject(SingBoxRenderer.renderConfig(descriptor, 2080).let { JSONObject(it).toString() })
            }.getOrNull() ?: runCatching {
                ExtendedSingBoxUriParser.parse(line)?.let(::JSONObject)
            }.getOrNull() ?: return null

            val sourceOutbounds = configText.optJSONArray("outbounds") ?: JSONArray()
            for (index in 0 until sourceOutbounds.length()) {
                val outbound = sourceOutbounds.optJSONObject(index) ?: return null
                val type = outbound.optString("type").lowercase()
                if (type in setOf("direct", "block", "dns")) continue
                if (type == "selector" || type == "urltest") return null
                val tag = "gm-sub-node-" + lineIndex + "-" + index
                outbound.put("tag", tag)
                outbounds.put(outbound)
                members.put(tag)
            }

            val sourceEndpoints = configText.optJSONArray("endpoints") ?: JSONArray()
            for (index in 0 until sourceEndpoints.length()) {
                val endpoint = sourceEndpoints.optJSONObject(index) ?: return null
                val type = endpoint.optString("type")
                if (type.isBlank()) return null
                val tag = "gm-sub-endpoint-" + lineIndex + "-" + index
                endpoint.put("tag", tag)
                endpoints.put(endpoint)
                members.put(tag)
            }
        }

        if (members.length() == 0) return null
        outbounds.put(JSONObject().put("type", "direct").put("tag", "gm-sub-direct"))
        val selectorTag = "gm-subscription-selector"
        val selector = JSONObject()
            .put("type", "selector")
            .put("tag", selectorTag)
            .put("outbounds", members)
            .put("default", members.getString(0))
        val orderedOutbounds = JSONArray().put(selector)
        for (index in 0 until outbounds.length()) orderedOutbounds.put(outbounds.get(index))

        val result = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "info").put("timestamp", true))
            .put("outbounds", orderedOutbounds)
            .put("route", JSONObject().put("final", selectorTag))
        if (endpoints.length() > 0) result.put("endpoints", endpoints)
        return result.toString()
    }
}
