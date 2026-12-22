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
    private const val PERIODIC_WORK_NAME = "goatvpn-periodic-maintenance-v2"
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
            15,
            TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .addTag("goatvpn-maintenance")
            .build()

        val manager = WorkManager.getInstance(context.applicationContext)
        manager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodic
        )

        val initial = OneTimeWorkRequestBuilder<GoatVpnMaintenanceWorker>()
            .setConstraints(constraints)
            .addTag("goatvpn-maintenance")
            .build()

        // KEEP protects only pending/running work. Without a durable marker,
        // every later app launch can enqueue another initial pass after completion.
        val preferences = context.applicationContext.getSharedPreferences(
            "goatvpn_maintenance_scheduler",
            Context.MODE_PRIVATE
        )
        if (!preferences.getBoolean("initial_maintenance_enqueued_v1", false)) {
            manager.enqueueUniqueWork(
                INITIAL_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                initial
            )
            preferences.edit().putBoolean("initial_maintenance_enqueued_v1", true).commit()
        }
    }
}
