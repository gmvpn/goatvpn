package com.goatvpn.app

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.goatvpn.app.data.ConfigDao
import com.goatvpn.app.data.ConfigRepository
import com.goatvpn.app.data.DatabaseProvider
import com.goatvpn.app.data.MaintenanceQueueEntity
import com.goatvpn.app.data.MaintenanceStateEntity
import kotlinx.coroutines.CancellationException

/**
 * VPN-off maintenance. It performs bounded batches and stores pending work
 * in Room so process death does not lose the queue.
 */
class GoatVpnMaintenanceWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (GoatVpnService.isVpnServiceActive()) {
            Log.i(TAG, "MAINTENANCE_SKIPPED foregroundVpnActive=true")
            return Result.success()
        }

        val dao = DatabaseProvider.getDatabase(applicationContext).configDao()
        val repository = ConfigRepository(applicationContext)
        val testClient = XrayTestClient(applicationContext) { ready ->
            Log.i(TAG, "MAINTENANCE_TEST_SERVICE_READY=$ready")
        }

        try {
            // Sync is independent of whether the local pool currently has free slots.
            repository.fillConfigPool().onSuccess { added ->
                Log.i(TAG, "MAINTENANCE_API_SYNC_SUCCESS added=$added")
            }.onFailure { error ->
                Log.w(TAG, "MAINTENANCE_API_SYNC_FAILED", error)
            }

            if (GoatVpnService.isVpnServiceActive()) {
                return Result.success()
            }

            if (!testClient.connectAndAwaitReady()) {
                Log.w(TAG, "MAINTENANCE_DEFERRED testServiceNotReady=true")
                return Result.retry()
            }

            val rolesHealthy = maintainActiveAndReserve(
                dao = dao,
                repository = repository,
                testClient = testClient
            )

            if (GoatVpnService.isVpnServiceActive()) {
                return Result.success()
            }

            if (!rolesHealthy) {
                Log.w(TAG, "MAINTENANCE_DEFERRED roleHealthUnknown=true")
                return Result.retry()
            }

            val state = repository.getBootstrapState()
            val excluded = setOfNotNull(state.activeConfigId, state.reserveConfigId)

            // Restore pending work from Room or create the next bounded batch.
            var tasks = dao.getMaintenanceTasks(GENERAL_TASK, MAX_GENERAL_BATCH)
            if (tasks.isEmpty()) {
                val cutoff = System.currentTimeMillis() - GENERAL_RETEST_INTERVAL_MS
                val due = dao.getGeneralTestCandidates(cutoff)
                    .asSequence()
                    .filter { it.id !in excluded }
                    .take(MAX_GENERAL_BATCH)
                    .toList()

                due.forEach { config ->
                    dao.enqueueMaintenanceTask(
                        MaintenanceQueueEntity(
                            configId = config.id,
                            taskType = GENERAL_TASK
                        )
                    )
                }
                tasks = dao.getMaintenanceTasks(GENERAL_TASK, MAX_GENERAL_BATCH)
            }

            var processed = 0
            for (task in tasks) {
                if (GoatVpnService.isVpnServiceActive()) {
                    Log.i(TAG, "MAINTENANCE_PAUSED foregroundVpnStarted=true")
                    break
                }

                val currentRoles = repository.getBootstrapState()
                if (
                    task.configId == currentRoles.activeConfigId ||
                    task.configId == currentRoles.reserveConfigId
                ) {
                    dao.removeMaintenanceTask(task.configId, task.taskType)
                    continue
                }

                val config = dao.getConfigById(task.configId)
                if (config == null) {
                    dao.removeMaintenanceTask(task.configId, task.taskType)
                    continue
                }

                dao.markMaintenanceAttempt(
                    configId = task.configId,
                    taskType = task.taskType,
                    attemptedAt = System.currentTimeMillis()
                )

                val result = ProcessTestGate.run(
                    TestCoordinator.Priority.GENERAL.order
                ) {
                    testClient.testConfigDetailedAwait(
                        shareLink = config.config,
                        testType = "GENERAL",
                        isRetry = false,
                        slowThresholdKbps = DEFAULT_SLOW_THRESHOLD_KBPS
                    )
                }

                if (result.isCancelled) {
                    Log.i(TAG, "MAINTENANCE_TEST_CANCELLED id=${task.configId}; keepingQueueItem=true")
                    return Result.retry()
                }

                if (result.isInconclusive && result.directHealthy != true) {
                    Log.w(
                        TAG,
                        "MAINTENANCE_NETWORK_UNKNOWN id=${task.configId}; keepingQueueItem=true"
                    )
                    return Result.retry()
                }

                repository.recordTestResult(
                    configId = config.id,
                    result = result,
                    isGeneralTest = true
                )
                dao.removeMaintenanceTask(task.configId, task.taskType)
                processed++

                Log.i(
                    TAG,
                    "MAINTENANCE_GENERAL_RESULT id=${task.configId} status=${result.status}"
                )
            }

            val oldState = dao.getMaintenanceState() ?: MaintenanceStateEntity()
            dao.saveMaintenanceState(
                oldState.copy(
                    lastGeneralScanAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            )

            Log.i(TAG, "MAINTENANCE_FINISHED generalProcessed=$processed queueRemaining=${dao.getMaintenanceTasks(GENERAL_TASK, MAX_GENERAL_BATCH).size}")
            return Result.success()

        } catch (cancelled: CancellationException) {
            if (isStopped) throw cancelled
            Log.w(TAG, "MAINTENANCE_CANCELLED_FOR_PRIORITY_PREEMPTION")
            return Result.retry()
        } catch (error: Exception) {
            Log.e(TAG, "MAINTENANCE_WORKER_FAILED", error)
            return Result.retry()
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                testClient.disconnectAndAwaitIdle()
            }
        }
    }

    private suspend fun maintainActiveAndReserve(
        dao: ConfigDao,
        repository: ConfigRepository,
        testClient: XrayTestClient
    ): Boolean {
        var state = repository.getBootstrapState()
        var active = state.activeConfigId?.let { dao.getConfigById(it) }
        var reserve = state.reserveConfigId?.let { dao.getConfigById(it) }
        var failedActiveId: String? = null
        var rejectedReserveId: String? = null

        if (state.activeConfigId != null && active == null) {
            repository.setBootstrapRoles(null, reserve?.id)
        }

        if (active != null) {
            val activeResult = testRoleConfig(
                config = active,
                type = "ACTIVE_OFFLINE",
                priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order,
                testClient = testClient
            )

            if (isNetworkUnknown(activeResult)) {
                Log.w(TAG, "MAINTENANCE_ACTIVE_NETWORK_UNKNOWN id=${active.id}")
                return false
            }

            repository.recordTestResult(active.id, activeResult, isGeneralTest = false)
            active = dao.getConfigById(active.id) ?: active

            if (!isHealthy(activeResult)) {
                failedActiveId = active.id
                repository.setBootstrapRoles(
                    activeConfigId = null,
                    reserveConfigId = reserve?.id
                )
                Log.w(
                    TAG,
                    "MAINTENANCE_ACTIVE_CONFIRMED_BAD id=${active.id} status=${activeResult.status} activeRoleCleared=true"
                )
                active = null
            }
        }

        // Refresh roles after the Active test, because persistence may have changed.
        state = repository.getBootstrapState()
        active = state.activeConfigId?.let { dao.getConfigById(it) }
        reserve = state.reserveConfigId?.let { dao.getConfigById(it) }

        var reserveResult: XrayTestResult? = null
        if (reserve != null) {
            reserveResult = testRoleConfig(
                config = reserve,
                type = "RESERVE_OFFLINE",
                priority = TestCoordinator.Priority.RESERVE_HEALTH.order,
                testClient = testClient
            )

            if (isNetworkUnknown(reserveResult)) {
                Log.w(TAG, "MAINTENANCE_RESERVE_NETWORK_UNKNOWN id=${reserve.id}; keepingRole=true")
                return false
            }

            repository.recordTestResult(reserve.id, reserveResult, isGeneralTest = false)
            reserve = dao.getConfigById(reserve.id) ?: reserve
        }

        val activeResultNow = active?.let { config ->
            dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()?.let { outcome ->
                // The Active role test just wrote this outcome; the full result
                // is not retained across process restart, so compare stored speeds.
                outcome.status
            }
        }

        val activeSpeed = active?.downloadSpeedKbps?.takeIf { it.isFinite() && it >= MINIMUM_SPEED_KBPS }
        val reserveSpeed = reserve?.downloadSpeedKbps?.takeIf { it.isFinite() && it >= MINIMUM_SPEED_KBPS }

        val activeHealthy = active != null &&
            activeResultNow in setOf("PASS", "SLOW") &&
            activeSpeed != null

        val reserveHealthy = reserveResult?.let { isHealthy(it) } == true &&
            reserveSpeed != null

        if (!activeHealthy && reserveHealthy && reserve != null) {
            repository.setBootstrapRoles(reserve.id, null)
            Log.i(TAG, "MAINTENANCE_RESERVE_PROMOTED active=${reserve.id} reason=ACTIVE_OFFLINE_FAILURE")
            active = reserve
            reserve = null
        } else if (activeHealthy && reserve != null && reserveHealthy) {
            val shouldPromote = isBetter(
                candidateStatus = reserveResult?.status,
                candidateSpeed = reserveSpeed,
                currentStatus = activeResultNow,
                currentSpeed = activeSpeed
            )
            if (shouldPromote) {
                repository.setBootstrapRoles(reserve.id, active.id)
                Log.i(TAG, "MAINTENANCE_RESERVE_PROMOTED active=${reserve.id} reserve=${active.id} reason=PERFORMANCE")
                active = reserve
                reserve = dao.getConfigById(state.activeConfigId ?: "")
            }
        } else if (reserve != null && !reserveHealthy) {
            rejectedReserveId = reserve.id
            repository.setBootstrapRoles(active?.id, null)
            Log.w(TAG, "MAINTENANCE_RESERVE_CLEARED id=${reserve.id}")
            reserve = null
        }

        // No Active: find a first working candidate in backend order.
        // Exclude the Active that just failed in this pass to avoid an immediate loop.
        if (active == null) {
            val candidates = orderedCandidates(
                dao,
                setOfNotNull(failedActiveId, rejectedReserveId, reserve?.id)
            )
            for (candidate in candidates) {
                val result = testRoleConfig(
                    candidate,
                    "BOOTSTRAP_OFFLINE",
                    TestCoordinator.Priority.ACTIVE_RECOVERY.order,
                    testClient
                )
                if (isNetworkUnknown(result)) return false
                repository.recordTestResult(candidate.id, result, isGeneralTest = false)
                if (isHealthy(result)) {
                    repository.setBootstrapRoles(candidate.id, null)
                    active = dao.getConfigById(candidate.id) ?: candidate
                    Log.i(TAG, "MAINTENANCE_INITIAL_ACTIVE_SELECTED id=${candidate.id}")
                    break
                }
            }
        }

        // Find Reserve if missing. Promote only after fresh comparison against Active.
        if (active != null && reserve == null) {
            val candidates = orderedCandidates(dao, setOf(active.id))
            for (candidate in candidates) {
                val result = testRoleConfig(
                    candidate,
                    "RESERVE_DISCOVERY_OFFLINE",
                    TestCoordinator.Priority.RESERVE_DISCOVERY.order,
                    testClient
                )
                if (isNetworkUnknown(result)) return false
                repository.recordTestResult(candidate.id, result, isGeneralTest = false)
                if (!isHealthy(result)) continue

                val freshActive = dao.getConfigById(active.id) ?: active
                val activeStatus = dao.getLastTwoLocalTestOutcomes(freshActive.id)
                    .firstOrNull()?.status
                val candidateIsBetter = isBetter(
                    candidateStatus = result.status,
                    candidateSpeed = result.downloadSpeedKbps,
                    currentStatus = activeStatus,
                    currentSpeed = freshActive.downloadSpeedKbps
                )

                if (candidateIsBetter) {
                    repository.setBootstrapRoles(candidate.id, freshActive.id)
                    Log.i(TAG, "MAINTENANCE_BETTER_CONFIG_PROMOTED active=${candidate.id} reserve=${freshActive.id}")
                } else {
                    repository.setBootstrapRoles(freshActive.id, candidate.id)
                    Log.i(TAG, "MAINTENANCE_RESERVE_DISCOVERED active=${freshActive.id} reserve=${candidate.id}")
                }
                return true
            }
        }

        return true
    }

    private suspend fun testRoleConfig(
        config: com.goatvpn.app.data.ConfigEntity,
        type: String,
        priority: Int,
        testClient: XrayTestClient
    ): XrayTestResult {
        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Test service is not ready"
            )
        }

        return ProcessTestGate.run(priority) {
            testClient.testConfigDetailedAwait(
                shareLink = config.config,
                testType = type,
                isRetry = false,
                slowThresholdKbps = DEFAULT_SLOW_THRESHOLD_KBPS
            )
        }
    }

    private suspend fun orderedCandidates(
        dao: ConfigDao,
        excluded: Set<String>
    ): List<com.goatvpn.app.data.ConfigEntity> {
        val all = dao.getAllConfigs().filter { it.id !in excluded }
        val scored = all.map { config ->
            val latestStatus = dao.getLastTwoLocalTestOutcomes(config.id)
                .firstOrNull()
                ?.status
                ?.uppercase()

            val statusRank = when (latestStatus) {
                "PASS" -> 0
                "SLOW" -> 1
                null -> 2
                "INCONCLUSIVE" -> 3
                "FAIL" -> 4
                else -> 4
            }

            Triple(config, statusRank, latestStatus)
        }

        return scored.sortedWith(
            compareBy<Triple<com.goatvpn.app.data.ConfigEntity, Int, String?>> { it.second }
                .thenBy { it.first.backendRank ?: Int.MAX_VALUE }
                .thenBy { it.first.addedAt }
                .thenBy { it.first.id }
        ).map { it.first }
    }

    private fun isHealthy(result: XrayTestResult): Boolean =
        (result.isPassed || result.isSlow) &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= MINIMUM_SPEED_KBPS
            } == true

    private fun isNetworkUnknown(result: XrayTestResult): Boolean =
        result.isInconclusive && result.directHealthy != true

    private fun isBetter(
        candidateStatus: String?,
        candidateSpeed: Double?,
        currentStatus: String?,
        currentSpeed: Double?
    ): Boolean {
        if (candidateStatus !in setOf("PASS", "SLOW") || candidateSpeed == null) return false
        if (currentStatus !in setOf("PASS", "SLOW") || currentSpeed == null) return true
        if (candidateStatus == "PASS" && currentStatus == "SLOW") return true
        if (candidateStatus == "SLOW" && currentStatus == "PASS") return false
        return candidateSpeed >= currentSpeed * SWITCH_ADVANTAGE
    }

    companion object {
        private const val TAG = "GoatVpnMaintenanceWorker"
        private const val GENERAL_TASK = "GENERAL"
        private const val MAX_GENERAL_BATCH = 5
        private const val GENERAL_RETEST_INTERVAL_MS = 3_600_000L
        private const val DEFAULT_SLOW_THRESHOLD_KBPS = 125.0
        private const val MINIMUM_SPEED_KBPS = 40.0
        private const val SWITCH_ADVANTAGE = 1.10
    }
}
