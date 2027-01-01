package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Persistent user settings translated into the pinned Hiddify Core HiddifyOptions JSON.
 * Defaults follow Hiddify Next 6.4.0 / Core c7bc366c for Android.
 */
internal data class GoatHiddifyNetworkSettings(
    val region: String = "other",
    val githubProxy: String = "",
    val defaultProxy: String = "lowest",
    val blockQuic: Boolean = true,
    val defaultOutbound: String = "proxy",
    val unownedTun: String = "",
    val strictProxyFilter: Boolean = false,
    val networkBonding: Boolean = false,
    val ipv6Mode: String = "ipv4_only",
    val remoteDnsAddress: String = "tcp://8.8.8.8",
    val remoteDnsOnly: Boolean = false,
    val remoteDnsDomainStrategy: String = "",
    val directDnsAddress: String = "1.1.1.1",
    val directDnsDomainStrategy: String = "",
    val enableFakeDns: Boolean = false,
    val independentDnsCache: Boolean = true,
    val resolveDestination: Boolean = true,
    val strictRoute: Boolean = true,
    val tunImplementation: String = "sing15",
    val mtu: Int = 9000,
    val autoRedirect: Boolean = true,
    val routeExcludeAddress: List<String> = emptyList(),
    val findProcess: Boolean = false,
    val logLevel: String = "warn",
    val enableTlsFragment: Boolean = false,
    val fragmentPackets: String = "tlshello",
    val fragmentSize: String = "10-100",
    val fragmentSleep: String = "50-200",
    val fragmentMaxDelayMs: Int = 0,
    val mixedSniCase: Boolean = false,
    val spoofSni: String = "",
    val spoofMethod: String = "wrong-sequence",
    val spoofTtl: Int = 0,
    val routeRuleJson: String = """{"rules":[]}""",
    val chainStatus: String = "off",
    val extraSecurityMode: String = "warp_auto",
    val extraSecurityWarpLicenseKey: String = "",
    val extraSecurityWarpMtu: Int = 0,
    val extraSecurityPsiphonRegion: String = "auto",
    val extraSecurityPsiphonProtocolMode: String = "auto",
    val extraSecurityPsiphonOslRootUrl: String = "",
    val unblockerMode: String = "psiphon",
    val unblockerWarpLicenseKey: String = "",
    val unblockerWarpEndpoint: String = "scan",
    val unblockerWarpCleanIp: String = "",
    val unblockerWarpCleanPort: Int = 0,
    val unblockerWarpMtu: Int = 0,
    val unblockerPsiphonRegion: String = "auto",
    val unblockerPsiphonProtocolMode: String = "auto",
    val unblockerPsiphonConduitPairingId: String = "",
    val unblockerPsiphonOslRootUrl: String = "",
    val unblockerPsiphonBeastMode: Boolean = false,
    val psiphonKeepServer: Boolean = false,
) {
    fun save(preferences: SharedPreferences) {
        validate()
        preferences.edit()
            .putString(KEY_REGION, region)
            .putString(KEY_GITHUB_PROXY, githubProxy.trim())
            .putString(KEY_DEFAULT_PROXY, defaultProxy)
            .putBoolean(KEY_BLOCK_QUIC, blockQuic)
            .putString(KEY_DEFAULT_OUTBOUND, defaultOutbound)
            .putString(KEY_UNOWNED_TUN, unownedTun)
            .putBoolean(KEY_STRICT_PROXY_FILTER, strictProxyFilter)
            .putBoolean(KEY_NETWORK_BONDING, networkBonding)
            .putString(KEY_IPV6_MODE, ipv6Mode)
            .putString(KEY_REMOTE_DNS_ADDRESS, remoteDnsAddress.trim())
            .putBoolean(KEY_REMOTE_DNS_ONLY, remoteDnsOnly)
            .putString(KEY_REMOTE_DNS_STRATEGY, remoteDnsDomainStrategy)
            .putString(KEY_DIRECT_DNS_ADDRESS, directDnsAddress.trim())
            .putString(KEY_DIRECT_DNS_STRATEGY, directDnsDomainStrategy)
            .putBoolean(KEY_FAKE_DNS, enableFakeDns)
            .putBoolean(KEY_INDEPENDENT_DNS_CACHE, independentDnsCache)
            .putBoolean(KEY_RESOLVE_DESTINATION, resolveDestination)
            .putBoolean(KEY_STRICT_ROUTE, strictRoute)
            .putString(KEY_TUN_IMPLEMENTATION, tunImplementation)
            .putInt(KEY_MTU, mtu)
            .putBoolean(KEY_AUTO_REDIRECT, autoRedirect)
            .putString(KEY_ROUTE_EXCLUDE_ADDRESS, JSONArray(routeExcludeAddress).toString())
            .putBoolean(KEY_FIND_PROCESS, findProcess)
            .putString(KEY_LOG_LEVEL, logLevel)
            .putBoolean(KEY_TLS_FRAGMENT, enableTlsFragment)
            .putString(KEY_FRAGMENT_PACKETS, fragmentPackets)
            .putString(KEY_FRAGMENT_SIZE, fragmentSize)
            .putString(KEY_FRAGMENT_SLEEP, fragmentSleep)
            .putInt(KEY_FRAGMENT_MAX_DELAY, fragmentMaxDelayMs)
            .putBoolean(KEY_MIXED_SNI_CASE, mixedSniCase)
            .putString(KEY_SPOOF_SNI, spoofSni.trim())
            .putString(KEY_SPOOF_METHOD, spoofMethod)
            .putInt(KEY_SPOOF_TTL, spoofTtl)
            .putString(KEY_ROUTE_RULE_JSON, routeRuleJson)
            .putString(KEY_CHAIN_STATUS, chainStatus)
            .putString(KEY_EXTRA_SECURITY_MODE, extraSecurityMode)
            .putString(KEY_EXTRA_SECURITY_WARP_LICENSE, extraSecurityWarpLicenseKey)
            .putInt(KEY_EXTRA_SECURITY_WARP_MTU, extraSecurityWarpMtu)
            .putString(KEY_EXTRA_SECURITY_PSIPHON_REGION, extraSecurityPsiphonRegion)
            .putString(KEY_EXTRA_SECURITY_PSIPHON_PROTOCOL, extraSecurityPsiphonProtocolMode)
            .putString(KEY_EXTRA_SECURITY_PSIPHON_OSL, extraSecurityPsiphonOslRootUrl)
            .putString(KEY_UNBLOCKER_MODE, unblockerMode)
            .putString(KEY_UNBLOCKER_WARP_LICENSE, unblockerWarpLicenseKey)
            .putString(KEY_UNBLOCKER_WARP_ENDPOINT, unblockerWarpEndpoint)
            .putString(KEY_UNBLOCKER_WARP_CLEAN_IP, unblockerWarpCleanIp)
            .putInt(KEY_UNBLOCKER_WARP_CLEAN_PORT, unblockerWarpCleanPort)
            .putInt(KEY_UNBLOCKER_WARP_MTU, unblockerWarpMtu)
            .putString(KEY_UNBLOCKER_PSIPHON_REGION, unblockerPsiphonRegion)
            .putString(KEY_UNBLOCKER_PSIPHON_PROTOCOL, unblockerPsiphonProtocolMode)
            .putString(KEY_UNBLOCKER_PSIPHON_CONDUIT, unblockerPsiphonConduitPairingId)
            .putString(KEY_UNBLOCKER_PSIPHON_OSL, unblockerPsiphonOslRootUrl)
            .putBoolean(KEY_UNBLOCKER_PSIPHON_BEAST, unblockerPsiphonBeastMode)
            .putBoolean(KEY_PSIPHON_KEEP_SERVER, psiphonKeepServer)
            .apply()
    }

    /** Persist the same complete snapshot for the main app and isolated Hiddify test process. */
    fun save(context: Context, preferences: SharedPreferences) {
        validate()
        val atomic = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
        val output = atomic.startWrite()
        try {
            output.write(toJson().toString().toByteArray(StandardCharsets.UTF_8))
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
        save(preferences)
    }

    fun validate() {
        require(region in REGIONS) { "Unsupported region" }
        require(githubProxy.isBlank() || githubProxy.startsWith("https://") || githubProxy.startsWith("http://")) { "GitHub proxy must be an HTTP(S) URL" }
        require(defaultProxy in DEFAULT_PROXIES) { "Unsupported default proxy strategy" }
        require(defaultOutbound in DEFAULT_OUTBOUNDS)
        require(unownedTun in UNOWNED_TUN_MODES)
        require(ipv6Mode in IPV6_MODES)
        require(remoteDnsDomainStrategy in DOMAIN_STRATEGIES)
        require(directDnsDomainStrategy in DOMAIN_STRATEGIES)
        require(remoteDnsAddress.isNotBlank() && directDnsAddress.isNotBlank())
        require(tunImplementation in TUN_IMPLEMENTATIONS)
        require(mtu in 576..9000)
        require(routeExcludeAddress.all { it.matches(Regex("[0-9a-fA-F:.]+(?:/[0-9]{1,3})?")) })
        require(logLevel in LOG_LEVELS)
        require(fragmentPackets in FRAGMENT_PACKETS)
        require(isRange(fragmentSize) && isRange(fragmentSleep))
        require(fragmentMaxDelayMs in 0..5000)
        require(spoofMethod in SPOOF_METHODS)
        require(spoofTtl in 0..255)
        val rules = JSONObject(routeRuleJson)
        require(rules.optJSONArray("rules") != null) { "Routing rules JSON must contain a rules array" }
        require(chainStatus in CHAIN_STATUSES)
        require(extraSecurityMode in CHAIN_MODES)
        require(unblockerMode in CHAIN_MODES)
        require(extraSecurityWarpMtu in 0..9000 && unblockerWarpMtu in 0..9000)
        require(unblockerWarpEndpoint in WARP_ENDPOINTS)
        require(unblockerWarpCleanPort in 0..65535)
        require(isPsiphonRegion(extraSecurityPsiphonRegion) && isPsiphonRegion(unblockerPsiphonRegion))
        require(extraSecurityPsiphonProtocolMode in PSIPHON_PROTOCOLS)
        require(unblockerPsiphonProtocolMode in PSIPHON_PROTOCOLS)
        require(validOptionalHttps(extraSecurityPsiphonOslRootUrl))
        require(validOptionalHttps(unblockerPsiphonOslRootUrl))
        require(extraSecurityPsiphonProtocolMode != "inproxy") {
            "Psiphon in-proxy is only supported on the unblocker hop"
        }
        if (chainStatus == "unblocker" && unblockerMode == "psiphon" &&
            unblockerPsiphonProtocolMode == "inproxy") {
            require(unblockerPsiphonConduitPairingId.isNotBlank()) {
                "A Conduit pairing ID is required for in-proxy mode"
            }
        }
        if (chainStatus == "unblocker" && unblockerMode == "warp_masque") {
            require(unblockerWarpEndpoint != "custom") {
                "Custom WARP endpoints are not applied to MASQUE mode"
            }
        }
        if (chainStatus == "unblocker" && unblockerMode != "psiphon" &&
            unblockerWarpEndpoint == "custom") {
            require(unblockerWarpCleanIp.isNotBlank() && unblockerWarpCleanPort in 1..65535) {
                "Custom WARP endpoint requires an IP/hostname and port"
            }
        }
    }

    private fun toJson(): JSONObject = JSONObject()
        .put(KEY_REGION, region)
        .put(KEY_GITHUB_PROXY, githubProxy.trim())
        .put(KEY_DEFAULT_PROXY, defaultProxy)
        .put(KEY_BLOCK_QUIC, blockQuic)
        .put(KEY_DEFAULT_OUTBOUND, defaultOutbound)
        .put(KEY_UNOWNED_TUN, unownedTun)
        .put(KEY_STRICT_PROXY_FILTER, strictProxyFilter)
        .put(KEY_NETWORK_BONDING, networkBonding)
        .put(KEY_IPV6_MODE, ipv6Mode)
        .put(KEY_REMOTE_DNS_ADDRESS, remoteDnsAddress.trim())
        .put(KEY_REMOTE_DNS_ONLY, remoteDnsOnly)
        .put(KEY_REMOTE_DNS_STRATEGY, remoteDnsDomainStrategy)
        .put(KEY_DIRECT_DNS_ADDRESS, directDnsAddress.trim())
        .put(KEY_DIRECT_DNS_STRATEGY, directDnsDomainStrategy)
        .put(KEY_FAKE_DNS, enableFakeDns)
        .put(KEY_INDEPENDENT_DNS_CACHE, independentDnsCache)
        .put(KEY_RESOLVE_DESTINATION, resolveDestination)
        .put(KEY_STRICT_ROUTE, strictRoute)
        .put(KEY_TUN_IMPLEMENTATION, tunImplementation)
        .put(KEY_MTU, mtu)
        .put(KEY_AUTO_REDIRECT, autoRedirect)
        .put(KEY_ROUTE_EXCLUDE_ADDRESS, JSONArray(routeExcludeAddress))
        .put(KEY_FIND_PROCESS, findProcess)
        .put(KEY_LOG_LEVEL, logLevel)
        .put(KEY_TLS_FRAGMENT, enableTlsFragment)
        .put(KEY_FRAGMENT_PACKETS, fragmentPackets)
        .put(KEY_FRAGMENT_SIZE, fragmentSize)
        .put(KEY_FRAGMENT_SLEEP, fragmentSleep)
        .put(KEY_FRAGMENT_MAX_DELAY, fragmentMaxDelayMs)
        .put(KEY_MIXED_SNI_CASE, mixedSniCase)
        .put(KEY_SPOOF_SNI, spoofSni.trim())
        .put(KEY_SPOOF_METHOD, spoofMethod)
        .put(KEY_SPOOF_TTL, spoofTtl)
        .put(KEY_ROUTE_RULE_JSON, routeRuleJson)
        .put(KEY_CHAIN_STATUS, chainStatus)
        .put(KEY_EXTRA_SECURITY_MODE, extraSecurityMode)
        .put(KEY_EXTRA_SECURITY_WARP_LICENSE, extraSecurityWarpLicenseKey)
        .put(KEY_EXTRA_SECURITY_WARP_MTU, extraSecurityWarpMtu)
        .put(KEY_EXTRA_SECURITY_PSIPHON_REGION, extraSecurityPsiphonRegion)
        .put(KEY_EXTRA_SECURITY_PSIPHON_PROTOCOL, extraSecurityPsiphonProtocolMode)
        .put(KEY_EXTRA_SECURITY_PSIPHON_OSL, extraSecurityPsiphonOslRootUrl)
        .put(KEY_UNBLOCKER_MODE, unblockerMode)
        .put(KEY_UNBLOCKER_WARP_LICENSE, unblockerWarpLicenseKey)
        .put(KEY_UNBLOCKER_WARP_ENDPOINT, unblockerWarpEndpoint)
        .put(KEY_UNBLOCKER_WARP_CLEAN_IP, unblockerWarpCleanIp)
        .put(KEY_UNBLOCKER_WARP_CLEAN_PORT, unblockerWarpCleanPort)
        .put(KEY_UNBLOCKER_WARP_MTU, unblockerWarpMtu)
        .put(KEY_UNBLOCKER_PSIPHON_REGION, unblockerPsiphonRegion)
        .put(KEY_UNBLOCKER_PSIPHON_PROTOCOL, unblockerPsiphonProtocolMode)
        .put(KEY_UNBLOCKER_PSIPHON_CONDUIT, unblockerPsiphonConduitPairingId)
        .put(KEY_UNBLOCKER_PSIPHON_OSL, unblockerPsiphonOslRootUrl)
        .put(KEY_UNBLOCKER_PSIPHON_BEAST, unblockerPsiphonBeastMode)
        .put(KEY_PSIPHON_KEEP_SERVER, psiphonKeepServer)

    companion object {
        const val PREFERENCES_NAME = "goatvpn_settings"
        private const val FILE_NAME = "hiddify_network_settings.json"
        const val KEY_REGION = "hiddify_region"
        const val KEY_GITHUB_PROXY = "hiddify_github_proxy"
        const val KEY_DEFAULT_PROXY = "hiddify_default_proxy"
        const val KEY_BLOCK_QUIC = "hiddify_block_quic"
        const val KEY_DEFAULT_OUTBOUND = "hiddify_default_outbound"
        const val KEY_UNOWNED_TUN = "hiddify_unowned_tun"
        const val KEY_STRICT_PROXY_FILTER = "hiddify_strict_proxy_filter"
        const val KEY_NETWORK_BONDING = "hiddify_network_bonding"
        const val KEY_IPV6_MODE = "hiddify_ipv6_mode"
        const val KEY_REMOTE_DNS_ADDRESS = "hiddify_remote_dns_address"
        const val KEY_REMOTE_DNS_ONLY = "hiddify_remote_dns_only"
        const val KEY_REMOTE_DNS_STRATEGY = "hiddify_remote_dns_domain_strategy"
        const val KEY_DIRECT_DNS_ADDRESS = "hiddify_direct_dns_address"
        const val KEY_DIRECT_DNS_STRATEGY = "hiddify_direct_dns_domain_strategy"
        const val KEY_FAKE_DNS = "hiddify_enable_fake_dns"
        const val KEY_INDEPENDENT_DNS_CACHE = "hiddify_independent_dns_cache"
        const val KEY_RESOLVE_DESTINATION = "hiddify_resolve_destination"
        const val KEY_STRICT_ROUTE = "hiddify_strict_route"
        const val KEY_TUN_IMPLEMENTATION = "hiddify_tun_implementation"
        const val KEY_MTU = "hiddify_mtu"
        const val KEY_AUTO_REDIRECT = "hiddify_auto_redirect"
        const val KEY_ROUTE_EXCLUDE_ADDRESS = "hiddify_route_exclude_address"
        const val KEY_FIND_PROCESS = "hiddify_find_process"
        const val KEY_LOG_LEVEL = "hiddify_log_level"
        const val KEY_TLS_FRAGMENT = "hiddify_tls_fragment"
        const val KEY_FRAGMENT_PACKETS = "hiddify_fragment_packets"
        const val KEY_FRAGMENT_SIZE = "hiddify_fragment_size"
        const val KEY_FRAGMENT_SLEEP = "hiddify_fragment_sleep"
        const val KEY_FRAGMENT_MAX_DELAY = "hiddify_fragment_max_delay"
        const val KEY_MIXED_SNI_CASE = "hiddify_mixed_sni_case"
        const val KEY_SPOOF_SNI = "hiddify_spoof_sni"
        const val KEY_SPOOF_METHOD = "hiddify_spoof_method"
        const val KEY_SPOOF_TTL = "hiddify_spoof_ttl"
        const val KEY_ROUTE_RULE_JSON = "hiddify_route_rule_json"
        const val KEY_CHAIN_STATUS = "hiddify_chain_status"
        const val KEY_EXTRA_SECURITY_MODE = "hiddify_extra_security_mode"
        const val KEY_EXTRA_SECURITY_WARP_LICENSE = "hiddify_extra_security_warp_license"
        const val KEY_EXTRA_SECURITY_WARP_MTU = "hiddify_extra_security_warp_mtu"
        const val KEY_EXTRA_SECURITY_PSIPHON_REGION = "hiddify_extra_security_psiphon_region"
        const val KEY_EXTRA_SECURITY_PSIPHON_PROTOCOL = "hiddify_extra_security_psiphon_protocol"
        const val KEY_EXTRA_SECURITY_PSIPHON_OSL = "hiddify_extra_security_psiphon_osl"
        const val KEY_UNBLOCKER_MODE = "hiddify_unblocker_mode"
        const val KEY_UNBLOCKER_WARP_LICENSE = "hiddify_unblocker_warp_license"
        const val KEY_UNBLOCKER_WARP_ENDPOINT = "hiddify_unblocker_warp_endpoint"
        const val KEY_UNBLOCKER_WARP_CLEAN_IP = "hiddify_unblocker_warp_clean_ip"
        const val KEY_UNBLOCKER_WARP_CLEAN_PORT = "hiddify_unblocker_warp_clean_port"
        const val KEY_UNBLOCKER_WARP_MTU = "hiddify_unblocker_warp_mtu"
        const val KEY_UNBLOCKER_PSIPHON_REGION = "hiddify_unblocker_psiphon_region"
        const val KEY_UNBLOCKER_PSIPHON_PROTOCOL = "hiddify_unblocker_psiphon_protocol"
        const val KEY_UNBLOCKER_PSIPHON_CONDUIT = "hiddify_unblocker_psiphon_conduit"
        const val KEY_UNBLOCKER_PSIPHON_OSL = "hiddify_unblocker_psiphon_osl"
        const val KEY_UNBLOCKER_PSIPHON_BEAST = "hiddify_unblocker_psiphon_beast"
        const val KEY_PSIPHON_KEEP_SERVER = "hiddify_psiphon_keep_server"

        val REGIONS = setOf("other", "ir", "cn", "ru", "af", "id", "tr", "br")
        val DEFAULT_PROXIES = setOf("lowest", "stable", "spread", "first-alive", "gaming", "streaming", "speed")
        val DEFAULT_OUTBOUNDS = setOf("proxy", "direct", "block")
        val UNOWNED_TUN_MODES = setOf("", "block", "bypass")
        val IPV6_MODES = setOf("ipv4_only", "prefer_ipv4", "prefer_ipv6")
        val DOMAIN_STRATEGIES = setOf("", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")
        val TUN_IMPLEMENTATIONS = setOf("sing15", "system", "gvisor", "mixed")
        val LOG_LEVELS = setOf("trace", "debug", "info", "warn", "error", "fatal", "panic", "disabled")
        val FRAGMENT_PACKETS = setOf("tlshello", "sni", "1-1", "1-2", "1-3", "1-4", "1-5")
        val SPOOF_METHODS = setOf("wrong-sequence", "wrong-checksum", "wrong-ack", "wrong-md5", "wrong-timestamp", "fake-ttl", "embed")
        val CHAIN_STATUSES = setOf("off", "extra_security", "unblocker")
        val CHAIN_MODES = setOf("warp_auto", "warp", "warp_masque", "warp_awg", "psiphon")
        val WARP_ENDPOINTS = setOf("profile", "scan", "custom")
        val PSIPHON_PROTOCOLS = setOf("auto", "direct", "cdn", "inproxy")

        private fun isRange(value: String): Boolean {
            val parts = value.split("-")
            if (parts.size !in 1..2) return false
            val numbers = parts.map { it.toIntOrNull() ?: return false }
            return numbers.all { it >= 0 } && (numbers.size == 1 || numbers[0] <= numbers[1])
        }

        private fun isPsiphonRegion(value: String): Boolean =
            value.equals("auto", ignoreCase = true) || value.matches(Regex("[A-Za-z]{2}"))

        private fun validOptionalHttps(value: String): Boolean =
            value.isBlank() || value.startsWith("https://", ignoreCase = true)

        fun load(context: Context): GoatHiddifyNetworkSettings {
            val fromFile = runCatching {
                val atomic = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
                val json = atomic.openRead().use { input ->
                    JSONObject(String(input.readBytes(), StandardCharsets.UTF_8))
                }
                fromJson(json)
            }.getOrNull()
            return fromFile ?: load(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))
        }

        private fun fromJson(json: JSONObject) = GoatHiddifyNetworkSettings(
            region = json.optString(KEY_REGION, "other"),
            githubProxy = json.optString(KEY_GITHUB_PROXY, ""),
            defaultProxy = json.optString(KEY_DEFAULT_PROXY, "lowest"),
            blockQuic = json.optBoolean(KEY_BLOCK_QUIC, true),
            defaultOutbound = json.optString(KEY_DEFAULT_OUTBOUND, "proxy"),
            unownedTun = json.optString(KEY_UNOWNED_TUN, ""),
            strictProxyFilter = json.optBoolean(KEY_STRICT_PROXY_FILTER, false),
            networkBonding = json.optBoolean(KEY_NETWORK_BONDING, false),
            ipv6Mode = json.optString(KEY_IPV6_MODE, "ipv4_only"),
            remoteDnsAddress = json.optString(KEY_REMOTE_DNS_ADDRESS, "tcp://8.8.8.8"),
            remoteDnsOnly = json.optBoolean(KEY_REMOTE_DNS_ONLY, false),
            remoteDnsDomainStrategy = json.optString(KEY_REMOTE_DNS_STRATEGY, ""),
            directDnsAddress = json.optString(KEY_DIRECT_DNS_ADDRESS, "1.1.1.1"),
            directDnsDomainStrategy = json.optString(KEY_DIRECT_DNS_STRATEGY, ""),
            enableFakeDns = json.optBoolean(KEY_FAKE_DNS, false),
            independentDnsCache = json.optBoolean(KEY_INDEPENDENT_DNS_CACHE, true),
            resolveDestination = json.optBoolean(KEY_RESOLVE_DESTINATION, true),
            strictRoute = json.optBoolean(KEY_STRICT_ROUTE, true),
            tunImplementation = json.optString(KEY_TUN_IMPLEMENTATION, "sing15"),
            mtu = json.optInt(KEY_MTU, 9000),
            autoRedirect = json.optBoolean(KEY_AUTO_REDIRECT, true),
            routeExcludeAddress = json.optJSONArray(KEY_ROUTE_EXCLUDE_ADDRESS)?.let { a ->
                (0 until a.length()).mapNotNull { index -> a.optString(index).takeIf { it.isNotBlank() } }
            } ?: emptyList(),
            findProcess = json.optBoolean(KEY_FIND_PROCESS, false),
            logLevel = json.optString(KEY_LOG_LEVEL, "warn"),
            enableTlsFragment = json.optBoolean(KEY_TLS_FRAGMENT, false),
            fragmentPackets = json.optString(KEY_FRAGMENT_PACKETS, "tlshello"),
            fragmentSize = json.optString(KEY_FRAGMENT_SIZE, "10-100"),
            fragmentSleep = json.optString(KEY_FRAGMENT_SLEEP, "50-200"),
            fragmentMaxDelayMs = json.optInt(KEY_FRAGMENT_MAX_DELAY, 0),
            mixedSniCase = json.optBoolean(KEY_MIXED_SNI_CASE, false),
            spoofSni = json.optString(KEY_SPOOF_SNI, ""),
            spoofMethod = json.optString(KEY_SPOOF_METHOD, "wrong-sequence"),
            spoofTtl = json.optInt(KEY_SPOOF_TTL, 0),
            routeRuleJson = json.optString(KEY_ROUTE_RULE_JSON, """{"rules":[]}"""),
            chainStatus = json.optString(KEY_CHAIN_STATUS, "off"),
            extraSecurityMode = json.optString(KEY_EXTRA_SECURITY_MODE, "warp_auto"),
            extraSecurityWarpLicenseKey = json.optString(KEY_EXTRA_SECURITY_WARP_LICENSE, ""),
            extraSecurityWarpMtu = json.optInt(KEY_EXTRA_SECURITY_WARP_MTU, 0),
            extraSecurityPsiphonRegion = json.optString(KEY_EXTRA_SECURITY_PSIPHON_REGION, "auto"),
            extraSecurityPsiphonProtocolMode = json.optString(KEY_EXTRA_SECURITY_PSIPHON_PROTOCOL, "auto"),
            extraSecurityPsiphonOslRootUrl = json.optString(KEY_EXTRA_SECURITY_PSIPHON_OSL, ""),
            unblockerMode = json.optString(KEY_UNBLOCKER_MODE, "psiphon"),
            unblockerWarpLicenseKey = json.optString(KEY_UNBLOCKER_WARP_LICENSE, ""),
            unblockerWarpEndpoint = json.optString(KEY_UNBLOCKER_WARP_ENDPOINT, "scan"),
            unblockerWarpCleanIp = json.optString(KEY_UNBLOCKER_WARP_CLEAN_IP, ""),
            unblockerWarpCleanPort = json.optInt(KEY_UNBLOCKER_WARP_CLEAN_PORT, 0),
            unblockerWarpMtu = json.optInt(KEY_UNBLOCKER_WARP_MTU, 0),
            unblockerPsiphonRegion = json.optString(KEY_UNBLOCKER_PSIPHON_REGION, "auto"),
            unblockerPsiphonProtocolMode = json.optString(KEY_UNBLOCKER_PSIPHON_PROTOCOL, "auto"),
            unblockerPsiphonConduitPairingId = json.optString(KEY_UNBLOCKER_PSIPHON_CONDUIT, ""),
            unblockerPsiphonOslRootUrl = json.optString(KEY_UNBLOCKER_PSIPHON_OSL, ""),
            unblockerPsiphonBeastMode = json.optBoolean(KEY_UNBLOCKER_PSIPHON_BEAST, false),
            psiphonKeepServer = json.optBoolean(KEY_PSIPHON_KEEP_SERVER, false),
        ).let { settings -> runCatching { settings.validate(); settings }.getOrElse { GoatHiddifyNetworkSettings() } }

        fun load(preferences: SharedPreferences): GoatHiddifyNetworkSettings {
            val json = JSONObject()
            preferences.all.forEach { (key, value) ->
                when (value) {
                    is String -> json.put(key, value)
                    is Boolean -> json.put(key, value)
                    is Int -> json.put(key, value)
                }
            }
            return fromJson(json)
        }
    }
}
