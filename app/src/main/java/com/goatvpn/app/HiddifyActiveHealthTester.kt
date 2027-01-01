package com.goatvpn.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.gmvpn.engine.hiddify.HiddifyCoreDownloadPolicy

/**
 * Active Lightweight runs the same Hiddify Core DownloadTest as full tests,
 * changing only the requested payload from 512 KiB to 16 KiB.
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
            return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_BEFORE_CORE_DOWNLOAD_TEST")
        }
        when (service.isMainCoreRunning()) {
            false -> return@withContext failed("HIDDIFY_MAIN_CORE_STOPPED")
            null -> return@withContext inconclusive("HIDDIFY_MAIN_CORE_STATE_UNKNOWN")
            true -> Unit
        }
        val result = ConfigTrafficGate.tryWithRoleAndConfigLocks(
            context = service.applicationContext,
            configId = request.configId,
            owner = "ACTIVE_LIGHTWEIGHT_CORE_DOWNLOAD",
            roleLockKey = ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY,
        ) {
            runBlocking(Dispatchers.IO) {
                service.testActiveCoreDownload(HiddifyCoreDownloadPolicy.LIGHT_TEST_BYTES)
            }
        } ?: return@withContext inconclusive("ACTIVE_CORE_DOWNLOAD_SKIPPED_BUSY_OR_NOT_READY")
        if (service.activeConfigId != request.configId) {
            return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_DURING_CORE_DOWNLOAD_TEST")
        }
        val speedKbps = result.speedBytesPerSecond?.takeIf { it > 0L }?.div(1024.0)
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "HIDDIFY_ACTIVE_LIGHTWEIGHT_DOWNLOAD_RESULT",
            level = if (result.status == "PASS") "INFO" else "WARN",
            module = "HiddifyActiveHealthTester",
            message = result.error,
            fields = mapOf(
                "activeId" to request.configId,
                "requestedBytes" to HiddifyCoreDownloadPolicy.LIGHT_TEST_BYTES,
                "parallel" to HiddifyCoreDownloadPolicy.PARALLEL,
                "outboundTag" to result.outboundTag,
                "requestAccepted" to result.requestAccepted,
                "updatedAfterRequest" to result.updatedAfterRequest,
                "downloadSpeedBytesPerSecond" to result.speedBytesPerSecond,
                "downloadSpeedKbps" to speedKbps,
                "responseCode" to result.responseCode,
                "status" to result.status,
                "error" to result.error,
            )
        )
        when (result.status) {
            "PASS" -> IndependentTestTopology.TestOutcome(
                request.configId, "PASS", speedKbps, null,
                request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
            )
            "FAIL" -> failed(result.error ?: "HIDDIFY_ACTIVE_CORE_DOWNLOAD_FAILED")
            else -> inconclusive(result.error ?: "HIDDIFY_ACTIVE_CORE_DOWNLOAD_INCONCLUSIVE")
        }
    }
}
