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
        throw UnsupportedOperationException(
            "IPv4/IPv6 path diagnostics are disabled by GoatVPN policy"
        )
    }
}
