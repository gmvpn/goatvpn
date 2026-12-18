package com.goatvpn.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * Resolves proxy-server hostnames on the physical network and supplies the
 * resulting A/AAAA set to Xray through dns.hosts.
 *
 * This avoids Xray's localdns path (which bypasses LibXray.SetDNS on the
 * DialerController path) while preserving the original hostname for TLS SNI
 * and certificate verification. AUTO keeps both families and uses Xray's
 * Happy Eyeballs dialer, preferring IPv4 for the initial attempt.
 */
internal object XrayIpFamilyPolicy {
    const val AUTO = "AUTO"
    const val IPV4 = "IPV4"
    const val IPV6 = "IPV6"

    // The selector enforces a family by retaining only matching A or AAAA records.
    const val FORCING_SUPPORTED = true

    data class Result(
        val dnsHosts: JSONObject,
        val resolvedHostCount: Int,
        val selectedAddressCount: Int,
        val unresolvedHostCount: Int
    )

    fun apply(
        outbounds: JSONArray,
        family: String,
        resolveHost: (String) -> List<InetAddress>
    ): Result = apply(outbounds, family) { hostname, _ -> resolveHost(hostname) }

    fun apply(
        outbounds: JSONArray,
        family: String,
        resolveHost: (String, String) -> List<InetAddress>
    ): Result = apply(outbounds, family, strict = true, resolveHost = resolveHost)

    fun apply(
        outbounds: JSONArray,
        family: String,
        strict: Boolean,
        resolveHost: (String, String) -> List<InetAddress>
    ): Result {
        require(family == AUTO || family == IPV4 || family == IPV6) {
            "Unsupported IP family: $family"
        }

        val hosts = JSONObject()
        var resolvedHostCount = 0
        var selectedAddressCount = 0
        var unresolvedHostCount = 0

        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(index) ?: continue
            val protocol = outbound.optString("protocol").lowercase()
            if (protocol in setOf("freedom", "blackhole", "dns")) continue

            val settings = outbound.optJSONObject("settings") ?: continue
            val targets = mutableListOf<JSONObject>()
            settings.optJSONArray("vnext")?.let { array ->
                for (targetIndex in 0 until array.length()) {
                    array.optJSONObject(targetIndex)?.let(targets::add)
                }
            }
            settings.optJSONArray("servers")?.let { array ->
                for (targetIndex in 0 until array.length()) {
                    array.optJSONObject(targetIndex)?.let(targets::add)
                }
            }
            if (protocol == "masque" && settings.optString("address").isNotBlank()) {
                targets += JSONObject().put("address", extractEndpointHost(settings.optString("address")))
            }
            if (protocol == "wireguard") {
                settings.optJSONArray("peers")?.let { peers ->
                    for (peerIndex in 0 until peers.length()) {
                        val endpoint = peers.optJSONObject(peerIndex)?.optString("endpoint").orEmpty()
                        val host = extractEndpointHost(endpoint)
                        if (host.isNotBlank()) targets += JSONObject().put("address", host)
                    }
                }
            }

            var outboundNeedsUseIp = false
            for (target in targets) {
                val hostname = target.optString("address").trim()
                if (hostname.isBlank()) continue
                val literal = parseIpLiteral(hostname)
                if (literal != null) {
                    val incompatibleLiteral = (family == IPV4 && literal !is Inet4Address) ||
                        (family == IPV6 && literal !is Inet6Address)
                    if (incompatibleLiteral) {
                        if (strict) {
                            throw IllegalStateException(
                                "Outbound $index server literal is incompatible with active family $family"
                            )
                        }
                        unresolvedHostCount++
                    }
                    continue
                }

                outboundNeedsUseIp = protocol != "wireguard" || outboundNeedsUseIp
                val resolution = runCatching { resolveHost(hostname, family) }
                if (resolution.isFailure) {
                    unresolvedHostCount++
                    if (strict) {
                        throw IllegalStateException(
                            "Failed to resolve proxy server hostname '$hostname'",
                            resolution.exceptionOrNull()
                        )
                    }
                    continue
                }
                val selected = resolution.getOrDefault(emptyList()).distinctBy { it.hostAddress }
                    .filter { address ->
                        val correctFamily = when (family) {
                            IPV4 -> address is Inet4Address
                            IPV6 -> address is Inet6Address
                            else -> address is Inet4Address || address is Inet6Address
                        }
                        correctFamily && isUsableResolvedAddress(address)
                    }
                if (selected.isEmpty()) {
                    unresolvedHostCount++
                    if (strict) {
                        throw IllegalStateException(
                            "No ${family} address available for proxy server hostname '$hostname'"
                        )
                    }
                    continue
                }

                val values = selected.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct()
                if (values.isEmpty()) {
                    unresolvedHostCount++
                    if (strict) {
                        throw IllegalStateException("Resolved proxy server '$hostname' has no usable IP address")
                    }
                    continue
                }
                hosts.put(hostname, if (values.size == 1) values.first() else JSONArray(values))
                resolvedHostCount++
                selectedAddressCount += values.size
            }

            if (outboundNeedsUseIp) {
                val stream = outbound.optJSONObject("streamSettings") ?: JSONObject()
                val sockopt = stream.optJSONObject("sockopt") ?: JSONObject()
                sockopt.put("domainStrategy", "UseIP")
                sockopt.put(
                    "happyEyeballs",
                    JSONObject()
                        .put("prioritizeIPv6", family == IPV6)
                        .put("interleave", 2)
                )
                stream.put("sockopt", sockopt)
                outbound.put("streamSettings", stream)
            }
        }

        return Result(hosts, resolvedHostCount, selectedAddressCount, unresolvedHostCount)
    }

    private fun extractEndpointHost(endpoint: String): String {
        val value = endpoint.trim()
        if (value.startsWith("[")) {
            val close = value.indexOf(']')
            return if (close > 1) value.substring(1, close) else value
        }
        if (value.count { it == ':' } == 1 && value.substringAfterLast(':').toIntOrNull() != null) {
            return value.substringBeforeLast(':')
        }
        return value
    }

    internal fun isUsableResolvedAddress(address: InetAddress): Boolean {
        // Private IPv4 and IPv6 ULA endpoints are valid for user-managed
        // LAN/VPN deployments. Reject only addresses that cannot be used as
        // a remote peer or would create an obvious local/loopback route.
        return !address.isAnyLocalAddress && !address.isLoopbackAddress &&
            !address.isLinkLocalAddress && !address.isMulticastAddress
    }

    private fun parseIpLiteral(value: String): InetAddress? {
        val host = value.removePrefix("[").substringBefore("]").substringBefore('%')
        val looksLikeIp = host.contains(':') ||
            host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        if (!looksLikeIp) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid proxy server IP literal: $value")
    }

    /** Global strategy also filters static hosts; AUTO must keep both families for outbound Happy Eyeballs. */
    fun dnsQueryStrategy(family: String): String = when (family) {
        IPV6 -> "UseIPv6"
        IPV4 -> "UseIPv4"
        AUTO -> "UseIP"
        else -> throw IllegalArgumentException("Unsupported IP family: $family")
    }

    /** Keep ordinary application DNS conservative in AUTO while outbound hosts retain A and AAAA. */
    fun perServerDnsQueryStrategy(family: String): String = when (family) {
        IPV6 -> "UseIPv6"
        IPV4, AUTO -> "UseIPv4"
        else -> throw IllegalArgumentException("Unsupported IP family: $family")
    }
}
