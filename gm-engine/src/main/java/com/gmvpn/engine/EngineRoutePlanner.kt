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
    enum class Engine { SING_BOX, XRAY }
    enum class InputFormat { SHARE_LINK, SING_BOX_JSON, XRAY_JSON, OUTBOUND_ARRAY }

    data class RoutePlan(
        val engine: Engine,
        val format: InputFormat,
        val protocol: String,
        val reason: String,
        val singBoxFallbackEligible: Boolean
    )

    class RouteException(val code: String, message: String) : IllegalArgumentException(message)

    private val singBoxShareSchemes = setOf("vless", "vmess", "trojan", "ss", "hy2", "hysteria2")

    fun plan(rawInput: String): RoutePlan {
        val normalized = rawInput.trim()
        if (normalized.isEmpty()) throw RouteException("EMPTY_INPUT", "Configuration is empty")

        val json = runCatching { JSONTokener(normalized).nextValue() }.getOrNull()
        if (json is JSONObject || json is JSONArray) return planJson(json)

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
        if (unique.size == 1 && unique.single() in singBoxShareSchemes) {
            // Validate every line with the exact production adapter. Legacy
            // VMess Base64(JSON) is intentionally routed to Xray's converter.
            val singBoxConvertible = lines.all { line ->
                runCatching {
                    val descriptor = ShareLinkParser.parseDescriptor(line)
                    SingBoxRenderer.renderConfig(descriptor, 2080)
                }.isSuccess
            }
            if (singBoxConvertible) {
                return RoutePlan(
                    Engine.SING_BOX, InputFormat.SHARE_LINK, unique.single(),
                    "SING_BOX_PRIMARY_ADAPTER_ACCEPTED", false
                )
            }
        }

        val protocol = unique.joinToString(",")
        return RoutePlan(
            Engine.XRAY, InputFormat.SHARE_LINK, protocol,
            if (unique.size > 1) "MIXED_OR_UNSUPPORTED_SUBSCRIPTION_REQUIRES_XRAY_CONVERSION"
            else "SING_BOX_ADAPTER_UNSUPPORTED_XRAY_AUXILIARY_CANDIDATE",
            true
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
            outbounds = root.optJSONArray("outbounds")
                ?: throw RouteException("UNRECOGNIZED_JSON", "JSON has no outbounds array")
            format = InputFormat.SING_BOX_JSON
        }
        if (outbounds.length() == 0) throw RouteException("EMPTY_OUTBOUNDS", "JSON contains no outbounds")

        var hasSingBox = false
        var hasXray = false
        var firstProtocol = "unknown"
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
                if (firstProtocol == "unknown") firstProtocol = type
            } else if (protocol.isNotEmpty()) {
                hasXray = true
                if (firstProtocol == "unknown") firstProtocol = protocol
            } else {
                throw RouteException("INVALID_OUTBOUND", "Outbound $index has no type/protocol")
            }
        }
        if (hasSingBox && hasXray) {
            throw RouteException("MIXED_NATIVE_SCHEMA", "A single runtime config cannot mix sing-box and Xray outbound schemas")
        }
        return if (hasXray) {
            RoutePlan(Engine.XRAY, InputFormat.XRAY_JSON, firstProtocol, "XRAY_NATIVE_JSON", false)
        } else {
            RoutePlan(Engine.SING_BOX, format, firstProtocol, "SING_BOX_NATIVE_JSON", false)
        }
    }
}
