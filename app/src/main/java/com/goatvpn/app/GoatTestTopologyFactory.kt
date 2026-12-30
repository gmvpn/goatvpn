package com.goatvpn.app

import android.content.Context
import android.app.ActivityManager

/** Creates the four physically isolated test-Core endpoints for one app process. */
object GoatTestTopologyFactory {
    fun create(
        context: Context,
        activeVpnTest: suspend (IndependentTestTopology.TestRequest) -> IndependentTestTopology.TestOutcome
    ): IndependentTestTopology {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        fun memorySnapshot(): ActivityManager.MemoryInfo =
            ActivityManager.MemoryInfo().also { info -> activityManager?.getMemoryInfo(info) }
        return IndependentTestTopology(
            activeVpnTest = activeVpnTest,
            reverseWorker = HiddifyProcessCoreWorker(
                context, "REVERSE", XrayTestReverseService::class.java
            ),
            workers = listOf(
                HiddifyProcessCoreWorker(context, "A", XrayTestWorkerAService::class.java),
                HiddifyProcessCoreWorker(context, "B", XrayTestWorkerBService::class.java),
                HiddifyProcessCoreWorker(context, "C", XrayTestWorkerCService::class.java)
            ),
            generalConcurrencyLimit = {
                val memory = memorySnapshot()
                if (memory.lowMemory || memory.availMem < 650L * 1024L * 1024L) 1 else 2
            },
            canRunThreeWay = {
                val memory = memorySnapshot()
                !memory.lowMemory && memory.availMem >= 900L * 1024L * 1024L
            }
        )
    }
}
