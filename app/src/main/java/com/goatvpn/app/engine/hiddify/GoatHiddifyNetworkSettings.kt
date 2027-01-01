package com.goatvpn.app.engine.hiddify

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/** User-editable DNS and IP-family options passed directly to Hiddify Core. */
internal data class GoatHiddifyNetworkSettings(
    val ipv6Mode: String = "ipv4_only",
    val remoteDnsAddress: String = "tcp://8.8.8.8",
    val remoteDnsOnly: Boolean = false,
    val remoteDnsDomainStrategy: String = "",
    val directDnsAddress: String = "1.1.1.1",
    val directDnsDomainStrategy: String = "",
    val enableFakeDns: Boolean = false,
) {
    fun save(preferences: SharedPreferences) {
        validate()
        preferences.edit()
            .putString(KEY_IPV6_MODE, ipv6Mode)
            .putString(KEY_REMOTE_DNS_ADDRESS, remoteDnsAddress.trim())
            .putBoolean(KEY_REMOTE_DNS_ONLY, remoteDnsOnly)
            .putString(KEY_REMOTE_DNS_STRATEGY, remoteDnsDomainStrategy)
            .putString(KEY_DIRECT_DNS_ADDRESS, directDnsAddress.trim())
            .putString(KEY_DIRECT_DNS_STRATEGY, directDnsDomainStrategy)
            .putBoolean(KEY_FAKE_DNS, enableFakeDns)
            .apply()
    }

    /** Persist settings for both the app process and isolated Hiddify test process. */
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

    private fun validate() {
        require(ipv6Mode in IPV6_MODES)
        require(remoteDnsDomainStrategy in DOMAIN_STRATEGIES)
        require(directDnsDomainStrategy in DOMAIN_STRATEGIES)
        require(remoteDnsAddress.isNotBlank() && directDnsAddress.isNotBlank())
    }

    private fun toJson(): JSONObject = JSONObject()
        .put(KEY_IPV6_MODE, ipv6Mode)
        .put(KEY_REMOTE_DNS_ADDRESS, remoteDnsAddress.trim())
        .put(KEY_REMOTE_DNS_ONLY, remoteDnsOnly)
        .put(KEY_REMOTE_DNS_STRATEGY, remoteDnsDomainStrategy)
        .put(KEY_DIRECT_DNS_ADDRESS, directDnsAddress.trim())
        .put(KEY_DIRECT_DNS_STRATEGY, directDnsDomainStrategy)
        .put(KEY_FAKE_DNS, enableFakeDns)

    companion object {
        const val PREFERENCES_NAME = "goatvpn_settings"
        private const val FILE_NAME = "hiddify_network_settings.json"
        const val KEY_IPV6_MODE = "hiddify_ipv6_mode"
        const val KEY_REMOTE_DNS_ADDRESS = "hiddify_remote_dns_address"
        const val KEY_REMOTE_DNS_ONLY = "hiddify_remote_dns_only"
        const val KEY_REMOTE_DNS_STRATEGY = "hiddify_remote_dns_domain_strategy"
        const val KEY_DIRECT_DNS_ADDRESS = "hiddify_direct_dns_address"
        const val KEY_DIRECT_DNS_STRATEGY = "hiddify_direct_dns_domain_strategy"
        const val KEY_FAKE_DNS = "hiddify_enable_fake_dns"

        val IPV6_MODES = setOf("ipv4_only", "prefer_ipv4", "prefer_ipv6")
        val DOMAIN_STRATEGIES = setOf("", "prefer_ipv4", "prefer_ipv6", "ipv4_only", "ipv6_only")

        fun load(context: Context): GoatHiddifyNetworkSettings {
            val fileSettings = runCatching {
                val atomic = AtomicFile(File(context.applicationContext.filesDir, FILE_NAME))
                val json = atomic.openRead().use { input ->
                    JSONObject(String(input.readBytes(), StandardCharsets.UTF_8))
                }
                GoatHiddifyNetworkSettings(
                    ipv6Mode = json.optString(KEY_IPV6_MODE, "ipv4_only")
                        .takeIf { it in IPV6_MODES } ?: "ipv4_only",
                    remoteDnsAddress = json.optString(KEY_REMOTE_DNS_ADDRESS, "tcp://8.8.8.8")
                        .trim().takeIf { it.isNotEmpty() } ?: "tcp://8.8.8.8",
                    remoteDnsOnly = json.optBoolean(KEY_REMOTE_DNS_ONLY, false),
                    remoteDnsDomainStrategy = json.optString(KEY_REMOTE_DNS_STRATEGY, "")
                        .takeIf { it in DOMAIN_STRATEGIES } ?: "",
                    directDnsAddress = json.optString(KEY_DIRECT_DNS_ADDRESS, "1.1.1.1")
                        .trim().takeIf { it.isNotEmpty() } ?: "1.1.1.1",
                    directDnsDomainStrategy = json.optString(KEY_DIRECT_DNS_STRATEGY, "")
                        .takeIf { it in DOMAIN_STRATEGIES } ?: "",
                    enableFakeDns = json.optBoolean(KEY_FAKE_DNS, false),
                )
            }.getOrNull()
            return fileSettings ?: load(
                context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            )
        }

        fun load(preferences: SharedPreferences): GoatHiddifyNetworkSettings =
            GoatHiddifyNetworkSettings(
                ipv6Mode = preferences.getString(KEY_IPV6_MODE, "ipv4_only")
                    ?.takeIf { it in IPV6_MODES } ?: "ipv4_only",
                remoteDnsAddress = preferences.getString(KEY_REMOTE_DNS_ADDRESS, "tcp://8.8.8.8")
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: "tcp://8.8.8.8",
                remoteDnsOnly = preferences.getBoolean(KEY_REMOTE_DNS_ONLY, false),
                remoteDnsDomainStrategy = preferences.getString(KEY_REMOTE_DNS_STRATEGY, "")
                    ?.takeIf { it in DOMAIN_STRATEGIES } ?: "",
                directDnsAddress = preferences.getString(KEY_DIRECT_DNS_ADDRESS, "1.1.1.1")
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: "1.1.1.1",
                directDnsDomainStrategy = preferences.getString(KEY_DIRECT_DNS_STRATEGY, "")
                    ?.takeIf { it in DOMAIN_STRATEGIES } ?: "",
                enableFakeDns = preferences.getBoolean(KEY_FAKE_DNS, false),
            )
    }
}
