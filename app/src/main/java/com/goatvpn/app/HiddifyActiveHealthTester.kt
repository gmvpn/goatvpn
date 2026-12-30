package com.goatvpn.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Active Lightweight health check through the production Hiddify Core.
 *
 * GoatVPN is intentionally excluded from its own VPN TUN to prevent protected
 * Core sockets from looping. Therefore an ordinary app socket is NOT valid
 * evidence of the main VPN route. Use the actual TUN descriptor, profile
 * identity and Hiddify's official UrlTestActive outbound verification instead.
 */
class HiddifyActiveHealthTester(
    private val service: GoatVpnService
) {
    suspend fun test(
        request: IndependentTestTopology.TestRequest
    ): IndependentTestTopology.TestOutcome = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        fun inconclusive(reason: String) = IndependentTestTopology.TestOutcome(
            request.configId, "INCONCLUSIVE", null, reason,
            request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
        )
        fun failed(reason: String) = IndependentTestTopology.TestOutcome(
            request.configId, "FAIL", null, reason,
            request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
        )

        if (service.activeConfigId != request.configId) {
            return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_BEFORE_HIDDIFY_HEALTH_CHECK")
        }

        // awaitActiveTunnelReady verifies the actual Hiddify profile, retained
        // Android TUN descriptor and official active-outbound URL test.
        if (!service.awaitActiveTunnelReady()) {
            // The caller independently checks direct connectivity. A conclusive
            // Active failure is counted only when the physical network is healthy.
            return@withContext failed("HIDDIFY_TUN_OR_OFFICIAL_ACTIVE_OUTBOUND_FAILED")
        }

        if (service.activeConfigId != request.configId) {
            return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_DURING_HIDDIFY_HEALTH_CHECK")
        }
        if (service.isMainCoreRunning() != true) {
            return@withContext failed("HIDDIFY_MAIN_CORE_STOPPED_AFTER_ACTIVE_OUTBOUND_CHECK")
        }

        DiagnosticLogger.record(
            category = "HEALTH",
            event = "HIDDIFY_ACTIVE_LIGHTWEIGHT_VERIFIED",
            module = "HiddifyActiveHealthTester",
            fields = mapOf(
                "activeId" to request.configId,
                "tunDescriptorEstablished" to true,
                "profileIdentityVerified" to true,
                "officialUrlTestActivePassed" to true,
                "vpnNetworkHandleRequired" to false,
                "appSocketDownloadUsed" to false
            )
        )
        IndependentTestTopology.TestOutcome(
            request.configId, "PASS", null, null,
            request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
        )
    }
}
