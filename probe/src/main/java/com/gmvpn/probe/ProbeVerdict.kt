package com.gmvpn.probe

/**
 * Backend result contract: overall_status mirrors Health, while Speed is
 * an independent measurement used by the publication eligibility policy.
 */
internal object ProbeVerdict {
    fun overall(healthStatus: String?, speedStatus: String?): String =
        when (healthStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            "INCONCLUSIVE" -> "INCONCLUSIVE"
            else -> "INCONCLUSIVE"
        }

    @Suppress("UNUSED_PARAMETER")
    fun speed(healthStatus: String?, speedStatus: String?): String =
        when (speedStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            "INCONCLUSIVE" -> "INCONCLUSIVE"
            else -> "INCONCLUSIVE"
        }
}
