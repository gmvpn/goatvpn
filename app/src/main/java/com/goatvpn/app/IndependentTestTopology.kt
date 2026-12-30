package com.goatvpn.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Independent execution topology. Every CoreWorker MUST own a separate Android
 * process, Hiddify runtime, port pair and private data directory.
 * Active health checks use the injected main-VPN path, never a test Core.
 */
class IndependentTestTopology(
    private val activeVpnTest: suspend (TestRequest) -> TestOutcome,
    private val reverseWorker: CoreWorker,
    private val workers: List<CoreWorker>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxConcurrentGeneral: Int = 2,
    private val idleShutdownMs: Long = 60_000L,
    private val generalConcurrencyLimit: () -> Int = { maxConcurrentGeneral },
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
    private val inFlightConfigIds = ConcurrentHashMap.newKeySet<String>()
    private val startedWorkers = ConcurrentHashMap.newKeySet<String>()
    private val workerStates = (workers + reverseWorker).associate { it.id to WorkerState.IDLE }.toMutableMap()
    private val workerLastUsed = (workers + reverseWorker).associate { it.id to clock() }.toMutableMap()
    private val networkEpoch = AtomicLong(0L)

    init {
        require(workers.map { it.id }.toSet().size == workers.size) { "Worker IDs must be unique" }
        require(workers.map { it.id }.toSet() == setOf("A", "B", "C")) {
            "General pool must contain exactly workers A, B and C"
        }
        require(reverseWorker.id !in workers.map { it.id }) {
            "Reverse worker must not be shared with the General pool"
        }
    }

    fun currentNetworkEpoch(): Long = networkEpoch.get()
    fun onNetworkChanged(): Long = networkEpoch.incrementAndGet()

    suspend fun runActive(request: TestRequest): TestOutcome =
        withUniqueConfigs(listOf(request)) {
            requireCurrentEpoch(request)
            val startedAt = clock()
            DiagnosticLogger.record(
                category = "SCHEDULER", event = "ISOLATED_LANE_TEST_STARTED",
                module = "IndependentTestTopology",
                fields = mapOf("lane" to "ACTIVE_VPN", "workerId" to "MAIN_VPN",
                    "configId" to request.configId, "networkEpoch" to request.networkEpoch,
                    "queueWaitMs" to (startedAt - request.submittedAtMs).coerceAtLeast(0L))
            )
            // Preserve LIGHTWEIGHT/FULL request identity for transfer sizing.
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
            finalResult
        }

    suspend fun runReverse(request: TestRequest): TestOutcome =
        withUniqueConfigs(listOf(request)) {
            requireCurrentEpoch(request)
            val result = runDedicated(reverseWorker, request.copy(kind = "REVERSE"))
            if (currentNetworkEpoch() == request.networkEpoch) result
            else result.copy(status = "INCONCLUSIVE", downloadKbps = null, reason = "NETWORK_EPOCH_CHANGED")
        }

    suspend fun runGeneral(request: TestRequest): TestOutcome =
        withUniqueConfigs(listOf(request)) {
            requireCurrentEpoch(request)
            acquireGeneralSlot()
            try {
                val worker = reserveFirstAvailable()
                val result = runDedicated(worker, request.copy(kind = "GENERAL"), alreadyReserved = true)
                if (currentNetworkEpoch() == request.networkEpoch) result
                else result.copy(status = "INCONCLUSIVE", downloadKbps = null, reason = "NETWORK_EPOCH_CHANGED")
            } finally {
                releaseGeneralSlot()
            }
        }

    /** Atomically reserves A/B/C, then runs all three measurements concurrently. */
    suspend fun runThreeWay(
        activeRequest: TestRequest,
        reverseRequest: TestRequest,
        generalRequest: TestRequest
    ): ThreeWayResult = withUniqueConfigs(listOf(activeRequest, reverseRequest, generalRequest)) {
        if (!canRunThreeWay()) {
            DiagnosticLogger.record(
                category = "OPTIMIZATION",
                event = "THREE_WAY_DEFERRED_LOW_MEMORY",
                level = "WARN",
                module = "IndependentTestTopology",
                fields = mapOf("reason" to "AVAILABLE_MEMORY_BELOW_SAFE_THRESHOLD")
            )
            throw IllegalStateException("THREE_WAY_DEFERRED_LOW_MEMORY")
        }
        val epoch = currentNetworkEpoch()
        require(listOf(activeRequest, reverseRequest, generalRequest).all { it.networkEpoch == epoch }) {
            "THREE_WAY_STALE_NETWORK_EPOCH"
        }

        // A tests on pool worker A, Reverse uses its dedicated Core, and
        // General uses pool worker C. Worker B remains available to General.
        val reserved = reserveThreeWayWorkers()

        try {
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
                val all = workers + reverseWorker
                val idle = all.filter {
                    it.id in startedWorkers &&
                        workerStates[it.id] in setOf(WorkerState.IDLE, WorkerState.STOPPED, WorkerState.POISONED)
                }
                idle.forEach { workerStates[it.id] = WorkerState.BUSY }
                idle
            }
            candidates.forEach { worker ->
                val stopped = runCatching { worker.shutdown() }.getOrDefault(false)
                if (stopped) startedWorkers.remove(worker.id)
                topologyMutex.withLock {
                    workerStates[worker.id] = if (stopped) WorkerState.STOPPED else WorkerState.POISONED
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
                (workers + reverseWorker).any { workerStates[it.id] == WorkerState.BUSY }
            }
            if (!busy) return
            if (clock() >= deadline) {
                topologyMutex.withLock {
                    (workers + reverseWorker).forEach { worker ->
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
        val candidates = topologyMutex.withLock {
            (workers + reverseWorker).filter {
                it.id in startedWorkers && workerStates[it.id] == WorkerState.IDLE &&
                    nowMs - (workerLastUsed[it.id] ?: nowMs) >= idleShutdownMs
            }.also { list -> list.forEach { workerStates[it.id] = WorkerState.BUSY } }
        }
        candidates.forEach { worker ->
            val stopped = runCatching { worker.shutdown() }.getOrDefault(false)
            if (stopped) startedWorkers.remove(worker.id)
            topologyMutex.withLock {
                workerStates[worker.id] = if (stopped) WorkerState.STOPPED else WorkerState.POISONED
            }
        }
    }

    fun workerStateSnapshot(): Map<String, WorkerState> = synchronized(workerStates) {
        workerStates.toMap()
    }

    /** Atomically reserve A, the dedicated Reverse Core, and C for comparison. */
    private suspend fun reserveThreeWayWorkers(): List<CoreWorker> {
        val ordered = listOf(
            workers.first { it.id == "A" },
            reverseWorker,
            workers.first { it.id == "C" }
        )
        while (true) {
            val reserved = topologyMutex.withLock {
                check(ordered.none { workerStates[it.id] == WorkerState.POISONED }) {
                    "THREE_WAY_REQUIRED_WORKER_POISONED"
                }
                if (ordered.all { workerStates[it.id] in setOf(WorkerState.IDLE, WorkerState.STOPPED) }) {
                    ordered.forEach { workerStates[it.id] = WorkerState.BUSY }
                    ordered
                } else null
            }
            if (reserved != null) {
                DiagnosticLogger.record(
                    category = "OPTIMIZATION", event = "THREE_WAY_WORKERS_RESERVED",
                    module = "IndependentTestTopology",
                    fields = mapOf("activeWorker" to reserved[0].id,
                        "reverseWorker" to reserved[1].id, "generalWorker" to reserved[2].id,
                        "generalWorkerBAvailable" to true)
                )
                return reserved
            }
            delay(100L)
        }
    }

    private suspend fun acquireGeneralSlot() {
        while (true) {
            val acquired = generalAdmissionMutex.withLock {
                val limit = generalConcurrencyLimit().coerceIn(1, 2)
                if (activeGeneralCount < limit) {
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
            // Queue behind an in-flight Reverse request instead of failing BUSY.
            while (true) {
                val acquired = topologyMutex.withLock {
                    when (workerStates[worker.id]) {
                        WorkerState.IDLE, WorkerState.STOPPED -> {
                            workerStates[worker.id] = WorkerState.BUSY
                            true
                        }
                        WorkerState.POISONED -> throw IllegalStateException("WORKER_POISONED:" + worker.id)
                        else -> false
                    }
                }
                if (acquired) break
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
     * A failed/cancelled RPC must not silently return a potentially live Core
     * to the pool. Reuse it only after the service confirms native shutdown.
     */
    private suspend fun reconcileWorkerAfterFailure(worker: CoreWorker, reason: String) {
        val stopped = runCatching { worker.shutdown() }.getOrDefault(false)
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

    private suspend fun <T> withUniqueConfigs(
        requests: List<TestRequest>,
        block: suspend () -> T
    ): T {
        val ids = requests.map { it.configId }
        require(ids.all { it.isNotBlank() } && ids.toSet().size == ids.size) {
            "DUPLICATE_OR_EMPTY_CONFIG_ID"
        }
        val acquired = mutableListOf<String>()
        try {
            ids.forEach { id ->
                check(inFlightConfigIds.add(id)) { "CONFIG_ALREADY_IN_FLIGHT:$id" }
                acquired += id
            }
            return block()
        } finally {
            acquired.forEach(inFlightConfigIds::remove)
        }
    }
}
