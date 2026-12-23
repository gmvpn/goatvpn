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
 * and certificate verification. AUTO keeps both families and uses the
 * v2rayNG-style IPv4-first Happy Eyeballs dialer (4 attempts, 250 ms delay).
 */
internal object XrayIpFamilyPolicy {
    const val AUTO = "AUTO"
    const val IPV4 = "IPV4"
    const val IPV6 = "IPV6"

    data class Result(
        val dnsHosts: JSONObject,
        val resolvedHostCount: Int,
        val selectedAddressCount: Int,
        val unresolvedHostCount: Int,
        val ipv4AddressCount: Int = 0,
        val ipv6AddressCount: Int = 0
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
        var ipv4AddressCount = 0
        var ipv6AddressCount = 0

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
                    val incompatibleLiteral = family == IPV4 && literal !is Inet4Address
                    if (incompatibleLiteral) {
                        // IPV4 is strict. IPV6 is a preference and must retain an
                        // IPv4 literal as a valid fallback, matching v2rayNG's
                        // preferIpv6 behavior.
                        throw IllegalStateException(
                            "Outbound $index server literal is incompatible with active family $family"
                        )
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
                            // IPV6 is a preference, not a filter: retain IPv4 when AAAA is absent.
                            IPV6 -> address is Inet4Address || address is Inet6Address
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

                // AUTO preserves the physical resolver ordering. It normally returns
                // IPv4 first, but may return IPv6 first on an IPv6-only network.
                val ordered = when (family) {
                    IPV6 -> selected.sortedBy { if (it is Inet6Address) 0 else 1 }
                    IPV4 -> selected.sortedBy { if (it is Inet4Address) 0 else 1 }
                    else -> selected
                }
                val values = ordered.mapNotNull { it.hostAddress?.substringBefore('%') }.distinct()
                ipv4AddressCount += ordered.count { it is Inet4Address }
                ipv6AddressCount += ordered.count { it is Inet6Address }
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
                sockopt.put("domainStrategy", dnsQueryStrategy(family))
                sockopt.put(
                    "happyEyeballs",
                    JSONObject()
                        .put("prioritizeIPv6", family == IPV6)
                        .put("maxConcurrentTry", 4)
                        .put("tryDelayMs", 250)
                        .put("interleave", 2)
                )
                stream.put("sockopt", sockopt)
                outbound.put("streamSettings", stream)
            }
        }

        return Result(hosts, resolvedHostCount, selectedAddressCount, unresolvedHostCount, ipv4AddressCount, ipv6AddressCount)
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

    internal fun isCarrierDnsInjectionAddress(address: InetAddress): Boolean {
        val bytes = address.address
        if (address is Inet4Address && bytes.size == 4) {
            // Iranian carrier DNS injection range also documented by Hiddify Core.
            return bytes[0] == 10.toByte() && bytes[1] == 10.toByte() &&
                bytes[2] == 34.toByte()
        }
        if (address is Inet6Address && bytes.size == 16) {
            // 2001:4188:2:600:10:10:34:0/120
            val prefix = byteArrayOf(
                0x20.toByte(), 0x01.toByte(), 0x41.toByte(), 0x88.toByte(),
                0x00, 0x02, 0x06, 0x00, 0x00, 0x10, 0x00, 0x10, 0x00, 0x34, 0x00
            )
            return bytes.copyOf(prefix.size).contentEquals(prefix)
        }
        return false
    }

    internal fun isUsableResolvedAddress(address: InetAddress): Boolean {
        // Private IPv4 and IPv6 ULA endpoints remain valid for user-managed
        // LAN/VPN deployments, except the carrier's known DNS-injection ranges.
        return !address.isAnyLocalAddress && !address.isLoopbackAddress &&
            !address.isLinkLocalAddress && !address.isMulticastAddress &&
            !isCarrierDnsInjectionAddress(address)
    }

    private fun parseIpLiteral(value: String): InetAddress? {
        val host = value.removePrefix("[").substringBefore("]").substringBefore('%')
        val looksLikeIp = host.contains(':') ||
            host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}"""))
        if (!looksLikeIp) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid proxy server IP literal: $value")
    }

    /**
     * Physical reachability selects only the proxy-server bootstrap family.
     * Destination DNS inside the VPN must always retain both A and AAAA records:
     * the proxy can reach IPv6 destinations even when the phone's physical link
     * itself has no IPv6 connectivity.
     */
    fun applicationDnsFamily(bootstrapFamily: String): String {
        require(bootstrapFamily == AUTO || bootstrapFamily == IPV4 || bootstrapFamily == IPV6) {
            "Unsupported bootstrap IP family: $bootstrapFamily"
        }
        return IPV4
    }

    /** Global strategy retains both families for static hosts and Happy Eyeballs. */
    fun dnsQueryStrategy(family: String): String = when (family) {
        IPV4 -> "UseIPv4"
        IPV6, AUTO -> "UseIP"
        else -> throw IllegalArgumentException("Unsupported IP family: $family")
    }

    /** App DNS retains both families in AUTO; IPV6 changes preference, not eligibility. */
    fun perServerDnsQueryStrategy(family: String): String = when (family) {
        IPV4 -> "UseIPv4"
        IPV6, AUTO -> "UseIP"
        else -> throw IllegalArgumentException("Unsupported IP family: $family")
    }

    /**
     * IPv6 is disabled unless its physical-network probe succeeds.
     * Once IPv6 is verified, retain dual-stack when IPv4 also works;
     * on IPv6-only networks prefer IPv6 while keeping IPv4 as fallback.
     */
    fun preferredFamily(ipv4Reachable: Boolean, ipv6Reachable: Boolean): String = when {
        !ipv6Reachable -> IPV4
        ipv4Reachable -> AUTO
        else -> IPV6
    }
}
