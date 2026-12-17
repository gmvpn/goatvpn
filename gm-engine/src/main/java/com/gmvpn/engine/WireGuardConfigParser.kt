package com.gmvpn.engine

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Converts standard WireGuard wg-quick configuration text into a sing-box endpoint. */
internal object WireGuardConfigParser {
    fun parse(raw: String): String? {
        val lines = raw.replace("\r\n", "\n").lineSequence().toList()
        if (lines.none { it.trim().equals("[Interface]", true) }) return null

        val sections = mutableListOf<Pair<String, LinkedHashMap<String, String>>>()
        var current: Pair<String, LinkedHashMap<String, String>>? = null
        lines.forEachIndexed { index, rawLine ->
            val line = rawLine.substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("[") && line.endsWith("]")) {
                val name = line.substring(1, line.length - 1).trim()
                require(name.equals("Interface", true) || name.equals("Peer", true)) {
                    "Unsupported WireGuard section '$name' at line ${index + 1}"
                }
                val section = name to linkedMapOf<String, String>()
                sections += section
                current = section
                return@forEachIndexed
            }
            val section = current ?: throw IllegalArgumentException("WireGuard key appears before a section at line ${index + 1}")
            val separator = line.indexOf('=')
            require(separator > 0) { "Invalid WireGuard key/value at line ${index + 1}" }
            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim()
            val previous = section.second.putIfAbsent(key, value)
            require(previous == null || previous == value) { "Conflicting WireGuard key '$key'" }
        }

        val interfaces = sections.filter { it.first.equals("Interface", true) }
        val peerSections = sections.filter { it.first.equals("Peer", true) }
        require(interfaces.size == 1) { "WireGuard config must contain exactly one Interface section" }
        require(peerSections.isNotEmpty()) { "WireGuard config has no Peer section" }
        val iface = interfaces.single().second
        val interfaceKeys = setOf("privatekey", "address", "dns", "mtu", "listenport", "fwmark", "table", "saveconfig")
        val peerKeys = setOf("publickey", "presharedkey", "endpoint", "allowedips", "persistentkeepalive")
        val unknownInterfaceKey = iface.keys.firstOrNull { it !in interfaceKeys }
        require(unknownInterfaceKey == null) { "Unsupported WireGuard Interface key '$unknownInterfaceKey'" }
        peerSections.forEachIndexed { index, section ->
            val unknownPeerKey = section.second.keys.firstOrNull { it !in peerKeys }
            require(unknownPeerKey == null) { "Unsupported WireGuard Peer[$index] key '$unknownPeerKey'" }
        }
        val privateKey = iface["privatekey"]?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("WireGuard Interface has no PrivateKey")
        val addresses = iface["address"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: throw IllegalArgumentException("WireGuard Interface has no Address")
        require(addresses.isNotEmpty()) { "WireGuard Interface Address is empty" }

        val peers = JSONArray()
        peerSections.forEachIndexed { index, section ->
            val values = section.second
            val publicKey = values["publickey"]?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("WireGuard Peer[$index] has no PublicKey")
            val endpoint = values["endpoint"]?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("WireGuard Peer[$index] has no Endpoint")
            val allowedIps = values["allowedips"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: throw IllegalArgumentException("WireGuard Peer[$index] has no AllowedIPs")
            require(allowedIps.isNotEmpty()) { "WireGuard Peer[$index] AllowedIPs is empty" }
            val uri = runCatching { URI("udp://$endpoint") }.getOrNull()
                ?: throw IllegalArgumentException("Invalid WireGuard endpoint in Peer[$index]")
            val host = uri.host?.removeSurrounding("[", "]")
                ?: throw IllegalArgumentException("Invalid WireGuard endpoint host in Peer[$index]")
            val port = uri.port
            require(port in 1..65535) { "Invalid WireGuard endpoint port in Peer[$index]" }

            val peer = JSONObject()
                .put("address", host)
                .put("port", port)
                .put("public_key", publicKey)
                .put("allowed_ips", JSONArray(allowedIps))
            values["presharedkey"]?.takeIf { it.isNotBlank() }?.let { peer.put("pre_shared_key", it) }
            values["persistentkeepalive"]?.toIntOrNull()?.let { peer.put("persistent_keepalive_interval", it) }
                ?: if (values["persistentkeepalive"] != null) throw IllegalArgumentException("Invalid PersistentKeepalive in Peer[$index]") else Unit
            peers.put(peer)
        }

        val endpoint = JSONObject()
            .put("type", "wireguard")
            .put("tag", "gm-probe-wireguard")
            .put("address", JSONArray(addresses))
            .put("private_key", privateKey)
            .put("peers", peers)
        iface["mtu"]?.toIntOrNull()?.let { endpoint.put("mtu", it) }
            ?: if (iface["mtu"] != null) throw IllegalArgumentException("Invalid WireGuard MTU") else Unit

        val config = JSONObject()
            .put("log", JSONObject().put("disabled", false).put("level", "warn").put("timestamp", true))
            .put("outbounds", JSONArray())
            .put("endpoints", JSONArray().put(endpoint))
            .put("route", JSONObject())
        iface["dns"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.let { dns ->
            val servers = JSONArray()
            dns.forEachIndexed { index, server ->
                val address = if (server.contains("://")) server else "udp://$server"
                servers.put(JSONObject()
                    .put("tag", "wg-dns-$index")
                    .put("address", address)
                    .put("detour", "gm-probe-endpoint-selector"))
            }
            if (servers.length() > 0) {
                config.put("dns", JSONObject().put("servers", servers).put("final", "wg-dns-0"))
            }
        }
        return config.toString()
    }
}
