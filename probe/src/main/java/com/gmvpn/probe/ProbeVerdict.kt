package com.gmvpn.probe

/** Backend result contract for the automatic Download-only Probe path. */
internal object ProbeVerdict {
    fun overall(healthStatus: String?, speedStatus: String?): String =
        speed(null, speedStatus)

    @Suppress("UNUSED_PARAMETER")
    fun speed(healthStatus: String?, speedStatus: String?): String =
        when (speedStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            "INCONCLUSIVE" -> "INCONCLUSIVE"
            else -> "INCONCLUSIVE"
        }
}
