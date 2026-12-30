package com.goatvpn.app

import android.content.Context

/** One bound test client per dedicated Android service process. */
class HiddifyProcessCoreWorker(
    context: Context,
    override val id: String,
    serviceClass: Class<out XrayTestService>
) : IndependentTestTopology.CoreWorker {
    private val client = XrayTestClient(context, {}, serviceClass, registerGlobalCancellation = false)

    override suspend fun test(
        request: IndependentTestTopology.TestRequest
    ): IndependentTestTopology.TestOutcome {
        val startedAt = System.currentTimeMillis()
        if (!client.connectAndAwaitReady()) {
            return IndependentTestTopology.TestOutcome(
                request.configId, "INCONCLUSIVE", null, "WORKER_SERVICE_NOT_READY",
                request.networkEpoch, id, startedAt, System.currentTimeMillis()
            )
        }
        val result = client.testConfigDetailedAwait(
            shareLink = request.config,
            testType = request.kind,
            isRetry = false,
            slowThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
            coordinationConfigId = request.configId,
            coordinationLockKey = request.configId
        )
        return IndependentTestTopology.TestOutcome(
            configId = request.configId,
            status = result.status,
            downloadKbps = result.downloadSpeedKbps,
            reason = result.reason,
            networkEpoch = request.networkEpoch,
            workerId = id,
            startedAtMs = startedAt,
            completedAtMs = System.currentTimeMillis(),
            latencyMs = result.pingMs
        )
    }

    override suspend fun shutdown(): Boolean {
        val stopped = client.shutdownCoreAwait()
        if (stopped) client.disconnect()
        return stopped
    }

    fun disconnect() = client.disconnect()
}
