package com.goatvpn.app

/**
 * Single source of truth for the minimum acceptable proxied download speed.
 * Comparison-only probes may explicitly pass 0 when they are not making an
 * Active/Reserve eligibility decision; production promotion still requires
 * this threshold.
 */
internal object TestSpeedPolicy {
    const val MINIMUM_ACCEPTABLE_KBPS = 40.0

    fun isFullRolePass(
        status: String?,
        downloadSpeedKbps: Double?,
        failed: Boolean,
        inconclusive: Boolean,
        cancelled: Boolean
    ): Boolean =
        status.equals("PASS", ignoreCase = true) &&
            !failed &&
            !inconclusive &&
            !cancelled &&
            downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_ACCEPTABLE_KBPS
            } == true

    fun isGeneralMeasurementUsable(
        status: String?,
        downloadSpeedKbps: Double?,
        failed: Boolean,
        inconclusive: Boolean,
        cancelled: Boolean
    ): Boolean =
        (status.equals("PASS", ignoreCase = true) || status.equals("SLOW", ignoreCase = true)) &&
            !failed &&
            !inconclusive &&
            !cancelled &&
            downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_ACCEPTABLE_KBPS
            } == true
}
