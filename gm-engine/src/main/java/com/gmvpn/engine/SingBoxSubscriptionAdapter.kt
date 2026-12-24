package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * Combines common and extended sing-box share links into one native config.
 * Each input node is retained; unsupported entries make the whole adapter
 * return null rather than silently producing a partial subscription.
 *
 * The returned config is a VPN-ready profile: the Android host owns the TUN
 * descriptor, while libbox receives it through PlatformInterface.openTun.
 * Probe replaces this inbound with its isolated SOCKS listener before testing.
 */
object SingBoxSubscriptionAdapter {
    private const val VPN_TUN_TAG = "gm-goatvpn-tun"
    private const val VPN_TUN_MTU = 9000

    fun parse(rawText: String, enableIpv6Tun: Boolean = true): String? {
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
                JSONObject(SingBoxRenderer.renderConfig(descriptor, 2080))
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

        // auto_route remains false because Android VpnService owns routing.
        // openTun() duplicates the established Android TUN FD from the host.
        val tunInbound = JSONObject()
            .put("type", "tun")
            .put("tag", VPN_TUN_TAG)
            .put("interface_name", "goatvpn")
            .put("address", JSONArray().put("10.0.0.1/30").apply {
                if (enableIpv6Tun) put("fdfe:dcba:9876::1/126")
            })
            .put("mtu", VPN_TUN_MTU)
            .put("auto_route", false)
            .put("strict_route", true)
            .put("stack", "system")

        val result = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "info").put("timestamp", true))
            .put("inbounds", JSONArray().put(tunInbound))
            .put("outbounds", orderedOutbounds)
            .put("route", JSONObject().put("final", selectorTag).put("auto_detect_interface", false))
        if (endpoints.length() > 0) result.put("endpoints", endpoints)
        return result.toString()
    }
}
