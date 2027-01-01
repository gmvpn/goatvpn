package com.gmvpn.engine.hiddify

import org.json.JSONArray
import org.json.JSONObject

/**
 * Flat HiddifyOptions payload for the official ChangeHiddifySettings RPC.
 * Keys and nested objects mirror the pinned Hiddify Core c7bc366c JSON contract.
 */
object HiddifySettingsPayload {
    private fun common(
        clashApiPort: Int,
        debug: Boolean,
        region: String = "other",
        defaultProxy: String = "lowest",
        blockQuic: Boolean = true,
        defaultOutbound: String = "proxy",
        unownedTun: String = "",
        strictProxyFilter: Boolean = false,
        networkBonding: Boolean = false,
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "1.1.1.1",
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
        routeRuleJson: String = """{"rules":[]}""",
        chainStatus: String = "off",
        extraSecurityMode: String = "warp_auto",
        extraSecurityWarpLicenseKey: String = "",
        extraSecurityWarpMtu: Int = 0,
        extraSecurityPsiphonRegion: String = "auto",
        extraSecurityPsiphonProtocolMode: String = "auto",
        extraSecurityPsiphonOslRootUrl: String = "",
        unblockerMode: String = "psiphon",
        unblockerWarpLicenseKey: String = "",
        unblockerWarpEndpoint: String = "scan",
        unblockerWarpCleanIp: String = "",
        unblockerWarpCleanPort: Int = 0,
        unblockerWarpMtu: Int = 0,
        unblockerPsiphonRegion: String = "auto",
        unblockerPsiphonProtocolMode: String = "auto",
        unblockerPsiphonConduitPairingId: String = "",
        unblockerPsiphonOslRootUrl: String = "",
        unblockerPsiphonBeastMode: Boolean = false,
        psiphonKeepServer: Boolean = false,
    ): JSONObject {
        require(clashApiPort in 1..65535)
        require(region in setOf("other", "ir", "cn", "ru", "af", "id", "tr", "br"))
        require(defaultProxy in setOf("lowest", "stable", "spread", "first-alive", "gaming", "streaming", "speed"))
        require(defaultOutbound in setOf("proxy", "direct", "block"))
        require(unownedTun in setOf("", "block", "bypass"))
        require(ipv6Mode in setOf("ipv4_only", "prefer_ipv4", "prefer_ipv6"))
        require(remoteDnsAddress.isNotBlank() && directDnsAddress.isNotBlank())
        val strategies = setOf("", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")
        require(remoteDnsDomainStrategy in strategies && directDnsDomainStrategy in strategies)
        require(logLevel in setOf("trace", "debug", "info", "warn", "error", "fatal", "panic", "disabled"))
        require(fragmentPackets in setOf("tlshello", "sni", "1-1", "1-2", "1-3", "1-4", "1-5"))
        require(fragmentMaxDelayMs in 0..5000 && spoofTtl in 0..255)
        require(spoofMethod in setOf("wrong-sequence", "wrong-checksum", "wrong-ack", "wrong-md5", "wrong-timestamp", "fake-ttl", "embed"))
        require(routeRuleJson.isNotBlank() && JSONObject(routeRuleJson).optJSONArray("rules") != null)
        require(chainStatus in setOf("off", "extra_security", "unblocker"))
        val chainModes = setOf("warp_auto", "warp", "warp_masque", "warp_awg", "psiphon")
        require(extraSecurityMode in chainModes && unblockerMode in chainModes)
        require(extraSecurityWarpMtu in 0..9000 && unblockerWarpMtu in 0..9000)
        require(unblockerWarpEndpoint in setOf("profile", "scan", "custom"))
        require(unblockerWarpCleanPort in 0..65535)
        require(extraSecurityPsiphonProtocolMode in setOf("auto", "direct", "cdn", "inproxy"))
        require(unblockerPsiphonProtocolMode in setOf("auto", "direct", "cdn", "inproxy"))
        require(extraSecurityPsiphonRegion.equals("auto", true) || extraSecurityPsiphonRegion.matches(Regex("[A-Za-z]{2}")))
        require(unblockerPsiphonRegion.equals("auto", true) || unblockerPsiphonRegion.matches(Regex("[A-Za-z]{2}")))
        require(extraSecurityPsiphonOslRootUrl.isBlank() || extraSecurityPsiphonOslRootUrl.startsWith("https://"))
        require(unblockerPsiphonOslRootUrl.isBlank() || unblockerPsiphonOslRootUrl.startsWith("https://"))

        val extraWarp = JSONObject()
            .put("license-key", extraSecurityWarpLicenseKey)
            .put("endpoint", "profile")
            .put("mtu", extraSecurityWarpMtu)
        val extraPsiphon = JSONObject()
            .put("region", extraSecurityPsiphonRegion.uppercase())
            .put("protocol-mode", extraSecurityPsiphonProtocolMode)
            .put("osl-root-url", extraSecurityPsiphonOslRootUrl)
        val unblockWarp = JSONObject()
            .put("license-key", unblockerWarpLicenseKey)
            .put("endpoint", unblockerWarpEndpoint)
            .put("clean-ip", unblockerWarpCleanIp)
            .put("clean-port", unblockerWarpCleanPort)
            .put("mtu", unblockerWarpMtu)
        val unblockPsiphon = JSONObject()
            .put("region", unblockerPsiphonRegion.uppercase())
            .put("protocol-mode", unblockerPsiphonProtocolMode)
            .put("conduit-pairing-id", unblockerPsiphonConduitPairingId)
            .put("osl-root-url", unblockerPsiphonOslRootUrl)
            .put("beast-mode", unblockerPsiphonBeastMode)

        val payload = JSONObject()
            .put("region", region)
            .put("default-proxy", defaultProxy)
            .put("block-quic", blockQuic)
            .put("unowned-tun", unownedTun)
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
            .put("chain-status", chainStatus)
            .put("extra-security", JSONObject()
                .put("mode", extraSecurityMode)
                .put("warp", extraWarp)
                .put("psiphon", extraPsiphon))
            .put("unblocker", JSONObject()
                .put("mode", unblockerMode)
                .put("warp", unblockWarp)
                .put("psiphon", unblockPsiphon))
            .put("psiphon-keep-server", psiphonKeepServer)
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
        val routeRules = JSONObject(routeRuleJson)
        if ((routeRules.optJSONArray("rules")?.length() ?: 0) > 0) {
            // A custom route-rule replaces Core's built-in region/LAN/ad rules, just as in Hiddify Next.
            payload.put("route-rule", routeRules)
        }
        return payload
    }

    fun vpn(
        clashApiPort: Int,
        debug: Boolean,
        systemProxyEnabled: Boolean = false,
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "1.1.1.1",
        directDnsDomainStrategy: String = "",
        enableFakeDns: Boolean = false,
        region: String = "other",
        defaultProxy: String = "lowest",
        blockQuic: Boolean = true,
        defaultOutbound: String = "proxy",
        unownedTun: String = "",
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
        routeRuleJson: String = """{"rules":[]}""",
        chainStatus: String = "off",
        extraSecurityMode: String = "warp_auto",
        extraSecurityWarpLicenseKey: String = "",
        extraSecurityWarpMtu: Int = 0,
        extraSecurityPsiphonRegion: String = "auto",
        extraSecurityPsiphonProtocolMode: String = "auto",
        extraSecurityPsiphonOslRootUrl: String = "",
        unblockerMode: String = "psiphon",
        unblockerWarpLicenseKey: String = "",
        unblockerWarpEndpoint: String = "scan",
        unblockerWarpCleanIp: String = "",
        unblockerWarpCleanPort: Int = 0,
        unblockerWarpMtu: Int = 0,
        unblockerPsiphonRegion: String = "auto",
        unblockerPsiphonProtocolMode: String = "auto",
        unblockerPsiphonConduitPairingId: String = "",
        unblockerPsiphonOslRootUrl: String = "",
        unblockerPsiphonBeastMode: Boolean = false,
        psiphonKeepServer: Boolean = false,
    ): String {
        require(tunImplementation in setOf("sing15", "system", "gvisor", "mixed"))
        require(mtu in 576..9000)
        return common(
            clashApiPort = clashApiPort,
            debug = debug,
            region = region,
            defaultProxy = defaultProxy,
            blockQuic = blockQuic,
            defaultOutbound = defaultOutbound,
            unownedTun = unownedTun,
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
            routeRuleJson = routeRuleJson,
            chainStatus = chainStatus,
            extraSecurityMode = extraSecurityMode,
            extraSecurityWarpLicenseKey = extraSecurityWarpLicenseKey,
            extraSecurityWarpMtu = extraSecurityWarpMtu,
            extraSecurityPsiphonRegion = extraSecurityPsiphonRegion,
            extraSecurityPsiphonProtocolMode = extraSecurityPsiphonProtocolMode,
            extraSecurityPsiphonOslRootUrl = extraSecurityPsiphonOslRootUrl,
            unblockerMode = unblockerMode,
            unblockerWarpLicenseKey = unblockerWarpLicenseKey,
            unblockerWarpEndpoint = unblockerWarpEndpoint,
            unblockerWarpCleanIp = unblockerWarpCleanIp,
            unblockerWarpCleanPort = unblockerWarpCleanPort,
            unblockerWarpMtu = unblockerWarpMtu,
            unblockerPsiphonRegion = unblockerPsiphonRegion,
            unblockerPsiphonProtocolMode = unblockerPsiphonProtocolMode,
            unblockerPsiphonConduitPairingId = unblockerPsiphonConduitPairingId,
            unblockerPsiphonOslRootUrl = unblockerPsiphonOslRootUrl,
            unblockerPsiphonBeastMode = unblockerPsiphonBeastMode,
            psiphonKeepServer = psiphonKeepServer,
        )
            .put("enable-tun", true)
            .put("mixed-port", 0)
            .put("enable-mixed-port", false)
            .put("set-system-proxy", systemProxyEnabled)
            .put("strict-route", strictRoute)
            .put("tun-implementation", tunImplementation)
            .put("mtu", mtu)
            .toString()
    }

    fun proxy(
        mixedPort: Int,
        clashApiPort: Int,
        debug: Boolean,
        ipv6Mode: String = "ipv4_only",
        remoteDnsAddress: String = "tcp://8.8.8.8",
        remoteDnsOnly: Boolean = false,
        remoteDnsDomainStrategy: String = "",
        directDnsAddress: String = "1.1.1.1",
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
