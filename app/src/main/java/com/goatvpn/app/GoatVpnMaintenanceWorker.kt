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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * VPN-off maintenance. It performs bounded batches and stores pending work
 * in Room so process death does not lose the queue.
 */
class GoatVpnMaintenanceWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    @Volatile
    private var workerDeadlineAtMs: Long = Long.MAX_VALUE

    override suspend fun doWork(): Result {
        DiagnosticLogger.initialize(applicationContext)
        DiagnosticLogger.record(
            category = "WORKER", event = "MAINTENANCE_WORK_REQUESTED",
            module = "GoatVpnMaintenanceWorker",
            fields = mapOf("runAttemptCount" to runAttemptCount, "workId" to id.toString())
        )
        return PROCESS_MUTEX.withLock {
            DiagnosticLogger.record(
                category = "WORKER", event = "MAINTENANCE_PROCESS_MUTEX_ACQUIRED",
                module = "GoatVpnMaintenanceWorker",
                fields = mapOf("runAttemptCount" to runAttemptCount)
            )
            doWorkExclusive()
        }
    }

    private suspend fun doWorkExclusive(): Result {
        workerDeadlineAtMs =
            System.currentTimeMillis() + WORKER_TIME_BUDGET_MS
        DiagnosticLogger.record(
            category = "WORKER", event = "MAINTENANCE_WORKER_STARTED",
            module = "GoatVpnMaintenanceWorker",
            fields = mapOf(
                "runAttemptCount" to runAttemptCount,
                "timeBudgetMs" to WORKER_TIME_BUDGET_MS,
                "deadlineAt" to workerDeadlineAtMs
            )
        )
        val dao = DatabaseProvider.getDatabase(applicationContext).configDao()
        val repository = ConfigRepository(applicationContext)
        val testClient = XrayTestClient(applicationContext) { ready ->
            Log.i(TAG, "MAINTENANCE_TEST_SERVICE_READY=$ready")
        }

        try {
            // Sync is independent of whether the local pool currently has free slots.
            repository.fillConfigPool().onSuccess { added ->
                Log.i(TAG, "MAINTENANCE_API_SYNC_SUCCESS added=$added")
                DiagnosticLogger.record(
                    category = "WORKER", event = "MAINTENANCE_API_SYNC_SUCCEEDED",
                    module = "GoatVpnMaintenanceWorker", fields = mapOf("added" to added)
                )
            }.onFailure { error ->
                Log.w(TAG, "MAINTENANCE_API_SYNC_FAILED", error)
                DiagnosticLogger.error(
                    category = "WORKER", event = "MAINTENANCE_API_SYNC_FAILED",
                    module = "GoatVpnMaintenanceWorker", error = error
                )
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

            // Resume a previously discovered healthy General candidate before
            // starting another General scan. The durable row is removed only
            // after a complete comparison or a definitive role change.
            val pendingOptimizations = dao.getMaintenanceTasks(
                OPTIMIZATION_TASK,
                MAX_OPTIMIZATION_BATCH
            )

            for (task in pendingOptimizations) {
                if (GoatVpnService.isVpnServiceActive()) {
                    Log.i(TAG, "OPTIMIZATION_DEFERRED foregroundVpnStarted=true id=${task.configId}")
                    return Result.success()
                }

                val roles = repository.getBootstrapState()
                val candidate = dao.getConfigById(task.configId)
                if (
                    candidate == null ||
                    roles.activeConfigId.isNullOrBlank() ||
                    task.configId == roles.activeConfigId ||
                    task.configId == roles.reserveConfigId
                ) {
                    dao.removeMaintenanceTask(task.configId, OPTIMIZATION_TASK)
                    continue
                }

                optimizeOfflineThreeWay(
                    candidateId = task.configId,
                    dao = dao,
                    repository = repository,
                    testClient = testClient
                )
                dao.removeMaintenanceTask(task.configId, OPTIMIZATION_TASK)
            }

            // If no durable comparison is pending, also inspect the latest valid
            // General samples already in Room. This catches candidates that were
            // healthy before process death or before the last worker batch.
            if (pendingOptimizations.isEmpty()) {
                val storedGeneralCandidate = findBestGeneralCandidateWorthComparing(
                    dao = dao,
                    repository = repository
                )
                if (storedGeneralCandidate != null) {
                    if (GoatVpnService.isVpnServiceActive()) return Result.success()
                    Log.i(
                        TAG,
                        "MAINTENANCE_STORED_GENERAL_COMPARISON candidate=${storedGeneralCandidate.id}"
                    )
                    optimizeOfflineThreeWay(
                        candidateId = storedGeneralCandidate.id,
                        dao = dao,
                        repository = repository,
                        testClient = testClient
                    )
                }
            }

            val state = repository.getBootstrapState()
            val excluded = setOfNotNull(state.activeConfigId, state.reserveConfigId)

            // Restore pending work from Room or create the next bounded batch.
            var tasks = dao.getMaintenanceTasks(GENERAL_TASK, MAX_GENERAL_BATCH)
            if (tasks.isEmpty()) {
                val cutoff = System.currentTimeMillis() - GENERAL_RETEST_INTERVAL_MS
                val due = dao.getGeneralTestCandidates(cutoff)
                    .asSequence()
                    .filter {
                        it.id !in excluded && repository.isSupportedConfig(it.config)
                    }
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

                if (GoatVpnService.isVpnServiceActive()) {
                    return Result.success()
                }
                ensureTimeForTest()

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

                // Persist the next stage before acknowledging completion of
                // the General queue item, so process death cannot lose it.
                if (isHealthy(result)) {
                    dao.enqueueMaintenanceTask(
                        MaintenanceQueueEntity(
                            configId = config.id,
                            taskType = OPTIMIZATION_TASK
                        )
                    )
                }

                dao.removeMaintenanceTask(task.configId, task.taskType)
                processed++

                Log.i(
                    TAG,
                    "MAINTENANCE_GENERAL_RESULT id=${task.configId} status=${result.status}"
                )
                DiagnosticLogger.record(
                    category = "GENERAL", event = "BACKGROUND_GENERAL_RESULT",
                    level = if (isHealthy(result)) "INFO" else "WARN",
                    module = "GoatVpnMaintenanceWorker", message = result.reason.orEmpty(),
                    fields = mapOf(
                        "configId" to task.configId,
                        "status" to result.status,
                        "speedKbps" to result.downloadSpeedKbps,
                        "directHealthy" to result.directHealthy,
                        "healthy" to isHealthy(result),
                        "attempt" to task.attempts + 1
                    )
                )

                if (isHealthy(result)) {
                    // The durable Optimization row was inserted before
                    // the General task was acknowledged above.
                    optimizeOfflineThreeWay(
                        candidateId = config.id,
                        dao = dao,
                        repository = repository,
                        testClient = testClient
                    )

                    dao.removeMaintenanceTask(
                        config.id,
                        OPTIMIZATION_TASK
                    )
                }
            }

            val oldState = dao.getMaintenanceState() ?: MaintenanceStateEntity()
            dao.saveMaintenanceState(
                oldState.copy(
                    lastGeneralScanAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            )

            val generalQueueRemaining = dao.getMaintenanceTasks(GENERAL_TASK, MAX_GENERAL_BATCH).size
            Log.i(TAG, "MAINTENANCE_FINISHED generalProcessed=$processed queueRemaining=$generalQueueRemaining")
            DiagnosticLogger.record(
                category = "WORKER", event = "MAINTENANCE_WORKER_FINISHED",
                module = "GoatVpnMaintenanceWorker",
                fields = mapOf(
                    "generalProcessed" to processed,
                    "generalQueueRemaining" to generalQueueRemaining,
                    "optimizationQueueRemaining" to dao.getMaintenanceTasks(OPTIMIZATION_TASK, MAX_OPTIMIZATION_BATCH).size
                )
            )
            return Result.success()

        } catch (cancelled: CancellationException) {
            if (isStopped) throw cancelled
            Log.w(TAG, "MAINTENANCE_CANCELLED_FOR_PRIORITY_PREEMPTION")
            DiagnosticLogger.record(
                category = "WORKER", event = "MAINTENANCE_WORKER_CANCELLED_FOR_PRIORITY",
                level = "WARN", module = "GoatVpnMaintenanceWorker", message = cancelled.message.orEmpty()
            )
            return Result.retry()
        } catch (error: Exception) {
            Log.e(TAG, "MAINTENANCE_WORKER_FAILED", error)
            DiagnosticLogger.error(
                category = "WORKER", event = "MAINTENANCE_WORKER_FAILED",
                module = "GoatVpnMaintenanceWorker", error = error
            )
            return Result.retry()
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                testClient.disconnectAndAwaitIdle()
                DiagnosticLogger.record(
                    category = "WORKER", event = "MAINTENANCE_TEST_CLIENT_DISCONNECTED",
                    module = "GoatVpnMaintenanceWorker"
                )
            }
        }
    }

    /**
     * VPN-off equivalent of the foreground three-way optimization.
     * Active, Reserve and the new General candidate are freshly tested
     * sequentially with the same test profile before persistent roles change.
     */
    private suspend fun optimizeOfflineThreeWay(
        candidateId: String,
        dao: ConfigDao,
        repository: ConfigRepository,
        testClient: XrayTestClient
    ): Boolean {
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN started before offline optimization")
        }

        var activeFailed = false
        var reserveFailed = false

        val optimized = ProcessTestGate.run(TestCoordinator.Priority.OPTIMIZATION.order) {
            val state = repository.getBootstrapState()
            val activeId = state.activeConfigId ?: return@run false
            val activeConfig = dao.getConfigById(activeId) ?: return@run false
            val reserveConfig = state.reserveConfigId
                ?.takeIf { it != activeId && it != candidateId }
                ?.let { dao.getConfigById(it) }
            val generalConfig = dao.getConfigById(candidateId) ?: return@run false
            if (generalConfig.id == activeId) return@run false

            val configs = buildList {
                add("ACTIVE" to activeConfig)
                reserveConfig?.let { add("RESERVE" to it) }
                add("GENERAL" to generalConfig)
            }

            val networkBefore = directNetworkFingerprint()
            if (networkBefore == null) {
                Log.w(TAG, "OFFLINE_OPTIMIZATION_DEFERRED directNetworkUnknown=true")
                throw CancellationException("Direct network unavailable before offline optimization")
            }

            val measured = mutableListOf<Pair<String, Pair<com.goatvpn.app.data.ConfigEntity, XrayTestResult>>>()
            for ((index, roleAndConfig) in configs.withIndex()) {
                if (GoatVpnService.isVpnServiceActive()) {
                    throw CancellationException("Foreground VPN started during offline optimization")
                }

                val (role, config) = roleAndConfig
                val comparisonTestType = when (role) {
                    "ACTIVE" -> "ACTIVE_COMPARISON_OFFLINE"
                    "RESERVE" -> "RESERVE_COMPARISON_OFFLINE"
                    else -> "OPTIMIZATION_OFFLINE"
                }
                val result = testRoleConfig(
                    config = config,
                    type = comparisonTestType,
                    priority = TestCoordinator.Priority.OPTIMIZATION.order,
                    testClient = testClient,
                    dao = dao,
                    fixedThresholdKbps = DEFAULT_SLOW_THRESHOLD_KBPS,
                    throughGate = false
                )

                if (result.isCancelled) throw CancellationException(result.reason)
                if (isNetworkUnknown(result)) {
                    Log.w(TAG, "OFFLINE_OPTIMIZATION_INVALID networkUnknown=true role=$role id=${config.id}")
                    throw CancellationException("Direct network unavailable during offline optimization")
                }

                repository.recordTestResult(
                    configId = config.id,
                    result = result,
                    isGeneralTest = false
                )

                val networkAfterCurrentTest = directNetworkFingerprint()
                if (networkAfterCurrentTest == null || networkAfterCurrentTest != networkBefore) {
                    Log.w(
                        TAG,
                        "OFFLINE_OPTIMIZATION_INVALID networkChangedDuringSequence=true " +
                            "role=$role config=${config.id} before=$networkBefore after=$networkAfterCurrentTest"
                    )
                    throw CancellationException("Direct network changed during offline optimization")
                }

                measured.add(role to (config to result))

                if (role == "ACTIVE" && !isHealthy(result)) {
                    // Preserve the previous Active role until a tested replacement exists.
                    activeFailed = true
                    Log.w(TAG, "OFFLINE_OPTIMIZATION_ACTIVE_FAILED id=$activeId; keepingPreviousRole=true")
                    return@run false
                }

                if (role == "RESERVE" && !isHealthy(result)) {
                    if (!setBootstrapRolesWhileVpnOff(
                            repository = repository,
                            activeId = activeId,
                            reserveId = null,
                            priority = TestCoordinator.Priority.RESERVE_DISCOVERY.order
                        )
                    ) return@run false
                    reserveFailed = true
                    Log.w(TAG, "OFFLINE_OPTIMIZATION_RESERVE_FAILED id=${config.id}; continuingGeneralComparison=true")
                }
            }

            val networkAfter = directNetworkFingerprint()
            if (networkAfter == null || networkAfter != networkBefore) {
                Log.w(TAG, "OFFLINE_OPTIMIZATION_INVALID directNetworkChangedOrUnknown=true before=$networkBefore after=$networkAfter")
                throw CancellationException("Direct network changed during offline optimization")
            }

            val activeMeasurement = measured.firstOrNull { it.second.first.id == activeId }?.second
                ?: return@run false
            if (!isHealthy(activeMeasurement.second)) return@run false

            val ranked = measured
                .map { it.second }
                .filter { isHealthy(it.second) }
                .sortedByDescending { it.second.downloadSpeedKbps ?: 0.0 }

            val bestAlternative = ranked.firstOrNull { it.first.id != activeId }
            val promote = bestAlternative != null && isBetter(
                candidateStatus = bestAlternative.second.status,
                candidateSpeed = bestAlternative.second.downloadSpeedKbps,
                currentStatus = activeMeasurement.second.status,
                currentSpeed = activeMeasurement.second.downloadSpeedKbps
            )

            if (!promote || bestAlternative == null) {
                val bestReserve = ranked.firstOrNull { it.first.id != activeId }?.first
                if (!setBootstrapRolesWhileVpnOff(
                        repository = repository,
                        activeId = activeId,
                        reserveId = bestReserve?.id,
                        priority = TestCoordinator.Priority.OPTIMIZATION.order
                    )
                ) return@run false

                Log.i(
                    TAG,
                    "OFFLINE_OPTIMIZATION_ACTIVE_RETAINED active=$activeId " +
                        "activeSpeed=${activeMeasurement.second.downloadSpeedKbps} " +
                        "bestAlternative=${bestAlternative?.first?.id} " +
                        "alternativeSpeed=${bestAlternative?.second?.downloadSpeedKbps} " +
                        "reserve=${bestReserve?.id} minimumImprovementPercent=10"
                )
                return@run true
            }

            val secondBest = ranked.firstOrNull { it.first.id != bestAlternative.first.id }?.first
            if (!setBootstrapRolesWhileVpnOff(
                    repository = repository,
                    activeId = bestAlternative.first.id,
                    reserveId = secondBest?.id,
                    priority = TestCoordinator.Priority.OPTIMIZATION.order
                )
            ) return@run false

            Log.i(
                TAG,
                "OFFLINE_OPTIMIZATION_PROMOTION active=${bestAlternative.first.id} " +
                    "reserve=${secondBest?.id} formerActive=$activeId " +
                    "improvementPercent=10"
            )
            true
        }

        // Emergency work is reacquired only after the comparison gate is released.
        if (activeFailed) {
            ProcessTestGate.run(TestCoordinator.Priority.ACTIVE_RECOVERY.order) {
                maintainActiveAndReserve(dao, repository, testClient)
            }
        } else if (reserveFailed) {
            ProcessTestGate.run(TestCoordinator.Priority.RESERVE_DISCOVERY.order) {
                maintainActiveAndReserve(dao, repository, testClient)
            }
        }

        return optimized
    }

    private fun directNetworkFingerprint(): String? {
        return try {
            val manager = applicationContext.getSystemService(
                android.net.ConnectivityManager::class.java
            ) ?: return null

            manager.allNetworks.mapNotNull { network ->
                val capabilities = manager.getNetworkCapabilities(network)
                    ?: return@mapNotNull null

                if (
                    !capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                    !capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                    !capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) return@mapNotNull null

                val transports = buildList {
                    if (capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) add("WIFI")
                    if (capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) add("CELLULAR")
                    if (capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) add("ETHERNET")
                }.sorted().joinToString(",")

                "${network}:$transports"
            }.sorted().joinToString("|")
        } catch (error: Exception) {
            Log.w(TAG, "OFFLINE_NETWORK_FINGERPRINT_FAILED", error)
            null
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
        val roleComparisonNetworkBefore = directNetworkFingerprint()

        if (state.activeConfigId != null && active == null) {
            if (!setBootstrapRolesWhileVpnOff(
                    repository = repository,
                    activeId = null,
                    reserveId = reserve?.id,
                    priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order
                )
            ) return false
        }

        if (state.reserveConfigId != null && reserve == null) {
            if (!setBootstrapRolesWhileVpnOff(
                    repository = repository,
                    activeId = active?.id,
                    reserveId = null,
                    priority = TestCoordinator.Priority.RESERVE_HEALTH.order
                )
            ) return false
        }

        var activeResult: XrayTestResult? = null
        if (active != null) {
            activeResult = testRoleConfig(
                config = active,
                type = "ACTIVE_OFFLINE",
                priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order,
                testClient = testClient,
                dao = dao
            )

            if (isNetworkUnknown(activeResult)) {
                Log.w(TAG, "MAINTENANCE_ACTIVE_NETWORK_UNKNOWN id=${active.id}")
                return false
            }

            repository.recordTestResult(active.id, activeResult, isGeneralTest = false)
            active = dao.getConfigById(active.id) ?: active

            if (!isHealthy(activeResult)) {
                failedActiveId = active.id
                // Do not clear Active here. Keep its role as the fallback while
                // Reserve/General candidates are tested independently.
                Log.w(
                    TAG,
                    "MAINTENANCE_ACTIVE_CONFIRMED_BAD id=${active.id} " +
                        "status=${activeResult.status} activeRolePreserved=true"
                )
            }
        }

        state = repository.getBootstrapState()
        active = state.activeConfigId?.let { dao.getConfigById(it) }
        reserve = state.reserveConfigId?.let { dao.getConfigById(it) }

        var reserveResult: XrayTestResult? = null
        if (reserve != null) {
            reserveResult = testRoleConfig(
                config = reserve,
                type = "RESERVE_OFFLINE",
                priority = TestCoordinator.Priority.RESERVE_HEALTH.order,
                testClient = testClient,
                dao = dao
            )

            if (isNetworkUnknown(reserveResult)) {
                Log.w(TAG, "MAINTENANCE_RESERVE_NETWORK_UNKNOWN id=${reserve.id}; keepingRole=true")
                return false
            }

            repository.recordTestResult(reserve.id, reserveResult, isGeneralTest = false)
            reserve = dao.getConfigById(reserve.id) ?: reserve
        }

        val roleComparisonNetworkAfter = directNetworkFingerprint()
        val roleComparisonStable = roleComparisonNetworkBefore != null &&
            roleComparisonNetworkAfter != null &&
            roleComparisonNetworkBefore == roleComparisonNetworkAfter

        var activeResultNow = active?.let { config ->
            dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()?.status
        }
        var activeSpeed = active?.downloadSpeedKbps?.takeIf {
            it.isFinite() && it >= MINIMUM_SPEED_KBPS
        }
        var reserveSpeed = reserve?.downloadSpeedKbps?.takeIf {
            it.isFinite() && it >= MINIMUM_SPEED_KBPS
        }

        var activeHealthy = active != null &&
            activeResultNow in setOf("PASS", "SLOW") &&
            activeSpeed != null
        val reserveHealthy = reserveResult?.let { isHealthy(it) } == true &&
            reserveSpeed != null

        if (!activeHealthy && reserveHealthy && reserve != null) {
            if (!setBootstrapRolesWhileVpnOff(
                    repository = repository,
                    activeId = reserve.id,
                    reserveId = null,
                    priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order
                )
            ) return false
            Log.i(TAG, "MAINTENANCE_RESERVE_PROMOTED active=${reserve.id} reason=ACTIVE_OFFLINE_FAILURE")
            active = reserve
            activeResultNow = reserveResult?.status
            activeSpeed = reserveSpeed
            reserve = null
            activeHealthy = true
        } else if (
            activeHealthy && reserveHealthy &&
            active != null && reserve != null &&
            roleComparisonStable &&
            isBetter(
                candidateStatus = reserveResult?.status,
                candidateSpeed = reserveSpeed,
                currentStatus = activeResultNow,
                currentSpeed = activeSpeed
            )
        ) {
            val previousActive = active
            if (!setBootstrapRolesWhileVpnOff(
                    repository = repository,
                    activeId = reserve.id,
                    reserveId = previousActive.id,
                    priority = TestCoordinator.Priority.RESERVE_HEALTH.order
                )
            ) return false
            active = reserve
            reserve = previousActive
            activeResultNow = reserveResult?.status
            activeSpeed = reserveSpeed
            reserveSpeed = previousActive.downloadSpeedKbps?.takeIf {
                it.isFinite() && it >= MINIMUM_SPEED_KBPS
            }
            Log.i(
                TAG,
                "MAINTENANCE_RESERVE_PROMOTED_FOR_PERFORMANCE active=${active.id} " +
                    "reserve=${reserve.id} improvementPercent=10"
            )
        } else if (activeHealthy && reserve != null && reserveHealthy) {
            Log.i(
                TAG,
                "MAINTENANCE_ROLES_HEALTHY active=${active?.id} reserve=${reserve.id} " +
                    "reservePromotionSkipped=true comparisonStable=$roleComparisonStable minimumImprovementPercent=10"
            )
        } else if (reserve != null && !reserveHealthy) {
            rejectedReserveId = reserve.id
            if (!setBootstrapRolesWhileVpnOff(
                    repository = repository,
                    activeId = active?.id,
                    reserveId = null,
                    priority = TestCoordinator.Priority.RESERVE_DISCOVERY.order
                )
            ) return false
            Log.w(TAG, "MAINTENANCE_RESERVE_CLEARED id=${reserve.id}")
            reserve = null
        }

        // If Active failed, keep its role while searching. Replace it only after
        // a candidate passes the same health floor used by foreground recovery.
        if (active == null || !activeHealthy) {
            val candidates = orderedCandidates(
                dao,
                repository,
                setOfNotNull(failedActiveId, rejectedReserveId, reserve?.id, active?.id)
            ).take(MAX_DISCOVERY_BATCH)

            for (candidate in candidates) {
                val result = testRoleConfig(
                    candidate,
                    "BOOTSTRAP_OFFLINE",
                    TestCoordinator.Priority.ACTIVE_RECOVERY.order,
                    testClient,
                    dao
                )
                if (isNetworkUnknown(result)) return false
                repository.recordTestResult(candidate.id, result, isGeneralTest = false)
                if (isHealthy(result)) {
                    if (!setBootstrapRolesWhileVpnOff(
                            repository = repository,
                            activeId = candidate.id,
                            reserveId = null,
                            priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order
                        )
                    ) return false
                    active = dao.getConfigById(candidate.id) ?: candidate
                    activeHealthy = true
                    Log.i(TAG, "MAINTENANCE_ACTIVE_RECOVERY_SUCCESS id=${candidate.id}")
                    break
                }
            }
        }

        if (active == null || !activeHealthy) {
            Log.w(TAG, "MAINTENANCE_ACTIVE_RECOVERY_EXHAUSTED retryLater=true previousActiveRolePreserved=${failedActiveId != null}")
            return false
        }

        if (reserve == null) {
            return discoverOfflineReserve(
                activeId = active.id,
                excludedIds = setOfNotNull(failedActiveId, rejectedReserveId),
                dao = dao,
                repository = repository,
                testClient = testClient
            )
        }

        return true
    }

    /**
     * Persist offline-maintenance role changes under the shared test gate.
     * A foreground VpnService start preempts the gate; the state check after
     * acquisition prevents a queued worker from mutating roles after VPN start.
     */
    private suspend fun setBootstrapRolesWhileVpnOff(
        repository: ConfigRepository,
        activeId: String?,
        reserveId: String?,
        priority: Int
    ): Boolean = ProcessTestGate.run(priority) {
        if (GoatVpnService.isVpnServiceActive()) {
            Log.i(
                TAG,
                "BACKGROUND_ROLE_UPDATE_DEFERRED foregroundVpnActive=true " +
                    "active=$activeId reserve=$reserveId"
            )
            return@run false
        }

        repository.setBootstrapRoles(
            activeConfigId = activeId,
            reserveConfigId = reserveId
        )
        true
    }

    /**
     * Tests Active and a General candidate with the same short profile.
     * The complete pair is protected by one process-wide gate so no lower-
     * priority General/IPv6 task can run between the measurements.
     */
    private suspend fun findBestGeneralCandidateWorthComparing(
        dao: ConfigDao,
        repository: ConfigRepository
    ): com.goatvpn.app.data.ConfigEntity? {
        val roles = repository.getBootstrapState()
        val active = roles.activeConfigId?.let { dao.getConfigById(it) }
        val reserve = roles.reserveConfigId?.let { dao.getConfigById(it) }

        fun validRoleSpeed(config: com.goatvpn.app.data.ConfigEntity?): Double? {
            if (config == null || config.lastOverallTestStatus !in setOf("PASS", "SLOW")) return null
            return config.downloadSpeedKbps?.takeIf {
                it.isFinite() && it >= MINIMUM_SPEED_KBPS
            }
        }

        val activeSpeed = validRoleSpeed(active)
        val reserveSpeed = validRoleSpeed(reserve)
        var best: com.goatvpn.app.data.ConfigEntity? = null
        var bestSpeed = Double.NEGATIVE_INFINITY

        for (config in dao.getAllConfigs()) {
            if (
                config.id == roles.activeConfigId ||
                config.id == roles.reserveConfigId ||
                !repository.isSupportedConfig(config.config)
            ) continue
            val generalAt = config.lastGeneralValidAt ?: continue
            if (
                config.lastGeneralValidStatus !in setOf("PASS", "SLOW") ||
                config.lastGeneralTestStatus !in setOf("PASS", "SLOW") ||
                config.lastGeneralTestAt != generalAt
            ) continue

            val latestLocal = dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()
            val localIsNewer = latestLocal != null && latestLocal.testedAt > generalAt
            val speed = if (localIsNewer) {
                if (
                    latestLocal!!.status !in setOf("PASS", "SLOW") ||
                    config.lastTestedAt != latestLocal.testedAt ||
                    config.lastOverallTestStatus !in setOf("PASS", "SLOW")
                ) continue
                config.downloadSpeedKbps
            } else {
                config.lastGeneralDownloadSpeedKbps
            } ?: continue

            if (!speed.isFinite() || speed < MINIMUM_SPEED_KBPS) continue
            val beatsActive = activeSpeed != null && speed >= activeSpeed * 1.10
            val beatsReserve = reserveSpeed != null && speed >= reserveSpeed * 1.10
            if (!beatsActive && !beatsReserve) continue

            if (speed > bestSpeed) {
                best = config
                bestSpeed = speed
            }
        }
        return best
    }

    private suspend fun discoverOfflineReserve(
        activeId: String,
        excludedIds: Set<String>,
        dao: ConfigDao,
        repository: ConfigRepository,
        testClient: XrayTestClient
    ): Boolean {
        var activeFailed = false
        var activeRecovered = false

        val discovered = ProcessTestGate.run(
            TestCoordinator.Priority.RESERVE_DISCOVERY.order
        ) {
            if (GoatVpnService.isVpnServiceActive()) return@run true

            val active = dao.getConfigById(activeId)
                ?: return@run false

            val networkBefore = directNetworkFingerprint()
            val activeResult = testRoleConfig(
                config = active,
                type = "ACTIVE_RESERVE_COMPARISON_OFFLINE",
                priority = TestCoordinator.Priority.RESERVE_DISCOVERY.order,
                testClient = testClient,
                dao = dao,
                fixedThresholdKbps = DEFAULT_SLOW_THRESHOLD_KBPS,
                throughGate = false
            )

            if (activeResult.isCancelled) {
                throw CancellationException(activeResult.reason)
            }
            if (isNetworkUnknown(activeResult)) {
                Log.w(TAG, "OFFLINE_RESERVE_DISCOVERY_PAUSED activeNetworkUnknown=true id=$activeId")
                return@run false
            }

            repository.recordTestResult(activeId, activeResult, isGeneralTest = false)

            if (!isHealthy(activeResult)) {
                activeFailed = true
                Log.w(TAG, "OFFLINE_RESERVE_DISCOVERY_ACTIVE_FAILED id=$activeId activeRolePreserved=true")
                return@run false
            }

            val networkAfterActive = directNetworkFingerprint()
            var activeComparisonStable =
                networkBefore != null &&
                    networkAfterActive != null &&
                    networkBefore == networkAfterActive

            val candidates = orderedCandidates(
                dao,
                repository,
                excludedIds + activeId
            ).take(MAX_DISCOVERY_BATCH)

            for (candidate in candidates) {
                if (GoatVpnService.isVpnServiceActive()) return@run true

                val candidateResult = testRoleConfig(
                    config = candidate,
                    type = "RESERVE_DISCOVERY_OFFLINE",
                    priority = TestCoordinator.Priority.RESERVE_DISCOVERY.order,
                    testClient = testClient,
                    dao = dao,
                    fixedThresholdKbps = DEFAULT_SLOW_THRESHOLD_KBPS,
                    throughGate = false
                )

                if (candidateResult.isCancelled) {
                    throw CancellationException(candidateResult.reason)
                }
                if (isNetworkUnknown(candidateResult)) {
                    Log.w(TAG, "OFFLINE_RESERVE_DISCOVERY_PAUSED candidateNetworkUnknown=true id=${candidate.id}")
                    return@run false
                }

                repository.recordTestResult(
                    candidate.id,
                    candidateResult,
                    isGeneralTest = false
                )

                val networkAfterCandidate = directNetworkFingerprint()
                if (
                    networkAfterCandidate == null ||
                    networkAfterCandidate != networkAfterActive
                ) {
                    activeComparisonStable = false
                }

                if (!isHealthy(candidateResult)) continue

                val comparisonStable = activeComparisonStable &&
                    networkAfterCandidate != null &&
                    networkAfterCandidate == networkAfterActive

                val candidateIsBetter = comparisonStable && isBetter(
                    candidateStatus = candidateResult.status,
                    candidateSpeed = candidateResult.downloadSpeedKbps,
                    currentStatus = activeResult.status,
                    currentSpeed = activeResult.downloadSpeedKbps
                )

                if (candidateIsBetter) {
                    if (!setBootstrapRolesWhileVpnOff(
                            repository = repository,
                            activeId = candidate.id,
                            reserveId = activeId,
                            priority = TestCoordinator.Priority.RESERVE_DISCOVERY.order
                        )
                    ) return@run true
                    Log.i(
                        TAG,
                        "OFFLINE_BETTER_CANDIDATE_PROMOTED active=${candidate.id} reserve=$activeId"
                    )
                } else {
                    if (!setBootstrapRolesWhileVpnOff(
                            repository = repository,
                            activeId = activeId,
                            reserveId = candidate.id,
                            priority = TestCoordinator.Priority.RESERVE_DISCOVERY.order
                        )
                    ) return@run true
                    Log.i(
                        TAG,
                        "OFFLINE_RESERVE_DISCOVERED active=$activeId reserve=${candidate.id} " +
                            "comparisonStable=$comparisonStable"
                    )
                }

                return@run true
            }

            Log.w(TAG, "OFFLINE_RESERVE_DISCOVERY_BATCH_EXHAUSTED active=$activeId retryLater=true")
            false
        }

        if (activeFailed) {
            // Release the discovery lock before entering emergency Active recovery.
            ProcessTestGate.run(TestCoordinator.Priority.ACTIVE_RECOVERY.order) {
                val candidates = orderedCandidates(dao, repository, excludedIds + activeId)
                    .take(MAX_DISCOVERY_BATCH)
                for (candidate in candidates) {
                    if (GoatVpnService.isVpnServiceActive()) return@run

                    val result = testRoleConfig(
                        config = candidate,
                        type = "BOOTSTRAP_OFFLINE",
                        priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order,
                        testClient = testClient,
                        dao = dao
                    )

                    if (result.isCancelled) throw CancellationException(result.reason)
                    if (isNetworkUnknown(result)) return@run
                    repository.recordTestResult(candidate.id, result, isGeneralTest = false)

                    if (isHealthy(result)) {
                        if (!setBootstrapRolesWhileVpnOff(
                                repository = repository,
                                activeId = candidate.id,
                                reserveId = null,
                                priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order
                            )
                        ) return@run
                        activeRecovered = true
                        Log.i(TAG, "OFFLINE_ACTIVE_RECOVERY_SUCCESS active=${candidate.id}")
                        break
                    }
                }
            }
        }

        if (activeRecovered) {
            val newActiveId = repository.getBootstrapState().activeConfigId
            if (!newActiveId.isNullOrBlank()) {
                return discoverOfflineReserve(
                    activeId = newActiveId,
                    excludedIds = excludedIds + activeId,
                    dao = dao,
                    repository = repository,
                    testClient = testClient
                )
            }
        }

        return discovered
    }

    private suspend fun testRoleConfig(
        config: com.goatvpn.app.data.ConfigEntity,
        type: String,
        priority: Int,
        testClient: XrayTestClient,
        dao: ConfigDao,
        fixedThresholdKbps: Double? = null,
        throughGate: Boolean = true
    ): XrayTestResult {
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN service started during background maintenance")
        }
        ensureTimeForTest()
        val threshold = fixedThresholdKbps ?: dynamicSlowThreshold(config, dao)
        val ready = testClient.connectAndAwaitReady()
        if (!ready) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Test service is not ready"
            )
        }

        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN service started before background test")
        }
        ensureTimeForTest()

        val testAction: suspend () -> XrayTestResult = {
            // The worker may have waited for the process-wide gate while a
            // foreground VPN connection was starting. Re-check after acquiring
            // the gate, immediately before issuing a VPN-off test.
            if (GoatVpnService.isVpnServiceActive()) {
                throw CancellationException(
                    "Foreground VPN became active before offline test execution"
                )
            }

            ensureTimeForTest()

            val result = testClient.testConfigDetailedAwait(
                shareLink = config.config,
                testType = type,
                isRetry = false,
                slowThresholdKbps = threshold
            )

            if (GoatVpnService.isVpnServiceActive()) {
                throw CancellationException(
                    "Foreground VPN started while offline test was running"
                )
            }
            result
        }

        return if (throughGate) {
            ProcessTestGate.run(priority, testAction)
        } else {
            testAction()
        }
    }

    /**
     * WorkManager workers have a bounded execution window. Leave enough
     * time for one maximum-duration config test and orderly Xray shutdown.
     * Unfinished durable queue items are retried by the next worker run.
     */
    private fun ensureTimeForTest() {
        val remaining = workerDeadlineAtMs - System.currentTimeMillis()
        if (remaining < MINIMUM_REMAINING_TEST_WINDOW_MS) {
            Log.i(
                TAG,
                "MAINTENANCE_TIME_SLICE_EXHAUSTED remainingMs=$remaining; durableWorkWillRetry=true"
            )
            throw CancellationException("Maintenance time slice ended before next test")
        }
    }

    private suspend fun dynamicSlowThreshold(
        config: com.goatvpn.app.data.ConfigEntity,
        dao: ConfigDao
    ): Double {
        // Keep VPN-off tests on exactly the same health threshold as foreground.
        Log.d(TAG, "FIXED_SLOW_THRESHOLD_OFFLINE id=${config.id} threshold=$DEFAULT_SLOW_THRESHOLD_KBPS")
        return DEFAULT_SLOW_THRESHOLD_KBPS
    }

    private suspend fun orderedCandidates(
        dao: ConfigDao,
        repository: ConfigRepository,
        excluded: Set<String>
    ): List<com.goatvpn.app.data.ConfigEntity> {
        data class CandidateScore(
            val config: com.goatvpn.app.data.ConfigEntity,
            val status: String?,
            val statusRank: Int,
            val testedAt: Long?,
            val freshnessScore: Double,
            val speedScore: Double,
            val weightedScore: Double
        )

        val now = System.currentTimeMillis()
        val all = dao.getAllConfigs().filter {
            it.id !in excluded && repository.isSupportedConfig(it.config)
        }

        // Match foreground Bootstrap: retain all historical observations and
        // decay freshness relative to the newest result instead of expiring at 1h.
        val observations = all.map { config ->
            val latestLocal = dao.getLastTwoLocalTestOutcomes(config.id).firstOrNull()
            val localStatus = latestLocal?.status?.uppercase()
                ?: config.lastOverallTestStatus?.uppercase()
            val localAt = latestLocal?.testedAt ?: config.lastTestedAt

            val hasGeneralAttemptStatus = !config.lastGeneralTestStatus.isNullOrBlank()
            val generalStatus = config.lastGeneralTestStatus?.uppercase()
                ?: config.lastGeneralValidStatus?.uppercase()
            val generalAt = if (hasGeneralAttemptStatus) {
                config.lastGeneralTestAt
            } else {
                config.lastGeneralValidAt
            }

            val localIsLatest = localAt != null &&
                localStatus != null &&
                (generalAt == null || localAt >= generalAt)

            val status = if (localIsLatest) localStatus else generalStatus
            val testedAt = if (localIsLatest) localAt else generalAt

            val speed = when {
                status != "PASS" && status != "SLOW" -> null
                localIsLatest &&
                    config.lastTestedAt == testedAt &&
                    config.lastOverallTestStatus?.uppercase() == status ->
                    config.downloadSpeedKbps
                !localIsLatest &&
                    config.lastGeneralValidAt == testedAt &&
                    config.lastGeneralValidStatus?.uppercase() == status ->
                    config.lastGeneralDownloadSpeedKbps
                else -> null
            }?.takeIf {
                testedAt != null &&
                    testedAt <= now &&
                    it.isFinite() &&
                    it >= MINIMUM_SPEED_KBPS
            }

            Triple(config, status, testedAt) to speed
        }

        val newestTestedAt = observations.mapNotNull { it.first.third }.maxOrNull()
        val fastestSpeed = observations.mapNotNull { it.second }.maxOrNull() ?: 0.0

        val scored = observations.map { (observation, speed) ->
            val (config, status, testedAt) = observation

            val freshnessScore = if (testedAt != null && newestTestedAt != null) {
                val ageBehindNewest = (newestTestedAt - testedAt)
                    .coerceAtLeast(0L)
                    .toDouble()
                40.0 * Math.pow(
                    0.5,
                    ageBehindNewest / RECENCY_HALF_LIFE_MS.toDouble()
                )
            } else {
                0.0
            }

            val speedScore = if (
                speed != null &&
                fastestSpeed.isFinite() &&
                fastestSpeed > 0.0
            ) {
                60.0 * (speed / fastestSpeed).coerceIn(0.0, 1.0)
            } else {
                0.0
            }

            val statusRank = when (status) {
                "PASS", "SLOW" -> 0
                null -> 1
                "INCONCLUSIVE", "FAIL" -> 2
                else -> 2
            }

            CandidateScore(
                config = config,
                status = status,
                statusRank = statusRank,
                testedAt = testedAt,
                freshnessScore = freshnessScore,
                speedScore = speedScore,
                weightedScore = freshnessScore + speedScore
            )
        }

        val ordered = scored.sortedWith(
            compareBy<CandidateScore> { it.statusRank }
                .thenByDescending {
                    if (it.statusRank == 0) it.speedScore else Double.NEGATIVE_INFINITY
                }
                .thenByDescending { it.freshnessScore }
                .thenBy {
                    // Rotate FAIL/INCONCLUSIVE oldest-first.
                    if (it.statusRank == 2) it.testedAt ?: Long.MIN_VALUE else 0L
                }
                .thenBy { it.config.backendRank ?: Int.MAX_VALUE }
                .thenBy { it.config.addedAt }
                .thenBy { it.config.id }
        )

        ordered.take(10).forEachIndexed { index, candidate ->
            Log.d(
                TAG,
                "OFFLINE_BOOTSTRAP_CANDIDATE_SCORE " +
                    "rank=${index + 1} id=${candidate.config.id} " +
                    "status=${candidate.status} " +
                    "freshnessPoints=${candidate.freshnessScore} " +
                    "speedPoints=${candidate.speedScore} " +
                    "total=${candidate.weightedScore} " +
                    "testedAt=${candidate.testedAt} " +
                    "backendRank=${candidate.config.backendRank}"
            )
        }

        return ordered.map { it.config }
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
        if (
            candidateStatus !in setOf("PASS", "SLOW") ||
            candidateSpeed == null ||
            !candidateSpeed.isFinite() ||
            candidateSpeed < MINIMUM_SPEED_KBPS
        ) return false
        if (
            currentStatus !in setOf("PASS", "SLOW") ||
            currentSpeed == null ||
            !currentSpeed.isFinite() ||
            currentSpeed < MINIMUM_SPEED_KBPS
        ) return true
        return candidateSpeed >= currentSpeed * 1.10
    }

    companion object {
        private val PROCESS_MUTEX = Mutex()

        private const val TAG = "GoatVpnMaintenanceWorker"
        private const val GENERAL_TASK = "GENERAL"
        private const val OPTIMIZATION_TASK = "OPTIMIZATION"
        private const val MAX_GENERAL_BATCH = 2
        private const val MAX_OPTIMIZATION_BATCH = 1
        private const val MAX_DISCOVERY_BATCH = 3
        private const val GENERAL_RETEST_INTERVAL_MS = 3_600_000L
        private const val SPEED_SAMPLE_MAX_AGE_MS = 3_600_000L
        private const val RECENCY_HALF_LIFE_MS = 24L * 60L * 60L * 1_000L
        private const val DEFAULT_SLOW_THRESHOLD_KBPS = 125.0
        private const val MINIMUM_SPEED_KBPS = 125.0
        private const val REQUIRED_COMPARISON_SAMPLES = 3
        private const val SLOW_THRESHOLD_FACTOR = 0.5
        private const val WORKER_TIME_BUDGET_MS = 7 * 60 * 1_000L
        private const val MINIMUM_REMAINING_TEST_WINDOW_MS = 150_000L
    }
}
