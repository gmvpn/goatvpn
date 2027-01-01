package com.gmvpn.engine.hiddify

import org.json.JSONObject

/**
 * GoatVPN's explicit Android defaults, aligned with Hiddify Next's pinned
 * ConfigOptionRepository defaults. Process-specific listener and TUN settings
 * are layered on top; settings not exposed by GoatVPN are not user-overridable.
 */
object HiddifySettingsPayload {
    private fun common(
        clashApiPort: Int,
        debug: Boolean,
        directDnsAddress: String = "udp://1.1.1.1",
        remoteDnsOnly: Boolean = false,
    ): JSONObject {
        require(clashApiPort in 1..65535)
        return JSONObject()
            .put("region", "other")
            .put("default-proxy", "lowest")
            .put("block-quic", true)
            .put("unowned-tun", "")
            .put("default-outbound", "proxy")
            .put("network-bonding", false)
            .put("ipv6-mode", "ipv4_only")
            .put("remote-dns-address", "tcp://8.8.8.8")
            .put("remote-dns-only", remoteDnsOnly)
            .put("direct-dns-address", directDnsAddress)
            .put("independent-dns-cache", true)
            .put("enable-fake-dns", false)
            .put("connection-test-url", "http://captive.apple.com/hotspot-detect.html")
            .put("url-test-interval", 600)
            .put("resolve-destination", true)
            .put("auto-redirect", true)
            .put("enable-clash-api", true)
            .put("clash-api-port", clashApiPort)
            .put("find-process", false)
            .put("enable-ntp", true)
            .put("log-level", if (debug) "debug" else "warn")
    }

    fun vpn(
        clashApiPort: Int,
        debug: Boolean,
        systemProxyEnabled: Boolean = false,
        directDnsAddress: String = "udp://1.1.1.1",
    ): String =
        common(clashApiPort, debug, directDnsAddress = directDnsAddress, remoteDnsOnly = false)
            .put("enable-tun", true)
            .put("mixed-port", 0)
            .put("enable-mixed-port", false)
            .put("set-system-proxy", systemProxyEnabled)
            .put("strict-route", true)
            .put("tun-implementation", "sing15")
            .put("mtu", 9000)
            .toString()

    fun proxy(mixedPort: Int, clashApiPort: Int, debug: Boolean): String {
        require(mixedPort in 1..65535)
        return common(clashApiPort, debug)
            .put("enable-tun", false)
            .put("mixed-port", mixedPort)
            .put("enable-mixed-port", true)
            .put("set-system-proxy", false)
            .toString()
    }
}
