package com.goatvpn.app

import com.goatvpn.app.engine.NativeXrayBridge
import com.gmvpn.engine.ClashYamlParser
import com.gmvpn.engine.ExtendedXrayUriParser
import com.gmvpn.engine.SubscriptionTextNormalizer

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
        val normalized = SubscriptionTextNormalizer.decode(links).trim()
        require(normalized.isNotBlank()) { "Config contains no share links" }

        parseNativeXrayOutbounds(normalized)?.let { return validateOutbounds(it, logTag) }
        val yamlAdapted = runCatching { ClashYamlParser.parse(normalized) }.getOrNull()
        if (yamlAdapted != null) {
            parseNativeXrayOutbounds(yamlAdapted)?.let { return validateOutbounds(it, logTag) }
        }

        val lines = normalized.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        val masqueLines = lines.filter { it.substringBefore("://").equals("masque", true) }
        val standardLines = lines.filterNot { it.substringBefore("://").equals("masque", true) }
        val outbounds = JSONArray()

        if (standardLines.isNotEmpty()) {
            val normalizedLinks = normalizeLegacyVmessLinks(standardLines.joinToString("\n"))
            val request = JSONObject()
                .put("apiVersion", 3)
                .put("method", "convertShareLinksToXrayJson")
                .put("payload", JSONObject().put("text", normalizedLinks))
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
            val converted = response.optJSONObject("data")?.optJSONArray("outbounds")
                ?: throw IllegalStateException("No valid outbounds returned")
            for (index in 0 until converted.length()) {
                val outbound = converted.optJSONObject(index)
                    ?: throw IllegalStateException("Invalid converted outbound at index $index")
                outbounds.put(JSONObject(outbound.toString()))
            }
        }

        masqueLines.forEachIndexed { lineIndex, line ->
            val native = ExtendedXrayUriParser.parse(line)
                ?: throw IllegalArgumentException("MASQUE URI could not be converted")
            val nativeOutbounds = JSONObject(native).optJSONArray("outbounds")
                ?: throw IllegalArgumentException("MASQUE adapter returned no outbounds")
            for (index in 0 until nativeOutbounds.length()) {
                val outbound = JSONObject(nativeOutbounds.getJSONObject(index).toString())
                outbound.put("tag", "gm-masque-$lineIndex-$index")
                outbounds.put(outbound)
            }
        }
        return validateOutbounds(outbounds, logTag)
    }

    fun nativeXrayConfig(input: String): JSONObject? {
        val normalized = SubscriptionTextNormalizer.decode(input).trim()
        val jsonText = when {
            normalized.startsWith("{") -> normalized
            normalized.startsWith("[") -> JSONObject().put("outbounds", JSONArray(normalized)).toString()
            else -> runCatching { ClashYamlParser.parse(normalized) }.getOrNull() ?: return null
        }
        val root = try {
            JSONObject(jsonText)
        } catch (error: Exception) {
            throw IllegalArgumentException("Malformed native Xray JSON/YAML", error)
        }
        if (root.optJSONArray("outbounds") == null) {
            if (root.optString("protocol").isBlank()) return null
            val outbound = JSONObject(root.toString())
            val normalizedRoot = JSONObject()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key !in setOf("protocol", "settings", "streamSettings")) {
                    normalizedRoot.put(key, root.get(key))
                }
            }
            normalizedRoot.put("outbounds", JSONArray().put(outbound))
            return normalizedRoot
        }
        return JSONObject(root.toString())
    }

    private fun parseNativeXrayOutbounds(input: String): JSONArray? {
        if (!input.startsWith("{") && !input.startsWith("[")) return null
        val value = try {
            if (input.startsWith("[")) JSONArray(input) else JSONObject(input)
        } catch (error: Exception) {
            throw IllegalArgumentException("Malformed native Xray JSON", error)
        }
        val outbounds = when (value) {
            is JSONArray -> JSONArray(value.toString())
            is JSONObject -> when {
                value.optString("protocol").isNotBlank() -> JSONArray().put(JSONObject(value.toString()))
                value.optJSONArray("outbounds") != null -> JSONArray(value.optJSONArray("outbounds").toString())
                else -> null
            }
            else -> null
        }
        return outbounds
    }

    private fun validateOutbounds(outbounds: JSONArray, logTag: String): JSONArray {
        if (outbounds.length() == 0) throw IllegalStateException("No valid outbound found")
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw IllegalStateException("Invalid outbound at index $index")
            if (outbound.optString("protocol").isBlank()) {
                throw IllegalStateException("Outbound at index $index has no Xray protocol")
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
