package com.goatvpn.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import com.gmvpn.engine.hiddify.HiddifyCoreDownloadPolicy

/**
 * Active Lightweight runs the same official Core UrlTestActive and DownloadTest
 * sequence as full Active tests. Only DownloadTest payload differs: 16 KiB vs 512 KiB.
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
        fun slow(speedKbps: Double, reason: String) = IndependentTestTopology.TestOutcome(
            request.configId, "SLOW", speedKbps, reason,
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
        val coreResults = try {
            ConfigTrafficGate.tryWithRoleAndConfigLocks(
                context = service.applicationContext,
                configId = request.configId,
                owner = "ACTIVE_LIGHTWEIGHT_CORE_URL_AND_DOWNLOAD",
                roleLockKey = ConfigTrafficGate.ACTIVE_TUNNEL_LOCK_KEY,
            ) {
                runBlocking(Dispatchers.IO) {
                    val urlTestPassed = service.testActiveCoreUrlTest()
                    val download = service.testActiveCoreDownload(HiddifyCoreDownloadPolicy.LIGHT_TEST_BYTES)
                    urlTestPassed to download
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            return@withContext inconclusive(
                "ACTIVE_CORE_URL_OR_DOWNLOAD_EXCEPTION: ${error::class.java.simpleName}: ${error.message}"
            )
        } ?: return@withContext inconclusive("ACTIVE_CORE_URL_AND_DOWNLOAD_SKIPPED_BUSY_OR_NOT_READY")
        val urlTestPassed = coreResults.first
        val result = coreResults.second
        if (service.activeConfigId != request.configId) {
            return@withContext inconclusive("ACTIVE_CONFIG_CHANGED_DURING_CORE_DOWNLOAD_TEST")
        }
        val speedKbps = result?.speedBytesPerSecond?.takeIf { it > 0L }?.div(1024.0)
        val verdict = when {
            urlTestPassed == false -> "FAIL"
            urlTestPassed == null -> "INCONCLUSIVE"
            result?.status == "PASS" && speedKbps != null &&
                speedKbps >= TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS -> "PASS"
            result?.status == "PASS" && speedKbps != null -> "SLOW"
            result?.status == "FAIL" -> "FAIL"
            else -> "INCONCLUSIVE"
        }
        DiagnosticLogger.record(
            category = "HEALTH",
            event = "HIDDIFY_ACTIVE_LIGHTWEIGHT_DOWNLOAD_RESULT",
            level = if (verdict == "PASS") "INFO" else "WARN",
            module = "HiddifyActiveHealthTester",
            message = result?.error.orEmpty(),
            fields = mapOf(
                "activeId" to request.configId,
                "urlTestPassed" to urlTestPassed,
                "requestedBytes" to HiddifyCoreDownloadPolicy.LIGHT_TEST_BYTES,
                "parallel" to HiddifyCoreDownloadPolicy.PARALLEL,
                "outboundTag" to result?.outboundTag,
                "requestAccepted" to result?.requestAccepted,
                "updatedAfterRequest" to result?.updatedAfterRequest,
                "downloadSpeedBytesPerSecond" to result?.speedBytesPerSecond,
                "downloadSpeedKbps" to speedKbps,
                "responseCode" to result?.responseCode,
                "coreStatus" to result?.status,
                "verdict" to verdict,
                "minimumSpeedKbps" to TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
                "error" to result?.error,
            )
        )
        when (verdict) {
            "PASS" -> IndependentTestTopology.TestOutcome(
                request.configId, "PASS", speedKbps, null,
                request.networkEpoch, "MAIN_VPN", startedAt, System.currentTimeMillis()
            )
            "SLOW" -> slow(speedKbps ?: 0.0, "HIDDIFY_CORE_DOWNLOAD_BELOW_MINIMUM_SPEED")
            "FAIL" -> failed(if (urlTestPassed == false) "HIDDIFY_ACTIVE_CORE_URLTEST_FAILED" else result?.error ?: "HIDDIFY_ACTIVE_CORE_DOWNLOAD_FAILED")
            else -> inconclusive(result?.error ?: if (urlTestPassed == null) "HIDDIFY_ACTIVE_CORE_URLTEST_INCONCLUSIVE" else "HIDDIFY_ACTIVE_CORE_DOWNLOAD_INCONCLUSIVE")
        }
    }
}
