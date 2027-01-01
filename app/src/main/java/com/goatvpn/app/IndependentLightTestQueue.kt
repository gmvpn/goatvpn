package com.goatvpn.app

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Independent FIFO lane for one lightweight health role.
 * It is deliberately outside TestCoordinator: priority work must neither
 * cancel nor preempt these short Core checks. Each completed check is followed
 * by a full five-second quiet interval before the next check in this lane.
 */
internal class IndependentLightTestQueue(
    private val laneName: String,
    private val intervalAfterCompletionMs: Long = 5_000L,
) {
    private val mutex = Mutex()
    @Volatile private var lastCompletedAtElapsedMs: Long = 0L
    private val pending = AtomicBoolean(false)

    /** Enqueue at most one outstanding check in this lane without blocking the monitor loop. */
    fun enqueue(scope: CoroutineScope, action: suspend () -> Unit): Boolean {
        if (!pending.compareAndSet(false, true)) return false
        scope.launch(Dispatchers.IO) {
            try {
                execute(action)
            } finally {
                pending.set(false)
            }
        }
        return true
    }

    suspend fun <T> execute(action: suspend () -> T): T = mutex.withLock {
        val elapsed = SystemClock.elapsedRealtime()
        val waitMs = (lastCompletedAtElapsedMs + intervalAfterCompletionMs - elapsed).coerceAtLeast(0L)
        if (waitMs > 0L) delay(waitMs)
        try {
            action()
        } finally {
            lastCompletedAtElapsedMs = SystemClock.elapsedRealtime()
            DiagnosticLogger.record(
                category = "SCHEDULER",
                event = "LIGHT_TEST_LANE_COMPLETED",
                module = "IndependentLightTestQueue",
                fields = mapOf("lane" to laneName, "quietIntervalMs" to intervalAfterCompletionMs)
            )
        }
    }
}
