package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Distinguishes native sing-box and Xray configuration documents before
 * starting either engine. This is format detection only; each native core
 * remains the final schema validator.
 */
object NativeConfigClassifier {
    enum class Kind { SING_BOX, XRAY }

    data class Classified(val kind: Kind, val config: JSONObject)

    private fun classifyOutbounds(outbounds: JSONArray): Kind? {
        val kinds = mutableSetOf<Kind>()
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val hasSingBoxType = outbound.optString("type").isNotBlank()
            val hasXrayProtocol = outbound.optString("protocol").isNotBlank()
            if (hasSingBoxType && hasXrayProtocol) return null
            if (hasSingBoxType) kinds += Kind.SING_BOX
            if (hasXrayProtocol) kinds += Kind.XRAY
        }
        return kinds.singleOrNull()
    }

    fun classify(raw: String): Classified? {
        val value = runCatching { JSONTokener(raw.trim()).nextValue() }.getOrNull() ?: return null
        return when (value) {
            is JSONArray -> {
                val outbounds = value
                if (outbounds.length() == 0) return null
                val kind = classifyOutbounds(outbounds) ?: return null
                Classified(kind, JSONObject().put("outbounds", outbounds))
            }
            is JSONObject -> {
                val outbounds = value.optJSONArray("outbounds")
                if (outbounds != null && outbounds.length() > 0) {
                    val kind = classifyOutbounds(outbounds) ?: return null
                    Classified(kind, value)
                } else if (value.optString("type").isNotBlank()) {
                    Classified(Kind.SING_BOX, JSONObject().put("outbounds", JSONArray().put(value)))
                } else if (value.optString("protocol").isNotBlank()) {
                    Classified(Kind.XRAY, JSONObject().put("outbounds", JSONArray().put(value)))
                } else {
                    val endpoints = value.optJSONArray("endpoints")
                    val hasTypedEndpoint = endpoints?.let { array ->
                        (0 until array.length()).any { array.optJSONObject(it)?.optString("type").orEmpty().isNotBlank() }
                    } ?: false
                    if (hasTypedEndpoint) Classified(Kind.SING_BOX, value) else null
                }
            }
            else -> null
        }
    }
}
