package com.goatvpn.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Independent execution topology. Every CoreWorker MUST own a separate Android
 * process, Hiddify runtime, port pair and private data directory.
 * Active lightweight health uses the main-VPN path; full Active recovery uses
 * its dedicated test Core, separate from Reverse and the A/B/C pool.
 */
class IndependentTestTopology(
    private val activeVpnTest: suspend (TestRequest) -> TestOutcome,
    private val activeRecoveryWorker: CoreWorker,
    private val reverseWorker: CoreWorker,
    private val workers: List<CoreWorker>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxConcurrentGeneral: Int = 2,
    private val idleShutdownMs: Long = 60_000L,
    private val generalConcurrencyLimit: () -> Int = { maxConcurrentGeneral },
    private val idleWorkerShutdownDelayMs: () -> Long = { idleShutdownMs },
    private val isCriticalResourcePressure: () -> Boolean = { false },
    private val canRunGeneral: () -> Boolean = { true },
    private val canRunThreeWay: () -> Boolean = { true }
) {
    enum class WorkerState { IDLE, BUSY, POISONED, STOPPED }

    data class TestRequest(
        val configId: String,
        val config: String,
        val kind: String,
        val networkEpoch: Long,
        val submittedAtMs: Long = System.currentTimeMillis()
    )

    data class TestOutcome(
        val configId: String,
        val status: String,
        val downloadKbps: Double?,
        val reason: String? = null,
        val networkEpoch: Long,
        val workerId: String,
        val startedAtMs: Long,
        val completedAtMs: Long,
        val latencyMs: Long? = null
    ) {
        val valid: Boolean
            get() = status in setOf("PASS", "SLOW") &&
                ((downloadKbps?.isFinite() == true && downloadKbps > 0.0) ||
                    (latencyMs != null && latencyMs > 0L)) &&
                completedAtMs >= startedAtMs
    }

    data class ThreeWayResult(
        val networkEpoch: Long,
        val active: TestOutcome,
        val reverse: TestOutcome,
        val general: TestOutcome,
        val valid: Boolean
    )

    interface CoreWorker {
        val id: String
        suspend fun test(request: TestRequest): TestOutcome
        /** True only after native Core shutdown is confirmed. */
        suspend fun shutdown(): Boolean
    }

    private val topologyMutex = Mutex()
    private val generalAdmissionMutex = Mutex()
    private var activeGeneralCount = 0
    private val startedWorkers = ConcurrentHashMap.newKeySet<String>()
    private val allWorkers = workers + reverseWorker + activeRecoveryWorker
    private val workerStates = java.util.concurrent.ConcurrentHashMap(
        allWorkers.associate { it.id to WorkerState.IDLE }
    )
    private val workerLastUsed = allWorkers.associate { it.id to clock() }.toMutableMap()
    private val networkEpoch = AtomicLong(0L)

    init {
        require(workers.map { it.id }.toSet().size == workers.size) { "Worker IDs must be unique" }
        require(workers.map { it.id }.toSet() == setOf("A", "B", "C")) {
            "General pool must contain exactly workers A, B and C"
        }
        require(reverseWorker.id !in workers.map { it.id }) {
            "Reverse worker must not be shared with the General pool"
        }
        require(activeRecoveryWorker.id !in (workers + reverseWorker).map { it.id }) {
            "Active recovery worker must have its own isolated process and Core"
        }
    }

    fun currentNetworkEpoch(): Long = networkEpoch.get()
    fun onNetworkChanged(): Long = networkEpoch.incrementAndGet()
    fun isUnderCriticalResourcePressure(): Boolean = isCriticalResourcePressure()
    fun canRunThreeWayNow(): Boolean = canRunThreeWay()

    /**
     * Active Lightweight uses the live main VPN/TUN path. It owns no test Core
     * and intentionally does not reserve the config ID globally: the same
     * Active config may be measured by General/Three-way in an isolated worker.
     */
    suspend fun runActive(request: TestRequest): TestOutcome {
        requireCurrentEpoch(request)
        val startedAt = clock()
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "ISOLATED_LANE_TEST_STARTED",
            module = "IndependentTestTopology",
            fields = mapOf("lane" to "ACTIVE_VPN", "workerId" to "MAIN_VPN",
                "configId" to request.configId, "networkEpoch" to request.networkEpoch,
                "queueWaitMs" to (startedAt - request.submittedAtMs).coerceAtLeast(0L))
        )
        val result = activeVpnTest(request)
        if (result.reason == "NETWORK_CHANGED_DURING_TEST") onNetworkChanged()
        val finalResult = if (currentNetworkEpoch() == request.networkEpoch) result
            else result.copy(status = "INCONCLUSIVE", downloadKbps = null, reason = "NETWORK_EPOCH_CHANGED")
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "ISOLATED_LANE_TEST_FINISHED",
            module = "IndependentTestTopology",
            fields = mapOf("lane" to "ACTIVE_VPN", "workerId" to "MAIN_VPN",
                "configId" to request.configId, "status" to finalResult.status,
                "downloadKbps" to finalResult.downloadKbps,
                "durationMs" to (clock() - startedAt).coerceAtLeast(0L))
        )
        return finalResult
    }

    /**
     * Full Active health/recovery uses a permanently reserved Hiddify process.
     * It never waits for the A/B/C General pool, including while Three-way
     * owns all three workers. This lane bypasses General's concurrency budget.
     */
    suspend fun runPriorityFull(request: TestRequest): TestOutcome {
        requireCurrentEpoch(request)
        return runDedicated(activeRecoveryWorker, request).let { result ->
            if (currentNetworkEpoch() == request.networkEpoch) result
            else result.copy(
                status = "INCONCLUSIVE",
                downloadKbps = null,
                reason = "NETWORK_EPOCH_CHANGED"
            )
        }
    }

    /**
     * Reverse/Reserve health and recovery use their own dedicated Core,
     * separate from A/B/C. This lane can run while General or Three-way uses
     * the pool, and preserves the caller's test classification for diagnostics.
     */
    suspend fun runReverse(request: TestRequest): TestOutcome {
        requireCurrentEpoch(request)
        // Preserve the exact request classification. XrayTestService uses
        // REVERSE_LIGHT to return immediately after Hiddify's official UrlTest;
        // renaming it to RESERVE_LIGHT would accidentally run the full downloads.
        val result = runDedicated(
            reverseWorker,
            request.copy(kind = normalizeReverseKind(request.kind))
        )
        return if (currentNetworkEpoch() == request.networkEpoch) result
            else result.copy(status = "INCONCLUSIVE", downloadKbps = null, reason = "NETWORK_EPOCH_CHANGED")
    }

    suspend fun runGeneral(request: TestRequest): TestOutcome {
        requireCurrentEpoch(request)
        acquireGeneralSlot()
        try {
            val worker = reserveFirstAvailable()
            val result = runDedicated(
                worker,
                request.copy(kind = request.kind.ifBlank { "GENERAL" }),
                alreadyReserved = true
            )
            return if (currentNetworkEpoch() == request.networkEpoch) result
                else result.copy(status = "INCONCLUSIVE", downloadKbps = null, reason = "NETWORK_EPOCH_CHANGED")
        } finally {
            releaseGeneralSlot()
        }
    }

    /**
     * Three-way owns the complete isolated A/B/C pool. The dedicated Reverse
     * lightweight Core is intentionally excluded, so Reverse health probes do
     * not block a comparison and a comparison does not block Reverse health.
     */
    suspend fun runThreeWay(
        activeRequest: TestRequest,
        reverseRequest: TestRequest,
        generalRequest: TestRequest
    ): ThreeWayResult {
        val requests = listOf(activeRequest, reverseRequest, generalRequest)
        val ids = requests.map { it.configId }
        require(ids.all { it.isNotBlank() } && ids.toSet().size == ids.size) {
            "DUPLICATE_OR_EMPTY_CONFIG_ID"
        }
        val epoch = currentNetworkEpoch()
        require(requests.all { it.networkEpoch == epoch }) { "THREE_WAY_STALE_NETWORK_EPOCH" }
        fun deferred(reason: String): ThreeWayResult {
            val now = clock()
            val outcomes = requests.map { request ->
                TestOutcome(
                    request.configId, "INCONCLUSIVE", null, reason,
                    request.networkEpoch, "NOT_RESERVED", now, now
                )
            }
            return ThreeWayResult(epoch, outcomes[0], outcomes[1], outcomes[2], valid = false)
        }
        if (!canRunThreeWay()) {
            DiagnosticLogger.record(
                category = "RESOURCE", event = "THREE_WAY_DEFERRED_RESOURCE_PRESSURE",
                level = "WARN", module = "IndependentTestTopology",
                fields = mapOf("reason" to "DYNAMIC_RESOURCE_BUDGET")
            )
            return deferred("THREE_WAY_DEFERRED_LOW_MEMORY")
        }
        val reserved = reserveThreeWayWorkers() ?: run {
            DiagnosticLogger.record(
                category = "OPTIMIZATION", event = "THREE_WAY_WORKER_RESERVATION_DEFERRED",
                level = "WARN", module = "IndependentTestTopology",
                fields = mapOf("timeoutMs" to 30_000L, "reason" to "WORKERS_BUSY_OR_RESOURCE_PRESSURE")
            )
            return deferred("THREE_WAY_WORKER_RESERVATION_DEFERRED")
        }
        return try {
            coroutineScope {
                val active = async { executeReserved(reserved[0], activeRequest.copy(kind = "THREE_WAY_ACTIVE")) }
                val reverse = async { executeReserved(reserved[1], reverseRequest.copy(kind = "THREE_WAY_REVERSE")) }
                val general = async { executeReserved(reserved[2], generalRequest.copy(kind = "THREE_WAY_GENERAL")) }
                val outcomes = listOf(active.await(), reverse.await(), general.await())
                val sameEpoch = outcomes.all { it.networkEpoch == epoch } && currentNetworkEpoch() == epoch
                ThreeWayResult(
                    epoch, outcomes[0], outcomes[1], outcomes[2],
                    valid = sameEpoch && outcomes.all { it.valid }
                )
            }
        } finally {
            topologyMutex.withLock {
                reserved.forEach { worker ->
                    if (workerStates[worker.id] != WorkerState.POISONED) {
                        workerStates[worker.id] = WorkerState.IDLE
                        workerLastUsed[worker.id] = clock()
                    }
                }
            }
        }
    }

    suspend fun shutdownAllWorkers(timeoutMs: Long = 15_000L) {
        val deadline = clock() + timeoutMs
        while (true) {
            val candidates = topologyMutex.withLock {
                val idle = allWorkers.filter {
                    it.id in startedWorkers &&
                        workerStates[it.id] in setOf(WorkerState.IDLE, WorkerState.STOPPED, WorkerState.POISONED)
                }
                idle.forEach { workerStates[it.id] = WorkerState.BUSY }
                idle
            }
            candidates.forEach { worker ->
                val stopped = shutdownWorkerConfirmed(worker)
                if (stopped) startedWorkers.remove(worker.id)
                withContext(NonCancellable) {
                    topologyMutex.withLock {
                        workerStates[worker.id] = if (stopped) WorkerState.STOPPED else WorkerState.POISONED
                    }
                }
                DiagnosticLogger.record(
                    category = "SCHEDULER", event = "WORKER_SHUTDOWN_RESULT",
                    level = if (stopped) "INFO" else "ERROR",
                    module = "IndependentTestTopology",
                    fields = mapOf("workerId" to worker.id, "confirmed" to stopped,
                        "reason" to "SCHEDULER_STOP")
                )
            }
            val busy = topologyMutex.withLock {
                allWorkers.any { workerStates[it.id] == WorkerState.BUSY }
            }
            if (!busy) return
            if (clock() >= deadline) {
                topologyMutex.withLock {
                    allWorkers.forEach { worker ->
                        if (workerStates[worker.id] == WorkerState.BUSY) {
                            workerStates[worker.id] = WorkerState.POISONED
                        }
                    }
                }
                return
            }
            delay(100L)
        }
    }

    suspend fun shutdownIdleWorkers(nowMs: Long = clock()) {
        val idleTimeoutMs = idleWorkerShutdownDelayMs().coerceAtLeast(0L)
        val candidates = topologyMutex.withLock {
            allWorkers.filter {
                it.id in startedWorkers && workerStates[it.id] == WorkerState.IDLE &&
                    nowMs - (workerLastUsed[it.id] ?: nowMs) >= idleTimeoutMs
            }.also { list -> list.forEach { workerStates[it.id] = WorkerState.BUSY } }
        }
        candidates.forEach { worker ->
            val stopped = shutdownWorkerConfirmed(worker)
            if (stopped) startedWorkers.remove(worker.id)
            withContext(NonCancellable) {
                topologyMutex.withLock {
                    workerStates[worker.id] = if (stopped) WorkerState.STOPPED else WorkerState.POISONED
                }
            }
        }
    }

    fun workerStateSnapshot(): Map<String, WorkerState> = workerStates.toMap()

    /** Atomically reserve the complete A/B/C comparison pool. */
    private suspend fun reserveThreeWayWorkers(): List<CoreWorker>? =
        withTimeoutOrNull(30_000L) {
            val ordered = listOf(
                workers.first { it.id == "A" },
                workers.first { it.id == "B" },
                workers.first { it.id == "C" }
            )
            while (true) {
                if (!canRunThreeWay()) {
                    DiagnosticLogger.record(
                        category = "RESOURCE", event = "THREE_WAY_RESERVATION_ABORTED",
                        level = "WARN", module = "IndependentTestTopology",
                        fields = mapOf("reason" to "RESOURCE_PRESSURE_CHANGED_WHILE_WAITING")
                    )
                    return@withTimeoutOrNull null
                }
                var poisoned = false
                val reserved = topologyMutex.withLock {
                    if (ordered.any { workerStates[it.id] == WorkerState.POISONED }) {
                        poisoned = true
                        null
                    } else if (ordered.all { workerStates[it.id] in setOf(WorkerState.IDLE, WorkerState.STOPPED) }) {
                        ordered.forEach { workerStates[it.id] = WorkerState.BUSY }
                        ordered
                    } else null
                }
                if (poisoned) {
                    DiagnosticLogger.record(
                        category = "OPTIMIZATION", event = "THREE_WAY_RESERVATION_ABORTED",
                        level = "ERROR", module = "IndependentTestTopology",
                        fields = mapOf("reason" to "REQUIRED_WORKER_POISONED")
                    )
                    return@withTimeoutOrNull null
                }
                if (reserved != null) {
                    DiagnosticLogger.record(
                        category = "OPTIMIZATION", event = "THREE_WAY_WORKERS_RESERVED",
                        module = "IndependentTestTopology",
                        fields = mapOf("activeWorker" to reserved[0].id,
                            "reverseWorker" to reserved[1].id, "generalWorker" to reserved[2].id,
                            "dedicatedReverseCoreAvailable" to true)
                    )
                    return@withTimeoutOrNull reserved
                }
                delay(100L)
            }
            null
        }

    private suspend fun acquireGeneralSlot() {
        while (true) {
            val acquired = generalAdmissionMutex.withLock {
                val limit = if (canRunGeneral()) generalConcurrencyLimit().coerceIn(0, 2) else 0
                if (limit > 0 && activeGeneralCount < limit) {
                    activeGeneralCount++
                    true
                } else false
            }
            if (acquired) return
            delay(200L)
        }
    }

    private suspend fun releaseGeneralSlot() {
        generalAdmissionMutex.withLock {
            activeGeneralCount = (activeGeneralCount - 1).coerceAtLeast(0)
        }
    }

    private suspend fun reserveFirstAvailable(): CoreWorker {
        while (true) {
            val worker = topologyMutex.withLock {
                val usableWorkers = workers.filter {
                    workerStates[it.id] != WorkerState.POISONED
                }
                check(usableWorkers.isNotEmpty()) {
                    "GENERAL_POOL_ALL_WORKERS_POISONED"
                }
                usableWorkers.sortedBy { it.id }
                    .firstOrNull { workerStates[it.id] in setOf(WorkerState.IDLE, WorkerState.STOPPED) }
                    ?.also { workerStates[it.id] = WorkerState.BUSY }
            }
            if (worker != null) return worker
            delay(100L)
        }
    }

    private suspend fun runDedicated(worker: CoreWorker, request: TestRequest, alreadyReserved: Boolean = false): TestOutcome {
        if (!alreadyReserved) {
            // Queue behind an in-flight Reverse request. A poisoned worker gets
            // one explicit teardown/rebind attempt before it is permanently rejected.
            var poisonRecoveryAttempted = false
            while (true) {
                var needsPoisonRecovery = false
                val acquired = topologyMutex.withLock {
                    when (workerStates[worker.id]) {
                        WorkerState.IDLE, WorkerState.STOPPED -> {
                            workerStates[worker.id] = WorkerState.BUSY
                            true
                        }
                        WorkerState.POISONED -> {
                            needsPoisonRecovery = true
                            false
                        }
                        else -> false
                    }
                }
                if (acquired) break
                if (needsPoisonRecovery) {
                    if (poisonRecoveryAttempted) {
                        throw IllegalStateException("WORKER_POISONED:" + worker.id)
                    }
                    poisonRecoveryAttempted = true
                    val recovered = shutdownWorkerConfirmed(worker)
                    withContext(NonCancellable) {
                        topologyMutex.withLock {
                            if (recovered) {
                                startedWorkers.remove(worker.id)
                                workerStates[worker.id] = WorkerState.STOPPED
                                workerLastUsed[worker.id] = clock()
                            } else {
                                workerStates[worker.id] = WorkerState.POISONED
                            }
                        }
                    }
                    DiagnosticLogger.record(
                        category = "SCHEDULER",
                        event = "POISONED_WORKER_RECOVERY_ATTEMPT",
                        level = if (recovered) "WARN" else "ERROR",
                        module = "IndependentTestTopology",
                        fields = mapOf("workerId" to worker.id, "shutdownConfirmed" to recovered,
                            "recoveryAttempt" to 1, "nextAction" to if (recovered) "RETRY_WORKER" else "KEEP_POISONED")
                    )
                    if (!recovered) throw IllegalStateException("WORKER_POISONED:" + worker.id)
                    continue
                }
                delay(100L)
            }
        }
        startedWorkers.add(worker.id)
        val startedAt = clock()
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "ISOLATED_WORKER_TEST_STARTED",
            module = "IndependentTestTopology",
            fields = mapOf("workerId" to worker.id, "configId" to request.configId,
                "testType" to request.kind, "networkEpoch" to request.networkEpoch,
                "queueWaitMs" to (startedAt - request.submittedAtMs).coerceAtLeast(0L))
        )
        return try {
            worker.test(request).also { outcome ->
                DiagnosticLogger.record(
                    category = "SCHEDULER", event = "ISOLATED_WORKER_TEST_FINISHED",
                    module = "IndependentTestTopology",
                    fields = mapOf("workerId" to worker.id, "configId" to request.configId,
                        "testType" to request.kind, "status" to outcome.status,
                        "downloadKbps" to outcome.downloadKbps,
                        "durationMs" to (clock() - startedAt).coerceAtLeast(0L))
                )
            }
        } catch (cancelled: CancellationException) {
            reconcileWorkerAfterFailure(worker, "CANCELLED")
            throw cancelled
        } catch (error: Throwable) {
            reconcileWorkerAfterFailure(worker, error.javaClass.simpleName)
            TestOutcome(
                request.configId, "INCONCLUSIVE", null,
                error.message ?: error.javaClass.simpleName,
                request.networkEpoch, worker.id, clock(), clock()
            )
        } finally {
            withContext(NonCancellable) {
                topologyMutex.withLock {
                    // Only a worker still owned by this call transitions to IDLE.
                    // STOPPED/POISONED outcomes from failure reconciliation are preserved.
                    if (workerStates[worker.id] == WorkerState.BUSY) {
                        workerStates[worker.id] = WorkerState.IDLE
                        workerLastUsed[worker.id] = clock()
                    }
                }
            }
        }
    }

    private suspend fun executeReserved(worker: CoreWorker, request: TestRequest): TestOutcome {
        startedWorkers.add(worker.id)
        val startedAt = clock()
        DiagnosticLogger.record(
            category = "OPTIMIZATION", event = "THREE_WAY_WORKER_STARTED",
            module = "IndependentTestTopology",
            fields = mapOf("workerId" to worker.id, "configId" to request.configId,
                "testType" to request.kind, "networkEpoch" to request.networkEpoch,
                "queueWaitMs" to (startedAt - request.submittedAtMs).coerceAtLeast(0L))
        )
        try {
            val outcome = worker.test(request)
            DiagnosticLogger.record(
                category = "OPTIMIZATION", event = "THREE_WAY_WORKER_FINISHED",
                module = "IndependentTestTopology",
                fields = mapOf("workerId" to worker.id, "configId" to request.configId,
                    "testType" to request.kind, "status" to outcome.status,
                    "downloadKbps" to outcome.downloadKbps,
                    "durationMs" to (clock() - startedAt).coerceAtLeast(0L))
            )
            check(outcome.workerId == worker.id) {
                "WORKER_ID_MISMATCH:${worker.id}:${outcome.workerId}"
            }
            return outcome
        } catch (error: Throwable) {
            reconcileWorkerAfterFailure(worker, error.javaClass.simpleName)
            throw error
        }
    }

    /**
     * Native Core teardown is a safety barrier and must outlive cancellation of
     * the test request that triggered it. Bound the cleanup independently.
     */
    private suspend fun shutdownWorkerConfirmed(worker: CoreWorker): Boolean =
        withContext(NonCancellable) {
            withTimeoutOrNull(12_000L) { worker.shutdown() } ?: false
        }

    /**
     * A failed/cancelled RPC must not silently return a potentially live Core
     * to the pool. Reuse it only after the service confirms native shutdown.
     */
    private suspend fun reconcileWorkerAfterFailure(worker: CoreWorker, reason: String) =
        withContext(NonCancellable) {
            val stopped = shutdownWorkerConfirmed(worker)
            if (stopped) startedWorkers.remove(worker.id)
            topologyMutex.withLock {
                workerStates[worker.id] = if (stopped) WorkerState.STOPPED else WorkerState.POISONED
            }
            DiagnosticLogger.record(
                category = "SCHEDULER",
                event = "WORKER_FAILURE_SHUTDOWN_RECONCILED",
                level = if (stopped) "WARN" else "ERROR",
                module = "IndependentTestTopology",
                fields = mapOf("workerId" to worker.id, "shutdownConfirmed" to stopped, "reason" to reason)
            )
        }

    private suspend fun requireCurrentEpoch(request: TestRequest) {
        check(request.networkEpoch == currentNetworkEpoch()) { "STALE_NETWORK_EPOCH" }
    }

    companion object {
        internal fun normalizeReverseKind(kind: String): String =
            kind.ifBlank { "RESERVE" }
    }
}
