package com.gmvpn.probe

/**
 * Compatibility facade. The canonical extended URI adapter is shared from
 * :gm-engine and is used by both Probe and GoatVPN.
 */
internal object ExtendedSingBoxUriParser {
    fun parse(rawText: String): String? =
        com.gmvpn.engine.ExtendedSingBoxUriParser.parse(rawText)
}
