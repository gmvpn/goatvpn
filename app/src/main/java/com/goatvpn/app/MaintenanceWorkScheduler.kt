package com.goatvpn.app

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object MaintenanceWorkScheduler {
    private const val PERIODIC_WORK_NAME = "goatvpn-periodic-maintenance-v1"
    private const val INITIAL_WORK_NAME = "goatvpn-initial-maintenance-v1"

    /**
     * Unique periodic maintenance survives Activity/Service destruction.
     * Android may defer execution under Doze, battery restrictions or Force Stop.
     */
    fun ensureScheduled(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val periodic = PeriodicWorkRequestBuilder<GoatVpnMaintenanceWorker>(
            1,
            TimeUnit.HOURS
        )
            .setConstraints(constraints)
            .addTag("goatvpn-maintenance")
            .build()

        val manager = WorkManager.getInstance(context.applicationContext)
        manager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            periodic
        )

        val initial = OneTimeWorkRequestBuilder<GoatVpnMaintenanceWorker>()
            .setConstraints(constraints)
            .addTag("goatvpn-maintenance")
            .build()

        manager.enqueueUniqueWork(
            INITIAL_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            initial
        )
    }
}
