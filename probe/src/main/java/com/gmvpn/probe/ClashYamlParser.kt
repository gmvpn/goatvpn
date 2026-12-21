package com.gmvpn.probe

/**
 * Compatibility facade for Probe tests and call sites.
 *
 * The implementation lives in :gm-engine so GoatVPN and Probe cannot drift
 * on Clash/Mihomo conversion or silently discard config sections.
 */
internal object ClashYamlParser {
    fun parse(raw: String): String? = com.gmvpn.engine.ClashYamlParser.parse(raw)
}
