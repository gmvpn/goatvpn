package com.gmvpn.probe

import com.gmvpn.engine.SingBoxRenderer
import org.json.JSONArray
import org.json.JSONObject

/** Non-executing shadow adapter. It never starts a second core or opens sockets. */
internal object ProbeEngineShadow {
    data class Audit(
        val status: String,
        val protocol: String?,
        val engineVersion: String,
        val errorCode: String? = null,
        val errorField: String? = null,
        val errorStage: String? = null,
        val errorType: String? = null
    )

    fun auditXrayOutbound(outbound: JSONObject): Audit {
        val protocol = outbound.optString("protocol").lowercase().takeIf { it.isNotBlank() }
        var stage = "descriptor"
        return try {
            val descriptor = descriptorFromXrayOutbound(outbound)
            stage = "renderer"
            SingBoxRenderer.renderOutbound(descriptor)
            Audit("RENDERED", protocol, SingBoxRenderer.ENGINE_VERSION)
        } catch (e: com.gmvpn.engine.ConversionException) {
            Audit(
                "REJECTED", protocol, SingBoxRenderer.ENGINE_VERSION,
                e.code, e.field, stage, e.javaClass.simpleName
            )
        } catch (e: Exception) {
            // Never log exception messages: parser errors may include source data.
            Audit(
                "INCONCLUSIVE", protocol, SingBoxRenderer.ENGINE_VERSION,
                "SHADOW_ADAPTER_ERROR", null, stage, e.javaClass.simpleName
            )
        }
    }

    internal fun descriptorFromXrayOutbound(outbound: JSONObject): Map<String, Any?> {
        val protocol = outbound.optString("protocol").lowercase()
        val settings = outbound.optJSONObject("settings") ?: error("missing_settings")
        val d = linkedMapOf<String, Any?>("schemaVersion" to 1, "protocol" to protocol)
        val endpoint: JSONObject
        when (protocol) {
            "vless", "vmess" -> {
                endpoint = settings.optJSONArray("vnext")?.optJSONObject(0) ?: error("missing_vnext")
                val user = endpoint.optJSONArray("users")?.optJSONObject(0) ?: error("missing_user")
                d["uuid"] = user.optString("id")
                if (protocol == "vmess") {
                    d["alterId"] = user.optInt("alterId", 0)
                    d["cipher"] = user.optString("security").ifBlank { "auto" }
                } else user.optString("flow").takeIf { it.isNotBlank() }?.let { d["flow"] = it }
            }
            "trojan", "shadowsocks" -> {
                endpoint = settings.optJSONArray("servers")?.optJSONObject(0) ?: error("missing_servers")
                if (protocol == "trojan") d["password"] = endpoint.optString("password")
                else {
                    d["method"] = endpoint.optString("method")
                    d["password"] = endpoint.optString("password")
                }
            }
            else -> throw com.gmvpn.engine.ConversionException("UNSUPPORTED_PROTOCOL", protocol)
        }
        val server = endpoint.optString("address")
        val port = endpoint.optInt("port", -1)
        if (server.isBlank() || port !in 1..65535) error("invalid_endpoint")
        d["server"] = server
        d["port"] = port

        val stream = outbound.optJSONObject("streamSettings")
        if (stream != null) {
            val network = stream.optString("network").lowercase()
            d["transport"] = when (network) {
                "", "raw", "tcp" -> "tcp"
                "ws", "grpc", "http", "httpupgrade" -> network
                else -> throw com.gmvpn.engine.ConversionException("UNSUPPORTED_FEATURE", "transport")
            }
            when (network) {
                "ws" -> stream.optJSONObject("wsSettings")?.let { s ->
                    s.optString("path").takeIf { it.isNotBlank() }?.let { d["path"] = it }
                    s.optJSONObject("headers")?.optString("Host")?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
                }
                "grpc" -> stream.optJSONObject("grpcSettings")?.optString("serviceName")
                    ?.takeIf { it.isNotBlank() }?.let { d["serviceName"] = it }
                "http" -> stream.optJSONObject("httpSettings")?.let { s ->
                    s.optString("path").takeIf { it.isNotBlank() }?.let { d["path"] = it }
                    s.optJSONArray("host")?.optString(0)?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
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
                        s.optString("fingerprint").takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
                        s.optJSONArray("alpn")?.let { d["alpn"] = it.asStrings() }
                    }
                }
                "reality" -> {
                    d["security"] = "reality"
                    stream.optJSONObject("realitySettings")?.let { s ->
                        s.optString("serverName").takeIf { it.isNotBlank() }?.let { d["sni"] = it }
                        s.optString("publicKey").takeIf { it.isNotBlank() }?.let { d["publicKey"] = it }
                        s.optString("shortId").takeIf { it.isNotBlank() }?.let { d["shortId"] = it }
                        s.optString("fingerprint").takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
                    }
                }
                "", "none" -> Unit
                else -> throw com.gmvpn.engine.ConversionException("UNSUPPORTED_FEATURE", "security")
            }
        }
        return d
    }

    private fun JSONArray.asStrings(): List<String> = (0 until length()).map { getString(it) }
}
