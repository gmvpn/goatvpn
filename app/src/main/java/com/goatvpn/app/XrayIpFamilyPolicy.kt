package com.goatvpn.app

import org.json.JSONArray

/**
 * IP-family policy for proxy-server connections.
 *
 * Forcing a family is currently disabled. Setting sockopt.domainStrategy
 * (ForceIPv4/ForceIPv6) makes Xray resolve the server name through its own
 * localdns resolver, which ignores LibXray.setDNS() once a DialerController is
 * registered. On Android it then queries [::1]:53, so every server addressed
 * by domain name fails to dial, although the same config passes its test.
 *
 * Do not set domainStrategy again until the bundled libXray resolves through
 * the configured DNS server on that path.
 */
internal object XrayIpFamilyPolicy {
    const val AUTO = "AUTO"
    const val IPV4 = "IPV4"
    const val IPV6 = "IPV6"

    /** False while applying a family cannot change how Xray dials. */
    const val FORCING_SUPPORTED = false

    fun apply(outbounds: JSONArray, family: String): JSONArray {
        require(family == AUTO || family == IPV4 || family == IPV6) {
            "Unsupported IP family: " + family
        }
        return outbounds
    }
}
