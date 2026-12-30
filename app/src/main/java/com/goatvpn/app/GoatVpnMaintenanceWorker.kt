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
        val testClient = XrayTestClient(applicationContext, onResult = { ready ->
            Log.i(TAG, "MAINTENANCE_TEST_SERVICE_READY=$ready")
        })
        // VPN-off General and Three-Way work still uses the isolated A/B/C
        // pool and the dedicated Reverse Core; it never falls back to the
        // legacy single test service.
        val testTopology = GoatTestTopologyFactory.create(applicationContext) { request ->
            val now = System.currentTimeMillis()
            IndependentTestTopology.TestOutcome(
                configId = request.configId,
                status = "INCONCLUSIVE",
                downloadKbps = null,
                reason = "MAIN_VPN_PATH_UNAVAILABLE_DURING_VPN_OFF_MAINTENANCE",
                networkEpoch = request.networkEpoch,
                workerId = "MAIN_VPN",
                startedAtMs = now,
                completedAtMs = now
            )
        }

        try {
            // Subscription sync runs only for vacant pool slots or a deletion-eligible replacement.
            repository.syncSubscriptionPoolIfNeeded().onSuccess { added ->
                Log.i(TAG, "MAINTENANCE_SUBSCRIPTION_MAINTENANCE_SUCCESS added=$added")
                DiagnosticLogger.record(
                    category = "WORKER", event = "MAINTENANCE_SUBSCRIPTION_MAINTENANCE_SUCCEEDED",
                    module = "GoatVpnMaintenanceWorker", fields = mapOf("added" to added)
                )
            }.onFailure { error ->
                // Kotlin Result.onFailure also receives CancellationException.
                // Never swallow WorkManager/foreground-VPN cancellation as a
                // subscription error; propagate it to the worker lifecycle.
                if (error is CancellationException) throw error
                Log.w(TAG, "MAINTENANCE_SUBSCRIPTION_MAINTENANCE_FAILED", error)
                DiagnosticLogger.error(
                    category = "WORKER", event = "MAINTENANCE_SUBSCRIPTION_MAINTENANCE_FAILED",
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
                testClient = testClient,
                testTopology = testTopology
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
                    roles.reserveConfigId.isNullOrBlank() ||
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
                    testTopology = testTopology
                )
                dao.removeMaintenanceTask(task.configId, OPTIMIZATION_TASK)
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
                    testGeneralViaIndependentPool(config, testTopology)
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
                if (isGeneralMeasurementUsable(result)) {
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
                    level = if (isGeneralMeasurementUsable(result)) "INFO" else "WARN",
                    module = "GoatVpnMaintenanceWorker", message = result.reason.orEmpty(),
                    fields = mapOf(
                        "configId" to task.configId,
                        "status" to result.status,
                        "speedKbps" to result.downloadSpeedKbps,
                        "directHealthy" to result.directHealthy,
                        "healthy" to isGeneralMeasurementUsable(result),
                        "attempt" to task.attempts + 1
                    )
                )

                if (isGeneralMeasurementUsable(result)) {
                    // The durable Optimization row was inserted before
                    // the General task was acknowledged above.
                    optimizeOfflineThreeWay(
                        candidateId = config.id,
                        dao = dao,
                        repository = repository,
                        testTopology = testTopology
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
                runCatching { testTopology.shutdownAllWorkers() }
                    .onFailure { Log.e(TAG, "MAINTENANCE_TEST_TOPOLOGY_SHUTDOWN_FAILED", it) }
                testClient.disconnectAndAwaitIdle()
                DiagnosticLogger.record(
                    category = "WORKER", event = "MAINTENANCE_TEST_CLIENT_DISCONNECTED",
                    module = "GoatVpnMaintenanceWorker"
                )
            }
        }
    }

    private suspend fun testGeneralViaIndependentPool(
        config: com.goatvpn.app.data.ConfigEntity,
        topology: IndependentTestTopology
    ): XrayTestResult {
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN started before General pool test")
        }
        ensureTimeForTest()
        val networkBefore = directNetworkFingerprint()
            ?: return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "DIRECT_NETWORK_UNKNOWN_BEFORE_GENERAL_POOL_TEST",
                directHealthy = false,
                engine = "HIDDIFY"
            )
        val epoch = topology.currentNetworkEpoch()
        val outcome = topology.runGeneral(
            IndependentTestTopology.TestRequest(
                configId = config.id,
                config = config.config,
                kind = "GENERAL_OFFLINE",
                networkEpoch = epoch
            )
        )
        val networkAfter = directNetworkFingerprint()
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN started during General pool test")
        }
        if (networkAfter == null || networkAfter != networkBefore) {
            topology.onNetworkChanged()
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "NETWORK_CHANGED_DURING_GENERAL_POOL_TEST",
                directHealthy = false,
                engine = "HIDDIFY"
            )
        }
        return XrayTestResult(
            status = outcome.status,
            downloadSpeedKbps = outcome.downloadKbps,
            pingMs = outcome.latencyMs,
            reason = outcome.reason,
            directHealthy = true,
            slowThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
            engine = "HIDDIFY",
            target1TransferElapsedMs =
                (outcome.completedAtMs - outcome.startedAtMs).coerceAtLeast(0L)
        )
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
        testTopology: IndependentTestTopology
    ): Boolean {
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN started before offline optimization")
        }

        val optimized = ProcessTestGate.run(
            TestCoordinator.Priority.OPTIMIZATION.order
        ) {
        val state = repository.getBootstrapState()
        val activeId = state.activeConfigId ?: return@run false
        val reserveId = state.reserveConfigId ?: return@run false
        if (candidateId == activeId || candidateId == reserveId) return@run false

        val configs = listOf(activeId, reserveId, candidateId)
            .mapNotNull { dao.getConfigById(it) }
        if (configs.size != 3) return@run false

        val networkBefore = directNetworkFingerprint()
        if (networkBefore == null) {
            Log.w(TAG, "OFFLINE_OPTIMIZATION_DEFERRED directNetworkUnknown=true")
            throw CancellationException("Direct network unavailable before offline optimization")
        }
        val epoch = testTopology.currentNetworkEpoch()
        val comparison = testTopology.runThreeWay(
            activeRequest = IndependentTestTopology.TestRequest(
                configId = configs[0].id, config = configs[0].config,
                kind = "ACTIVE_COMPARISON_OFFLINE", networkEpoch = epoch
            ),
            reverseRequest = IndependentTestTopology.TestRequest(
                configId = configs[1].id, config = configs[1].config,
                kind = "RESERVE_COMPARISON_OFFLINE", networkEpoch = epoch
            ),
            generalRequest = IndependentTestTopology.TestRequest(
                configId = configs[2].id, config = configs[2].config,
                kind = "GENERAL_OPTIMIZATION_OFFLINE", networkEpoch = epoch
            )
        )
        if (!comparison.valid) {
            throw CancellationException(
                "Offline Three-Way comparison invalid: active=${comparison.active.status}/${comparison.active.workerId} " +
                    "reverse=${comparison.reverse.status}/${comparison.reverse.workerId} " +
                    "general=${comparison.general.status}/${comparison.general.workerId} " +
                    "epoch=${comparison.networkEpoch}"
            )
        }

        val outcomes = listOf(comparison.active, comparison.reverse, comparison.general)
        val measured = configs.mapIndexed { index, config ->
            val outcome = outcomes[index]
            val result = XrayTestResult(
                status = outcome.status,
                downloadSpeedKbps = outcome.downloadKbps,
                pingMs = outcome.latencyMs,
                reason = outcome.reason,
                directHealthy = true,
                slowThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
                engine = "HIDDIFY",
                target1TransferElapsedMs =
                    (outcome.completedAtMs - outcome.startedAtMs).coerceAtLeast(0L)
            )
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "OFFLINE_THREE_WAY_WORKER_RESULT",
                level = if (isHealthy(result)) "INFO" else "WARN",
                module = "GoatVpnMaintenanceWorker",
                fields = mapOf(
                    "configId" to config.id,
                    "role" to listOf("ACTIVE", "REVERSE", "GENERAL")[index],
                    "workerId" to outcome.workerId,
                    "status" to outcome.status,
                    "speedKbps" to outcome.downloadKbps,
                    "networkEpoch" to outcome.networkEpoch,
                    "valid" to outcome.valid
                )
            )
            config to result
        }

        val networkAfter = directNetworkFingerprint()
        if (
            networkBefore == null ||
            networkAfter == null ||
            networkBefore != networkAfter
        ) {
            Log.w(TAG, "OFFLINE_OPTIMIZATION_INVALID directNetworkChangedOrUnknown=true before=$networkBefore after=$networkAfter")
            throw CancellationException("Direct network changed during offline optimization")
        }

        // Persist only after all three results and the final network identity
        // have been validated. Partial comparison data must not affect ranking.
        for ((config, result) in measured) {
            repository.recordTestResult(
                configId = config.id,
                result = result,
                isGeneralTest = false
            )
        }

        val ranked = measured.sortedWith(
            compareBy<Pair<com.goatvpn.app.data.ConfigEntity, XrayTestResult>> {
                when {
                    it.second.isPassed -> 0
                    it.second.isSlow -> 1
                    else -> 2
                }
            }.thenByDescending {
                it.second.downloadSpeedKbps ?: 0.0
            }
        )

        val winner = ranked.firstOrNull { isHealthy(it.second) }
        if (winner == null) {
            Log.w(TAG, "OFFLINE_OPTIMIZATION_NO_HEALTHY_CANDIDATE allThreeUnhealthy=true")
            return@run false
        }

        // Match foreground policy: a healthy Active is replaced only when
        // the winner is more than 10% faster. An unhealthy Active is replaced
        // by the best healthy measurement without a percentage hurdle.
        val activeMeasurement = measured.firstOrNull { it.first.id == activeId } ?: return@run false
        val activeHealthy = isHealthy(activeMeasurement.second)
        val activeSpeed = activeMeasurement.second.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it > 0.0 }
        val winnerSpeed = winner.second.downloadSpeedKbps
            ?.takeIf { it.isFinite() && it > 0.0 } ?: return@run false
        val winnerIsBetter = winner.first.id != activeId &&
            (!activeHealthy || (activeSpeed != null && winnerSpeed > activeSpeed * 1.10))

        if (!winnerIsBetter) {
            // Active is already rank 1. Assign the best remaining healthy
            // candidate to Reserve without changing the Active role.
            val bestReserve = ranked.firstOrNull {
                it.first.id != activeId && isHealthy(it.second)
            }?.first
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
                    "reserve=${bestReserve?.id} comparisonWinner=${winner.first.id} " +
                    "activeRank=1"
            )
            return@run true
        }

        val second = ranked.firstOrNull {
            it.first.id != winner.first.id && isHealthy(it.second)
        }?.first
        if (!setBootstrapRolesWhileVpnOff(
                repository = repository,
                activeId = winner.first.id,
                reserveId = second?.id,
                priority = TestCoordinator.Priority.OPTIMIZATION.order
            )
        ) return@run false

        Log.i(
            TAG,
            "OFFLINE_OPTIMIZATION_PROMOTION active=${winner.first.id} reserve=${second?.id} formerActive=$activeId"
        )
        true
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
            }.sorted().joinToString("|").takeIf { it.isNotBlank() }
        } catch (error: Exception) {
            Log.w(TAG, "OFFLINE_NETWORK_FINGERPRINT_FAILED", error)
            null
        }
    }

    private suspend fun maintainActiveAndReserve(
        dao: ConfigDao,
        repository: ConfigRepository,
        testClient: XrayTestClient,
        testTopology: IndependentTestTopology
    ): Boolean {
        var state = repository.getBootstrapState()
        var active = state.activeConfigId?.let { dao.getConfigById(it) }
        var reserve = state.reserveConfigId?.let { dao.getConfigById(it) }
        var failedActiveId: String? = null
        var rejectedReserveId: String? = null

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

        if (active != null) {
            val activeResult = testRoleConfig(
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
                if (!setBootstrapRolesWhileVpnOff(
                        repository = repository,
                        activeId = null,
                        reserveId = reserve?.id,
                        priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order
                    )
                ) return false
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
                testClient = testClient,
                dao = dao,
                testTopology = testTopology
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

        val activeSpeed = active?.downloadSpeedKbps?.takeIf { it.isFinite() && it > 0.0 }
        val reserveSpeed = reserve?.downloadSpeedKbps?.takeIf { it.isFinite() && it > 0.0 }

        val activeHealthy = active != null &&
            activeResultNow == "PASS" &&
            activeSpeed?.let { it.isFinite() && it >= TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS } == true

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
            reserve = null
        } else if (activeHealthy && reserve != null && reserveHealthy) {
            Log.i(
                TAG,
                "MAINTENANCE_ROLES_HEALTHY active=${active?.id} reserve=${reserve.id} " +
                    "promotionDeferredToEqualProfileOptimization=true"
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

        // No Active: find a first working candidate in backend order.
        // Exclude the Active that just failed in this pass to avoid an immediate loop.
        if (active == null) {
            val candidates = orderedCandidates(
                dao,
                repository,
                setOfNotNull(failedActiveId, rejectedReserveId, reserve?.id)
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
                    Log.i(TAG, "MAINTENANCE_INITIAL_ACTIVE_SELECTED id=${candidate.id}")
                    break
                }
            }
        }

        if (active == null) {
            Log.w(TAG, "MAINTENANCE_ACTIVE_DISCOVERY_BATCH_EXHAUSTED retryLater=true")
            return false
        }

        // Reserve discovery is a single, equal-profile Active-vs-candidate comparison.
        if (active != null && reserve == null) {
            return discoverOfflineReserve(
                activeId = active.id,
                excludedIds = setOfNotNull(failedActiveId, rejectedReserveId),
                dao = dao,
                repository = repository,
                testClient = testClient,
                testTopology = testTopology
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
    private suspend fun discoverOfflineReserve(
        activeId: String,
        excludedIds: Set<String>,
        dao: ConfigDao,
        repository: ConfigRepository,
        testClient: XrayTestClient,
        testTopology: IndependentTestTopology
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
                fixedThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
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
                if (!setBootstrapRolesWhileVpnOff(
                        repository = repository,
                        activeId = null,
                        reserveId = null,
                        priority = TestCoordinator.Priority.ACTIVE_RECOVERY.order
                    )
                ) return@run false
                activeFailed = true
                Log.w(TAG, "OFFLINE_RESERVE_DISCOVERY_ACTIVE_FAILED id=$activeId")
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
                    fixedThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
                    throughGate = false,
                    testTopology = testTopology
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
                    testClient = testClient,
                    testTopology = testTopology
                )
            }
        }

        return discovered
    }

    private suspend fun testViaDedicatedReverseCore(
        config: com.goatvpn.app.data.ConfigEntity,
        type: String,
        topology: IndependentTestTopology
    ): XrayTestResult {
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN started before dedicated Reverse test")
        }
        ensureTimeForTest()
        val networkBefore = directNetworkFingerprint()
            ?: return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "DIRECT_NETWORK_UNKNOWN_BEFORE_REVERSE_TEST",
                directHealthy = false,
                engine = "HIDDIFY"
            )
        val epoch = topology.currentNetworkEpoch()
        val outcome = topology.runReverse(
            IndependentTestTopology.TestRequest(
                configId = config.id,
                config = config.config,
                kind = type,
                networkEpoch = epoch
            )
        )
        val networkAfter = directNetworkFingerprint()
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN started during dedicated Reverse test")
        }
        if (networkAfter == null || networkAfter != networkBefore) {
            topology.onNetworkChanged()
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "NETWORK_CHANGED_DURING_REVERSE_TEST",
                directHealthy = false,
                engine = "HIDDIFY"
            )
        }
        return XrayTestResult(
            status = outcome.status,
            downloadSpeedKbps = outcome.downloadKbps,
            pingMs = outcome.latencyMs,
            reason = outcome.reason,
            directHealthy = true,
            slowThresholdKbps = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS,
            engine = "HIDDIFY",
            target1TransferElapsedMs =
                (outcome.completedAtMs - outcome.startedAtMs).coerceAtLeast(0L)
        )
    }

    private suspend fun testRoleConfig(
        config: com.goatvpn.app.data.ConfigEntity,
        type: String,
        priority: Int,
        testClient: XrayTestClient,
        dao: ConfigDao,
        fixedThresholdKbps: Double? = null,
        throughGate: Boolean = true,
        testTopology: IndependentTestTopology? = null
    ): XrayTestResult {
        if (GoatVpnService.isVpnServiceActive()) {
            throw CancellationException("Foreground VPN service started during background maintenance")
        }
        ensureTimeForTest()
        val threshold = fixedThresholdKbps ?: dynamicSlowThreshold(config, dao)
        val useDedicatedReverse = testTopology != null &&
            type.startsWith("RESERVE", ignoreCase = true)
        val ready = useDedicatedReverse || testClient.connectAndAwaitReady()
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

            val result = if (useDedicatedReverse) {
                testViaDedicatedReverseCore(config, type, testTopology!!)
            } else {
                testClient.testConfigDetailedAwait(
                    shareLink = config.config,
                    testType = type,
                    isRetry = false,
                    slowThresholdKbps = threshold,
                    coordinationConfigId = config.id,
                    coordinationLockKey = config.id
                )
            }

            if (GoatVpnService.isVpnServiceActive()) {
                throw CancellationException(
                    "Foreground VPN started while offline test was running"
                )
            }
            if (result.isCancelled) {
                throw CancellationException(
                    result.reason ?: "Offline config test was cancelled"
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
        Log.d(TAG, "FIXED_SLOW_THRESHOLD_OFFLINE id=${config.id} threshold=${TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS}")
        return TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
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
                    it > 0.0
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
                    if (it.statusRank <= 1) {
                        it.weightedScore
                    } else {
                        Double.NEGATIVE_INFINITY
                    }
                }
                .thenBy {
                    // Rotate failures oldest-first so one recent failure
                    // cannot monopolize the bounded background discovery batch.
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

    // Managed Active/Reserve roles require a full PASS, never SLOW.
    private fun isHealthy(result: XrayTestResult): Boolean =
        result.status.equals("PASS", ignoreCase = true) &&
            !result.isFailed &&
            !result.isInconclusive &&
            !result.isCancelled &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
            } == true

    // General observations may use SLOW to schedule a full Three-way check,
    // but that measurement is never itself sufficient to assign a role.
    private fun isGeneralMeasurementUsable(result: XrayTestResult): Boolean =
        (result.isPassed || result.isSlow) &&
            !result.isInconclusive &&
            !result.isCancelled &&
            result.downloadSpeedKbps?.let {
                it.isFinite() && it >= TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS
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
            candidateStatus != "PASS" ||
            candidateSpeed?.let { it.isFinite() && it > 0.0 } != true
        ) return false
        if (
            currentStatus !in setOf("PASS", "SLOW") ||
            currentSpeed?.let { it.isFinite() && it > 0.0 } != true
        ) return true
        if (candidateStatus == "PASS" && currentStatus == "SLOW") return true
        if (candidateStatus == "SLOW" && currentStatus == "PASS") return false
        return candidateSpeed > currentSpeed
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
        private const val REQUIRED_COMPARISON_SAMPLES = 3
        private const val SLOW_THRESHOLD_FACTOR = 0.5
        private const val WORKER_TIME_BUDGET_MS = 7 * 60 * 1_000L
        private const val MINIMUM_REMAINING_TEST_WINDOW_MS = 150_000L
    }
}
