package com.gmvpn.engine

import android.net.Network
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Resolves proxy bootstrap hostnames without accepting known carrier DNS-injection
 * ranges. It first tries the physical network resolver, then pinned-IP DoH
 * endpoints so the DoH provider hostname itself never needs local DNS.
 */
object PhysicalDnsResolver {
    data class Result(
        val addresses: List<InetAddress>,
        val source: String
    )

    private data class Provider(
        val host: String,
        val ip: String,
        val path: String,
        val source: String
    )

    private val providers = listOf(
        Provider("cloudflare-dns.com", "1.1.1.1", "/dns-query", "CLOUDFLARE_DOH"),
        Provider("dns.google", "8.8.8.8", "/resolve", "GOOGLE_DOH")
    )

    fun resolve(hostname: String, family: String, network: Network): Result {
        val normalizedFamily = family.uppercase()
        require(normalizedFamily in setOf("AUTO", "IPV4", "IPV6")) {
            "Unsupported bootstrap DNS family: $family"
        }

        val systemAnswers = runCatching { network.getAllByName(hostname).toList() }
            .getOrDefault(emptyList())
        var merged = mergeAndOrder(systemAnswers, emptyList(), normalizedFamily)
        val hasUsableSystemAnswers = merged.isNotEmpty()
        if (!needsDohCompletion(merged, normalizedFamily)) {
            return Result(merged, "SYSTEM")
        }

        val sources = mutableListOf<String>()
        for (provider in providers) {
            // A partial system answer is not sufficient for dual-stack proxy
            // bootstrap. Query both record families and merge only usable answers.
            val dohAnswers = queryDoh(network, hostname, normalizedFamily, provider)
            if (filterUsable(dohAnswers, normalizedFamily).isNotEmpty()) sources += provider.source
            merged = mergeAndOrder(merged, dohAnswers, normalizedFamily)
            if (!needsDohCompletion(merged, normalizedFamily)) break
        }
        val source = when {
            merged.isEmpty() -> "UNRESOLVED"
            sources.isEmpty() -> "SYSTEM_PARTIAL"
            else -> (listOf("SYSTEM").takeIf { hasUsableSystemAnswers }.orEmpty() + sources)
                .distinct().joinToString("+")
        }
        return Result(merged, source)
    }

    private fun queryDoh(
        network: Network,
        hostname: String,
        family: String,
        provider: Provider
    ): List<InetAddress> {
        val client = runCatching {
            OkHttpClient.Builder()
                .socketFactory(network.socketFactory)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        return when (hostname.lowercase()) {
                            provider.host -> listOf(InetAddress.getByName(provider.ip))
                            else -> Dns.SYSTEM.lookup(hostname)
                        }
                    }
                })
                .proxy(Proxy.NO_PROXY)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .build()
        }.getOrNull() ?: return emptyList()

        return try {
            // IPV6 is a preference, not a strict filter: query both records
            // so the caller can keep IPv4 as a fallback (v2rayNG/Hiddify behavior).
            val queryTypes = if (family == "IPV4") listOf("A") else listOf("A", "AAAA")
            val addresses = mutableListOf<InetAddress>()
            for (queryType in queryTypes) {
                val encodedName = URLEncoder.encode(hostname, "UTF-8")
                val url = "https://${provider.host}${provider.path}?name=$encodedName&type=$queryType"
                val request = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build()
                runCatching {
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@use
                        val payload = response.body?.string().orEmpty()
                        val answers = JSONObject(payload).optJSONArray("Answer") ?: return@use
                        for (index in 0 until answers.length()) {
                            val answer = answers.optJSONObject(index) ?: continue
                            val type = answer.optInt("type")
                            if ((queryType == "A" && type != 1) ||
                                (queryType == "AAAA" && type != 28)
                            ) continue
                            parseAddress(answer.optString("data"))?.let(addresses::add)
                        }
                    }
                }
            }
            addresses.distinctBy { it.hostAddress }
        } finally {
            runCatching { client.connectionPool.evictAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
        }
    }

    /**
     * AUTO and IPV6 require a dual-stack bootstrap set when both families can
     * be resolved. IPV6 changes ordering only; it never discards IPv4 fallback.
     */
    internal fun needsDohCompletion(addresses: List<InetAddress>, family: String): Boolean {
        if (family == "IPV4") return addresses.none { it is Inet4Address }
        return addresses.none { it is Inet4Address } || addresses.none { it is Inet6Address }
    }

    internal fun mergeAndOrder(
        systemAnswers: List<InetAddress>,
        dohAnswers: List<InetAddress>,
        family: String
    ): List<InetAddress> {
        require(family in setOf("AUTO", "IPV4", "IPV6")) {
            "Unsupported bootstrap DNS family: $family"
        }
        val merged = filterUsable(systemAnswers + dohAnswers, family)
        return when (family) {
            "IPV6" -> merged.sortedBy { if (it is Inet6Address) 0 else 1 }
            else -> merged.sortedBy { if (it is Inet4Address) 0 else 1 }
        }
    }

    internal fun filterUsable(addresses: List<InetAddress>, family: String): List<InetAddress> =
        addresses.distinctBy { it.hostAddress }.filter { address ->
            val correctFamily = when (family) {
                "IPV4" -> address is Inet4Address
                "IPV6", "AUTO" -> address is Inet4Address || address is Inet6Address
                else -> false
            }
            correctFamily && isUsable(address)
        }

    private fun isUsable(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        if (address is Inet4Address && bytes.size == 4) {
            return !(
                (bytes[0].toInt() and 0xff) == 10 &&
                    (bytes[1].toInt() and 0xff) == 10 &&
                    (bytes[2].toInt() and 0xff) == 34
            )
        }
        if (address is Inet6Address && bytes.size == 16) {
            // Carrier-injected IPv6 range: 2001:4188:2:600:10:10:34:0/120.
            val prefix = byteArrayOf(
                0x20.toByte(), 0x01.toByte(), 0x41.toByte(), 0x88.toByte(),
                0x00, 0x02, 0x06, 0x00, 0x00, 0x10, 0x00, 0x10, 0x00, 0x34, 0x00
            )
            if (bytes.copyOf(prefix.size).contentEquals(prefix)) return false
        }
        return true
    }

    private fun parseAddress(value: String): InetAddress? {
        val host = value.trim().removePrefix("[").substringBefore("]").substringBefore('%')
        val looksLikeIp = host.contains(':') ||
            host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        if (!looksLikeIp) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }
}
