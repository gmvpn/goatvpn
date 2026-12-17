package com.gmvpn.probe

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * Converts imported sing-box documents into an isolated Probe-only SOCKS path.
 * Probe itself is already bound to the verified cellular Network, so native
 * outbound sockets must use that process-bound default route rather than
 * trying to discover or bind an interface independently.
 */
internal object ProbeSingBoxConfigNormalizer {
    fun prepare(config: JSONObject, finalTag: String, socksPort: Int) {
        require(finalTag.isNotBlank()) { "Probe proxy outbound tag is empty" }
        require(socksPort in 1..65535) { "Invalid Probe SOCKS port" }

        config.put("inbounds", JSONArray().put(
            JSONObject()
                .put("type", "socks")
                .put("tag", "gm-probe-socks")
                .put("listen", "127.0.0.1")
                .put("listen_port", socksPort)
        ))

        val route = config.optJSONObject("route") ?: JSONObject()
        val originalRules = route.optJSONArray("rules") ?: JSONArray()
        val probeRule = JSONObject()
            .put("inbound", JSONArray().put("gm-probe-socks"))
            .put("action", "route")
            .put("outbound", finalTag)

        // JSONArray.put(index, value) replaces an existing element on Android;
        // it does not insert. Build a new array to truly prepend the Probe rule
        // without silently deleting the user's first route rule.
        val rules = JSONArray().put(probeRule)
        for (index in 0 until originalRules.length()) {
            val rule = originalRules.opt(index)
            if (rule != null && rule !== JSONObject.NULL) rules.put(rule)
        }
        route.put("rules", rules)
        if (route.optString("final").isBlank()) route.put("final", finalTag)

        // Probe's process is already bound to the verified IranCell Network.
        // sing-box interface auto-detection is unnecessary here and can select
        // a different interface or fail in the isolated test environment.
        route.put("auto_detect_interface", false)
        config.put("route", route)

        migrateLegacyHttpsDns(config)
    }

    private fun migrateLegacyHttpsDns(config: JSONObject) {
        val servers = config.optJSONObject("dns")?.optJSONArray("servers") ?: return
        for (index in 0 until servers.length()) {
            val server = servers.optJSONObject(index) ?: continue
            val address = server.optString("address")
            if (!address.startsWith("https://", ignoreCase = true)) continue
            val uri = runCatching { URI(address) }.getOrNull() ?: continue
            val host = uri.host ?: continue

            val tls = server.optJSONObject("tls") ?: JSONObject()
            tls.put("enabled", true)
            if (tls.optString("server_name").isBlank()) {
                val serverName = when (host.lowercase()) {
                    "1.1.1.1", "1.0.0.1" -> "cloudflare-dns.com"
                    "8.8.8.8", "8.8.4.4" -> "dns.google"
                    else -> if (host.any { it.isLetter() }) host else ""
                }
                if (serverName.isNotBlank()) tls.put("server_name", serverName)
            }

            val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/dns-query"
            val fullPath = path + (uri.rawQuery?.let { "?$it" } ?: "")
            server.remove("address")
            server.put("type", "https")
            server.put("server", host)
            server.put("server_port", uri.port.takeIf { it in 1..65535 } ?: 443)
            server.put("path", fullPath)
            server.put("tls", tls)
        }
    }
}
