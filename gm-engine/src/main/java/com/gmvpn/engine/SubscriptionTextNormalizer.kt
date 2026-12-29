package com.gmvpn.engine

import java.nio.charset.StandardCharsets
import java.io.ByteArrayOutputStream

/** Decodes standard and URL-safe base64 subscription bodies without altering plain links/configs. */
object SubscriptionTextNormalizer {
    private val knownSchemes = listOf(
        "vless://", "vmess://", "trojan://", "ss://", "shadowsocks://", "ssr://", "hy2://", "hysteria://",
        "hysteria2://", "tuic://", "anytls://", "shadowtls://", "socks://", "socks5://",
        "socks4://", "http://", "https://", "ssh://", "wg://", "wireguard://", "naive://", "naive+https://", "masque://"
    )

    /**
     * Decodes a subscription envelope while preserving the decoded config text
     * byte-for-byte at the UTF-8 string level. Unlike decode(), this method
     * never trims entries or rewrites aliases such as shadowsocks://.
     */
    fun decodePreservingContent(raw: String): String {
        val text = raw.removePrefix("\uFEFF")
        if (text.isEmpty() || looksLikeConfig(text)) return text

        val body = text.lineSequence().filterNot { line ->
            val lower = line.trim().lowercase()
            lower.startsWith("#profile-title:") || lower.startsWith("#subscription-userinfo:") ||
                lower.startsWith("#support-url:") || lower.startsWith("#profile-web-page-url:") ||
                lower.startsWith("#profile-update-interval:")
        }.joinToString("").filterNot(Char::isWhitespace)
        if (body.isEmpty()) return text

        return decodeBase64(body)?.takeIf { looksLikeConfig(it) } ?: text
    }

    fun decode(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return text
        if (text.startsWith("{") || text.startsWith("[") ||
            text.contains("://") || text.contains("proxies:") || text.contains("outbounds:") ||
            text.contains("endpoints:")) return normalizeAliases(text)

        val body = text.lineSequence().filterNot { line ->
            val lower = line.trim().lowercase()
            lower.startsWith("#profile-title:") || lower.startsWith("#subscription-userinfo:") ||
                lower.startsWith("#support-url:") || lower.startsWith("#profile-web-page-url:") ||
                lower.startsWith("#profile-update-interval:")
        }.joinToString("").filterNot(Char::isWhitespace)
        if (body.isEmpty()) return text

        val decoded = decodeBase64(body)?.takeIf { looksLikeConfig(it) }
        return normalizeAliases(decoded?.trim() ?: text)
    }

    private fun normalizeAliases(value: String): String =
        value.replace(Regex("(?i)(?<![A-Za-z0-9+.-])shadowsocks://"), "ss://")

    // Android's java.util.Base64 is unavailable on API 24-25. This small
    // strict decoder accepts standard and URL-safe alphabets without raising
    // the Probe minSdk or silently skipping invalid bytes.
    private fun decodeBase64(value: String): String? {
        val output = ByteArrayOutputStream()
        var accumulator = 0
        var bitCount = 0
        var paddingStarted = false
        for (character in value) {
            if (character.isWhitespace()) continue
            if (character == '=') {
                paddingStarted = true
                continue
            }
            if (paddingStarted) return null
            val digit = when (character) {
                in 'A'..'Z' -> character - 'A'
                in 'a'..'z' -> character - 'a' + 26
                in '0'..'9' -> character - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                else -> return null
            }
            accumulator = (accumulator shl 6) or digit
            bitCount += 6
            if (bitCount >= 8) {
                bitCount -= 8
                output.write((accumulator shr bitCount) and 0xff)
                accumulator = accumulator and ((1 shl bitCount) - 1)
            }
        }
        if (bitCount == 6) return null
        return String(output.toByteArray(), StandardCharsets.UTF_8)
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
