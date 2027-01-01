package com.goatvpn.app

/**
 * Result contract for lightweight Active/Reserve health probes.
 *
 * Kept independent from the legacy Xray health-service transport so the
 * scheduler can consume Hiddify-backed health checks without an Xray engine.
 */
data class HealthPathDiagnosticResult(
    val testRunId: String,
    val path: String,
    val status: String,
    val result: String?,
    val reason: String? = null
)

data class HealthProbeResult(
    val role: String,
    val configId: String,
    val status: String,
    val directHealthy: Boolean?,
    val successfulTarget: String?,
    val reason: String?,
    val bytesRead: Int,
    val networkHandle: Long? = null
) {
    val isPassed: Boolean get() = status == "PASS"
    val isFailed: Boolean get() = status == "FAIL"
    val isInconclusive: Boolean get() = status == "INCONCLUSIVE"
}
