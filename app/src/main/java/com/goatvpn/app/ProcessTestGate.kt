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

    suspend fun <T> run(
        priority: Int,
        block: suspend () -> T
    ): T {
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

        preemptBelow(priority)

        return mutex.withLock {
            val currentJob = currentCoroutineContext()[Job]
            synchronized(stateLock) {
                ownerJob = currentJob
                ownerPriority = priority
            }

            try {
                block()
            } finally {
                synchronized(stateLock) {
                    if (ownerJob === currentJob) {
                        ownerJob = null
                        ownerPriority = Int.MAX_VALUE
                    }
                }
            }
        }
    }

    /**
     * A foreground VPN start supersedes any VPN-off maintenance test,
     * including an Active-health test of the same nominal priority.
     */
    fun preemptAll(reason: String) {
        val job = synchronized(stateLock) { ownerJob }
        job?.cancel(CancellationException(reason))
    }

    fun preemptBelow(priority: Int) {
        val job = synchronized(stateLock) {
            if (ownerPriority > priority) ownerJob else null
        }
        job?.cancel(
            CancellationException("Preempted by higher-priority config maintenance")
        )
    }
}
