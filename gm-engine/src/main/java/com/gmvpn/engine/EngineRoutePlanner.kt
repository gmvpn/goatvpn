package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Pure, deterministic engine selection. This class never loads either native
 * runtime. It is safe to use from the app/coordinator process.
 *
 * sing-box is always evaluated first. Xray is selected only when the input is
 * an Xray-native document or the sing-box adapter cannot represent the link.
 * A native sing-box runtime failure is deliberately NOT a reason to retry in
 * Xray: doing so can hide broken credentials, network outages and core bugs.
 */
object EngineRoutePlanner {
    enum class Engine { HIDDIFY, SING_BOX, XRAY }
    enum class InputFormat { SHARE_LINK, SING_BOX_JSON, XRAY_JSON, OUTBOUND_ARRAY }

    data class AdapterRejection(
        val protocol: String,
        val stage: String,
        val exceptionType: String,
        val code: String? = null,
        val field: String? = null
    )

    data class RoutePlan(
        val engine: Engine,
        val format: InputFormat,
        val protocol: String,
        val reason: String,
        val singBoxFallbackEligible: Boolean,
        val adapterRejections: List<AdapterRejection> = emptyList()
    )

    class RouteException(val code: String, message: String) : IllegalArgumentException(message)

    private val singBoxShareSchemes = setOf("vless", "vmess", "trojan", "ss", "hy2", "hysteria2")

    fun plan(rawInput: String): RoutePlan {
        val normalized = SubscriptionTextNormalizer.decode(rawInput).trim()
        if (normalized.isEmpty()) throw RouteException("EMPTY_INPUT", "Configuration is empty")

        // wg-quick begins with "[Interface]", which JSONTokener can mistake
        // for a JSON array prefix. Detect this format before attempting JSON.
        if (normalized.lineSequence().any { it.trim().equals("[Interface]", ignoreCase = true) }) {
            val wireGuardConfig = WireGuardConfigParser.parse(normalized)
                ?: throw RouteException("INVALID_WIREGUARD_CONFIG", "WireGuard Interface section was detected but could not be parsed")
            return planJson(JSONTokener(wireGuardConfig).nextValue())
                .copy(reason = "WIREGUARD_TO_SING_BOX")
        }

        val json = runCatching { JSONTokener(normalized).nextValue() }.getOrNull()
        if (json is JSONObject || json is JSONArray) return planJson(json)

        // Plain Shadowsocks links follow the same sing-box-first policy as
        // other supported share links. Xray is selected only when the
        // sing-box adapter/capability check rejects the representation.
        runCatching { SingBoxSubscriptionAdapter.parse(normalized) }.getOrNull()?.let {
            return planJson(JSONTokener(it).nextValue()).copy(reason = "SING_BOX_SUBSCRIPTION_ADAPTER")
        }

        // Structured formats and extended protocol URIs are parsed by the
        // same adapters used by the app's production config renderer.
        runCatching { ClashYamlParser.parse(normalized) }.getOrNull()?.let {
            return planJson(JSONTokener(it).nextValue()).copy(reason = "CLASH_YAML_TO_SING_BOX")
        }
        runCatching { ExtendedXrayUriParser.parse(normalized) }.getOrNull()?.let {
            return planJson(JSONTokener(it).nextValue()).copy(reason = "XRAY_MASQUE_AUXILIARY")
        }
        // Raw share links must be accepted by the same complete subscription
        // adapter used by VPN startup. Do not let the extended URI parser
        // independently rescue a link/subscription after that production
        // adapter rejected it; that would create a test/connect mismatch.

        val lines = normalized.replace("\r\n", "\n").lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
            .toList()
        if (lines.isEmpty()) throw RouteException("EMPTY_INPUT", "No configuration entries found")

        val schemes = lines.map { line ->
            val separator = line.indexOf("://")
            if (separator <= 0) throw RouteException("UNRECOGNIZED_FORMAT", "Input is not JSON or a supported share-link format")
            line.substring(0, separator).lowercase()
        }
        val unique = schemes.distinct()
        // Validate each entry independently. A subscription may legitimately
        // contain several sing-box protocol families (for example VLESS + SS).
        // Legacy VMess Base64(JSON) and any unsupported feature force the
        // whole subscription through the Xray converter instead of dropping
        // only the incompatible node.
        val adapterRejections = mutableListOf<AdapterRejection>()
        val singBoxConvertible = lines.map { line ->
            val scheme = line.substringBefore("://").lowercase()
            if (scheme !in singBoxShareSchemes) {
                adapterRejections += AdapterRejection(
                    protocol = scheme,
                    stage = "PROTOCOL_GATE",
                    exceptionType = "UnsupportedProtocol"
                )
                false
            } else {
                val descriptor = try {
                    ShareLinkParser.parseDescriptor(line)
                } catch (error: Exception) {
                    val conversion = error as? ConversionException
                    adapterRejections += AdapterRejection(
                        protocol = scheme,
                        stage = "PARSE",
                        exceptionType = error.javaClass.simpleName,
                        code = conversion?.code,
                        field = conversion?.field
                    )
                    null
                }
                if (descriptor == null) {
                    false
                } else {
                    try {
                        SingBoxRenderer.renderConfig(descriptor, 2080)
                        true
                    } catch (error: Exception) {
                        val conversion = error as? ConversionException
                        adapterRejections += AdapterRejection(
                            protocol = scheme,
                            stage = "RENDER",
                            exceptionType = error.javaClass.simpleName,
                            code = conversion?.code,
                            field = conversion?.field
                        )
                        false
                    }
                }
            }
        }.all { it }
        if (singBoxConvertible) {
            // Every individual node rendered, but the complete production
            // subscription adapter rejected the assembled profile above.
            // Never let the test runner validate a per-node shortcut that the
            // VPN runtime cannot start. Xray is a valid alternate only when it
            // can represent every protocol in the subscription.
            val xrayCompatibleProtocols = setOf("vless", "vmess", "trojan", "ss")
            if (unique.all { it in xrayCompatibleProtocols }) {
                val assemblyRejection = AdapterRejection(
                    protocol = unique.joinToString(","),
                    stage = "SUBSCRIPTION_ASSEMBLY",
                    exceptionType = "SingBoxSubscriptionAssemblyRejected"
                )
                return RoutePlan(
                    Engine.XRAY,
                    InputFormat.SHARE_LINK,
                    unique.joinToString(","),
                    "SING_BOX_SUBSCRIPTION_ASSEMBLY_REJECTED_XRAY_CANDIDATE",
                    true,
                    adapterRejections = adapterRejections + assemblyRejection
                )
            }
            throw RouteException(
                "SING_BOX_SUBSCRIPTION_ASSEMBLY_REJECTED",
                "Individual nodes are sing-box renderable, but the complete production subscription profile could not be assembled"
            )
        }

        if ("ssr" in unique) {
            throw RouteException("UNSUPPORTED_BY_BOTH", "ShadowsocksR is not supported by the pinned sing-box or Xray adapters")
        }
        val singBoxOnly = unique.firstOrNull {
            it in setOf("tuic", "anytls", "shadowtls", "hysteria", "naive", "naive+https", "wg", "wireguard")
        }
        if (singBoxOnly != null) {
            throw RouteException(
                "SING_BOX_ADAPTER_REJECTED",
                "The $singBoxOnly link is sing-box-only but its URI could not be converted losslessly"
            )
        }
        if ("masque" in unique) {
            val masqueLines = lines.filter { it.substringBefore("://").equals("masque", true) }
            if (masqueLines.isEmpty() || masqueLines.any {
                runCatching { ExtendedXrayUriParser.parse(it) }.getOrNull() == null
            }) {
                throw RouteException(
                    "XRAY_MASQUE_ADAPTER_REJECTED",
                    "The MASQUE URI could not be converted to a valid Xray native config"
                )
            }
            return RoutePlan(
                Engine.XRAY, InputFormat.SHARE_LINK, unique.joinToString(","),
                "MIXED_MASQUE_XRAY_AUXILIARY", true
            )
        }

        val protocol = unique.joinToString(",")
        return RoutePlan(
            Engine.XRAY, InputFormat.SHARE_LINK, protocol,
            if (unique.size > 1) "MIXED_OR_UNSUPPORTED_SUBSCRIPTION_REQUIRES_XRAY_CONVERSION"
            else "SING_BOX_ADAPTER_UNSUPPORTED_XRAY_AUXILIARY_CANDIDATE",
            true,
            adapterRejections = adapterRejections
        )
    }

    /**
     * Returns the canonical sing-box JSON payload for the same input accepted
     * by [plan]. Callers (VPN and isolated Reserve) must consume this adapter
     * output instead of re-parsing the original share-link as JSON.
     */
    fun toSingBoxConfigJson(rawInput: String): String {
        val normalized = SubscriptionTextNormalizer.decode(rawInput).trim()
        val route = plan(normalized)
        require(route.engine == Engine.SING_BOX) {
            "Input is not compatible with sing-box: ${route.reason} (${route.format})"
        }

        val parsed = runCatching { JSONTokener(normalized).nextValue() }.getOrNull()
        if (parsed is JSONObject) return parsed.toString()
        if (parsed is JSONArray) {
            return JSONObject().put("outbounds", parsed).toString()
        }

        val adapted = SingBoxSubscriptionAdapter.parse(normalized)
            ?: ClashYamlParser.parse(normalized)
            ?: WireGuardConfigParser.parse(normalized)
            ?: ExtendedSingBoxUriParser.parse(normalized)
            ?: ExtendedXrayUriParser.parse(normalized)
        if (!adapted.isNullOrBlank()) {
            val adaptedValue = JSONTokener(adapted).nextValue()
            return when (adaptedValue) {
                is JSONObject -> adaptedValue.toString()
                is JSONArray -> JSONObject().put("outbounds", adaptedValue).toString()
                else -> throw RouteException(
                    "INVALID_ADAPTER_OUTPUT",
                    "Sing-box adapter did not return a JSON object or outbound array"
                )
            }
        }

        if (route.format == InputFormat.SHARE_LINK) {
            val descriptors = ShareLinkParser.parseSubscriptionDescriptors(normalized)
            if (descriptors.isNotEmpty()) return JSONObject(SingBoxRenderer.renderVpnConfig(descriptors)).toString()
        }
        throw RouteException(
            "SING_BOX_CONFIG_UNAVAILABLE",
            "No canonical sing-box config could be produced for ${route.format}"
        )
    }

    private fun planJson(value: Any): RoutePlan {
        val root: JSONObject
        val format: InputFormat
        val outbounds: JSONArray
        if (value is JSONArray) {
            root = JSONObject().put("outbounds", value)
            outbounds = value
            format = InputFormat.OUTBOUND_ARRAY
        } else {
            root = value as JSONObject
            val directType = root.optString("type").trim()
            val directProtocol = root.optString("protocol").trim()
            if (directType.isNotEmpty() && directProtocol.isNotEmpty()) {
                throw RouteException("AMBIGUOUS_OUTBOUND", "JSON mixes sing-box and Xray outbound schema")
            }
            if (directType.isNotEmpty()) {
                outbounds = JSONArray().put(root)
                format = InputFormat.OUTBOUND_ARRAY
            } else if (directProtocol.isNotEmpty()) {
                outbounds = JSONArray().put(root)
                format = InputFormat.XRAY_JSON
            } else {
                outbounds = root.optJSONArray("outbounds") ?: JSONArray()
                format = InputFormat.SING_BOX_JSON
                if (outbounds.length() == 0) {
                    val endpoints = root.optJSONArray("endpoints")
                    if (endpoints != null && endpoints.length() > 0 &&
                        (0 until endpoints.length()).all { endpoints.optJSONObject(it)?.optString("type").orEmpty().isNotBlank() }) {
                        val firstEndpointType = endpoints.optJSONObject(0)?.optString("type").orEmpty()
                        return RoutePlan(
                            Engine.SING_BOX, InputFormat.SING_BOX_JSON, firstEndpointType,
                            "SING_BOX_NATIVE_ENDPOINTS", false
                        )
                    }
                    throw RouteException("EMPTY_OUTBOUNDS", "JSON contains no typed outbounds or endpoints")
                }
            }
        }
        if (outbounds.length() == 0) throw RouteException("EMPTY_OUTBOUNDS", "JSON contains no outbounds")

        var hasSingBox = false
        var hasXray = false
        var firstProtocol = "unknown"
        val protocols = linkedSetOf<String>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index)
                ?: throw RouteException("INVALID_OUTBOUND", "Outbound $index is not an object")
            val type = outbound.optString("type").trim()
            val protocol = outbound.optString("protocol").trim()
            if (type.isNotEmpty() && protocol.isNotEmpty()) {
                throw RouteException("AMBIGUOUS_OUTBOUND", "Outbound $index mixes sing-box and Xray schema")
            }
            if (type.isNotEmpty()) {
                hasSingBox = true
                if (type !in setOf("selector", "urltest", "direct", "block", "dns")) {
                    protocols.add(type)
                    if (firstProtocol == "unknown") firstProtocol = type
                }
            } else if (protocol.isNotEmpty()) {
                hasXray = true
                if (protocol !in setOf("freedom", "blackhole", "dns")) {
                    protocols.add(protocol)
                    if (firstProtocol == "unknown") firstProtocol = protocol
                }
            } else {
                throw RouteException("INVALID_OUTBOUND", "Outbound $index has no type/protocol")
            }
        }
        if (hasSingBox && hasXray) {
            throw RouteException("MIXED_NATIVE_SCHEMA", "A single runtime config cannot mix sing-box and Xray outbound schemas")
        }
        val protocolSummary = protocols.joinToString(",").ifBlank { firstProtocol }
        return if (hasXray) {
            RoutePlan(Engine.XRAY, InputFormat.XRAY_JSON, protocolSummary, "XRAY_NATIVE_JSON", false)
        } else {
            RoutePlan(Engine.SING_BOX, format, protocolSummary, "SING_BOX_NATIVE_JSON", false)
        }
    }
}
