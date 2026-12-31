package com.goatvpn.app

import android.content.Context

/** Creates isolated Hiddify test-Core endpoints and a live resource-pressure policy. */
object GoatTestTopologyFactory {
    fun create(
        context: Context,
        activeVpnTest: suspend (IndependentTestTopology.TestRequest) -> IndependentTestTopology.TestOutcome
    ): IndependentTestTopology {
        val pressure = DynamicResourcePressureController(context)
        return IndependentTestTopology(
            activeVpnTest = activeVpnTest,
            activeRecoveryWorker = HiddifyProcessCoreWorker(
                context, "ACTIVE_RECOVERY", XrayTestActiveRecoveryService::class.java
            ),
            reverseWorker = HiddifyProcessCoreWorker(
                context, "REVERSE", XrayTestReverseService::class.java
            ),
            workers = listOf(
                HiddifyProcessCoreWorker(context, "A", XrayTestWorkerAService::class.java),
                HiddifyProcessCoreWorker(context, "B", XrayTestWorkerBService::class.java),
                HiddifyProcessCoreWorker(context, "C", XrayTestWorkerCService::class.java)
            ),
            generalConcurrencyLimit = { pressure.snapshot().generalConcurrency },
            idleWorkerShutdownDelayMs = { pressure.snapshot().idleWorkerShutdownMs },
            isCriticalResourcePressure = { pressure.snapshot().level == DynamicResourcePressureController.Level.CRITICAL },
            canRunGeneral = { pressure.snapshot().allowGeneral },
            canRunThreeWay = { pressure.snapshot().allowThreeWay }
        )
    }
}
