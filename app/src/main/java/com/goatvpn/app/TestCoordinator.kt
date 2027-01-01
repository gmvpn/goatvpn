package com.goatvpn.app

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Single entry point for all config tests and comparisons.
 *
 * A comparison is submitted as one task, so General maintenance work cannot be
 * interleaved between Active, Reserve and the General candidate.
 * Active recovery may preempt any lower-priority task.
 */
class TestCoordinator(
    parentScope: CoroutineScope,
    private val preemptGlobalGate: Boolean = true,
    private val serializeThroughGlobalGate: Boolean = true
) {
    enum class Priority(val order: Int) {
        ACTIVE_RECOVERY(0),
        ACTIVE_HEALTH(1),
        RESERVE_HEALTH(2),
        RESERVE_DISCOVERY(2),
        OPTIMIZATION(3),
        GENERAL(4),
    }

    private data class Task(
        val id: Long,
        val name: String,
        val priority: Priority,
        val action: suspend () -> Any?,
        val result: CompletableDeferred<Any?>,
        val submittedAtMs: Long,
        var cancelRequested: Boolean = false
    )

    private val scope = CoroutineScope(
        parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.IO
    )

    private val lock = Any()
    private val ids = AtomicLong(0L)
    // Dynamic aging requires selecting by current effective priority.
    private val queue = mutableListOf<Task>()

    private var drainJob: Job? = null
    private var runningTask: Task? = null
    private var runningAction: Job? = null

    @Volatile
    var comparisonRunning: Boolean = false
        private set

    @Volatile
    var currentTaskName: String? = null
        private set

    suspend fun <T> execute(
        name: String,
        priority: Priority,
        action: suspend () -> T
    ): T {
        DiagnosticLogger.record(
            category = "SCHEDULER",
            event = "TEST_TASK_SUBMITTED",
            module = "TestCoordinator",
            fields = mapOf("taskName" to name, "priority" to priority.name, "priorityOrder" to priority.order)
        )
        val result = CompletableDeferred<Any?>()
        val task = Task(
            id = ids.incrementAndGet(),
            name = name,
            priority = priority,
            action = { action() },
            result = result,
            submittedAtMs = System.currentTimeMillis()
        )

        // Only genuine Active recovery may interrupt running work.
        if (priority == Priority.ACTIVE_RECOVERY && preemptGlobalGate) {
            ProcessTestGate.preemptBelow(priority.order)
        }

        synchronized(lock) {
            if (!scope.isActive) {
                throw CancellationException("Coordinator is already shut down")
            }
            queue.add(task)

            val current = runningTask
            if (
                priority == Priority.ACTIVE_RECOVERY &&
                current != null &&
                current.priority != Priority.ACTIVE_RECOVERY
            ) {
                Log.w(
                    TAG,
                    "PREEMPT_REQUEST current=${current.name} incoming=$name"
                )
                DiagnosticLogger.record(
                    category = "SCHEDULER", event = "TEST_TASK_PREEMPT_REQUESTED",
                    level = "WARN", module = "TestCoordinator",
                    fields = mapOf(
                        "currentTask" to current.name,
                        "currentPriority" to current.priority.name,
                        "incomingTask" to name,
                        "incomingPriority" to priority.name
                    )
                )
                runningAction?.cancel(
                    CancellationException("Preempted by Active Recovery")
                )
            }

            scheduleDrainLocked()
        }

        return try {
            @Suppress("UNCHECKED_CAST")
            (result.await() as T)
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                queue.remove(task)
                if (runningTask === task) {
                    task.cancelRequested = true
                    runningAction?.cancel(cancelled)
                }
            }
            throw cancelled
        }
    }

    fun cancelQueuedBelow(priority: Priority) {
        synchronized(lock) {
            val removed = queue.filter { it.priority.order > priority.order }
            queue.removeAll(removed.toSet())
            removed.forEach {
                it.result.cancel(
                    CancellationException("Discarded by higher-priority recovery")
                )
            }
            if (removed.isNotEmpty()) {
                Log.i(TAG, "QUEUED_TASKS_CANCELLED priority=$priority count=${removed.size}")
                DiagnosticLogger.record(
                    category = "SCHEDULER", event = "LOWER_PRIORITY_QUEUE_CLEARED",
                    level = "WARN", module = "TestCoordinator",
                    fields = mapOf("priority" to priority.name, "removedCount" to removed.size)
                )
            }
        }
    }

    /** Preempt only one priority class while preserving lower-cost work. */
    fun preemptAtPriority(priority: Priority, reason: String) {
        synchronized(lock) {
            val removed = queue.filter { it.priority.order == priority.order }
            queue.removeAll(removed.toSet())
            removed.forEach {
                it.result.cancel(CancellationException("$reason:${priority.name}"))
            }
            val current = runningTask
            val preempted = current != null && current.priority.order == priority.order
            if (preempted) {
                current?.cancelRequested = true
                runningAction?.cancel(CancellationException("$reason:${priority.name}"))
            }
            if (preempted || removed.isNotEmpty()) {
                DiagnosticLogger.record(
                    category = "SCHEDULER",
                    event = "PRIORITY_CLASS_PREEMPTION",
                    level = "WARN",
                    module = "TestCoordinator",
                    fields = mapOf(
                        "priority" to priority.name,
                        "reason" to reason,
                        "runningTask" to current?.name,
                        "runningPreempted" to preempted,
                        "queuedTasksRemoved" to removed.size
                    )
                )
                scheduleDrainLocked()
            }
        }
    }

    /**
     * Cross-lane emergency arbitration. Unlike cancelQueuedBelow(), this also
     * interrupts an already running lower-priority General/Three-way action.
     * Worker owners must still confirm native shutdown before reuse.
     */
    fun preemptBelow(priority: Priority, reason: String = "ROLE_RECOVERY_PRIORITY") {
        synchronized(lock) {
            val removed = queue.filter { it.priority.order > priority.order }
            queue.removeAll(removed.toSet())
            removed.forEach {
                it.result.cancel(CancellationException("$reason:${priority.name}"))
            }
            val current = runningTask
            val preempted = current != null && current.priority.order > priority.order
            if (preempted) {
                current?.cancelRequested = true
                runningAction?.cancel(CancellationException("$reason:${priority.name}"))
            }
            if (preempted || removed.isNotEmpty()) {
                DiagnosticLogger.record(
                    category = "SCHEDULER",
                    event = "CROSS_LANE_PRIORITY_PREEMPTION",
                    level = "WARN",
                    module = "TestCoordinator",
                    fields = mapOf(
                        "priority" to priority.name,
                        "reason" to reason,
                        "runningTask" to current?.name,
                        "runningPriority" to current?.priority?.name,
                        "runningPreempted" to preempted,
                        "queuedTasksRemoved" to removed.size
                    )
                )
                scheduleDrainLocked()
            }
        }
    }

    fun shutdown() {
        synchronized(lock) {
            queue.forEach {
                it.result.cancel(CancellationException("Coordinator stopped"))
            }
            queue.clear()
            runningAction?.cancel(CancellationException("Coordinator stopped"))
            drainJob?.cancel()
            drainJob = null
            runningTask = null
            runningAction = null
            comparisonRunning = false
            currentTaskName = null
        }
        scope.cancel()
    }

    /**
     * Waits until the coordinator's drain/action coroutines have fully exited.
     * Service teardown uses this before stopping the main Xray Core, because
     * an in-flight Bootstrap action may be inside switchActiveConfig().
     */
    suspend fun awaitTermination() {
        scope.coroutineContext[Job]?.join()
    }


    private fun effectivePriority(task: Task, nowMs: Long = System.currentTimeMillis()): Int {
        // Low-priority maintenance gradually earns service time. Aging is
        // capped at OPTIMIZATION so it never outranks Active/Reserve health.
        if (task.priority.order < Priority.OPTIMIZATION.order) return task.priority.order
        val ageSteps = ((nowMs - task.submittedAtMs).coerceAtLeast(0L) /
            LOW_PRIORITY_AGING_INTERVAL_MS).toInt()
        return (task.priority.order - ageSteps).coerceAtLeast(Priority.OPTIMIZATION.order)
    }

    /** Must be called while holding lock. */
    private fun selectNextTaskLocked(): Task? {
        if (queue.isEmpty()) return null
        val now = System.currentTimeMillis()
        val next = queue.minWithOrNull(
            compareBy<Task> { effectivePriority(it, now) }
                .thenBy { it.submittedAtMs }
                .thenBy { it.id }
        ) ?: return null
        queue.remove(next)
        return next
    }

    private fun scheduleDrainLocked() {
        if (drainJob?.isActive == true) return
        drainJob = scope.launch {
            drainQueue()
        }
    }

    private suspend fun drainQueue() {
        while (scope.isActive) {
            val task = synchronized(lock) {
                val next = selectNextTaskLocked()
                if (next == null) {
                    drainJob = null
                    return
                }
                runningTask = next
                currentTaskName = next.name
                comparisonRunning = next.priority == Priority.OPTIMIZATION
                DiagnosticLogger.record(
                    category = "SCHEDULER", event = "TEST_TASK_STARTED",
                    module = "TestCoordinator",
                    fields = mapOf(
                        "taskId" to next.id,
                        "taskName" to next.name,
                        "priority" to next.priority.name,
                        "effectivePriority" to effectivePriority(next),
                        "queueWaitMs" to (System.currentTimeMillis() - next.submittedAtMs),
                        "queueRemaining" to queue.size
                    )
                )
                next
            }

            val actionJob = scope.launch {
                try {
                    val value = if (serializeThroughGlobalGate) {
                        ProcessTestGate.run(task.priority.order) { task.action() }
                    } else {
                        task.action()
                    }
                    task.result.complete(value)
                    DiagnosticLogger.record(
                        category = "SCHEDULER", event = "TEST_TASK_ACTION_COMPLETED",
                        module = "TestCoordinator", fields = mapOf("taskId" to task.id, "taskName" to task.name)
                    )
                } catch (cancelled: CancellationException) {
                    task.result.cancel(cancelled)
                    DiagnosticLogger.record(
                        category = "SCHEDULER", event = "TEST_TASK_ACTION_CANCELLED",
                        level = "WARN", module = "TestCoordinator",
                        message = cancelled.message.orEmpty(),
                        fields = mapOf("taskId" to task.id, "taskName" to task.name)
                    )
                } catch (error: Exception) {
                    task.result.completeExceptionally(error)
                    Log.e(TAG, "TASK_FAILED name=${task.name}", error)
                    DiagnosticLogger.error(
                        category = "SCHEDULER", event = "TEST_TASK_ACTION_FAILED",
                        module = "TestCoordinator", error = error,
                        fields = mapOf("taskId" to task.id, "taskName" to task.name)
                    )
                }
            }

            synchronized(lock) {
                runningAction = actionJob
                if (task.cancelRequested || task.result.isCancelled) {
                    actionJob.cancel(
                        CancellationException("Caller no longer owns task: ${task.name}")
                    )
                }
                val waitingEmergency = queue.firstOrNull {
                    it.priority == Priority.ACTIVE_RECOVERY
                }
                if (
                    waitingEmergency != null &&
                    task.priority != Priority.ACTIVE_RECOVERY
                ) {
                    actionJob.cancel(
                        CancellationException("Preempted by ${waitingEmergency.name}")
                    )
                }
            }

            actionJob.join()

            // The job may be cancelled before its body starts. Always
            // complete the caller's deferred so no queued task can hang.
            if (!task.result.isCompleted) {
                task.result.cancel(
                    CancellationException("Task was cancelled before completion: ${task.name}")
                )
            }

            DiagnosticLogger.record(
                category = "SCHEDULER", event = "TEST_TASK_FINISHED",
                level = if (task.result.isCancelled) "WARN" else "INFO",
                module = "TestCoordinator",
                fields = mapOf(
                    "taskId" to task.id,
                    "taskName" to task.name,
                    "cancelled" to task.result.isCancelled,
                    "completed" to task.result.isCompleted
                )
            )
            synchronized(lock) {
                if (runningTask === task) {
                    runningTask = null
                    runningAction = null
                    currentTaskName = null
                    comparisonRunning = false
                }
            }
        }
    }

    companion object {
        private const val TAG = "TestCoordinator"
        private const val LOW_PRIORITY_AGING_INTERVAL_MS = 30_000L
    }
}
