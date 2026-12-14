package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * Applies a strict IP-family policy to proxy-server connections.
 * AUTO leaves Xray's normal resolver/dialer behavior untouched.
 */
internal object XrayIpFamilyPolicy {
    const val AUTO = "AUTO"
    const val IPV4 = "IPV4"
    const val IPV6 = "IPV6"

    fun apply(outbounds: JSONArray, family: String): JSONArray {
        require(family == AUTO || family == IPV4 || family == IPV6) {
            "Unsupported IP family: " + family
        }
        if (family == AUTO) return outbounds

        val strategy = if (family == IPV4) "ForceIPv4" else "ForceIPv6"
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val protocol = outbound.optString("protocol").lowercase()
            if (protocol == "freedom" || protocol == "blackhole" || protocol == "dns") {
                continue
            }

            val streamSettings = outbound.optJSONObject("streamSettings") ?: JSONObject()
            val sockopt = streamSettings.optJSONObject("sockopt") ?: JSONObject()
            sockopt.put("domainStrategy", strategy)
            streamSettings.put("sockopt", sockopt)
            outbound.put("streamSettings", streamSettings)
        }
        return outbounds
    }
}
