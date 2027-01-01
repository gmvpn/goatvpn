package com.goatvpn.app.data

/**
 * Classifies subscription payloads without rewriting their source text.
 * The returned value is metadata only; ConfigRepository stores and forwards
 * the original line unchanged to Hiddify Core.
 */
internal object SubscriptionConfigClassifier {
    private val uriSchemes = listOf(
        "vless", "vmess", "trojan", "ss", "shadowsocks",
        "hysteria", "hysteria2", "hy2", "tuic", "anytls",
        "shadowtls", "socks", "socks4", "socks5",
        "http", "https", "ssh", "naive", "naive+https",
        "wireguard", "wg", "masque"
    )

    fun protocol(raw: String): String? {
        val value = raw.trimStart()
        val lower = value.lowercase()
        uriSchemes.firstOrNull { lower.startsWith("$it://") }?.let { return it }

        // WireGuard profiles use INI-style section headers such as [Interface].
        // Detect them before the JSON-array branch, which also starts with '['.
        if (lower.startsWith("[interface]")) return "wireguard"

        // Backend stores native JSON documents as one compact line at the
        // ingestion boundary. Accept only recognizable proxy/profile shapes.
        if (value.startsWith("{") || value.startsWith("[")) {
            if (
                lower.contains("\"outbounds\"") ||
                lower.contains("\"endpoints\"") ||
                lower.contains("\"proxies\"") ||
                lower.contains("\"protocol\"") ||
                lower.contains("\"type\"")
            ) {
                return when {
                    lower.contains("\"proxies\"") -> "clash"
                    lower.contains("\"protocol\"") -> "xray"
                    lower.contains("\"outbounds\"") || lower.contains("\"endpoints\"") -> "sing-box"
                    else -> "native"
                }
            }
            return null
        }

        return when {
            lower.startsWith("proxies:") -> "clash"
            lower.startsWith("outbounds:") || lower.startsWith("endpoints:") -> "sing-box"
            lower.startsWith("- type:") -> "sing-box"
            lower.startsWith("- protocol:") -> "xray"
            lower.startsWith("[interface]") -> "wireguard"
            else -> null
        }
    }
}
