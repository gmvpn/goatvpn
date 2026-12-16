package com.gmvpn.probe

import com.gmvpn.engine.SingBoxRenderer
import org.json.JSONArray
import org.json.JSONObject

/** Converts share-parser outbound JSON into the canonical GM Engine descriptor. */
internal object ProbeEngineShadow {
    data class Audit(
        val status: String,
        val protocol: String?,
        val engineVersion: String,
        val errorCode: String? = null,
        val errorField: String? = null,
        val errorStage: String? = null,
        val errorType: String? = null,
        val structure: String? = null
    )

    private class DescriptorFailure(val code: String, val field: String) :
        IllegalArgumentException(code)

    fun auditOutbound(outbound: JSONObject): Audit {
        val protocol = outbound.optString("protocol").lowercase().takeIf { it.isNotBlank() }
        var stage = "descriptor"
        val structure = structureSummary(outbound)
        return try {
            val descriptor = descriptorFromParserOutbound(outbound)
            stage = "renderer"
            SingBoxRenderer.renderOutbound(descriptor)
            Audit("RENDERED", protocol, SingBoxRenderer.ENGINE_VERSION, structure = structure)
        } catch (e: DescriptorFailure) {
            Audit("INCONCLUSIVE", protocol, SingBoxRenderer.ENGINE_VERSION,
                e.code, e.field, stage, e.javaClass.simpleName, structure)
        } catch (e: com.gmvpn.engine.ConversionException) {
            Audit("REJECTED", protocol, SingBoxRenderer.ENGINE_VERSION,
                e.code, e.field, stage, e.javaClass.simpleName, structure)
        } catch (e: Exception) {
            // Never log exception messages: parser errors may include source data.
            Audit("INCONCLUSIVE", protocol, SingBoxRenderer.ENGINE_VERSION,
                "SHADOW_ADAPTER_ERROR", null, stage, e.javaClass.simpleName, structure)
        }
    }


    /**
     * Reports JSON structure only. Never emits endpoint values, IDs, passwords,
     * public keys, SNI values, or any other configuration secrets.
     */
    private fun structureSummary(outbound: JSONObject): String {
        fun keys(value: JSONObject?): String =
            value?.keys()?.asSequence()?.toList()?.sorted()?.joinToString(",") ?: "none"
        val settings = outbound.optJSONObject("settings")
        val vnext = settings?.opt("vnext")
        val servers = settings?.opt("servers")
        fun kind(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "missing"
            is JSONArray -> "array(${value.length()})"
            is JSONObject -> "object"
            else -> value.javaClass.simpleName
        }
        return "rootKeys=[${keys(outbound)}];settingsKeys=[${keys(settings)}];" +
            "vnext=${kind(vnext)};servers=${kind(servers)}"
    }

    fun auditDescriptor(descriptor: Map<String, Any?>): Audit {
        val protocol = descriptor["protocol"]?.toString()
        return try {
            SingBoxRenderer.renderOutbound(descriptor)
            Audit("RENDERED", protocol, SingBoxRenderer.ENGINE_VERSION, structure = "canonical-descriptor")
        } catch (e: com.gmvpn.engine.ConversionException) {
            Audit("REJECTED", protocol, SingBoxRenderer.ENGINE_VERSION,
                e.code, e.field, "renderer", e.javaClass.simpleName, "canonical-descriptor")
        } catch (e: Exception) {
            Audit("INCONCLUSIVE", protocol, SingBoxRenderer.ENGINE_VERSION,
                "RENDERER_ERROR", null, "renderer", e.javaClass.simpleName, "canonical-descriptor")
        }
    }

    internal fun descriptorFromParserOutbound(outbound: JSONObject): Map<String, Any?> {
        val protocol = outbound.optString("protocol").lowercase()
        if (protocol !in setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2")) {
            throw com.gmvpn.engine.ConversionException("UNSUPPORTED_PROTOCOL", protocol.ifBlank { "protocol" })
        }
        val settings = outbound.optJSONObject("settings")
            ?: throw DescriptorFailure("MISSING_SETTINGS", "settings")
        val d = linkedMapOf<String, Any?>("schemaVersion" to 1, "protocol" to protocol)
        val endpoint: JSONObject
        when (protocol) {
            "vless", "vmess" -> {
                val vnext = settings.optJSONArray("vnext")
                if (vnext != null) {
                    endpoint = vnext.optJSONObject(0)
                        ?: throw DescriptorFailure("MISSING_VNEXT_ENDPOINT", "settings.vnext[0]")
                    val users = endpoint.optJSONArray("users")
                        ?: throw DescriptorFailure("MISSING_USERS", "settings.vnext[0].users")
                    val user = users.optJSONObject(0)
                        ?: throw DescriptorFailure("MISSING_USER", "settings.vnext[0].users[0]")
                    val id = user.optString("id")
                    if (id.isBlank()) throw DescriptorFailure("MISSING_USER_ID", "settings.vnext[0].users[0].id")
                    d["uuid"] = id
                    if (protocol == "vmess") {
                        d["alterId"] = user.optInt("alterId", 0)
                        d["cipher"] = user.optString("security").ifBlank { "auto" }
                        d["globalPadding"] = user.optBoolean("globalPadding", false)
                        d["authenticatedLength"] = user.optBoolean("authenticatedLength", true)
                    } else user.optString("flow").takeIf { it.isNotBlank() }?.let { d["flow"] = it }
                } else {
                    // Flattened share-converter output is valid only when it
                    // actually contains an endpoint address.
                    if (settings.length() == 0 || !settings.has("address") ||
                        settings.optString("address").isBlank() || settings.optString("address") == "null") {
                        throw DescriptorFailure("MISSING_VNEXT", "settings.vnext")
                    }
                    endpoint = settings
                    val id = settings.optString("id")
                    if (id.isBlank()) throw DescriptorFailure("MISSING_USER_ID", "settings.id")
                    d["uuid"] = id
                    if (protocol == "vmess") {
                        d["alterId"] = settings.optInt("alterId", settings.optInt("aid", 0))
                        d["cipher"] = settings.optString("security")
                            .ifBlank { settings.optString("encryption").ifBlank { "auto" } }
                        d["globalPadding"] = settings.optBoolean("globalPadding", false)
                        d["authenticatedLength"] = settings.optBoolean("authenticatedLength", true)
                    } else settings.optString("flow").takeIf { it.isNotBlank() }?.let { d["flow"] = it }
                }
            }
            "trojan", "shadowsocks", "hysteria2" -> {
                val servers = settings.optJSONArray("servers")
                endpoint = if (servers != null) {
                    servers.optJSONObject(0)
                        ?: throw DescriptorFailure("MISSING_SERVER", "settings.servers[0]")
                } else settings
                when (protocol) {
                    "trojan" -> d["password"] = endpoint.optString("password")
                    "shadowsocks" -> {
                        d["method"] = endpoint.optString("method")
                        d["password"] = endpoint.optString("password")
                    }
                    "hysteria2" -> {
                        d["auth"] = endpoint.optString("password")
                        d["security"] = "tls"
                    }
                }
            }
            else -> throw com.gmvpn.engine.ConversionException("UNSUPPORTED_PROTOCOL", "protocol")
        }
        val server = endpoint.optString("address")
        val port = endpoint.optInt("port", -1)
        if (server.isBlank()) throw DescriptorFailure("MISSING_ENDPOINT_HOST", "settings.endpoint.address")
        if (port !in 1..65535) throw DescriptorFailure("INVALID_ENDPOINT_PORT", "settings.endpoint.port")
        d["server"] = server
        d["port"] = port

        val stream = outbound.optJSONObject("streamSettings")
        if (stream != null) {
            val declaredNetwork = stream.optString("network").trim().lowercase()
            // Infer an omitted transport only when the corresponding Xray
            // settings block identifies it unambiguously.
            val inferredNetwork = when {
                stream.has("wsSettings") -> "ws"
                stream.has("grpcSettings") -> "grpc"
                stream.has("httpSettings") -> "http"
                stream.has("httpupgradeSettings") -> "httpupgrade"
                else -> ""
            }
            val network = when (declaredNetwork) {
                "" -> inferredNetwork.ifBlank { "tcp" }
                "raw" -> "raw"
                "tcp", "none" -> "tcp"
                "websocket" -> "ws"
                "h2" -> "http"
                else -> declaredNetwork
            }
            d["transport"] = when (network) {
                "tcp", "raw", "none" -> "tcp"
                "ws", "grpc", "http", "httpupgrade", "quic" -> network
                // XHTTP/SplitHTTP is not wire-compatible with sing-box HTTP.
                else -> throw com.gmvpn.engine.ConversionException("UNSUPPORTED_FEATURE", "transport")
            }
            when (network) {
                "ws" -> stream.optJSONObject("wsSettings")?.let { s ->
                    s.optString("path").takeIf { it.isNotBlank() }?.let { d["path"] = it }
                    s.optJSONObject("headers")?.optString("Host")?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
                    if (s.has("maxEarlyData")) d["maxEarlyData"] = s.optInt("maxEarlyData")
                    s.optString("earlyDataHeaderName").takeIf { it.isNotBlank() }?.let { d["earlyDataHeaderName"] = it }
                }
                "grpc" -> stream.optJSONObject("grpcSettings")?.let { s ->
                    val serviceName = s.optString("serviceName").ifBlank {
                        s.optString("path").trim().trimStart('/')
                    }
                    serviceName.takeIf { it.isNotBlank() }?.let { d["serviceName"] = it }
                    s.optString("authority").takeIf { it.isNotBlank() }?.let { d["authority"] = it }
                    if (s.has("multiMode")) d["mode"] = if (s.optBoolean("multiMode")) "multi" else "gun"
                }
                "http" -> stream.optJSONObject("httpSettings")?.let { s ->
                    s.optString("path").takeIf { it.isNotBlank() }?.let { d["path"] = it }
                    when (val hosts = s.opt("host")) {
                        is JSONArray -> hosts.optString(0).takeIf { it.isNotBlank() }?.let { d["host"] = it }
                        is String -> hosts.takeIf { it.isNotBlank() }?.let { d["host"] = it }
                    }
                    val explicitMethod = outbound.optString("transportHttpMethod").trim()
                    if (explicitMethod.isNotEmpty()) d["httpMethod"] = explicitMethod
                    else if (stream.optString("security").lowercase() != "tls") d["httpMethod"] = "GET"
                }
                "raw" -> stream.optJSONObject("rawSettings")?.optJSONObject("header")?.let { h ->
                    h.optString("type").takeIf { it.isNotBlank() && !it.equals("none", true) }?.let { d["headerType"] = it }
                }
                "httpupgrade" -> stream.optJSONObject("httpupgradeSettings")?.let { s ->
                    s.optString("path").takeIf { it.isNotBlank() }?.let { d["path"] = it }
                    s.optString("host").takeIf { it.isNotBlank() }?.let { d["host"] = it }
                }
            }
            when (stream.optString("security").lowercase()) {
                "tls" -> {
                    d["security"] = "tls"
                    stream.optJSONObject("tlsSettings")?.let { s ->
                        s.optString("serverName").takeIf { it.isNotBlank() }?.let { d["sni"] = it }
                        s.optString("fingerprint").takeIf { it.isNotBlank() && it != "null" }?.let { d["fingerprint"] = it }
                        s.optJSONArray("alpn")?.let { d["alpn"] = it.asStrings() }
                        if (s.has("allowInsecure")) d["insecure"] = s.optBoolean("allowInsecure")
                        if (s.has("disableSni")) d["disableSni"] = s.optBoolean("disableSni")
                    }
                }
                "reality" -> {
                    d["security"] = "reality"
                    stream.optJSONObject("realitySettings")?.let { s ->
                        s.optString("serverName").takeIf { it.isNotBlank() }?.let { d["sni"] = it }
                        s.optString("publicKey").takeIf { it.isNotBlank() }?.let { d["publicKey"] = it }
                        s.optString("shortId").takeIf { it.isNotBlank() }?.let { d["shortId"] = it }
                        s.optString("fingerprint").takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
                        s.optString("spiderX").takeIf { it.isNotBlank() }?.let { d["spiderX"] = it }
                    }
                }
                "", "none" -> Unit
                else -> throw com.gmvpn.engine.ConversionException("UNSUPPORTED_FEATURE", "security")
            }
            if (outbound.optBoolean("transportAlpnOverride", false) ||
                network in setOf("ws", "grpc", "httpupgrade")) {
                if (d.containsKey("alpn")) d["alpn"] = listOf("h2", "http/1.1")
            }
        }
        outbound.optString("packetEncoding").takeIf { it.isNotBlank() }?.let { d["packetEncoding"] = it }
        if (protocol == "vmess") {
            d["globalPadding"] = outbound.optBoolean("globalPadding", false)
            d["authenticatedLength"] = outbound.optBoolean("authenticatedLength", true)
        }
        return d
    }

    private fun JSONArray.asStrings(): List<String> = (0 until length()).map { getString(it) }
}
