package com.gmvpn.probe

/**
 * Probe result contract shared with gmvpn-backend:
 * overall_status mirrors Health; Speed is an independent measurement.
 */
internal object ProbeVerdict {
    @Suppress("UNUSED_PARAMETER")
    fun overall(healthStatus: String?, speedStatus: String?): String =
        when (healthStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            "INCONCLUSIVE" -> "INCONCLUSIVE"
            else -> "INCONCLUSIVE"
        }

    fun speed(healthStatus: String?, speedStatus: String?): String {
        if (healthStatus?.uppercase() != "PASS") return "SKIPPED"
        return when (speedStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            "INCONCLUSIVE" -> "INCONCLUSIVE"
            else -> "INCONCLUSIVE"
        }
    }
}
