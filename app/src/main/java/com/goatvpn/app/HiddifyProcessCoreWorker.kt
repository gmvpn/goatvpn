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
            timeoutMs = 195_000L, // Hiddify Core watchdog is 180s; allow cancellation/teardown reply.
            testType = request.kind,
            isRetry = false,
            slowThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
            coordinationConfigId = request.configId,
            coordinationLockKey = request.configId
        )
        if (HiddifyWorkerTimeoutPolicy.requiresConfirmedTeardown(result.status, result.reason)) {
            val stopped = runCatching { client.shutdownCoreAwait(timeoutMs = 15_000L) }.getOrDefault(false)
            DiagnosticLogger.record(
                category = "SCHEDULER", event = "HIDDIFY_WORKER_TIMEOUT_TEARDOWN",
                level = if (stopped) "WARN" else "ERROR", module = "HiddifyProcessCoreWorker",
                fields = mapOf("workerId" to id, "configId" to request.configId,
                    "reason" to result.reason, "shutdownConfirmed" to stopped)
            )
            if (!stopped) throw IllegalStateException("WORKER_TIMEOUT_SHUTDOWN_UNCONFIRMED:" + id + ":" + result.reason)
            client.disconnect()
        }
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
        val stopped = try {
            client.shutdownCoreAwait()
        } catch (error: Throwable) {
            DiagnosticLogger.error(
                category = "SCHEDULER",
                event = "HIDDIFY_WORKER_SHUTDOWN_REQUEST_FAILED",
                module = "HiddifyProcessCoreWorker",
                error = error,
                fields = mapOf("workerId" to id)
            )
            false
        } finally {
            // Always release a stale binding. If shutdown was not confirmed the
            // topology remains POISONED and must reconnect + retry before reuse.
            client.disconnect()
        }
        DiagnosticLogger.record(
            category = "SCHEDULER",
            event = "HIDDIFY_WORKER_SHUTDOWN_CONFIRMED",
            level = if (stopped) "INFO" else "ERROR",
            module = "HiddifyProcessCoreWorker",
            fields = mapOf("workerId" to id, "confirmed" to stopped,
                "clientDisconnected" to true)
        )
        return stopped
    }

    fun disconnect() = client.disconnect()
}
