package com.gmvpn.probe

import java.nio.charset.StandardCharsets
import java.util.Base64

/** Decodes standard and URL-safe base64 subscription bodies without altering plain links/configs. */
internal object SubscriptionTextNormalizer {
    private val knownSchemes = listOf(
        "vless://", "vmess://", "trojan://", "ss://", "ssr://", "hy2://", "hysteria://",
        "hysteria2://", "tuic://", "anytls://", "shadowtls://", "socks://", "socks5://",
        "socks4://", "http://", "https://", "ssh://", "wg://", "wireguard://", "naive://", "naive+https://", "masque://"
    )

    fun decode(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return text
        if (text.startsWith("{") || text.startsWith("[") ||
            text.contains("://") || text.contains("proxies:") || text.contains("outbounds:") ||
            text.contains("endpoints:")) return text

        val body = text.lineSequence().filterNot { line ->
            val lower = line.trim().lowercase()
            lower.startsWith("#profile-title:") || lower.startsWith("#subscription-userinfo:") ||
                lower.startsWith("#support-url:") || lower.startsWith("#profile-web-page-url:") ||
                lower.startsWith("#profile-update-interval:")
        }.joinToString("").filterNot(Char::isWhitespace)
        if (body.isEmpty()) return text

        val normalized = body.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        val decoded = sequenceOf(
            { Base64.getDecoder().decode(padded) },
            { Base64.getUrlDecoder().decode(body) },
            { Base64.getMimeDecoder().decode(body) }
        ).mapNotNull { decoder -> runCatching { String(decoder(), StandardCharsets.UTF_8) }.getOrNull() }
            .firstOrNull { candidate -> looksLikeConfig(candidate) }
        return decoded?.trim() ?: text
    }

    private fun looksLikeConfig(value: String): Boolean {
        val normalized = value.trim().lowercase()
        return knownSchemes.any { normalized.contains(it) } ||
            normalized.startsWith("{") || normalized.startsWith("[") ||
            normalized.contains("\nproxies:") || normalized.startsWith("proxies:") ||
            normalized.contains("\noutbounds:") || normalized.startsWith("outbounds:") ||
            normalized.contains("\nendpoints:") || normalized.startsWith("endpoints:")
    }
}
