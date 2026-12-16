package com.gmvpn.probe

import java.util.concurrent.atomic.AtomicLong

/** Process-wide generation guard for Probe's process-default cellular binding. */
internal object ProbeProcessOwnership {
    internal val lock = Any()
    private val sequence = AtomicLong(0L)
    @Volatile private var activeToken: Long = 0L

    fun claim(): Long = synchronized(lock) {
        sequence.incrementAndGet().also { activeToken = it }
    }

    fun isCurrent(token: Long): Boolean = activeToken == token
    fun currentToken(): Long = activeToken
}
