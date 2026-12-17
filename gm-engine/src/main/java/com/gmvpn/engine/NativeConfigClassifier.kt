package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Distinguishes native sing-box and Xray configuration documents before
 * starting either engine. This is format detection only; each native core
 * remains the final schema validator.
 */
internal object NativeConfigClassifier {
    enum class Kind { SING_BOX, XRAY }

    data class Classified(val kind: Kind, val config: JSONObject)

    fun classify(raw: String): Classified? {
        val value = runCatching { JSONTokener(raw.trim()).nextValue() }.getOrNull() ?: return null
        return when (value) {
            is JSONArray -> {
                val outbounds = value
                if (outbounds.length() == 0) return null
                val first = (0 until outbounds.length())
                    .mapNotNull { outbounds.optJSONObject(it) }
                    .firstOrNull { it.optString("type").isNotBlank() || it.optString("protocol").isNotBlank() }
                    ?: return null
                when {
                    first.optString("type").isNotBlank() ->
                        Classified(Kind.SING_BOX, JSONObject().put("outbounds", outbounds))
                    first.optString("protocol").isNotBlank() ->
                        Classified(Kind.XRAY, JSONObject().put("outbounds", outbounds))
                    else -> null
                }
            }
            is JSONObject -> {
                val outbounds = value.optJSONArray("outbounds")
                if (outbounds != null && outbounds.length() > 0) {
                    val first = (0 until outbounds.length())
                        .mapNotNull { outbounds.optJSONObject(it) }
                        .firstOrNull { it.optString("type").isNotBlank() || it.optString("protocol").isNotBlank() }
                        ?: return null
                    when {
                        first.optString("type").isNotBlank() ->
                            Classified(Kind.SING_BOX, value)
                        first.optString("protocol").isNotBlank() ->
                            Classified(Kind.XRAY, value)
                        else -> null
                    }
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
