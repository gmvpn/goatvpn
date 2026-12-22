package com.goatvpn.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Process-wide single-test gate shared by the foreground scheduler and
 * WorkManager. Active recovery is allowed to cancel a lower-priority owner.
 */
object ProcessTestGate {
    private val mutex = Mutex()
    private val stateLock = Any()

    private var ownerJob: Job? = null
    private var ownerPriority: Int = Int.MAX_VALUE
    private val cancellationHandlers = java.util.concurrent.ConcurrentHashMap<Any, (String) -> Unit>()

    fun registerCancellationHandler(owner: Any, handler: (String) -> Unit) { cancellationHandlers[owner] = handler }
    fun unregisterCancellationHandler(owner: Any) { cancellationHandlers.remove(owner) }

    suspend fun <T> run(
        priority: Int,
        block: suspend () -> T
    ): T {
        DiagnosticLogger.record(
            category = "SCHEDULER",
            event = "TEST_GATE_REQUESTED",
            module = "ProcessTestGate",
            fields = mapOf("priority" to priority)
        )
        val callerJob = currentCoroutineContext()[Job]
        val alreadyOwnsGate = callerJob != null &&
            synchronized(stateLock) {
                ownerJob === callerJob
            }

        // Nested work in the same coroutine is part of the already-exclusive
        // operation; do not reacquire the Mutex or preempt its own owner.
        if (alreadyOwnsGate) {
            return block()
        }

        // Routine health/maintenance requests wait for the current owner;
        // only emergency Active recovery may cancel it.
        if (priority == 0) preemptBelow(priority)

        val requestedAt = System.currentTimeMillis()
        return mutex.withLock {
            val currentJob = currentCoroutineContext()[Job]
            synchronized(stateLock) {
                ownerJob = currentJob
                ownerPriority = priority
            }
            DiagnosticLogger.record(
                category = "SCHEDULER",
                event = "TEST_GATE_ACQUIRED",
                module = "ProcessTestGate",
                fields = mapOf(
                    "priority" to priority,
                    "waitMs" to (System.currentTimeMillis() - requestedAt)
                )
            )

            try {
                block()
            } finally {
                synchronized(stateLock) {
                    if (ownerJob === currentJob) {
                        ownerJob = null
                        ownerPriority = Int.MAX_VALUE
                    }
                }
                DiagnosticLogger.record(
                    category = "SCHEDULER",
                    event = "TEST_GATE_RELEASED",
                    module = "ProcessTestGate",
                    fields = mapOf(
                        "priority" to priority,
                        "heldMs" to (System.currentTimeMillis() - requestedAt)
                    )
                )
            }
        }
    }

    /**
     * A foreground VPN start supersedes any VPN-off maintenance test,
     * including an Active-health test of the same nominal priority.
     */
    fun preemptAll(reason: String) {
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "TEST_GATE_PREEMPT_ALL",
            level = "WARN", module = "ProcessTestGate", fields = mapOf("reason" to reason)
        )
        cancellationHandlers.values.toList().forEach { handler ->
            runCatching { handler.invoke(reason) }.onFailure { error ->
                DiagnosticLogger.error(category = "SCHEDULER", event = "TEST_GATE_CANCELLATION_HANDLER_FAILED",
                    module = "ProcessTestGate", error = error, fields = mapOf("reason" to reason))
            }
        }
        val job = synchronized(stateLock) { ownerJob }
        job?.cancel(CancellationException(reason))
    }

    fun preemptBelow(priority: Int) {
        DiagnosticLogger.record(
            category = "SCHEDULER", event = "TEST_GATE_PREEMPT_BELOW",
            module = "ProcessTestGate", fields = mapOf("incomingPriority" to priority)
        )
        val shouldPreempt = synchronized(stateLock) { ownerJob != null && ownerPriority > priority }
        if (!shouldPreempt) return
        cancellationHandlers.values.toList().forEach { handler ->
            runCatching { handler.invoke("PREEMPTED_BY_HIGHER_PRIORITY_TEST:$priority") }.onFailure { error ->
                DiagnosticLogger.error(
                    category = "SCHEDULER",
                    event = "TEST_GATE_CANCELLATION_HANDLER_FAILED",
                    module = "ProcessTestGate",
                    error = error,
                    fields = mapOf("incomingPriority" to priority)
                )
            }
        }
        val job = synchronized(stateLock) {
            if (ownerPriority > priority) ownerJob else null
        }
        job?.cancel(
            CancellationException("Preempted by higher-priority config maintenance")
        )
    }
}
