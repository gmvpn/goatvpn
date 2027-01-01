package com.goatvpn.app.engine.hiddify

/** Fail-closed validation for user-selected Android VPN package routing. */
internal object HiddifyPerAppRoutingPolicy {
    fun validate(mode: String, selectedPackages: Set<String>, configured: Boolean) {
        if (!configured) return // Hiddify profile include/exclude rules remain authoritative.
        require(mode == "INCLUDE" || mode == "EXCLUDE") {
            "Unsupported per-app routing mode: $mode"
        }
        if (mode == "INCLUDE") {
            require(selectedPackages.isNotEmpty()) {
                "Per-app INCLUDE mode has no selected apps; refusing unrestricted VPN routing"
            }
        }
    }
}
