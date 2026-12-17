package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Single source of truth for converting subscription/share links into Xray
 * outbounds. Both production VPN startup/switching and isolated config tests
 * must use this exact conversion path.
 */
internal object XrayConfigConverter {

    fun convertShareLinksToOutbounds(
        links: String,
        logTag: String
    ): JSONArray {
        require(links.isNotBlank()) { "Config link is empty" }

        val normalizedLinks = normalizeLegacyVmessLinks(links)
        require(normalizedLinks.isNotBlank()) { "Config contains no share links" }

        val payload = JSONObject()
            .put("text", normalizedLinks)

        val request = JSONObject()
            .put("apiVersion", 3)
            .put("method", "convertShareLinksToXrayJson")
            .put("payload", payload)

        val responseText = NativeXrayBridge.invokeNative(request.toString())
        val response = try {
            JSONObject(responseText)
        } catch (error: Exception) {
            throw IllegalStateException("Invalid libXray conversion response", error)
        }

        if (!response.optBoolean("success")) {
            throw IllegalStateException(
                response.optString("error").takeIf { it.isNotBlank() }
                    ?: "Failed to convert proxy links"
            )
        }

        val data = response.optJSONObject("data")
            ?: throw IllegalStateException("Missing conversion data")
        val outbounds = data.optJSONArray("outbounds")
            ?: throw IllegalStateException("No valid outbounds returned")

        if (outbounds.length() == 0) {
            throw IllegalStateException("No valid outbound found")
        }

        // Validate the Xray outbound shape without restricting protocol names.
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalStateException("Invalid outbound at index $index")
            if (outbound.optString("protocol").isBlank()) {
                throw IllegalStateException("Outbound at index $index has no protocol")
            }
        }

        // Never log outbound JSON: it may contain UUIDs, passwords or tokens.
        Log.d(logTag, "OUTBOUND_CONVERSION_SUCCESS count=${outbounds.length()}")
        return outbounds
    }

    /**
     * libXray accepts VMessAEAD URIs, but not legacy vmess://Base64(JSON).
     * Convert legacy AEAD-compatible (aid=0) entries to equivalent URIs.
     * Non-zero alterId is rejected rather than silently changing semantics.
     */
    private fun normalizeLegacyVmessLinks(links: String): String {
        return links.lineSequence().map { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) {
                rawLine
            } else {
                val encoded = line.substringAfter("://").substringBefore("#")
                if (!line.startsWith("vmess://") || encoded.contains("@")) {
                    rawLine
                } else {
                    val padded = encoded + "=".repeat((4 - encoded.length % 4) % 4)
                    val base64Flags = if (encoded.any { it == '-' || it == '_' }) {
                        Base64.URL_SAFE
                    } else {
                        Base64.DEFAULT
                    }
                    val decoded = try {
                        Base64.decode(padded, base64Flags)
                    } catch (error: Exception) {
                        throw IllegalArgumentException("Invalid legacy VMess Base64 payload", error)
                    }
                    val node = try {
                        JSONObject(String(decoded, Charsets.UTF_8))
                    } catch (error: Exception) {
                        throw IllegalArgumentException("Invalid legacy VMess JSON payload", error)
                    }

                    val host = node.optString("add").trim()
                    val port = node.optString("port").trim()
                    val uuid = node.optString("id").trim()
                    val portNumber = port.toIntOrNull()
                    val alterId = node.optInt("aid", 0)

                    require(
                        host.isNotEmpty() &&
                            portNumber != null &&
                            portNumber in 1..65535 &&
                            uuid.isNotEmpty()
                    ) {
                        "Legacy VMess link is missing a valid server, port or UUID"
                    }
                    require(alterId == 0) {
                        "Legacy VMess alterId=$alterId is not supported by this libXray share-link parser"
                    }

                    val uriHost = if (host.contains(":") && !host.startsWith("[")) {
                        "[$host]"
                    } else {
                        host
                    }

                    val query = mutableListOf<Pair<String, String>>()
                    query += "encryption" to "none"
                    val tls = node.optString("tls").ifBlank { node.optString("security") }
                    if (tls.isNotBlank() && tls != "none") query += "security" to tls
                    val network = node.optString("net").ifBlank { "tcp" }
                    query += "type" to network

                    listOf(
                        "sni", "fp", "alpn", "host", "path", "serviceName",
                        "mode", "authority", "pbk", "sid"
                    ).forEach { key ->
                        val value = node.optString(key)
                        if (value.isNotBlank() && value != "null") query += key to value
                    }

                    val queryText = query.joinToString("&") { (key, value) ->
                        URLEncoder.encode(key, "UTF-8") + "=" +
                            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
                    }
                    val remark = node.optString("ps")
                    val fragment = if (remark.isNotBlank() && remark != "null") {
                        "#" + URLEncoder.encode(remark, "UTF-8").replace("+", "%20")
                    } else {
                        ""
                    }
                    "vmess://$uuid@$uriHost:$port?$queryText$fragment"
                }
            }
        }.joinToString("\n")
    }
}
