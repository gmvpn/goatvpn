package com.gmvpn.probe

/**
 * Compatibility facade over the shared WireGuard QuickConfig adapter.
 */
internal object WireGuardConfigParser {
    fun parse(raw: String): String? =
        com.gmvpn.engine.WireGuardConfigParser.parse(raw)
}
