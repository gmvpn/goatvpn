package com.gmvpn.probe

/** Shared tri-state verdict contract used when assembling a queued job result. */
internal object ProbeVerdict {
    fun overall(healthStatus: String?, speedStatus: String?): String = when (healthStatus?.uppercase()) {
        "FAIL" -> "FAIL"
        "INCONCLUSIVE" -> "INCONCLUSIVE"
        "PASS" -> when (speedStatus?.uppercase()) {
            "PASS" -> "PASS"
            "FAIL" -> "FAIL"
            else -> "INCONCLUSIVE"
        }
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
