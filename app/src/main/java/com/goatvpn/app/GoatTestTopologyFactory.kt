package com.goatvpn.app

import android.content.Context

/** Creates the four physically isolated test-Core endpoints for one app process. */
object GoatTestTopologyFactory {
    fun create(
        context: Context,
        activeVpnTest: suspend (IndependentTestTopology.TestRequest) -> IndependentTestTopology.TestOutcome
    ): IndependentTestTopology = IndependentTestTopology(
        activeVpnTest = activeVpnTest,
        reverseWorker = HiddifyProcessCoreWorker(
            context, "REVERSE", XrayTestReverseService::class.java
        ),
        workers = listOf(
            HiddifyProcessCoreWorker(context, "A", XrayTestWorkerAService::class.java),
            HiddifyProcessCoreWorker(context, "B", XrayTestWorkerBService::class.java),
            HiddifyProcessCoreWorker(context, "C", XrayTestWorkerCService::class.java)
        )
    )
}
