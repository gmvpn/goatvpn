package com.gmvpn.engine.hiddify

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the exact flat Hiddify Core settings document used by Hiddify Next's
 * ChangeHiddifySettings RPC. Android-only process and TUN values are layered
 * on top; no option is nested under a synthetic "settings" property.
 */
object HiddifySettingsPayload {
    private fun common(
        clashApiPort: Int,
        debug: Boolean,
        region: String = "other",
        defaultProxy: String = "lowest",
        blockQuic: Boolean = true,
        defaultOutbound: String = "proxy",
        strictProxyFilter: Boolean = false,
        networkBonding: Boolean = false,
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "udp://1.1.1.1",
        directDnsDomainStrategy: String = "",
        enableFakeDns: Boolean = false,
        independentDnsCache: Boolean = true,
        resolveDestination: Boolean = true,
        autoRedirect: Boolean = true,
        routeExcludeAddress: List<String> = emptyList(),
        findProcess: Boolean = false,
        logLevel: String = if (debug) "debug" else "warn",
        enableTlsFragment: Boolean = false,
        fragmentPackets: String = "tlshello",
        fragmentSize: String = "10-100",
        fragmentSleep: String = "50-200",
        fragmentMaxDelayMs: Int = 0,
        mixedSniCase: Boolean = false,
        spoofSni: String = "",
        spoofMethod: String = "wrong-sequence",
        spoofTtl: Int = 0,
    ): JSONObject {
        require(clashApiPort in 1..65535)
        require(region in setOf("other", "ir", "cn", "ru", "af", "id"))
        require(defaultProxy in setOf("lowest", "first"))
        require(defaultOutbound in setOf("proxy", "direct", "block"))
        require(ipv6Mode in setOf("ipv4_only", "prefer_ipv4", "prefer_ipv6"))
        val validStrategies = setOf("", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")
        require(remoteDnsDomainStrategy in validStrategies)
        require(directDnsDomainStrategy in validStrategies)
        require(remoteDnsAddress.isNotBlank() && directDnsAddress.isNotBlank())
        require(logLevel in setOf("trace", "debug", "info", "warn", "error", "fatal", "panic", "disabled"))
        require(fragmentPackets in setOf("tlshello", "sni", "1-1", "1-2", "1-3", "1-4", "1-5"))
        require(fragmentMaxDelayMs in 0..5000)
        require(spoofMethod in setOf("wrong-sequence", "wrong-checksum", "wrong-ack", "wrong-md5", "wrong-timestamp", "fake-ttl", "embed"))
        require(spoofTtl in 0..255)
        return JSONObject()
            .put("region", region)
            .put("default-proxy", defaultProxy)
            .put("block-quic", blockQuic)
            .put("unowned-tun", "")
            .put("default-outbound", defaultOutbound)
            .put("strict-proxy-filter", strictProxyFilter)
            .put("network-bonding", networkBonding)
            .put("ipv6-mode", ipv6Mode)
            .put("remote-dns-address", remoteDnsAddress.trim())
            .put("remote-dns-only", remoteDnsOnly)
            .put("remote-dns-domain-strategy", remoteDnsDomainStrategy)
            .put("direct-dns-address", directDnsAddress.trim())
            .put("direct-dns-domain-strategy", directDnsDomainStrategy)
            .put("independent-dns-cache", independentDnsCache)
            .put("enable-fake-dns", enableFakeDns)
            .put("connection-test-url", "http://captive.apple.com/hotspot-detect.html")
            .put("url-test-interval", 600)
            .put("resolve-destination", resolveDestination)
            .put("auto-redirect", autoRedirect)
            .put("route-exclude-address", JSONArray(routeExcludeAddress))
            .put("enable-clash-api", true)
            .put("clash-api-port", clashApiPort)
            .put("find-process", findProcess)
            .put("enable-ntp", true)
            .put("log-level", logLevel)
            .put(
                "tls-tricks",
                JSONObject()
                    .put("enable-fragment", enableTlsFragment)
                    .put("fragment-packets", fragmentPackets)
                    .put("fragment-size", fragmentSize)
                    .put("fragment-sleep", fragmentSleep)
                    .put("fragment-max-delay", fragmentMaxDelayMs)
                    .put("mixed-sni-case", mixedSniCase)
                    // Padding is intentionally not exposed: the pinned Core currently does not apply it.
                    .put("enable-padding", false)
                    .put("spoof-sni", spoofSni.trim())
                    .put("spoof-method", spoofMethod)
                    .put("spoof-ttl", spoofTtl)
            )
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
        region: String = "other",
        defaultProxy: String = "lowest",
        blockQuic: Boolean = true,
        defaultOutbound: String = "proxy",
        strictProxyFilter: Boolean = false,
        networkBonding: Boolean = false,
        independentDnsCache: Boolean = true,
        resolveDestination: Boolean = true,
        strictRoute: Boolean = true,
        tunImplementation: String = "sing15",
        mtu: Int = 9000,
        autoRedirect: Boolean = true,
        routeExcludeAddress: List<String> = emptyList(),
        findProcess: Boolean = false,
        logLevel: String = if (debug) "debug" else "warn",
        enableTlsFragment: Boolean = false,
        fragmentPackets: String = "tlshello",
        fragmentSize: String = "10-100",
        fragmentSleep: String = "50-200",
        fragmentMaxDelayMs: Int = 0,
        mixedSniCase: Boolean = false,
        spoofSni: String = "",
        spoofMethod: String = "wrong-sequence",
        spoofTtl: Int = 0,
    ): String =
        common(
            clashApiPort = clashApiPort,
            debug = debug,
            region = region,
            defaultProxy = defaultProxy,
            blockQuic = blockQuic,
            defaultOutbound = defaultOutbound,
            strictProxyFilter = strictProxyFilter,
            networkBonding = networkBonding,
            ipv6Mode = ipv6Mode,
            remoteDnsAddress = remoteDnsAddress,
            remoteDnsOnly = remoteDnsOnly,
            remoteDnsDomainStrategy = remoteDnsDomainStrategy,
            directDnsAddress = directDnsAddress,
            directDnsDomainStrategy = directDnsDomainStrategy,
            enableFakeDns = enableFakeDns,
            independentDnsCache = independentDnsCache,
            resolveDestination = resolveDestination,
            autoRedirect = autoRedirect,
            routeExcludeAddress = routeExcludeAddress,
            findProcess = findProcess,
            logLevel = logLevel,
            enableTlsFragment = enableTlsFragment,
            fragmentPackets = fragmentPackets,
            fragmentSize = fragmentSize,
            fragmentSleep = fragmentSleep,
            fragmentMaxDelayMs = fragmentMaxDelayMs,
            mixedSniCase = mixedSniCase,
            spoofSni = spoofSni,
            spoofMethod = spoofMethod,
            spoofTtl = spoofTtl,
        )
            .put("enable-tun", true)
            .put("mixed-port", 0)
            .put("enable-mixed-port", false)
            .put("set-system-proxy", systemProxyEnabled)
            .put("strict-route", strictRoute)
            .put("tun-implementation", tunImplementation)
            .put("mtu", mtu)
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
            clashApiPort = clashApiPort,
            debug = debug,
            ipv6Mode = ipv6Mode,
            remoteDnsAddress = remoteDnsAddress,
            remoteDnsOnly = remoteDnsOnly,
            remoteDnsDomainStrategy = remoteDnsDomainStrategy,
            directDnsAddress = directDnsAddress,
            directDnsDomainStrategy = directDnsDomainStrategy,
            enableFakeDns = enableFakeDns,
        )
            .put("enable-tun", false)
            .put("mixed-port", mixedPort)
            .put("enable-mixed-port", true)
            .put("set-system-proxy", false)
            .toString()
    }
}
