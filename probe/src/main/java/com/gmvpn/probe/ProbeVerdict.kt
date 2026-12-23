package com.gmvpn.probe

/**
 * Probe acceptance is based exclusively on the proxy download measurement.
 * The legacy health argument remains for source compatibility but is ignored.
 */
internal object ProbeVerdict {
    @Suppress("UNUSED_PARAMETER")
    fun overall(healthStatus: String?, speedStatus: String?): String =
        when (speedStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            "INCONCLUSIVE" -> "INCONCLUSIVE"
            else -> "INCONCLUSIVE"
        }

    @Suppress("UNUSED_PARAMETER")
    fun speed(healthStatus: String?, speedStatus: String?): String =
        overall(null, speedStatus)
}
