package com.gmvpn.engine

/**
 * Strict canonical descriptor -> sing-box 1.14.9 renderer.
 * Every accepted descriptor field is either emitted into the sing-box schema
 * or rejected with a stable UNSUPPORTED_FEATURE error. No silent field loss.
 */
class ConversionException(val code: String, val field: String? = null) :
    IllegalArgumentException(code + (field?.let { ": " + it } ?: ""))

object SingBoxRenderer {
    const val ENGINE_VERSION = "1.14.9"
    private val protocols = setOf("vless", "vmess", "trojan", "shadowsocks", "hysteria2")
    private val transports = setOf("tcp", "ws", "grpc", "http", "httpupgrade", "quic")
    private val ssMethods = setOf(
        "none", "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
        "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
        "2022-blake3-chacha20-poly1305", "aes-128-ctr", "aes-192-ctr",
        "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
        "rc4-md5", "chacha20-ietf", "xchacha20"
    )

    private fun present(d: Map<String, Any?>, key: String): Boolean =
        d[key] != null && d[key] != "" && d[key] != false
    private fun required(d: Map<String, Any?>, key: String): Any =
        d[key]?.takeIf { it != "" } ?: throw ConversionException("INVALID_CONFIG", key)
    private fun str(d: Map<String, Any?>, key: String): String? =
        (d[key] as? String)?.takeIf { it.isNotBlank() }
    private fun reject(d: Map<String, Any?>, vararg keys: String) {
        keys.firstOrNull { present(d, it) }?.let { throw ConversionException("UNSUPPORTED_FEATURE", it) }
    }
    private fun bool(d: Map<String, Any?>, key: String, default: Boolean): Boolean {
        val value = d[key] ?: return default
        if (value !is Boolean) throw ConversionException("INVALID_CONFIG", key)
        return value
    }
    private fun int(d: Map<String, Any?>, key: String, default: Int? = null): Int? {
        val value = d[key] ?: return default
        val parsed = when (value) {
            is Int -> value
            is Long -> value.toInt()
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        } ?: throw ConversionException("INVALID_CONFIG", key)
        return parsed
    }
    private fun stringList(d: Map<String, Any?>, key: String): List<String>? {
        val value = d[key] ?: return null
        val list = when (value) {
            is String -> value.split(',').map(String::trim).filter(String::isNotEmpty)
            is List<*> -> value.map {
                it as? String ?: throw ConversionException("INVALID_CONFIG", key)
            }
            else -> throw ConversionException("INVALID_CONFIG", key)
        }
        if (list.isEmpty()) throw ConversionException("INVALID_CONFIG", key)
        return list
    }

    /** Normalize config_parser identity keys without losing case/underscore variants. */
    fun normalizeLegacyIdentity(identity: Map<String, Any?>): Map<String, Any?> {
        fun norm(value: String) = value.trim().lowercase().replace("_", "").replace("-", "")
        val protocolRaw = identity.entries.firstOrNull { norm(it.key) == "protocol" }?.value as? String
            ?: throw ConversionException("INVALID_CONFIG", "protocol")
        val protocol = when (norm(protocolRaw)) {
            "hy2", "hysteria2" -> "hysteria2"
            "ss" -> "ss"
            "ssr" -> "ssr"
            else -> norm(protocolRaw)
        }
        val fields = when (protocol) {
            "vless" -> mapOf(
                "uuid" to "uuid", "id" to "uuid", "security" to "security", "tls" to "security",
                "encryption" to "encryption",
                "pbk" to "publicKey", "publickey" to "publicKey", "sid" to "shortId", "shortid" to "shortId",
                "spx" to "spiderX", "spiderx" to "spiderX", "sni" to "sni", "servername" to "sni",
                "hostname" to "sni", "flow" to "flow", "host" to "host", "path" to "path",
                "servicename" to "serviceName", "alpn" to "alpn", "fp" to "fingerprint",
                "fingerprint" to "fingerprint", "ech" to "ech", "minversion" to "minVersion",
                "maxversion" to "maxVersion", "packetencoding" to "packetEncoding",
                "ed" to "maxEarlyData", "maxearlydata" to "maxEarlyData", "eh" to "earlyDataHeaderName",
                "earlydataheadername" to "earlyDataHeaderName", "allowinsecure" to "insecure",
                "insecure" to "insecure", "nosni" to "disableSni", "disablesni" to "disableSni",
                "fragment" to "fragment", "fgsleep" to "fragmentFallbackDelay",
                "fragmentfallbackdelay" to "fragmentFallbackDelay", "headertype" to "headerType",
                "authority" to "authority", "mode" to "mode", "httpmethod" to "httpMethod",
                "muxtype" to "multiplex.protocol", "muxmaxc" to "multiplex.max_connections",
                "mux" to "multiplex.min_streams", "muxsmax" to "multiplex.max_streams",
                "muxpad" to "multiplex.padding", "muxup" to "multiplex.brutal.up_mbps",
                "muxdown" to "multiplex.brutal.down_mbps"
            )
            "vmess" -> mapOf(
                "uuid" to "uuid", "id" to "uuid", "aid" to "alterId", "alterid" to "alterId",
                "cipher" to "cipher", "scy" to "cipher", "encryption" to "cipher", "tls" to "security",
                "sni" to "sni", "servername" to "sni", "hostname" to "sni", "fp" to "fingerprint",
                "fingerprint" to "fingerprint", "alpn" to "alpn", "host" to "host", "path" to "path",
                "headertype" to "headerType", "servicename" to "serviceName", "seed" to "seed",
                "mode" to "mode", "authority" to "authority", "packetencoding" to "packetEncoding",
                "globalpadding" to "globalPadding", "authenticatedlength" to "authenticatedLength",
                "ed" to "maxEarlyData", "maxearlydata" to "maxEarlyData", "eh" to "earlyDataHeaderName",
                "earlydataheadername" to "earlyDataHeaderName", "allowinsecure" to "insecure",
                "insecure" to "insecure", "nosni" to "disableSni", "disablesni" to "disableSni",
                "fragment" to "fragment", "fgsleep" to "fragmentFallbackDelay",
                "fragmentfallbackdelay" to "fragmentFallbackDelay", "ech" to "ech",
                "minversion" to "minVersion", "maxversion" to "maxVersion", "httpmethod" to "httpMethod",
                "muxtype" to "multiplex.protocol", "muxmaxc" to "multiplex.max_connections",
                "mux" to "multiplex.min_streams", "muxsmax" to "multiplex.max_streams",
                "muxpad" to "multiplex.padding", "muxup" to "multiplex.brutal.up_mbps",
                "muxdown" to "multiplex.brutal.down_mbps"
            )
            "trojan" -> mapOf(
                "password" to "password", "security" to "security", "tls" to "security",
                "sni" to "sni", "servername" to "sni", "hostname" to "sni",
                "fp" to "fingerprint", "fingerprint" to "fingerprint", "alpn" to "alpn",
                "host" to "host", "path" to "path", "servicename" to "serviceName",
                "mode" to "mode", "authority" to "authority", "flow" to "flow", "ech" to "ech",
                "minversion" to "minVersion", "maxversion" to "maxVersion",
                "allowinsecure" to "insecure", "insecure" to "insecure",
                "nosni" to "disableSni", "disablesni" to "disableSni", "fragment" to "fragment",
                "fgsleep" to "fragmentFallbackDelay", "fragmentfallbackdelay" to "fragmentFallbackDelay",
                "httpmethod" to "httpMethod", "muxtype" to "multiplex.protocol",
                "muxmaxc" to "multiplex.max_connections", "mux" to "multiplex.min_streams",
                "muxsmax" to "multiplex.max_streams", "muxpad" to "multiplex.padding",
                "muxup" to "multiplex.brutal.up_mbps", "muxdown" to "multiplex.brutal.down_mbps"
            )
            "ss" -> mapOf(
                "method" to "method", "password" to "password", "plugin" to "plugin",
                "pluginopts" to "pluginOptions", "pluginoptions" to "pluginOptions",
                "muxtype" to "multiplex.protocol", "muxmaxc" to "multiplex.max_connections",
                "mux" to "multiplex.min_streams", "muxsmax" to "multiplex.max_streams",
                "muxpad" to "multiplex.padding", "muxup" to "multiplex.brutal.up_mbps",
                "muxdown" to "multiplex.brutal.down_mbps"
            )
            "ssr" -> mapOf(
                "method" to "method", "password" to "password",
                "protocolparamtype" to "ssrProtocol", "protocolparam" to "ssrProtocolParam",
                "obfs" to "obfs", "obfsparam" to "obfsParam"
            )
            "hysteria2" -> mapOf(
                "auth" to "auth", "password" to "auth", "security" to "security", "tls" to "security",
                "sni" to "sni", "servername" to "sni", "hostname" to "sni", "alpn" to "alpn",
                "fp" to "fingerprint", "fingerprint" to "fingerprint",
                "pcs" to "pinnedPeerCertificateSha256", "pinnedpeercertificatesha256" to "pinnedPeerCertificateSha256",
                "vcn" to "verifyPeerCertificateByName", "verifypeercertificatebyname" to "verifyPeerCertificateByName",
                "insecure" to "insecure", "allowinsecure" to "insecure", "pinsha256" to "pinSHA256",
                "ech" to "ech", "obfs" to "obfs", "obfspassword" to "obfsPassword",
                "up" to "up", "upmbps" to "up", "down" to "down", "downmbps" to "down",
                "serverports" to "serverPorts", "mport" to "serverPorts", "hopinterval" to "hopInterval",
                "obfsminpacketsize" to "obfsMinPacketSize", "obfsmaxpacketsize" to "obfsMaxPacketSize",
                "nosni" to "disableSni", "disablesni" to "disableSni", "fragment" to "fragment",
                "fgsleep" to "fragmentFallbackDelay", "fragmentfallbackdelay" to "fragmentFallbackDelay",
                "minversion" to "minVersion", "maxversion" to "maxVersion"
            )
            else -> throw ConversionException("UNSUPPORTED_PROTOCOL", "protocol")
        }
        fun uniqueValue(keys: Set<String>, field: String): Any? {
            val values = identity.entries.filter { norm(it.key) in keys }.map { it.value }
                .filter { it != null && it != "" }.distinct()
            if (values.size > 1) throw ConversionException("INVALID_CONFIG", "conflicting_" + field)
            return values.firstOrNull()
        }
        fun legacyBoolean(value: Any?, field: String): Boolean = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "1", "true", "yes", "on" -> true
                "0", "false", "no", "off", "" -> false
                else -> throw ConversionException("INVALID_CONFIG", field)
            }
            else -> throw ConversionException("INVALID_CONFIG", field)
        }

        val result = linkedMapOf<String, Any?>(
            "schemaVersion" to 1,
            "protocol" to when (protocol) { "ss" -> "shadowsocks"; "ssr" -> "shadowsocksr"; else -> protocol }
        )
        uniqueValue(setOf("server", "add", "address"), "server")?.let { result["server"] = it }
        uniqueValue(setOf("port", "serverport"), "port")?.let { result["port"] = it }

        val networkValue = uniqueValue(setOf("network", "net"), "network")?.toString()?.trim()?.lowercase()
        val typeValue = uniqueValue(setOf("type"), "type")?.toString()?.trim()?.lowercase()
        val explicitTransport = uniqueValue(setOf("transport"), "transport")?.toString()?.trim()?.lowercase()
        val headerType = uniqueValue(setOf("headertype", "header"), "headerType")?.toString()?.trim()?.lowercase()
        if (!headerType.isNullOrBlank() && headerType !in setOf("none", "http"))
            throw ConversionException("UNSUPPORTED_FEATURE", "headerType")
        if (!headerType.isNullOrBlank() && headerType == "http" &&
            !networkValue.isNullOrBlank() && networkValue !in setOf("tcp", "raw", "none"))
            throw ConversionException("INVALID_CONFIG", "headerType_transport_conflict")
        val rawTransport = when {
            !explicitTransport.isNullOrBlank() -> explicitTransport
            !networkValue.isNullOrBlank() && networkValue in setOf("tcp", "raw", "none") &&
                (typeValue == "http" || headerType == "http") -> "http"
            !networkValue.isNullOrBlank() -> networkValue
            typeValue in setOf("tcp", "raw", "none") && headerType == "http" -> "http"
            !typeValue.isNullOrBlank() -> typeValue
            else -> null
        }
        if (headerType == "http" && rawTransport != null &&
            rawTransport !in setOf("tcp", "raw", "none", "http"))
            throw ConversionException("INVALID_CONFIG", "headerType_transport_conflict")
        fun normalizeTransportName(value: String): String = when (value.lowercase()) {
            "raw", "none", "tcp" -> "tcp"
            "websocket" -> "ws"
            "h2" -> "http"
            else -> value.lowercase()
        }
        if (!explicitTransport.isNullOrBlank() && !networkValue.isNullOrBlank() &&
            normalizeTransportName(explicitTransport) != normalizeTransportName(networkValue) &&
            !(networkValue in setOf("tcp", "raw", "none") && explicitTransport == "http"))
            throw ConversionException("INVALID_CONFIG", "conflicting_transport")
        val selectedTransport = if (headerType == "http" &&
            (rawTransport == null || rawTransport in setOf("tcp", "raw", "none"))) "http" else rawTransport
        selectedTransport?.let {
            result["transport"] = when (it) {
                "raw", "none", "tcp" -> "tcp"
                "websocket" -> "ws"
                "h2" -> "http"
                else -> it
            }
        }

        val metadataKeys = setOf("protocol", "server", "add", "address", "port", "serverport",
            "network", "net", "type", "transport", "headertype", "header",
            "name", "remark", "remarks", "ps", "tag", "version")
        val known = metadataKeys + fields.keys + if (protocol == "vmess") setOf("security") else emptySet()
        val multiplex = linkedMapOf<String, Any?>()
        val assigned = linkedMapOf<String, Any?>()
        identity.forEach { (key, value) ->
            val normalized = norm(key)
            if (normalized in metadataKeys || value == null || value == "") return@forEach
            if (normalized !in known) throw ConversionException("UNSUPPORTED_FEATURE", key)
            var target = fields[normalized]
            if (protocol == "vmess" && normalized == "security") {
                val securityValue = value.toString().trim().lowercase()
                target = if (securityValue in setOf("tls", "none", "reality")) "security" else "cipher"
            }
            if (target != null) {
                val booleanFields = setOf("insecure", "disableSni", "fragment", "globalPadding", "authenticatedLength")
                val normalizedValue = when {
                    target in booleanFields || target == "multiplex.padding" -> legacyBoolean(value, key)
                    else -> value
                }
                if (target.startsWith("multiplex.")) {
                    val muxKey = target.substringAfter("multiplex.")
                    val previous = multiplex[muxKey]
                    if (previous != null && previous != normalizedValue)
                        throw ConversionException("INVALID_CONFIG", "conflicting_" + target)
                    multiplex[muxKey] = normalizedValue
                } else {
                    val previous = assigned[target]
                    if (previous != null && previous != normalizedValue)
                        throw ConversionException("INVALID_CONFIG", "conflicting_" + target)
                    assigned[target] = normalizedValue
                    result[target] = normalizedValue
                }
            }
        }
        if (multiplex.isNotEmpty()) {
            if (multiplex["protocol"] == null)
                throw ConversionException("INVALID_CONFIG", "multiplex.protocol")
            multiplex["enabled"] = true
            val brutalUp = multiplex.remove("brutal.up_mbps")
            val brutalDown = multiplex.remove("brutal.down_mbps")
            if (brutalUp != null || brutalDown != null) {
                if (brutalUp == null || brutalDown == null)
                    throw ConversionException("INVALID_CONFIG", "multiplex.brutal")
                multiplex["brutal"] = mapOf("enabled" to true, "up_mbps" to brutalUp, "down_mbps" to brutalDown)
            }
            result["multiplex"] = multiplex
        }
        return result
    }

    fun renderOutbound(descriptor: Map<String, Any?>): Map<String, Any?> {
        val d = descriptor.toMutableMap()
        val protocol = str(d, "protocol")?.lowercase() ?: throw ConversionException("INVALID_CONFIG", "protocol")
        if (protocol == "shadowsocksr") throw ConversionException("UNSUPPORTED_PROTOCOL", protocol)
        if (protocol !in protocols) throw ConversionException("UNSUPPORTED_PROTOCOL", "protocol")

        val common = setOf("schemaVersion", "protocol", "server", "port", "security", "tls",
            "sni", "fingerprint", "alpn", "insecure", "disableSni", "minVersion", "maxVersion",
            "transport", "host", "hostList", "path", "serviceName", "headerType", "authority", "mode", "encryption",
            "publicKey", "shortId", "spiderX", "ech", "maxEarlyData", "earlyDataHeaderName",
            "packetEncoding", "globalPadding", "authenticatedLength", "seed", "httpMethod", "multiplex",
            "fragment", "fragmentFallbackDelay",
            "pinnedPeerCertificateSha256", "verifyPeerCertificateByName", "pinSHA256",
            "serverPorts", "hopInterval", "obfsMinPacketSize", "obfsMaxPacketSize")
        val protocolFields = when (protocol) {
            "vless" -> setOf("uuid", "flow")
            "vmess" -> setOf("uuid", "cipher", "alterId")
            "trojan" -> setOf("password")
            "shadowsocks" -> setOf("method", "password", "plugin", "pluginOptions")
            else -> setOf("auth", "obfs", "obfsPassword", "up", "down")
        }
        d.forEach { (key, value) ->
            if (value != null && value != "" && key !in common && key !in protocolFields)
                throw ConversionException("UNSUPPORTED_FEATURE", key)
        }

        val server = required(d, "server") as? String
            ?: throw ConversionException("INVALID_CONFIG", "server")
        if (server.isBlank()) throw ConversionException("INVALID_CONFIG", "server")
        val port = int(d, "port") ?: throw ConversionException("INVALID_CONFIG", "port")
        if (port !in 1..65535) throw ConversionException("INVALID_CONFIG", "port")
        val out = linkedMapOf<String, Any?>("type" to protocol, "tag" to "proxy",
            "server" to server, "server_port" to port)
        // Proxy hostnames must be resolvable before the proxy can carry remote
        // DNS. Use the independent local bootstrap resolver, never the proxy-
        // routed DNS server itself.
        if (!isIpLiteral(server)) {
            out["domain_resolver"] = mapOf(
                "server" to "goat-bootstrap-dns",
                "strategy" to "prefer_ipv4"
            )
        }

        when (protocol) {
            "vless" -> {
                out["uuid"] = required(d, "uuid")
                str(d, "encryption")?.let {
                    if (it != "none") throw ConversionException("UNSUPPORTED_FEATURE", "encryption")
                }
                str(d, "flow")?.let {
                    if (it != "xtls-rprx-vision") throw ConversionException("UNSUPPORTED_FEATURE", "flow")
                    out["flow"] = it
                }
                val packetEncoding = str(d, "packetEncoding") ?: "xudp"
                if (packetEncoding !in setOf("xudp", "packetaddr")) throw ConversionException("UNSUPPORTED_FEATURE", "packetEncoding")
                out["packet_encoding"] = packetEncoding
            }
            "vmess" -> {
                out["uuid"] = required(d, "uuid")
                val cipher = str(d, "cipher") ?: "auto"
                if (cipher !in setOf("auto", "none", "zero", "aes-128-gcm",
                        "chacha20-poly1305", "aes-128-ctr", "aes-128-cfb"))
                    throw ConversionException("UNSUPPORTED_FEATURE", "cipher")
                out["security"] = cipher
                val aid = int(d, "alterId", 0)!!
                if (aid < 0) throw ConversionException("INVALID_CONFIG", "alterId")
                out["alter_id"] = aid
                out["global_padding"] = bool(d, "globalPadding", false)
                out["authenticated_length"] = bool(d, "authenticatedLength", true)
                val packetEncoding = str(d, "packetEncoding") ?: "xudp"
                if (packetEncoding !in setOf("xudp", "packetaddr")) throw ConversionException("UNSUPPORTED_FEATURE", "packetEncoding")
                out["packet_encoding"] = packetEncoding
            }
            "trojan" -> {
                out["password"] = required(d, "password")
                reject(d, "flow")
            }
            "shadowsocks" -> {
                val method = (required(d, "method") as? String)?.lowercase()
                    ?: throw ConversionException("INVALID_CONFIG", "method")
                if (method !in ssMethods) throw ConversionException("UNSUPPORTED_FEATURE", "method")
                out["method"] = method
                out["password"] = required(d, "password")
                str(d, "plugin")?.let {
                    if (it !in setOf("obfs-local", "v2ray-plugin"))
                        throw ConversionException("UNSUPPORTED_FEATURE", "plugin")
                    out["plugin"] = it
                    out["plugin_opts"] = str(d, "pluginOptions") ?: ""
                } ?: reject(d, "pluginOptions")
            }
            "hysteria2" -> {
                out["password"] = required(d, "auth")
                str(d, "obfs")?.let { type ->
                    if (type !in setOf("salamander", "gecko")) throw ConversionException("UNSUPPORTED_FEATURE", "obfs")
                    val obfs = linkedMapOf<String, Any?>("type" to type)
                    if (type == "salamander") obfs["password"] = required(d, "obfsPassword")
                    if (type == "gecko") {
                        int(d, "obfsMinPacketSize")?.let { obfs["min_packet_size"] = it }
                        int(d, "obfsMaxPacketSize")?.let { obfs["max_packet_size"] = it }
                    } else reject(d, "obfsMinPacketSize", "obfsMaxPacketSize")
                    out["obfs"] = obfs
                } ?: reject(d, "obfsPassword", "obfsMinPacketSize", "obfsMaxPacketSize")
                listOf("up" to "up_mbps", "down" to "down_mbps").forEach { (src, dst) ->
                    str(d, src)?.let { raw ->
                        val n = raw.trim().lowercase().removeSuffix("mbps").trim().toDoubleOrNull()
                            ?: throw ConversionException("INVALID_CONFIG", src)
                        if (n <= 0.0 || n % 1.0 != 0.0) throw ConversionException("INVALID_CONFIG", src)
                        out[dst] = n.toInt()
                    }
                }
                stringList(d, "serverPorts")?.let {
                    if (it.any { item -> item.isBlank() }) throw ConversionException("INVALID_CONFIG", "serverPorts")
                    out.remove("server_port")
                    out["server_ports"] = it
                }
                str(d, "hopInterval")?.let { out["hop_interval"] = it }
            }
        }

        if (protocol != "vmess") reject(d, "globalPadding", "authenticatedLength")
        if (protocol !in setOf("vless", "vmess")) reject(d, "packetEncoding")
        val tls = renderTls(d, protocol)
        if (protocol in setOf("trojan", "hysteria2") && tls == null)
            throw ConversionException("INVALID_CONFIG", "tls_required")
        if (protocol == "vless" && present(d, "flow") && tls == null)
            throw ConversionException("INVALID_CONFIG", "flow_requires_tls")
        if (tls != null) out["tls"] = tls
        val transport = renderTransport(d)
        if (protocol == "hysteria2" && transport != null) throw ConversionException("UNSUPPORTED_FEATURE", "transport")
        if (transport != null) out["transport"] = transport
        if ((str(d, "transport") ?: "tcp").lowercase() != "http") reject(d, "httpMethod")
        renderMultiplex(d, protocol)?.let { out["multiplex"] = it }

        val consumed = common + protocolFields
        d.forEach { (key, value) ->
            if (key !in consumed && value != null && value != "")
                throw ConversionException("UNSUPPORTED_FEATURE", key)
        }
        return out
    }

    private fun isIpLiteral(value: String): Boolean {
        val host = value.trim().removePrefix("[").substringBefore("]").substringBefore('%')
        if (host.contains(':')) return true
        val parts = host.split('.')
        return parts.size == 4 && parts.all { part ->
            part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }

    private fun isValidRealityPublicKey(value: String): Boolean =
        value.matches(Regex("[A-Za-z0-9+/_-]{43}=?"))

    private fun isValidRealityShortId(value: String): Boolean =
        value.length <= 16 && value.length % 2 == 0 &&
            value.all { it in "0123456789abcdefABCDEF" }

    private fun renderTls(d: Map<String, Any?>, protocol: String): Map<String, Any?>? {
        val security = when (val value = d["security"]) {
            is String -> value.lowercase()
            is Boolean -> if (value) "tls" else ""
            else -> if (protocol == "trojan" || protocol == "hysteria2") "tls" else ""
        }
        val tlsValue = d["tls"]
        if (tlsValue != null && tlsValue !is Boolean && tlsValue !is String)
            throw ConversionException("INVALID_CONFIG", "tls")
        val enabled = security in setOf("tls", "reality") || tlsValue == true || tlsValue == "tls"
        if (!enabled) {
            if (security !in setOf("", "none", "auto") || tlsValue == "reality")
                throw ConversionException("UNSUPPORTED_FEATURE", "security")
            reject(d, "sni", "fingerprint", "alpn", "publicKey", "shortId", "spiderX",
                "insecure", "disableSni", "minVersion", "maxVersion", "ech", "fragment",
                "fragmentFallbackDelay", "pinnedPeerCertificateSha256", "verifyPeerCertificateByName", "pinSHA256")
            return null
        }
        val result = linkedMapOf<String, Any?>("enabled" to true)
        val disableSni = bool(d, "disableSni", false)
        if (security == "reality" && disableSni)
            throw ConversionException("INVALID_CONFIG", "reality_requires_sni")
        val serverName = str(d, "sni") ?: if (security == "reality") str(d, "server") else null
        serverName?.let { result["server_name"] = it }
        if (bool(d, "insecure", false)) result["insecure"] = true
        if (disableSni) result["disable_sni"] = true
        val fragment = bool(d, "fragment", false)
        if (fragment) result["fragment"] = true
        str(d, "fragmentFallbackDelay")?.let {
            if (!fragment) throw ConversionException("INVALID_CONFIG", "fragmentFallbackDelay")
            result["fragment_fallback_delay"] = it
        }
        str(d, "minVersion")?.let {
            if (it !in setOf("1.0", "1.1", "1.2", "1.3")) throw ConversionException("INVALID_CONFIG", "minVersion")
            result["min_version"] = it
        }
        str(d, "maxVersion")?.let {
            if (it !in setOf("1.0", "1.1", "1.2", "1.3")) throw ConversionException("INVALID_CONFIG", "maxVersion")
            result["max_version"] = it
        }
        val versionOrder = listOf("1.0", "1.1", "1.2", "1.3")
        val minVersion = str(d, "minVersion")
        val maxVersion = str(d, "maxVersion")
        if (minVersion != null && maxVersion != null &&
            versionOrder.indexOf(minVersion) > versionOrder.indexOf(maxVersion))
            throw ConversionException("INVALID_CONFIG", "tls_version_range")
        stringList(d, "alpn")?.let { result["alpn"] = it }
        val certificatePins = stringList(d, "pinnedPeerCertificateSha256")
        val publicKeyPins = stringList(d, "pinSHA256")
        if (certificatePins != null && publicKeyPins != null)
            throw ConversionException("INVALID_CONFIG", "duplicate_certificate_pin")
        (certificatePins ?: publicKeyPins)?.let { result["certificate_public_key_sha256"] = it }
        val fingerprint = str(d, "fingerprint") ?: if (security == "reality") "chrome" else null
        if (security == "reality" && fingerprint.isNullOrBlank())
            throw ConversionException("INVALID_CONFIG", "reality_utls_fingerprint")
        if (!disableSni || security == "reality")
            fingerprint?.let { result["utls"] = mapOf("enabled" to true, "fingerprint" to it) }
        if (security == "reality") {
            if (protocol != "vless") throw ConversionException("UNSUPPORTED_FEATURE", "reality")
            reject(d, "spiderX")
            val publicKey = required(d, "publicKey").toString().trim()
            if (!isValidRealityPublicKey(publicKey))
                throw ConversionException("INVALID_CONFIG", "reality_public_key")
            val shortId = str(d, "shortId") ?: ""
            if (!isValidRealityShortId(shortId))
                throw ConversionException("INVALID_CONFIG", "reality_short_id")
            result["reality"] = mapOf("enabled" to true,
                "public_key" to publicKey,
                "short_id" to shortId)
        } else {
            reject(d, "publicKey", "shortId", "spiderX")
        }
        when (val ech = d["ech"]) {
            null, false, "0", "false", "off" -> Unit
            true, "1", "true", "on" -> result["ech"] = mapOf("enabled" to true)
            is String -> result["ech"] = mapOf("enabled" to true, "config" to listOf(ech))
            else -> throw ConversionException("INVALID_CONFIG", "ech")
        }
        reject(d, "verifyPeerCertificateByName")
        return result
    }

    private fun renderTransport(d: Map<String, Any?>): Map<String, Any?>? {
        val kind = (str(d, "transport") ?: "tcp").lowercase()
        if (kind == "tcp") {
            reject(d, "host", "hostList", "path", "serviceName", "headerType",
                "authority", "mode", "maxEarlyData", "earlyDataHeaderName", "seed")
            return null
        }
        if (kind !in transports) throw ConversionException("UNSUPPORTED_FEATURE", "transport")
        val result = linkedMapOf<String, Any?>("type" to kind)
        when (kind) {
            "ws" -> {
                val path = str(d, "path")
                val earlyData = int(d, "maxEarlyData")
                val earlyHeader = str(d, "earlyDataHeaderName")
                if (path.isNullOrBlank() && (earlyData != null || earlyHeader != null))
                    throw ConversionException("INVALID_CONFIG", "websocket_early_data_requires_path")
                path?.let { result["path"] = if (it.startsWith("/")) it else "/" + it }
                str(d, "host")?.let { result["headers"] = mapOf("Host" to it) }
                earlyData?.let {
                    if (it < 0) throw ConversionException("INVALID_CONFIG", "maxEarlyData")
                    result["max_early_data"] = it
                }
                earlyHeader?.let { result["early_data_header_name"] = it }
                reject(d, "hostList", "serviceName", "headerType", "authority", "mode", "seed")
            }
            "grpc" -> {
                str(d, "serviceName")?.let { result["service_name"] = it }
                // Match Hiddify's explicit 15-second gRPC keepalive defaults.
                result["idle_timeout"] = "15s"
                result["ping_timeout"] = "15s"
                // sing-box 1.14.9 gRPC transport has no authority or multiMode fields.
                reject(d, "host", "hostList", "path", "headerType", "authority", "mode",
                    "maxEarlyData", "earlyDataHeaderName", "seed")
            }
            "http" -> {
                val httpPath = str(d, "path") ?: "/"
                result["path"] = if (httpPath.startsWith("/")) httpPath else "/" + httpPath
                val hosts = stringList(d, "hostList")
                if (hosts != null && present(d, "host")) throw ConversionException("INVALID_CONFIG", "host")
                (hosts ?: str(d, "host")?.let { listOf(it) })?.let { result["host"] = it }
                str(d, "httpMethod")?.let {
                    if (it !in setOf("GET", "POST", "PUT", "HEAD", "OPTIONS")) throw ConversionException("INVALID_CONFIG", "httpMethod")
                    result["method"] = it
                }
                result["idle_timeout"] = "15s"
                result["ping_timeout"] = "15s"
                reject(d, "serviceName", "headerType", "authority", "mode",
                    "maxEarlyData", "earlyDataHeaderName", "seed")
            }
            "httpupgrade" -> {
                str(d, "path")?.let { result["path"] = if (it.startsWith("/")) it else "/" + it }
                str(d, "host")?.let { result["host"] = it }
                reject(d, "hostList", "serviceName", "headerType", "authority", "mode",
                    "maxEarlyData", "earlyDataHeaderName", "seed")
            }
            "quic" -> reject(d, "host", "hostList", "path", "serviceName", "headerType",
                "authority", "mode", "maxEarlyData", "earlyDataHeaderName", "seed")
        }
        return result
    }

    private fun renderMultiplex(d: Map<String, Any?>, protocol: String): Map<String, Any?>? {
        val raw = d["multiplex"] ?: return null
        if (protocol == "hysteria2") throw ConversionException("UNSUPPORTED_FEATURE", "multiplex")
        val mux = raw as? Map<*, *> ?: throw ConversionException("INVALID_CONFIG", "multiplex")
        val unknownMuxKey = mux.keys.firstOrNull {
            it !in setOf("enabled", "protocol", "max_connections", "min_streams", "max_streams", "padding", "brutal")
        }
        if (unknownMuxKey != null) throw ConversionException("UNSUPPORTED_FEATURE", "multiplex." + unknownMuxKey)
        val enabled = mux["enabled"] as? Boolean
            ?: throw ConversionException("INVALID_CONFIG", "multiplex.enabled")
        if (!enabled) {
            if (mux.keys.any { it != "enabled" })
                throw ConversionException("INVALID_CONFIG", "disabled_multiplex_has_options")
            return null
        }
        val result = linkedMapOf<String, Any?>("enabled" to true)
        val type = mux["protocol"] as? String
            ?: throw ConversionException("INVALID_CONFIG", "multiplex.protocol")
        if (type !in setOf("h2mux", "smux", "yamux")) throw ConversionException("UNSUPPORTED_FEATURE", "multiplex.protocol")
        result["protocol"] = type
        fun muxInt(key: String): Int? {
            val value = mux[key] ?: return null
            val parsed = when (value) {
                is Int -> value
                is Long -> value.toInt()
                is Number -> value.toInt()
                is String -> value.toIntOrNull()
                else -> null
            } ?: throw ConversionException("INVALID_CONFIG", "multiplex." + key)
            if (parsed <= 0) throw ConversionException("INVALID_CONFIG", "multiplex." + key)
            return parsed
        }
        val maxConnections = muxInt("max_connections")
        val minStreams = muxInt("min_streams")
        val maxStreams = muxInt("max_streams")
        if (maxStreams != null && (maxConnections != null || minStreams != null))
            throw ConversionException("INVALID_CONFIG", "multiplex_limits_conflict")
        maxConnections?.let { result["max_connections"] = it }
        minStreams?.let { result["min_streams"] = it }
        maxStreams?.let { result["max_streams"] = it }
        val padding = mux["padding"]
        if (padding != null) {
            if (padding !is Boolean) throw ConversionException("INVALID_CONFIG", "multiplex.padding")
            result["padding"] = padding
        }
        val brutal = mux["brutal"]
        if (brutal != null) {
            val b = brutal as? Map<*, *> ?: throw ConversionException("INVALID_CONFIG", "multiplex.brutal")
            val unknownBrutalKey = b.keys.firstOrNull { it !in setOf("enabled", "up_mbps", "down_mbps") }
            if (unknownBrutalKey != null) throw ConversionException("UNSUPPORTED_FEATURE", "multiplex.brutal." + unknownBrutalKey)
            if (b["enabled"] != null && b["enabled"] != true)
                throw ConversionException("INVALID_CONFIG", "multiplex.brutal.enabled")
            fun brutalInt(key: String): Int {
                val value = b[key]
                return when (value) {
                    is Number -> value.toInt()
                    is String -> value.toIntOrNull()
                    else -> null
                } ?: throw ConversionException("INVALID_CONFIG", "multiplex.brutal." + key)
            }
            val up = brutalInt("up_mbps")
            val down = brutalInt("down_mbps")
            if (up <= 0 || down <= 0) throw ConversionException("INVALID_CONFIG", "multiplex.brutal")
            result["brutal"] = mapOf("enabled" to true, "up_mbps" to up, "down_mbps" to down)
        }
        return result
    }


    /**
     * Render a production VPN config. Unlike renderConfig(), this replaces
     * Probe's loopback SOCKS inbound with a TUN inbound. The Android host
     * supplies the already-established VpnService TUN fd through PlatformInterface.
     */
    fun renderVpnConfig(
        descriptors: List<Map<String, Any?>>,
        mtu: Int = 1300
    ): Map<String, Any?> {
        if (descriptors.isEmpty()) throw ConversionException("INVALID_CONFIG", "outbounds")
        if (mtu !in 576..9000) throw ConversionException("INVALID_CONFIG", "mtu")

        val tags = descriptors.indices.map { "gm-node-$it" }
        val nodeOutbounds = descriptors.mapIndexed { index, descriptor ->
            renderOutbound(descriptor).toMutableMap().apply { put("tag", tags[index]) }
        }
        val selector = linkedMapOf<String, Any?>(
            "type" to "selector",
            "tag" to "proxy",
            "outbounds" to tags,
            "default" to tags.first()
        )
        val tunInbound = linkedMapOf<String, Any?>(
            "type" to "tun",
            "tag" to "tun-in",
            "address" to listOf("10.0.0.1/30", "fd00:676f:6174::1/126"),
            "mtu" to mtu,
            // GoatVpnService already owns the Android routes and per-app policy.
            // libbox receives a duplicate of that TUN descriptor via Binder.
            "auto_route" to false,
            "strict_route" to false,
            "stack" to "system"
        )
        return linkedMapOf(
            "log" to mapOf("disabled" to false, "level" to "info", "timestamp" to true),
            "dns" to mapOf(
                "servers" to listOf(
                    mapOf(
                        "type" to "local",
                        "tag" to "goat-bootstrap-dns",
                        "prefer_go" to true
                    ),
                    mapOf(
                        "type" to "https",
                        "tag" to "goat-remote-dns",
                        "server" to "1.1.1.1",
                        "server_port" to 443,
                        "path" to "/dns-query",
                        "tls" to mapOf("enabled" to true, "server_name" to "cloudflare-dns.com"),
                        "detour" to "proxy"
                    )
                ),
                "final" to "goat-remote-dns"
            ),
            "inbounds" to listOf(tunInbound),
            "outbounds" to listOf(selector) + nodeOutbounds + listOf(mapOf("type" to "direct", "tag" to "direct")),
            "route" to mapOf(
                "rules" to listOf(mapOf("protocol" to "dns", "action" to "hijack-dns")),
                "final" to "proxy",
                "default_domain_resolver" to "goat-bootstrap-dns",
                "auto_detect_interface" to false
            )
        )
    }

    fun renderConfig(descriptor: Map<String, Any?>, listenPort: Int = 2080): Map<String, Any?> {
        if (listenPort !in 1..65535) throw ConversionException("INVALID_CONFIG", "listenPort")
        return mapOf(
            "log" to mapOf("disabled" to false, "level" to "warn", "timestamp" to true),
            "dns" to mapOf(
                "servers" to listOf(
                    mapOf("type" to "local", "tag" to "goat-bootstrap-dns", "prefer_go" to true),
                    mapOf(
                        "type" to "https", "tag" to "goat-remote-dns",
                        "server" to "1.1.1.1", "server_port" to 443, "path" to "/dns-query",
                        "tls" to mapOf("enabled" to true, "server_name" to "cloudflare-dns.com"),
                        "detour" to "proxy"
                    )
                ),
                "final" to "goat-remote-dns"
            ),
            "inbounds" to listOf(mapOf("type" to "socks", "tag" to "gm-local-socks",
                "listen" to "127.0.0.1", "listen_port" to listenPort)),
            "outbounds" to listOf(renderOutbound(descriptor), mapOf("type" to "direct", "tag" to "direct")),
            "route" to mapOf("final" to "proxy", "default_domain_resolver" to "goat-bootstrap-dns")
        )
    }
}
