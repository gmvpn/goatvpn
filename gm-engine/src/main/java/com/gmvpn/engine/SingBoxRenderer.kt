package com.gmvpn.engine

/**
 * Strict Kotlin reference adapter for the GM canonical descriptor -> sing-box 1.14.9.
 * Platform integrations must keep credentials out of logs and preserve their own lifecycle.
 */
class ConversionException(val code: String, val field: String? = null) :
    IllegalArgumentException(code + (field?.let { ": $it" } ?: ""))

object SingBoxRenderer {
    const val ENGINE_VERSION = "1.14.9"
    private val protocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2")
    private val transports = setOf("tcp", "ws", "grpc", "http", "httpupgrade")

    private fun present(d: Map<String, Any?>, key: String) =
        d[key] != null && d[key] != ""
    private fun required(d: Map<String, Any?>, key: String): Any =
        d[key]?.takeIf { it != "" } ?: throw ConversionException("INVALID_CONFIG", key)
    private fun reject(d: Map<String, Any?>, vararg keys: String) {
        keys.firstOrNull { present(d, it) }?.let { throw ConversionException("UNSUPPORTED_FEATURE", it) }
    }
    private fun str(d: Map<String, Any?>, key: String): String? =
        (d[key] as? String)?.takeIf { it.isNotEmpty() }

    /** Normalize Backend config_parser identity keys. Unknown non-empty keys fail closed. */
    fun normalizeLegacyIdentity(identity: Map<String, Any?>): Map<String, Any?> {
        val rawProtocol = identity["protocol"] as? String
            ?: throw ConversionException("INVALID_CONFIG", "protocol")
        val protocol = if (rawProtocol == "hy2") "hysteria2" else rawProtocol
        val maps = legacyFields()
        val fieldMap = maps[protocol] ?: throw ConversionException("UNSUPPORTED_PROTOCOL", "protocol")
        val result = linkedMapOf<String, Any?>(
            "schemaVersion" to 1,
            "protocol" to when (protocol) {
                "ss" -> "shadowsocks"
                "ssr" -> "shadowsocksr"
                else -> protocol
            }
        )
        listOf("server", "port").forEach { key ->
            identity[key]?.takeIf { it != "" }?.let { result[key] = it }
        }
        val allowed = setOf("protocol", "server", "port") + fieldMap.keys
        identity.forEach { (key, value) ->
            if (key !in allowed && value != null && value != "")
                throw ConversionException("UNSUPPORTED_FEATURE", key)
            val target = fieldMap[key]
            if (target != null && value != null && value != "" && !(key == "insecure" && value == false))
                result[target] = value
        }
        if (protocol == "vmess" && identity["tls"] == "none") result["security"] = "none"
        return result
    }

    private fun legacyFields(): Map<String, Map<String, String>> = mapOf(
        "vless" to mapOf("uuid" to "uuid", "security" to "security", "pbk" to "publicKey",
            "sid" to "shortId", "spx" to "spiderX", "sni" to "sni", "flow" to "flow",
            "type" to "transport", "host" to "host", "path" to "path",
            "serviceName" to "serviceName", "alpn" to "alpn", "fp" to "fingerprint"),
        "vmess" to mapOf("uuid" to "uuid", "aid" to "alterId", "cipher" to "cipher",
            "network" to "transport", "tls" to "security", "sni" to "sni", "fp" to "fingerprint",
            "alpn" to "alpn", "host" to "host", "path" to "path", "headerType" to "headerType",
            "serviceName" to "serviceName", "seed" to "seed", "mode" to "mode", "authority" to "authority"),
        "trojan" to mapOf("password" to "password", "security" to "security", "sni" to "sni",
            "fp" to "fingerprint", "alpn" to "alpn", "type" to "transport", "host" to "host",
            "path" to "path", "serviceName" to "serviceName", "mode" to "mode",
            "authority" to "authority", "flow" to "flow"),
        "ss" to mapOf("method" to "method", "password" to "password", "plugin" to "plugin",
            "plugin_opts" to "pluginOptions"),
        "ssr" to mapOf("method" to "method", "password" to "password",
            "protocol_param_type" to "ssrProtocol", "protocol_param" to "ssrProtocolParam",
            "obfs" to "obfs", "obfs_param" to "obfsParam"),
        "hysteria2" to mapOf("auth" to "auth", "sni" to "sni", "alpn" to "alpn",
            "fp" to "fingerprint", "pcs" to "pinnedPeerCertificateSha256",
            "vcn" to "verifyPeerCertificateByName", "insecure" to "insecure",
            "pinSHA256" to "pinSHA256", "ech" to "ech", "obfs" to "obfs",
            "obfs-password" to "obfsPassword", "congestion" to "congestion",
            "up" to "up", "down" to "down")
    )

    fun renderOutbound(descriptor: Map<String, Any?>): Map<String, Any?> {
        val d = descriptor.toMutableMap()
        val protocol = str(d, "protocol") ?: throw ConversionException("INVALID_CONFIG", "protocol")
        if (protocol == "shadowsocksr") throw ConversionException("UNSUPPORTED_PROTOCOL", protocol)
        if (protocol !in protocols) throw ConversionException("UNSUPPORTED_PROTOCOL", "protocol")

        val allowed = when (protocol) {
            "vless" -> setOf("uuid", "flow")
            "vmess" -> setOf("uuid", "cipher", "alterId")
            "trojan" -> setOf("password")
            "shadowsocks" -> setOf("method", "password", "plugin", "pluginOptions")
            else -> setOf("auth", "obfs", "obfsPassword", "up", "down")
        }
        val shared = setOf("schemaVersion", "protocol", "server", "port", "security", "tls",
            "sni", "fingerprint", "alpn", "insecure", "transport", "host", "path",
            "serviceName", "headerType", "authority", "mode", "publicKey", "shortId",
            "pinnedPeerCertificateSha256", "verifyPeerCertificateByName", "pinSHA256", "ech")
        d.forEach { (key, value) ->
            if (value != null && value != "" && key !in shared && key !in allowed)
                throw ConversionException("UNSUPPORTED_FEATURE", key)
        }

        val server = required(d, "server") as? String
            ?: throw ConversionException("INVALID_CONFIG", "server")
        val port = required(d, "port")
        if (port !is Int || port !in 1..65535) throw ConversionException("INVALID_CONFIG", "port")
        val out = linkedMapOf<String, Any?>("type" to protocol, "tag" to "proxy",
            "server" to server, "server_port" to port)

        when (protocol) {
            "vless" -> {
                out["uuid"] = required(d, "uuid")
                str(d, "flow")?.let {
                    if (it != "xtls-rprx-vision") throw ConversionException("UNSUPPORTED_FEATURE", "flow")
                    out["flow"] = it
                }
            }
            "vmess" -> {
                out["uuid"] = required(d, "uuid")
                val cipher = str(d, "cipher") ?: "auto"
                if (cipher !in setOf("auto", "none", "zero", "aes-128-gcm",
                        "chacha20-poly1305", "aes-128-ctr", "aes-128-cfb"))
                    throw ConversionException("UNSUPPORTED_FEATURE", "cipher")
                out["security"] = cipher
                val aid = d["alterId"] ?: 0
                if (aid !is Int || aid < 0) throw ConversionException("INVALID_CONFIG", "alterId")
                out["alter_id"] = aid
            }
            "trojan" -> out["password"] = required(d, "password")
            "shadowsocks" -> {
                out["method"] = required(d, "method")
                out["password"] = required(d, "password")
                str(d, "plugin")?.let {
                    if (it !in setOf("obfs-local", "v2ray-plugin"))
                        throw ConversionException("UNSUPPORTED_FEATURE", "plugin")
                    out["plugin"] = it
                    out["plugin_opts"] = str(d, "pluginOptions") ?: ""
                }
            }
            "hysteria2" -> {
                out["password"] = required(d, "auth")
                str(d, "obfs")?.let {
                    if (it != "salamander") throw ConversionException("UNSUPPORTED_FEATURE", "obfs")
                    out["obfs"] = mapOf("type" to it, "password" to required(d, "obfsPassword"))
                }
                listOf("up" to "up_mbps", "down" to "down_mbps").forEach { (src, dst) ->
                    str(d, src)?.let { raw ->
                        val n = raw.trim().lowercase().removeSuffix("mbps").trim().toDoubleOrNull()
                            ?: throw ConversionException("UNSUPPORTED_FEATURE", src)
                        if (n <= 0.0 || n % 1.0 != 0.0)
                            throw ConversionException("UNSUPPORTED_FEATURE", src)
                        out[dst] = n.toInt()
                    }
                }
                if (!present(d, "security")) d["security"] = "tls"
            }
        }
        val tls = renderTls(d, protocol == "vless")
        if (protocol == "hysteria2" && tls == null) throw ConversionException("INVALID_CONFIG", "tls")
        if (tls != null) out["tls"] = tls
        val transport = renderTransport(d)
        if (protocol == "hysteria2" && transport != null)
            throw ConversionException("UNSUPPORTED_FEATURE", "transport")
        if (transport != null) out["transport"] = transport

        val consumed = setOf("schemaVersion", "protocol", "server", "port", "uuid", "password",
            "auth", "method", "alterId", "cipher", "security", "tls", "sni", "fingerprint",
            "alpn", "flow", "transport", "host", "path", "serviceName", "publicKey", "shortId",
            "plugin", "pluginOptions", "obfs", "obfsPassword", "up", "down", "insecure",
            "headerType", "authority", "mode", "pinnedPeerCertificateSha256",
            "verifyPeerCertificateByName", "pinSHA256", "ech")
        d.forEach { (key, value) ->
            if (key !in consumed && value != null) throw ConversionException("UNSUPPORTED_FEATURE", key)
        }
        return out
    }

    private fun renderTls(d: Map<String, Any?>, realityAllowed: Boolean): Map<String, Any?>? {
        val security = (str(d, "security") ?: "").lowercase()
        val tlsValue = d["tls"]
        if (tlsValue != null && tlsValue != "" && tlsValue != true && tlsValue != false)
            throw ConversionException("UNSUPPORTED_FEATURE", "tls")
        val enabled = security in setOf("tls", "reality") || tlsValue == true
        if (!enabled) {
            if (security !in setOf("", "none", "auto"))
                throw ConversionException("UNSUPPORTED_FEATURE", "security")
            reject(d, "sni", "fingerprint", "alpn", "publicKey", "shortId", "insecure",
                "pinnedPeerCertificateSha256", "verifyPeerCertificateByName", "pinSHA256", "ech", "seed", "spiderX")
            return null
        }
        val result = linkedMapOf<String, Any?>("enabled" to true)
        str(d, "sni")?.let { result["server_name"] = it }
        if (d["insecure"] == true) result["insecure"] = true
        if (present(d, "alpn")) {
            val alpn = d["alpn"] as? List<*> ?: throw ConversionException("INVALID_CONFIG", "alpn")
            if (alpn.any { it !is String }) throw ConversionException("INVALID_CONFIG", "alpn")
            result["alpn"] = alpn
        }
        val fingerprint = str(d, "fingerprint")
            ?: if (security == "reality") "chrome" else null
        fingerprint?.let { result["utls"] = mapOf("enabled" to true, "fingerprint" to it) }
        if (security == "reality") {
            if (!realityAllowed) throw ConversionException("UNSUPPORTED_FEATURE", "reality")
            result["reality"] = mapOf("enabled" to true, "public_key" to required(d, "publicKey"),
                "short_id" to (str(d, "shortId") ?: ""))
        } else if (present(d, "publicKey") || present(d, "shortId") || present(d, "spiderX")) {
            throw ConversionException("UNSUPPORTED_FEATURE", "reality_fields_without_reality")
        }
        reject(d, "pinnedPeerCertificateSha256", "verifyPeerCertificateByName",
            "pinSHA256", "ech", "seed", "spiderX")
        return result
    }

    private fun renderTransport(d: Map<String, Any?>): Map<String, Any?>? {
        val kind = (str(d, "transport") ?: "tcp").lowercase()
        if (kind == "tcp") {
            reject(d, "host", "path", "serviceName", "headerType", "authority", "mode")
            return null
        }
        if (kind !in transports) throw ConversionException("UNSUPPORTED_FEATURE", "transport")
        val result = linkedMapOf<String, Any?>("type" to kind)
        when (kind) {
            "ws" -> {
                str(d, "path")?.let { result["path"] = it }
                str(d, "host")?.let { result["headers"] = mapOf("Host" to it) }
                reject(d, "serviceName", "headerType", "authority", "mode")
            }
            "grpc" -> {
                str(d, "serviceName")?.let { result["service_name"] = it }
                reject(d, "host", "path", "headerType", "authority", "mode")
            }
            "http" -> {
                str(d, "path")?.let { result["path"] = it }
                str(d, "host")?.let { result["host"] = listOf(it) }
                reject(d, "serviceName", "headerType", "authority", "mode")
            }
            "httpupgrade" -> {
                str(d, "path")?.let { result["path"] = it }
                str(d, "host")?.let { result["host"] = it }
                reject(d, "serviceName", "headerType", "authority", "mode")
            }
        }
        return result
    }

    fun renderConfig(descriptor: Map<String, Any?>, listenPort: Int = 2080): Map<String, Any?> {
        if (listenPort !in 1..65535) throw ConversionException("INVALID_CONFIG", "listenPort")
        return mapOf(
            "log" to mapOf("disabled" to false, "level" to "warn", "timestamp" to true),
            "inbounds" to listOf(mapOf("type" to "socks", "tag" to "gm-local-socks",
                "listen" to "127.0.0.1", "listen_port" to listenPort)),
            "outbounds" to listOf(renderOutbound(descriptor), mapOf("type" to "direct", "tag" to "direct")),
            "route" to mapOf("final" to "proxy")
        )
    }
}
