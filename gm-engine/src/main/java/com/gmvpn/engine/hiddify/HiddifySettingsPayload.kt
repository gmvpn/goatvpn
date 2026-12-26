package com.gmvpn.engine.hiddify

import org.json.JSONObject

/**
 * Explicit GoatVPN policy overrides over Hiddify Core's DefaultHiddifyOptions.
 * Unspecified settings are deliberately left to the pinned Core defaults.
 */
object HiddifySettingsPayload {
    fun vpn(clashApiPort: Int, debug: Boolean): String {
        require(clashApiPort in 1..65535)
        return JSONObject()
            .put("enable-tun", true)
            .put("enable-clash-api", true)
            .put("clash-api-port", clashApiPort)
            .put("mixed-port", 0)
            .put("enable-mixed-port", false)
            .put("set-system-proxy", false)
            .put("strict-route", true)
            .put("tun-implementation", "sing15")
            .put("mtu", 9000)
            .put("resolve-destination", true)
            .put("enable-ntp", true)
            .put("log-level", if (debug) "debug" else "warn")
            .toString()
    }

    fun proxy(mixedPort: Int, clashApiPort: Int, debug: Boolean): String {
        require(mixedPort in 1..65535)
        require(clashApiPort in 1..65535)
        return JSONObject()
            .put("enable-tun", false)
            .put("enable-clash-api", true)
            .put("clash-api-port", clashApiPort)
            .put("mixed-port", mixedPort)
            .put("enable-mixed-port", true)
            .put("set-system-proxy", false)
            .put("enable-ntp", true)
            .put("log-level", if (debug) "debug" else "warn")
            .toString()
    }
}
