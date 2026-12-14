package com.goatvpn.app

import java.net.InetAddress

/**
 * Selects a directly reachable DNS endpoint for isolated libXray processes.
 *
 * Android LinkProperties can expose loopback resolvers on some devices/ROMs.
 * Those resolvers are local to Android's resolver plumbing and are not
 * necessarily listening on the app's raw UDP socket path, so never pass them
 * to libXray's process-wide custom resolver.
 */
internal object DirectDnsResolver {
    const val FALLBACK_ENDPOINT = "1.1.1.1:53"

    data class Selection(
        val endpoint: String,
        val source: String,
        val rejectedServers: List<String> = emptyList()
    )

    fun select(dnsServers: List<InetAddress>): Selection? {
        val rejected = mutableListOf<String>()
        for (address in dnsServers) {
            if (!isUsable(address)) {
                rejected += address.hostAddress ?: address.toString()
                continue
            }
            return Selection(
                endpoint = endpoint(address),
                source = "ANDROID_LINK_PROPERTIES",
                rejectedServers = rejected
            )
        }
        return null
    }

    fun fallback(rejectedServers: List<String> = emptyList()): Selection =
        Selection(
            endpoint = FALLBACK_ENDPOINT,
            source = "CLOUDFLARE_FALLBACK",
            rejectedServers = rejectedServers
        )

    internal fun isUsable(address: InetAddress): Boolean =
        !address.isAnyLocalAddress &&
            !address.isLoopbackAddress &&
            !address.isMulticastAddress &&
            !address.isLinkLocalAddress

    private fun endpoint(address: InetAddress): String {
        val host = address.hostAddress?.substringBefore("%")
            ?: throw IllegalArgumentException("DNS address has no host representation")
        return if (host.contains(":")) "[$host]:53" else "$host:53"
    }
}
