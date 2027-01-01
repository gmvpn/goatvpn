package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * User-owned settings that are translated to Hiddify Core options.
 * Defaults follow Hiddify Next 6.4.0 / Core c7bc366c for Android where applicable.
 */
internal data class GoatHiddifyNetworkSettings(
    val region: String = "other",
    val defaultProxy: String = "lowest",
    val blockQuic: Boolean = true,
    val defaultOutbound: String = "proxy",
    val strictProxyFilter: Boolean = false,
    val networkBonding: Boolean = false,
    val ipv6Mode: String = "ipv4_only",
    val remoteDnsAddress: String = "tcp://8.8.8.8",
    val remoteDnsOnly: Boolean = false,
    val remoteDnsDomainStrategy: String = "",
    val directDnsAddress: String = "udp://1.1.1.1",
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
) {
    fun save(preferences: SharedPreferences) {
        validate()
        val e = preferences.edit()
            .putString(KEY_REGION, region)
            .putString(KEY_DEFAULT_PROXY, defaultProxy)
            .putBoolean(KEY_BLOCK_QUIC, blockQuic)
            .putString(KEY_DEFAULT_OUTBOUND, defaultOutbound)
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
        e.apply()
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
        require(defaultProxy in DEFAULT_PROXIES) { "Unsupported default proxy strategy" }
        require(defaultOutbound in DEFAULT_OUTBOUNDS) { "Unsupported default outbound" }
        require(ipv6Mode in IPV6_MODES)
        require(remoteDnsDomainStrategy in DOMAIN_STRATEGIES)
        require(directDnsDomainStrategy in DOMAIN_STRATEGIES)
        require(remoteDnsAddress.isNotBlank() && directDnsAddress.isNotBlank())
        require(tunImplementation in TUN_IMPLEMENTATIONS)
        require(mtu in 576..9000) { "MTU must be between 576 and 9000" }
        require(routeExcludeAddress.all { it.matches(Regex("[0-9a-fA-F:.]+(?:/[0-9]{1,3})?")) }) {
            "Route exclusions must be IP addresses or CIDR ranges"
        }
        require(logLevel in LOG_LEVELS)
        require(fragmentPackets in FRAGMENT_PACKETS)
        require(isRange(fragmentSize) && isRange(fragmentSleep))
        require(fragmentMaxDelayMs in 0..5000)
        require(spoofMethod in SPOOF_METHODS)
        require(spoofTtl in 0..255)
    }

    private fun toJson(): JSONObject = JSONObject()
        .put(KEY_REGION, region)
        .put(KEY_DEFAULT_PROXY, defaultProxy)
        .put(KEY_BLOCK_QUIC, blockQuic)
        .put(KEY_DEFAULT_OUTBOUND, defaultOutbound)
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

    companion object {
        const val PREFERENCES_NAME = "goatvpn_settings"
        private const val FILE_NAME = "hiddify_network_settings.json"
        const val KEY_REGION = "hiddify_region"
        const val KEY_DEFAULT_PROXY = "hiddify_default_proxy"
        const val KEY_BLOCK_QUIC = "hiddify_block_quic"
        const val KEY_DEFAULT_OUTBOUND = "hiddify_default_outbound"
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

        val REGIONS = setOf("other", "ir", "cn", "ru", "af", "id")
        val DEFAULT_PROXIES = setOf("lowest", "first")
        val DEFAULT_OUTBOUNDS = setOf("proxy", "direct", "block")
        val IPV6_MODES = setOf("ipv4_only", "prefer_ipv4", "prefer_ipv6")
        val DOMAIN_STRATEGIES = setOf("", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")
        val TUN_IMPLEMENTATIONS = setOf("sing15", "system", "gvisor", "mixed")
        val LOG_LEVELS = setOf("trace", "debug", "info", "warn", "error", "fatal", "panic", "disabled")
        val FRAGMENT_PACKETS = setOf("tlshello", "sni", "1-1", "1-2", "1-3", "1-4", "1-5")
        val SPOOF_METHODS = setOf("wrong-sequence", "wrong-checksum", "wrong-ack", "wrong-md5", "wrong-timestamp", "fake-ttl", "embed")

        private fun isRange(value: String): Boolean {
            val parts = value.split("-")
            if (parts.size !in 1..2) return false
            val numbers = parts.map { it.toIntOrNull() ?: return false }
            return numbers.all { it >= 0 } && (numbers.size == 1 || numbers[0] <= numbers[1])
        }

        fun load(context: Context): GoatHiddifyNetworkSettings {
            val fromFile = runCatching {
                val atomic = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
                val json = atomic.openRead().use { input ->
                    JSONObject(String(input.readBytes(), StandardCharsets.UTF_8))
                }
                fromJson(json)
            }.getOrNull()
            return fromFile ?: load(
                context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            )
        }

        private fun fromJson(json: JSONObject) = GoatHiddifyNetworkSettings(
            region = json.optString(KEY_REGION, "other"),
            defaultProxy = json.optString(KEY_DEFAULT_PROXY, "lowest"),
            blockQuic = json.optBoolean(KEY_BLOCK_QUIC, true),
            defaultOutbound = json.optString(KEY_DEFAULT_OUTBOUND, "proxy"),
            strictProxyFilter = json.optBoolean(KEY_STRICT_PROXY_FILTER, false),
            networkBonding = json.optBoolean(KEY_NETWORK_BONDING, false),
            ipv6Mode = json.optString(KEY_IPV6_MODE, "ipv4_only"),
            remoteDnsAddress = json.optString(KEY_REMOTE_DNS_ADDRESS, "tcp://8.8.8.8"),
            remoteDnsOnly = json.optBoolean(KEY_REMOTE_DNS_ONLY, false),
            remoteDnsDomainStrategy = json.optString(KEY_REMOTE_DNS_STRATEGY, ""),
            directDnsAddress = json.optString(KEY_DIRECT_DNS_ADDRESS, "udp://1.1.1.1"),
            directDnsDomainStrategy = json.optString(KEY_DIRECT_DNS_STRATEGY, ""),
            enableFakeDns = json.optBoolean(KEY_FAKE_DNS, false),
            independentDnsCache = json.optBoolean(KEY_INDEPENDENT_DNS_CACHE, true),
            resolveDestination = json.optBoolean(KEY_RESOLVE_DESTINATION, true),
            strictRoute = json.optBoolean(KEY_STRICT_ROUTE, true),
            tunImplementation = json.optString(KEY_TUN_IMPLEMENTATION, "sing15"),
            mtu = json.optInt(KEY_MTU, 9000),
            autoRedirect = json.optBoolean(KEY_AUTO_REDIRECT, true),
            routeExcludeAddress = json.optJSONArray(KEY_ROUTE_EXCLUDE_ADDRESS)?.let { a ->
                (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }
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
        ).let { runCatching { it.validate(); it }.getOrElse { GoatHiddifyNetworkSettings() } }

        fun load(preferences: SharedPreferences): GoatHiddifyNetworkSettings {
            val json = JSONObject()
                .put(KEY_REGION, preferences.getString(KEY_REGION, "other"))
                .put(KEY_DEFAULT_PROXY, preferences.getString(KEY_DEFAULT_PROXY, "lowest"))
                .put(KEY_BLOCK_QUIC, preferences.getBoolean(KEY_BLOCK_QUIC, true))
                .put(KEY_DEFAULT_OUTBOUND, preferences.getString(KEY_DEFAULT_OUTBOUND, "proxy"))
                .put(KEY_STRICT_PROXY_FILTER, preferences.getBoolean(KEY_STRICT_PROXY_FILTER, false))
                .put(KEY_NETWORK_BONDING, preferences.getBoolean(KEY_NETWORK_BONDING, false))
                .put(KEY_IPV6_MODE, preferences.getString(KEY_IPV6_MODE, "ipv4_only"))
                .put(KEY_REMOTE_DNS_ADDRESS, preferences.getString(KEY_REMOTE_DNS_ADDRESS, "tcp://8.8.8.8"))
                .put(KEY_REMOTE_DNS_ONLY, preferences.getBoolean(KEY_REMOTE_DNS_ONLY, false))
                .put(KEY_REMOTE_DNS_STRATEGY, preferences.getString(KEY_REMOTE_DNS_STRATEGY, ""))
                .put(KEY_DIRECT_DNS_ADDRESS, preferences.getString(KEY_DIRECT_DNS_ADDRESS, "udp://1.1.1.1"))
                .put(KEY_DIRECT_DNS_STRATEGY, preferences.getString(KEY_DIRECT_DNS_STRATEGY, ""))
                .put(KEY_FAKE_DNS, preferences.getBoolean(KEY_FAKE_DNS, false))
                .put(KEY_INDEPENDENT_DNS_CACHE, preferences.getBoolean(KEY_INDEPENDENT_DNS_CACHE, true))
                .put(KEY_RESOLVE_DESTINATION, preferences.getBoolean(KEY_RESOLVE_DESTINATION, true))
                .put(KEY_STRICT_ROUTE, preferences.getBoolean(KEY_STRICT_ROUTE, true))
                .put(KEY_TUN_IMPLEMENTATION, preferences.getString(KEY_TUN_IMPLEMENTATION, "sing15"))
                .put(KEY_MTU, preferences.getInt(KEY_MTU, 9000))
                .put(KEY_AUTO_REDIRECT, preferences.getBoolean(KEY_AUTO_REDIRECT, true))
                .put(KEY_ROUTE_EXCLUDE_ADDRESS, preferences.getString(KEY_ROUTE_EXCLUDE_ADDRESS, "[]"))
                .put(KEY_FIND_PROCESS, preferences.getBoolean(KEY_FIND_PROCESS, false))
                .put(KEY_LOG_LEVEL, preferences.getString(KEY_LOG_LEVEL, "warn"))
                .put(KEY_TLS_FRAGMENT, preferences.getBoolean(KEY_TLS_FRAGMENT, false))
                .put(KEY_FRAGMENT_PACKETS, preferences.getString(KEY_FRAGMENT_PACKETS, "tlshello"))
                .put(KEY_FRAGMENT_SIZE, preferences.getString(KEY_FRAGMENT_SIZE, "10-100"))
                .put(KEY_FRAGMENT_SLEEP, preferences.getString(KEY_FRAGMENT_SLEEP, "50-200"))
                .put(KEY_FRAGMENT_MAX_DELAY, preferences.getInt(KEY_FRAGMENT_MAX_DELAY, 0))
                .put(KEY_MIXED_SNI_CASE, preferences.getBoolean(KEY_MIXED_SNI_CASE, false))
                .put(KEY_SPOOF_SNI, preferences.getString(KEY_SPOOF_SNI, ""))
                .put(KEY_SPOOF_METHOD, preferences.getString(KEY_SPOOF_METHOD, "wrong-sequence"))
                .put(KEY_SPOOF_TTL, preferences.getInt(KEY_SPOOF_TTL, 0))
            return fromJson(json)
        }
    }
}
