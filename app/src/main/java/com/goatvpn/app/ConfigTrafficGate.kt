package com.goatvpn.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process serialization for network work performed by the isolated
 * :xray_test and :xray_health processes.
 *
 * The kernel releases FileLock automatically if a process dies, so this
 * cannot leave a stale persisted "busy" flag behind.
 */
internal object ConfigTrafficGate {
    private const val TAG = "ConfigTrafficGate"
    private const val DIRECTORY = "config-traffic-gates"
    const val ACTIVE_TUNNEL_LOCK_KEY = "__goatvpn_active_tunnel__"

    private val processLocks = ConcurrentHashMap<String, ReentrantLock>()

    fun <T> withLock(
        context: Context,
        configId: String,
        owner: String,
        lockKey: String = configId,
        block: () -> T
    ): T {
        require(configId.isNotBlank()) { "Config traffic lock requires a config ID" }
        require(lockKey.isNotBlank()) { "Config traffic lock requires a lock key" }
        val key = stableKey(lockKey)
        val processLock = processLocks.computeIfAbsent(key) { ReentrantLock() }
        processLock.lockInterruptibly()
        try {
            val lockFile = lockFile(context, key)
            RandomAccessFile(lockFile, "rw").use { file ->
                val osLock = file.channel.lock()
                try {
                    Log.i(TAG, "CONFIG_TRAFFIC_LOCK_ACQUIRED configId=$configId owner=$owner")
                    return block()
                } finally {
                    runCatching { osLock.release() }
                    Log.i(TAG, "CONFIG_TRAFFIC_LOCK_RELEASED configId=$configId owner=$owner")
                }
            }
        } finally {
            processLock.unlock()
        }
    }

    /**
     * A lightweight probe must never wait behind a full download. It skips
     * this cycle and lets the scheduler retry on its next normal interval.
     */
    fun <T> tryWithLock(
        context: Context,
        configId: String,
        owner: String,
        lockKey: String = configId,
        block: () -> T
    ): T? {
        if (configId.isBlank() || lockKey.isBlank()) return null
        val key = stableKey(lockKey)
        val processLock = processLocks.computeIfAbsent(key) { ReentrantLock() }
        if (!processLock.tryLock()) {
            Log.d(TAG, "CONFIG_TRAFFIC_LOCK_BUSY configId=$configId owner=$owner scope=process")
            return null
        }

        try {
            val lockFile = lockFile(context, key)
            RandomAccessFile(lockFile, "rw").use { file ->
                val osLock = try {
                    file.channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                }
                if (osLock == null) {
                    Log.d(TAG, "CONFIG_TRAFFIC_LOCK_BUSY configId=$configId owner=$owner scope=processes")
                    return null
                }
                try {
                    Log.i(TAG, "CONFIG_TRAFFIC_LOCK_ACQUIRED configId=$configId owner=$owner")
                    return block()
                } finally {
                    runCatching { osLock.release() }
                    Log.i(TAG, "CONFIG_TRAFFIC_LOCK_RELEASED configId=$configId owner=$owner")
                }
            }
        } finally {
            processLock.unlock()
        }
    }

    /**
     * Acquire a role-level lock first and then the config-level lock. The
     * consistent order prevents deadlocks while draining a Reserve probe when
     * that same config is promoted to Active.
     */
    fun <T> withRoleAndConfigLocks(
        context: Context,
        configId: String,
        owner: String,
        roleLockKey: String,
        block: () -> T
    ): T {
        if (roleLockKey == configId) {
            return withLock(context, configId, owner, lockKey = configId, block = block)
        }
        return withLock(context, configId, owner, lockKey = roleLockKey) {
            withLock(context, configId, owner, lockKey = configId, block = block)
        }
    }

    /**
     * Non-blocking counterpart used by lightweight probes. If either lock is
     * occupied, the probe skips this cycle and releases any lock it acquired.
     */
    fun <T> tryWithRoleAndConfigLocks(
        context: Context,
        configId: String,
        owner: String,
        roleLockKey: String,
        block: () -> T
    ): T? {
        if (roleLockKey == configId) {
            return tryWithLock(context, configId, owner, lockKey = configId, block = block)
        }
        return tryWithLock(context, configId, owner, lockKey = roleLockKey) {
            tryWithLock(context, configId, owner, lockKey = configId, block = block)
        }
    }

    private fun lockFile(context: Context, key: String): File {
        val directory = File(context.applicationContext.noBackupFilesDir, DIRECTORY)
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
            throw IllegalStateException("Unable to create config traffic lock directory")
        }
        return File(directory, "$key.lock")
    }

    private fun stableKey(configId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(configId.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}

/**
 * Main-process ownership marker used by ConfigTestScheduler to avoid dispatching
 * a probe while BootstrapManager is switching/verifying the same config.
 * The OS file lock remains the authoritative guard across Android processes.
 */
internal object ConfigFullTestRegistry {
    private val lock = Any()
    private val owners = HashMap<String, Int>()

    fun isInFlight(configId: String): Boolean = synchronized(lock) {
        owners[configId]?.let { it > 0 } == true
    }

    suspend fun <T> withGuard(
        configId: String,
        owner: String,
        block: suspend () -> T
    ): T {
        require(configId.isNotBlank()) { "Full-test registry requires a config ID" }
        synchronized(lock) {
            owners[configId] = (owners[configId] ?: 0) + 1
        }
        try {
            DiagnosticLogger.record(
                category = "TEST",
                event = "CONFIG_FULL_TEST_GUARD_ACQUIRED",
                module = "ConfigFullTestRegistry",
                fields = mapOf("configId" to configId, "owner" to owner)
            )
            return block()
        } finally {
            val remaining = synchronized(lock) {
                val count = (owners[configId] ?: 1) - 1
                if (count <= 0) owners.remove(configId) else owners[configId] = count
                count.coerceAtLeast(0)
            }
            DiagnosticLogger.record(
                category = "TEST",
                event = "CONFIG_FULL_TEST_GUARD_RELEASED",
                module = "ConfigFullTestRegistry",
                fields = mapOf("configId" to configId, "owner" to owner, "remainingOwners" to remaining)
            )
        }
    }
}
