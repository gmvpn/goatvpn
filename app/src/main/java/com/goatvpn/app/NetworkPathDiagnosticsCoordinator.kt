package com.goatvpn.app

import org.json.JSONObject
import java.util.UUID

/**
 * Runs the same IPv4/IPv6 DNS -> TCP -> TLS -> HTTP matrix over each real
 * application route. Paths execute sequentially so the isolated native
 * Xray instances are never overlapped or replaced.
 *
 * This is an explicit diagnostic API only; results do not feed health,
 * config ranking, acceptance thresholds, or automatic switching.
 */
class NetworkPathDiagnosticsCoordinator(
    private val healthClient: XrayHealthClient,
    private val testClient: XrayTestClient
) {
    data class PathResult(
        val path: String,
        val status: String,
        val details: String?
    )

    data class Report(
        val testRunId: String,
        val active: PathResult,
        val reserve: PathResult,
        val general: PathResult
    ) {
        fun toJson(): String = JSONObject()
            .put("testRunId", testRunId)
            .put("active", JSONObject().put("status", active.status).put("details", active.details))
            .put("reserve", JSONObject().put("status", reserve.status).put("details", reserve.details))
            .put("general", JSONObject().put("status", general.status).put("details", general.details))
            .toString()
    }

    suspend fun run(
        activeConfigId: String,
        reserveConfigId: String?,
        reserveShareLink: String?,
        generalConfigId: String,
        generalShareLink: String,
        timeoutPerPathMs: Long = 300_000L
    ): Report {
        require(activeConfigId.isNotBlank()) { "Active config ID is required" }
        require(generalConfigId.isNotBlank() && generalShareLink.isNotBlank()) {
            "General config ID and share link are required"
        }
        require(timeoutPerPathMs in 30_000L..600_000L) {
            "Diagnostic timeout must be between 30 and 600 seconds"
        }

        val runId = UUID.randomUUID().toString()

        val active = try {
            val result = healthClient.diagnoseActivePath(
                testRunId = runId,
                configId = activeConfigId,
                timeoutMs = timeoutPerPathMs
            )
            PathResult(result.path, result.status, result.result ?: result.reason)
        } catch (error: Exception) {
            PathResult("ACTIVE", "INCONCLUSIVE", error.message ?: error.javaClass.simpleName)
        }

        val reserve = if (reserveConfigId.isNullOrBlank() || reserveShareLink.isNullOrBlank()) {
            PathResult("RESERVE", "SKIPPED", "No current Reserve config was supplied")
        } else {
            try {
                val result = healthClient.diagnoseReservePath(
                    testRunId = runId,
                    configId = reserveConfigId,
                    shareLink = reserveShareLink,
                    timeoutMs = timeoutPerPathMs
                )
                PathResult(result.path, result.status, result.result ?: result.reason)
            } catch (error: Exception) {
                PathResult("RESERVE", "INCONCLUSIVE", error.message ?: error.javaClass.simpleName)
            }
        }

        val general = try {
            val result = testClient.testConfigDetailedAwait(
                shareLink = generalShareLink,
                timeoutMs = timeoutPerPathMs,
                testType = "NETWORK_PATH_DIAGNOSTICS_GENERAL",
                slowThresholdKbps = 0.0,
                coordinationConfigId = generalConfigId,
                coordinationLockKey = generalConfigId,
                diagnosticRunId = runId
            )
            PathResult(
                "GENERAL",
                if (result.status == "PASS") "SUCCESS" else result.status,
                result.reason
            )
        } catch (error: Exception) {
            PathResult("GENERAL", "INCONCLUSIVE", error.message ?: error.javaClass.simpleName)
        }

        val report = Report(runId, active, reserve, general)
        DiagnosticLogger.record(
            category = "NETWORK_PATH_DIAGNOSTICS",
            event = "THREE_PATH_DIAGNOSTIC_REPORT",
            level = if (listOf(active, reserve, general).all { it.status == "SUCCESS" || it.status == "SKIPPED" }) {
                "INFO"
            } else {
                "WARN"
            },
            module = "NetworkPathDiagnosticsCoordinator",
            fields = mapOf(
                "testRunId" to runId,
                "activeStatus" to active.status,
                "reserveStatus" to reserve.status,
                "generalStatus" to general.status
            )
        )
        return report
    }
}
