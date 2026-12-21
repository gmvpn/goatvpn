package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Strict share-link parser for the sing-box 1.14.9 descriptor.
 *
 * Query names are normalized before lookup. Repeated list values are preserved;
 * conflicting repeated scalar values are rejected instead of silently overwritten.
 * Unsupported transports/features are rejected explicitly by the renderer.
 */
object ShareLinkParser {
    private class Query(raw: String?) {
        private val values = linkedMapOf<String, MutableList<String>>()

        init {
            if (!raw.isNullOrBlank()) {
                raw.split('&').forEach { item ->
                    if (item.isEmpty()) return@forEach
                    val split = item.indexOf('=')
                    val key = ShareLinkParser.canonical(ShareLinkParser.percentDecodeQuery(if (split < 0) item else item.substring(0, split)))
                    if (key.isBlank()) return@forEach
                    val value = ShareLinkParser.percentDecodeQuery(if (split < 0) "" else item.substring(split + 1))
                    values.getOrPut(key) { mutableListOf() }.add(value)
                }
            }
        }

        fun one(vararg names: String): String? {
            val found = names.asSequence().mapNotNull { values[ShareLinkParser.canonical(it)] }.flatten().toList()
            if (found.isEmpty()) return null
            val distinct = found.distinct()
            if (distinct.size > 1) throw ConversionException("INVALID_CONFIG", "conflicting_query_parameter")
            return distinct.first()
        }

        fun list(vararg names: String): List<String> =
            names.asSequence().mapNotNull { values[ShareLinkParser.canonical(it)] }.flatten()
                .flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }.toList()

        fun has(vararg names: String): Boolean = names.any { values.containsKey(ShareLinkParser.canonical(it)) }

        fun bool(vararg names: String): Boolean? = one(*names)?.let { ShareLinkParser.parseBoolean(it) }

        fun int(vararg names: String): Int? {
            val value = one(*names) ?: return null
            return value.toIntOrNull() ?: throw ConversionException("INVALID_CONFIG", ShareLinkParser.canonical(names.first()))
        }

        fun keys(): Set<String> = values.keys

        fun raw(vararg names: String): List<String> =
            names.asSequence().mapNotNull { values[ShareLinkParser.canonical(it)] }.flatten().toList()
    }

    fun parseSubscriptionDescriptors(rawText: String): List<Map<String, Any?>> {
        val lines = rawText.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        if (lines.isEmpty()) throw ConversionException("INVALID_SHARE_LINK", "emptySubscription")
        return lines.map { parseDescriptor(it) }
    }

    fun parseDescriptor(rawText: String): Map<String, Any?> {
        val lines = rawText.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        if (lines.size != 1) throw ConversionException("INVALID_SHARE_LINK", "linkCount")
        val link = lines.single()
        val uri = try { URI(link) } catch (_: Exception) {
            throw ConversionException("INVALID_SHARE_LINK", "uri")
        }
        val scheme = uri.scheme?.lowercase() ?: throw ConversionException("INVALID_SHARE_LINK", "scheme")
        val query = Query(uri.rawQuery)
        // Xray-compatible share links commonly include udp=1. Probe measures
        // TCP HTTP health and download traffic only; the flag does not alter
        // those checks, so validate it but do not leak it into the sing-box
        // outbound descriptor as an unsupported engine field.
        query.bool("udp")
        val descriptor = when (scheme) {
            "vless" -> parseVless(uri, query)
            "vmess" -> parseVmess(uri, query)
            "trojan" -> parseTrojan(uri, query)
            "ss" -> parseShadowsocks(uri, query)
            "hy2", "hysteria2" -> parseHysteria2(uri, query)
            else -> throw ConversionException("UNSUPPORTED_PROTOCOL", scheme)
        }
        validateQuery(query, if (scheme == "hy2") "hysteria2" else scheme,
            descriptor["transport"]?.toString() ?: "tcp")
        return descriptor
    }

    private fun validateQuery(q: Query, protocol: String, transport: String) {
        val common = if (protocol == "ss") emptySet() else setOf("security", "sni", "servername", "hostname",
            "fp", "fingerprint", "alpn", "insecure", "allowinsecure", "disablesni", "nosni",
            "minversion", "maxversion", "ech", "fragment", "fragmentfallbackdelay", "fgsleep")
        val transportKeys = if (protocol == "hysteria2" || protocol == "ss") emptySet() else {
            val base = setOf("net", "network", "type")
            base + when (transport) {
                "ws" -> setOf("path", "host", "wshost", "ed", "maxearlydata", "eh", "earlydataheadername")
                "http" -> setOf("path", "host", "headertype", "header", "httpmethod")
                "httpupgrade" -> setOf("path", "host")
                "grpc" -> setOf("path", "servicename", "authority", "mode")
                "tcp" -> setOf("headertype", "header")
                else -> emptySet()
            }
        }
        val protocolKeys = when (protocol) {
            "vless" -> setOf("encryption", "flow", "pbk", "publickey", "sid", "shortid", "spx", "spiderx",
                "packetencoding", "muxtype", "muxmaxc", "mux", "muxsmax", "muxpad", "muxup", "muxdown")
            "vmess" -> setOf("encryption", "scy", "cipher", "aid", "alterid", "tls", "globalpadding",
                "authenticatedlength", "packetencoding", "muxtype", "muxmaxc", "mux", "muxsmax",
                "muxpad", "muxup", "muxdown")
            "trojan" -> setOf("muxtype", "muxmaxc", "mux", "muxsmax", "muxpad", "muxup", "muxdown")
            "ss" -> setOf("plugin", "pluginopts", "pluginoptions", "muxtype", "muxmaxc",
                "mux", "muxsmax", "muxpad", "muxup", "muxdown")
            "hysteria2", "hy2" -> setOf("auth", "obfs", "obfspassword", "up", "upmbps", "down",
                "downmbps", "pinsha256", "pcs", "vcn", "serverports", "mport", "hopinterval",
                "obfsminpacketsize", "obfsmaxpacketsize")
            else -> emptySet()
        }
        val allowed = common + transportKeys + protocolKeys + setOf("udp")
        q.keys().firstOrNull { it !in allowed }?.let {
            throw ConversionException("UNSUPPORTED_FEATURE", it)
        }
    }

    private fun parseVless(uri: URI, q: Query): Map<String, Any?> {
        val (host, port) = endpoint(uri, 443)
        val d = base("vless", host, port)
        d["uuid"] = requiredUserInfo(uri)
        val encryption = q.one("encryption")?.lowercase()
        if (!encryption.isNullOrBlank() && encryption != "none") {
            throw ConversionException("UNSUPPORTED_FEATURE", "encryption")
        }
        q.one("flow")?.takeIf { it.isNotBlank() }?.let { d["flow"] = it }
        addTls(d, q, "none", host, true)
        addTransport(d, q)
        d["packetEncoding"] = q.one("packetencoding", "packetEncoding") ?: "xudp"
        addMultiplex(d, q)
        return d
    }

    private fun parseVmess(uri: URI, q: Query): Map<String, Any?> {
        if (uri.rawUserInfo.isNullOrBlank()) {
            val payload = uri.rawSchemeSpecificPart.removePrefix("//").substringBefore('#')
            val jsonText = decodeBase64(percentDecode(payload))
                ?: throw ConversionException("INVALID_SHARE_LINK", "vmess_base64")
            val json = try {
                JSONObject(jsonText)
            } catch (_: Exception) {
                throw ConversionException("INVALID_SHARE_LINK", "vmess_json")
            }
            val allowedFields = setOf(
                "v", "ps", "remark", "remarks", "name", "add", "port", "id", "aid", "scy",
                "net", "type", "host", "path", "tls", "security", "sni", "alpn", "fp",
                "fingerprint", "allowInsecure", "insecure", "encryption", "packetEncoding",
                "globalPadding", "authenticatedLength", "serviceName", "headerType", "udp"
            )
            val unknownField = json.keys().asSequence().firstOrNull { it !in allowedFields }
            if (unknownField != null) {
                throw ConversionException("UNSUPPORTED_FEATURE", "vmess.$unknownField")
            }
            val host = json.optString("add").takeIf { it.isNotBlank() }
                ?: throw ConversionException("INVALID_SHARE_LINK", "vmess_server")
            val port = json.optString("port").toIntOrNull()
                ?: throw ConversionException("INVALID_CONFIG", "port")
            val uuid = json.optString("id").takeIf { it.isNotBlank() }
                ?: throw ConversionException("INVALID_SHARE_LINK", "vmess_uuid")
            val queryValues = linkedMapOf<String, String>()
            fun copyField(source: String, target: String = source) {
                if (!json.has(source) || json.isNull(source)) return
                val value = json.opt(source)
                val encoded = when (value) {
                    is JSONArray -> (0 until value.length()).joinToString(",") { value.optString(it) }
                    is Boolean -> value.toString()
                    else -> value?.toString().orEmpty()
                }
                if (encoded.isNotBlank()) queryValues[target] = encoded
            }
            listOf(
                "aid", "scy", "net", "type", "host", "path", "sni", "alpn",
                "security", "encryption", "packetEncoding", "globalPadding",
                "authenticatedLength", "serviceName", "headerType", "udp"
            ).forEach { copyField(it) }
            copyField("fp", "fp")
            copyField("fingerprint", "fingerprint")
            copyField("insecure", "insecure")
            copyField("allowInsecure", "insecure")
            val tlsValue = json.optString("tls").lowercase()
            when (tlsValue) {
                "tls" -> queryValues["tls"] = "tls"
                "none", "" -> if (json.has("tls")) queryValues["tls"] = "none"
                "reality" -> queryValues["security"] = "reality"
                else -> throw ConversionException("UNSUPPORTED_FEATURE", "vmess.tls")
            }
            val vmessQuery = Query(
                queryValues.entries.joinToString("&") { (key, value) ->
                    URLEncoder.encode(key, StandardCharsets.UTF_8.name()) + "=" +
                        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
                }
            )
            return parseVmessFields(host, port, uuid, vmessQuery)
        }
        val (host, port) = endpoint(uri, 443)
        return parseVmessFields(host, port, requiredUserInfo(uri), q)
    }

    private fun parseVmessFields(
        host: String,
        port: Int,
        uuid: String,
        q: Query
    ): Map<String, Any?> {
        val d = base("vmess", host, port)
        d["uuid"] = uuid
        val alterId = q.int("aid", "alterId") ?: 0
        if (alterId < 0) throw ConversionException("INVALID_CONFIG", "alterId")
        d["alterId"] = alterId
        val rawSecurity = q.one("security")?.lowercase()
        val explicitTls = q.bool("tls")
        if ((rawSecurity == "none" && explicitTls == true) ||
            (rawSecurity == "tls" && explicitTls == false))
            throw ConversionException("INVALID_CONFIG", "conflicting_tls_settings")
        val explicitCipher = q.one("encryption", "scy", "cipher")
        if (rawSecurity !in setOf("tls", "reality", "none", null) &&
            explicitCipher != null && explicitCipher != rawSecurity)
            throw ConversionException("INVALID_CONFIG", "conflicting_vmess_cipher")
        val cipher = explicitCipher
            ?: if (rawSecurity !in setOf("tls", "reality", "none", null)) rawSecurity else "auto"
        d["cipher"] = cipher?.lowercase() ?: "auto"
        val tlsSecurity = when {
            rawSecurity in setOf("tls", "reality", "none") -> rawSecurity ?: "none"
            explicitTls == true || q.one("tls")?.equals("tls", true) == true -> "tls"
            else -> "none"
        }
        addTls(d, q, tlsSecurity, host, false, tlsSecurity)
        addTransport(d, q)
        d["packetEncoding"] = q.one("packetencoding") ?: "xudp"
        d["globalPadding"] = q.bool("globalpadding") ?: false
        d["authenticatedLength"] = q.bool("authenticatedlength") ?: true
        addMultiplex(d, q)
        return d
    }

    private fun parseTrojan(uri: URI, q: Query): Map<String, Any?> {
        val (host, port) = endpoint(uri, 443)
        val d = base("trojan", host, port)
        d["password"] = requiredUserInfo(uri)
        if (q.one("security")?.lowercase() in setOf("none", "auto"))
            throw ConversionException("INVALID_CONFIG", "tls_required")
        addTls(d, q, "tls", host, false)
        addTransport(d, q)
        addMultiplex(d, q)
        return d
    }

    private fun parseHysteria2(uri: URI, q: Query): Map<String, Any?> {
        val (host, port) = endpoint(uri, 443)
        val d = base("hysteria2", host, port)
        val requestedSecurity = q.one("security")?.lowercase()
        if (requestedSecurity != null && requestedSecurity != "tls")
            throw ConversionException("UNSUPPORTED_FEATURE", "security")
        val userInfo = uri.rawUserInfo?.let { percentDecode(it) }.orEmpty()
        val normalizedUserAuth = if (userInfo.isBlank()) null else {
            if (userInfo.contains(':')) userInfo else {
                val decoded = decodeBase64(userInfo)
                val parts = decoded?.split(':')
                if (parts != null && parts.size == 2) parts.joinToString(":") else userInfo
            }
        }
        val queryAuth = q.one("auth")?.takeIf { it.isNotBlank() }
        if (normalizedUserAuth != null && queryAuth != null && normalizedUserAuth != queryAuth)
            throw ConversionException("INVALID_CONFIG", "conflicting_hysteria2_auth")
        val auth = normalizedUserAuth ?: queryAuth
            ?: throw ConversionException("INVALID_SHARE_LINK", "userinfo")
        // Hysteria2 userpass is represented to sing-box as "username:password".
        d["auth"] = auth
        d["security"] = "tls"
        val sni = (q.one("sni") ?: q.one("hostname") ?: q.one("serverName"))?.takeIf { it.isNotBlank() }
        if (sni != null) d["sni"] = sni
        if (q.bool("disableSni", "noSni") == true || (sni != null && isIpLiteral(sni))) d["disableSni"] = true
        q.one("fp", "fingerprint")?.takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
        q.list("alpn").takeIf { it.isNotEmpty() }?.let { alpn ->
            val transportHint = (q.one("net", "network") ?: q.one("type") ?: "").lowercase()
            d["alpn"] = if (transportHint in setOf("ws", "httpupgrade", "grpc", "h2"))
                listOf("h2", "http/1.1") else alpn
        }
        if (q.bool("insecure", "allowInsecure") == true) d["insecure"] = true
        q.one("obfs")?.takeIf { it.isNotBlank() }?.let { d["obfs"] = it.lowercase() }
        q.one("obfs-password", "obfsPassword")?.takeIf { it.isNotBlank() }?.let { d["obfsPassword"] = it }
        q.int("obfsMinPacketSize")?.let { d["obfsMinPacketSize"] = it }
        q.int("obfsMaxPacketSize")?.let { d["obfsMaxPacketSize"] = it }
        q.one("up", "upMbps")?.takeIf { it.isNotBlank() }?.let { d["up"] = it }
        q.one("down", "downMbps")?.takeIf { it.isNotBlank() }?.let { d["down"] = it }
        q.one("pinSHA256", "pcs")?.takeIf { it.isNotBlank() }?.let { d["pinSHA256"] = it }
        q.one("vcn")?.takeIf { it.isNotBlank() }?.let { d["verifyPeerCertificateByName"] = it }
        q.one("ech")?.takeIf { it.isNotBlank() && !it.equals("0", true) && !it.equals("false", true) }?.let { d["ech"] = it }
        if (q.bool("fragment") == true) d["fragment"] = true
        q.one("fragmentFallbackDelay", "fgsleep")?.takeIf { it.isNotBlank() }?.let { d["fragmentFallbackDelay"] = it }
        q.one("serverPorts", "mport")?.takeIf { it.isNotBlank() }?.let { d["serverPorts"] = it.split(',').map(String::trim) }
        q.one("hopInterval")?.takeIf { it.isNotBlank() }?.let { d["hopInterval"] = it }
        if (q.bool("disableSni", "noSni") == true) d["disableSni"] = true
        q.one("minVersion")?.takeIf { it.isNotBlank() }?.let { d["minVersion"] = it }
        q.one("maxVersion")?.takeIf { it.isNotBlank() }?.let { d["maxVersion"] = it }
        return d
    }

    private fun parseShadowsocks(uri: URI, q: Query): Map<String, Any?> {
        var host: String? = uri.host?.removeSurrounding("[", "]")
        var port = uri.port
        var auth: String? = uri.rawUserInfo?.let { percentDecode(it) }

        // Legacy SIP002 form is ss://BASE64(method:password@host:port).
        // java.net.URI may parse that Base64 token as a hostname, so host is
        // non-empty even though credentials and endpoint are still encoded.
        if (host.isNullOrBlank() || (auth.isNullOrBlank() && port == -1)) {
            val rawPayload = if (host.isNullOrBlank()) {
                uri.rawSchemeSpecificPart.substringBefore('#').substringBefore('?').removePrefix("//")
            } else {
                uri.rawAuthority?.substringBefore('#') ?: host.orEmpty()
            }
            val payload = percentDecode(rawPayload).trim()
            val decoded = decodeBase64(payload)
                ?: throw ConversionException("INVALID_SHARE_LINK", "shadowsocks")
            val at = decoded.lastIndexOf('@')
            if (at <= 0) throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.userinfo")
            auth = decoded.substring(0, at).trim()
            val endpoint = parseAuthority(decoded.substring(at + 1).trim(), 443)
            host = endpoint.first
            port = endpoint.second
        } else if (auth.isNullOrBlank()) {
            throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.userinfo")
        }

        val rawAuth = auth ?: throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.credentials")
        val decodedAuth = decodeBase64(rawAuth)?.takeIf { it.contains(':') } ?: rawAuth
        val separator = decodedAuth.indexOf(':')
        val method: String
        val password: String
        when {
            separator > 0 && separator < decodedAuth.lastIndex -> {
                method = decodedAuth.substring(0, separator)
                password = decodedAuth.substring(separator + 1)
            }
            separator < 0 -> {
                // SIP002 also permits password-only links; Hiddify maps these to method=none.
                method = "none"
                password = rawAuth
            }
            separator > 0 && decodedAuth.substring(0, separator).equals("none", true) -> {
                method = "none"
                password = decodedAuth.substring(0, separator)
            }
            else -> throw ConversionException("INVALID_SHARE_LINK", "shadowsocks.credentials")
        }
        val d = base("shadowsocks", host!!, if (port == -1) 443 else port)
        d["method"] = method
        d["password"] = password
        val pluginValue = q.one("plugin")
        val separatePluginOptions = q.one("pluginopts", "pluginOptions")
        if (!pluginValue.isNullOrBlank()) {
            val parts = pluginValue.split(';', limit = 2)
            d["plugin"] = parts[0]
            val embeddedOptions = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
            if (embeddedOptions != null && !separatePluginOptions.isNullOrBlank() &&
                embeddedOptions != separatePluginOptions)
                throw ConversionException("INVALID_CONFIG", "conflicting_plugin_options")
            val options = embeddedOptions ?: separatePluginOptions.orEmpty()
            if (options.isNotBlank()) d["pluginOptions"] = options
        } else if (!separatePluginOptions.isNullOrBlank()) {
            throw ConversionException("INVALID_CONFIG", "pluginOptions")
        }
        addMultiplex(d, q)
        return d
    }

    private fun addTls(
        d: MutableMap<String, Any?>,
        q: Query,
        defaultSecurity: String,
        server: String,
        realityAllowed: Boolean,
        securityOverride: String? = null
    ) {
        val security = (securityOverride ?: q.one("security")?.lowercase() ?: defaultSecurity).ifBlank { defaultSecurity }
        when (security) {
            "", "none", "auto" -> {
                val hasTlsParameters =
                    !q.one("sni", "serverName", "hostname").isNullOrBlank() ||
                    !q.one("fp", "fingerprint").isNullOrBlank() ||
                    q.list("alpn").isNotEmpty() ||
                    q.bool("insecure", "allowInsecure") == true ||
                    q.bool("disableSni", "noSni") == true ||
                    !q.one("minVersion").isNullOrBlank() ||
                    !q.one("maxVersion").isNullOrBlank() ||
                    !q.one("fragmentFallbackDelay", "fgsleep").isNullOrBlank() ||
                    q.one("ech")?.let { it != "0" && !it.equals("false", true) } == true ||
                    q.bool("fragment") == true ||
                    !q.one("pbk", "publicKey", "sid", "shortId", "spx", "spiderX").isNullOrBlank()
                if (hasTlsParameters) throw ConversionException("INVALID_CONFIG", "tls_parameters_without_tls")
                return
            }
            "tls" -> d["security"] = "tls"
            "reality" -> {
                if (!realityAllowed) throw ConversionException("UNSUPPORTED_FEATURE", "reality")
                d["security"] = "reality"
            }
            else -> throw ConversionException("UNSUPPORTED_FEATURE", "security")
        }
        q.one("sni", "serverName", "hostname")?.takeIf { it.isNotBlank() }?.let { d["sni"] = it }
            ?: run { d["sni"] = server }
        q.one("fp", "fingerprint")?.takeIf { it.isNotBlank() }?.let { d["fingerprint"] = it }
        q.list("alpn").takeIf { it.isNotEmpty() }?.let { alpn ->
            val transportHint = (q.one("net", "network") ?: q.one("type") ?: "").lowercase()
            d["alpn"] = if (transportHint in setOf("ws", "httpupgrade", "grpc", "h2"))
                listOf("h2", "http/1.1") else alpn
        }
        if (q.bool("insecure", "allowInsecure") == true) d["insecure"] = true
        if (q.bool("disableSni", "noSni") == true) d["disableSni"] = true
        q.one("minVersion")?.takeIf { it.isNotBlank() }?.let { d["minVersion"] = it }
        q.one("maxVersion")?.takeIf { it.isNotBlank() }?.let { d["maxVersion"] = it }
        q.one("ech")?.takeIf { it.isNotBlank() && !it.equals("0", true) && !it.equals("false", true) }?.let { d["ech"] = it }
        if (q.bool("fragment") == true) d["fragment"] = true
        q.one("fragmentFallbackDelay", "fgsleep")?.takeIf { it.isNotBlank() }?.let { d["fragmentFallbackDelay"] = it }
        if (security == "reality") {
            q.one("pbk", "publicKey")?.takeIf { it.isNotBlank() }?.let { d["publicKey"] = it }
            q.one("sid", "shortId")?.let { d["shortId"] = it }
            q.one("spx", "spiderX")?.takeIf { it.isNotBlank() }?.let { d["spiderX"] = it }
        }
    }

    private fun addTransport(d: MutableMap<String, Any?>, q: Query) {
        val network = (q.one("net", "network") ?: q.one("type") ?: "tcp").lowercase()
        val type = q.one("type")?.lowercase()
        val headerType = q.one("headerType", "header")?.lowercase()
        if (type != null) {
            val compatible = when (network) {
                "tcp", "raw", "none" -> type in setOf("tcp", "raw", "none", "http")
                "ws", "websocket" -> type in setOf("none", "ws", "websocket")
                "grpc" -> type in setOf("none", "grpc")
                "http", "h2" -> type in setOf("none", "http", "h2")
                "httpupgrade" -> type in setOf("none", "httpupgrade")
                "quic" -> type in setOf("none", "quic")
                else -> type == network
            }
            if (!compatible) throw ConversionException("INVALID_CONFIG", "conflicting_transport")
        }
        val raw = if ((type == "http" || headerType == "http") && network in setOf("", "tcp", "raw")) "http" else network
        val transport = when (raw) {
            "", "tcp", "raw", "none" -> "tcp"
            "ws", "websocket" -> "ws"
            "grpc", "http", "httpupgrade", "quic" -> raw
            "h2" -> "http"
            else -> throw ConversionException("UNSUPPORTED_FEATURE", "transport")
        }
        if (transport == "http" && !headerType.isNullOrBlank() && headerType !in setOf("http", "none"))
            throw ConversionException("UNSUPPORTED_FEATURE", "headerType")
        d["transport"] = transport
        when (transport) {
            "ws" -> {
                val path = q.one("path").orEmpty()
                val parsedPath = parsePathAndEarlyData(path, q)
                val earlyData = parsedPath.second
                if (earlyData != null && earlyData < 0)
                    throw ConversionException("INVALID_CONFIG", "maxEarlyData")
                val earlyHeader = q.one("eh", "earlyDataHeaderName")
                if (path.isBlank() && ((earlyData ?: 0) > 0 || !earlyHeader.isNullOrBlank()))
                    throw ConversionException("INVALID_CONFIG", "websocket_early_data_requires_path")
                if (parsedPath.first.isNotBlank()) {
                    d["path"] = parsedPath.first
                    earlyData?.takeIf { it > 0 }?.let { d["maxEarlyData"] = it }
                    d["earlyDataHeaderName"] = earlyHeader?.takeIf { it.isNotBlank() }
                        ?: "Sec-WebSocket-Protocol"
                }
                q.one("host", "wshost")?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
            }
            "http" -> {
                q.one("path")?.takeIf { it.isNotBlank() }?.let { d["path"] = it }
                q.list("host").takeIf { it.isNotEmpty() }?.let { d["hostList"] = it }
                val method = q.one("httpMethod")
                if (!method.isNullOrBlank()) d["httpMethod"] = method
                else {
                    val shouldUseGet = if (d["protocol"] == "vmess")
                        q.one("security")?.lowercase() != "tls"
                    else d["security"] != "tls"
                    if (shouldUseGet) d["httpMethod"] = "GET"
                }
            }
            "httpupgrade" -> {
                q.one("path")?.takeIf { it.isNotBlank() }?.let { d["path"] = it }
                q.one("host")?.takeIf { it.isNotBlank() }?.let { d["host"] = it }
            }
            "grpc" -> {
                val serviceName = q.one("serviceName", "service_name")?.takeIf { it.isNotBlank() }
                val pathServiceName = q.one("path")?.takeIf { it.isNotBlank() }
                if (serviceName != null && pathServiceName != null && serviceName != pathServiceName)
                    throw ConversionException("INVALID_CONFIG", "conflicting_grpc_service_name")
                (serviceName ?: pathServiceName)?.let { d["serviceName"] = it }
                q.one("authority")?.takeIf { it.isNotBlank() }?.let { d["authority"] = it }
                q.one("mode")?.takeIf { it.isNotBlank() }?.let { d["mode"] = it }
            }
            "tcp" -> {
                if (headerType.isNullOrBlank() || headerType == "none") Unit
                else throw ConversionException("UNSUPPORTED_FEATURE", "headerType")
            }
        }
    }

    private fun parsePathAndEarlyData(path: String, q: Query): Pair<String, Int?> {
        if (path.isBlank()) return "" to q.int("ed", "maxEarlyData")
        val uri = try { URI(path) } catch (_: Exception) { return path to q.int("ed", "maxEarlyData") }
        val pathQuery = Query(uri.rawQuery)
        val early = q.int("ed", "maxEarlyData") ?: pathQuery.int("ed")
        val remaining = uri.rawQuery?.split('&')?.filterNot { it.substringBefore('=').equals("ed", true) }
            ?.filter { it.isNotBlank() }?.joinToString("&")
        val normalized = buildString {
            append(uri.rawPath.ifBlank { "/" })
            if (!remaining.isNullOrBlank()) append("?").append(remaining)
        }
        return normalized to early
    }

    private fun addMultiplex(d: MutableMap<String, Any?>, q: Query) {
        val type = q.one("muxtype")?.takeIf { it.isNotBlank() }
        val hasOtherMuxOptions = q.has("muxmaxc", "mux", "muxsmax", "muxpad", "muxup", "muxdown")
        if (type == null) {
            if (hasOtherMuxOptions) throw ConversionException("INVALID_CONFIG", "muxtype")
            return
        }
        if (type !in setOf("h2mux", "smux", "yamux")) throw ConversionException("UNSUPPORTED_FEATURE", "muxtype")
        val mux = linkedMapOf<String, Any?>("enabled" to true, "protocol" to type)
        q.int("muxmaxc")?.let { mux["max_connections"] = it }
        q.int("mux")?.let { mux["min_streams"] = it }
        q.int("muxsmax")?.let { mux["max_streams"] = it }
        q.bool("muxpad")?.let { mux["padding"] = it }
        val up = q.int("muxup")
        val down = q.int("muxdown")
        if (up != null || down != null) {
            if (up == null || down == null || up <= 0 || down <= 0)
                throw ConversionException("INVALID_CONFIG", "multiplex_brutal")
            mux["brutal"] = mapOf("enabled" to true, "up_mbps" to up, "down_mbps" to down)
        }
        d["multiplex"] = mux
    }

    private fun endpoint(uri: URI, defaultPort: Int): Pair<String, Int> {
        val authority = uri.rawAuthority?.substringAfterLast('@')
            ?: throw ConversionException("INVALID_SHARE_LINK", "authority")
        return parseAuthority(authority, defaultPort)
    }

    private fun parseAuthority(authority: String, defaultPort: Int): Pair<String, Int> {
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            if (end <= 1) throw ConversionException("INVALID_SHARE_LINK", "authority")
            val host = authority.substring(1, end)
            val suffix = authority.substring(end + 1)
            val port = if (suffix.isBlank()) defaultPort else {
                if (!suffix.startsWith(":")) throw ConversionException("INVALID_SHARE_LINK", "authority")
                suffix.substring(1).toIntOrNull() ?: throw ConversionException("INVALID_CONFIG", "port")
            }
            if (port !in 1..65535) throw ConversionException("INVALID_CONFIG", "port")
            return host to port
        }
        val separator = authority.lastIndexOf(':')
        if (separator < 0) return authority to defaultPort
        if (authority.indexOf(':') != separator) throw ConversionException("INVALID_SHARE_LINK", "ipv6_brackets")
        val host = authority.substring(0, separator)
        val port = authority.substring(separator + 1).toIntOrNull()
            ?: throw ConversionException("INVALID_CONFIG", "port")
        if (host.isBlank() || port !in 1..65535) throw ConversionException("INVALID_CONFIG", "endpoint")
        return host to port
    }

    private fun requiredUserInfo(uri: URI): String {
        val raw = uri.rawUserInfo?.let { percentDecode(it) }?.takeIf { it.isNotBlank() }
            ?: throw ConversionException("INVALID_SHARE_LINK", "userinfo")
        if (raw.contains(':')) return raw
        val decoded = decodeBase64(raw)
        val parts = decoded?.split(':')
        return if (parts != null && parts.size == 2) parts[0] else raw
    }

    private fun base(protocol: String, host: String, port: Int): MutableMap<String, Any?> {
        if (host.isBlank()) throw ConversionException("INVALID_CONFIG", "server")
        if (port !in 1..65535) throw ConversionException("INVALID_CONFIG", "port")
        return linkedMapOf("schemaVersion" to 1, "protocol" to protocol, "server" to host, "port" to port)
    }

    private fun isIpLiteral(value: String): Boolean {
        val host = value.substringBefore('%')
        if (host.contains(':')) return host.matches(Regex("^[0-9a-fA-F:.]+$"))
        val parts = host.split('.')
        return parts.size == 4 && parts.all { it.toIntOrNull()?.let { octet -> octet in 0..255 } == true }
    }

    private fun canonical(value: String): String =
        value.trim().lowercase().replace("_", "").replace("-", "")

    private fun percentDecode(value: String): String = try {
        URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    } catch (_: Exception) { value }

    private fun percentDecodeQuery(value: String): String = try {
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    } catch (_: Exception) { value }

    private fun parseBoolean(value: String): Boolean = when (value.trim().lowercase()) {
        "1", "true", "yes", "on", "tls" -> true
        "0", "false", "no", "off", "none", "" -> false
        else -> throw ConversionException("INVALID_CONFIG", "boolean_parameter")
    }

    private fun decodeBase64(value: String): String? {
        val normalized = value.trim().replace('-', '+').replace('_', '/')
        if (normalized.isEmpty()) return null
        val compact = normalized.filterNot(Char::isWhitespace)
        val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
        val decoded = sequenceOf(
            { Base64.getDecoder().decode(padded) },
            { Base64.getUrlDecoder().decode(compact) },
            { Base64.getMimeDecoder().decode(compact) }
        ).firstNotNullOfOrNull { decoder -> runCatching { decoder() }.getOrNull() } ?: return null
        return runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(decoded)).toString()
        }.getOrNull()
    }
}
