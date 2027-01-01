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
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "udp://1.1.1.1",
        directDnsDomainStrategy: String = "",
        enableFakeDns: Boolean = false,
    ): JSONObject {
        require(clashApiPort in 1..65535)
        require(ipv6Mode in setOf("ipv4_only", "prefer_ipv4", "prefer_ipv6"))
        val validStrategies = setOf("", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")
        require(remoteDnsDomainStrategy in validStrategies)
        require(directDnsDomainStrategy in validStrategies)
        require(remoteDnsAddress.isNotBlank() && directDnsAddress.isNotBlank())
        return JSONObject()
            .put("region", "other")
            .put("default-proxy", "lowest")
            .put("block-quic", true)
            .put("unowned-tun", "")
            .put("default-outbound", "proxy")
            .put("network-bonding", false)
            .put("ipv6-mode", ipv6Mode)
            .put("remote-dns-address", remoteDnsAddress)
            .put("remote-dns-only", remoteDnsOnly)
            .put("remote-dns-domain-strategy", remoteDnsDomainStrategy)
            .put("direct-dns-address", directDnsAddress)
            .put("direct-dns-domain-strategy", directDnsDomainStrategy)
            .put("independent-dns-cache", true)
            .put("enable-fake-dns", enableFakeDns)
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
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "udp://1.1.1.1",
        directDnsDomainStrategy: String = "",
        enableFakeDns: Boolean = false,
    ): String =
        common(
            clashApiPort, debug, ipv6Mode, remoteDnsAddress, remoteDnsOnly,
            remoteDnsDomainStrategy, directDnsAddress, directDnsDomainStrategy, enableFakeDns
        )
            .put("enable-tun", true)
            .put("mixed-port", 0)
            .put("enable-mixed-port", false)
            .put("set-system-proxy", systemProxyEnabled)
            .put("strict-route", true)
            .put("tun-implementation", "sing15")
            .put("mtu", 9000)
            .toString()

    fun proxy(
        mixedPort: Int,
        clashApiPort: Int,
        debug: Boolean,
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "udp://1.1.1.1",
        directDnsDomainStrategy: String = "",
        enableFakeDns: Boolean = false,
    ): String {
        require(mixedPort in 1..65535)
        return common(
            clashApiPort, debug, ipv6Mode, remoteDnsAddress, remoteDnsOnly,
            remoteDnsDomainStrategy, directDnsAddress, directDnsDomainStrategy, enableFakeDns
        )
            .put("enable-tun", false)
            .put("mixed-port", mixedPort)
            .put("enable-mixed-port", true)
            .put("set-system-proxy", false)
            .toString()
    }
}
