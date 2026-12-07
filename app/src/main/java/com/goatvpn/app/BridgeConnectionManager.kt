package com.goatvpn.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Process-scoped owner for BridgeService. The connection never captures a client Service. */
internal object BridgeConnectionManager {
    private const val TAG = "BridgeConnectionManager"
    private const val PROTECT_TIMEOUT_SECONDS = 10L

    private val lock = Any()
    private val ids = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<Boolean>>()
    @Volatile private var messenger: Messenger? = null
    @Volatile private var ready = CountDownLatch(1)
    private var appContext: Context? = null
    private var bound = false
    private var leases = 0

    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what != BridgeService.MSG_PROTECT_RESULT) return@Handler false
        pending.remove(msg.arg1)?.complete(msg.arg2 == 1)
        true
    })

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val connected = service?.let { Messenger(it) }
            messenger = connected
            ready.countDown()
            DiagnosticLogger.record(
                category = "BRIDGE",
                event = if (connected != null) "BRIDGE_CONNECTED" else "BRIDGE_CONNECTED_WITHOUT_BINDER",
                level = if (connected != null) "INFO" else "ERROR",
                module = "BridgeConnectionManager",
                fields = mapOf("binderPresent" to (connected != null), "leases" to leases)
            )
            Log.i(TAG, "BRIDGE_CONNECTED binderPresent=${connected != null}")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            messenger = null
            // Android normally reconnects an unexpectedly disconnected service.
            // Replace the latch so new protect calls wait for that reconnection,
            // rather than observing the already-open latch from the old binder.
            ready = CountDownLatch(1)
            DiagnosticLogger.record(
                category = "BRIDGE", event = "BRIDGE_DISCONNECTED",
                level = "ERROR", module = "BridgeConnectionManager",
                fields = mapOf("leases" to leases, "rebindExpected" to true)
            )
            Log.e(TAG, "BRIDGE_DISCONNECTED; waiting for framework reconnection")
        }

        override fun onBindingDied(name: ComponentName?) {
            rebindAfterBindingFailure("BINDING_DIED")
        }

        override fun onNullBinding(name: ComponentName?) {
            rebindAfterBindingFailure("NULL_BINDING")
        }
    }

    private fun rebindAfterBindingFailure(reason: String) {
        synchronized(lock) {
            messenger = null
            ready = CountDownLatch(1)
            val context = appContext
            if (leases <= 0 || context == null) {
                ready.countDown()
                return
            }
            if (bound) {
                runCatching { context.unbindService(connection) }
                    .onFailure { Log.w(TAG, "BRIDGE_REBIND_UNBIND_FAILED", it) }
            }
            bound = false
            bound = runCatching {
                context.bindService(
                    Intent(context, BridgeService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
                )
            }.getOrDefault(false)
            DiagnosticLogger.record(
                category = "BRIDGE",
                event = "BRIDGE_REBIND_ATTEMPTED",
                level = if (bound) "WARN" else "ERROR",
                module = "BridgeConnectionManager",
                message = reason,
                fields = mapOf("bound" to bound, "leases" to leases)
            )
            if (!bound) ready.countDown()
        }
    }

    fun acquire(context: Context): Boolean = synchronized(lock) {
        if (leases > 0) {
            leases++
            if (!bound) {
                val app = appContext ?: context.applicationContext.also { appContext = it }
                bound = app.bindService(
                    Intent(app, BridgeService::class.java),
                    connection,
                    Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
                )
                if (!bound) ready.countDown()
            }
            Log.i(TAG, "BRIDGE_LEASE_REUSED bound=$bound leases=$leases")
            return@synchronized bound
        }

        val app = context.applicationContext
        appContext = app
        messenger = null
        ready = CountDownLatch(1)
        bound = app.bindService(
            Intent(app, BridgeService::class.java),
            connection,
            Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
        )
        leases = if (bound) 1 else 0
        if (!bound) {
            appContext = null
            ready.countDown()
        }
        DiagnosticLogger.record(
            category = "BRIDGE", event = "BRIDGE_LEASE_ACQUIRED",
            level = if (bound) "INFO" else "ERROR",
            module = "BridgeConnectionManager",
            fields = mapOf("bound" to bound, "leases" to leases)
        )
        Log.i(TAG, "BRIDGE_LEASE_ACQUIRED bound=$bound leases=$leases")
        bound
    }

    fun awaitReady(timeoutSeconds: Long = PROTECT_TIMEOUT_SECONDS): Boolean {
        val deadline = SystemClock.elapsedRealtime() +
            TimeUnit.SECONDS.toMillis(timeoutSeconds)
        var opened = false
        while (true) {
            if (messenger != null) return true
            val current = ready
            val remainingMs = deadline - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) break
            opened = current.await(remainingMs, TimeUnit.MILLISECONDS)
            if (messenger != null) return true
            // A disconnect can replace the latch while this caller is waiting.
            // In that case, wait on the new connection attempt until the same
            // overall deadline instead of failing against the stale latch.
            if (!opened && current === ready) break
            if (opened && current === ready) break
        }

        DiagnosticLogger.record(
            category = "BRIDGE", event = "BRIDGE_READY_WAIT_FAILED",
            level = "ERROR", module = "BridgeConnectionManager",
            fields = mapOf(
                "opened" to opened,
                "messengerPresent" to (messenger != null),
                "timeoutSeconds" to timeoutSeconds,
                "leases" to leases,
                "bound" to bound
            )
        )
        return false
    }

    fun release() {
        val toUnbind = synchronized(lock) {
            if (leases <= 0) return
            leases--
            if (leases != 0) return
            val context = appContext
            appContext = null
            val shouldUnbind = bound
            bound = false
            messenger = null
            ready.countDown()
            pending.values.forEach { it.complete(false) }
            pending.clear()
            if (shouldUnbind) context else null
        }
        if (toUnbind != null) {
            runCatching { toUnbind.unbindService(connection) }
                .onFailure { Log.w(TAG, "BRIDGE_UNBIND_FAILED", it) }
        }
        DiagnosticLogger.record(
            category = "BRIDGE", event = "BRIDGE_LEASE_RELEASED",
            module = "BridgeConnectionManager"
        )
        Log.i(TAG, "BRIDGE_LEASE_RELEASED")
    }

    fun protect(fd: Long): Boolean {
        if (!awaitReady()) {
            Log.e(TAG, "PROTECT_BRIDGE_NOT_READY")
            return false
        }
        val bridge = messenger ?: return false
        val id = ids.getAndIncrement()
        val startedAt = SystemClock.elapsedRealtime()
        val result = CompletableFuture<Boolean>()
        pending[id] = result
        var descriptor: ParcelFileDescriptor? = null
        return try {
            descriptor = ParcelFileDescriptor.fromFd(fd.toInt())
            bridge.send(Message.obtain(null, BridgeService.MSG_PROTECT_FD).apply {
                arg1 = id
                replyTo = replies
                data = Bundle().apply { putParcelable(BridgeService.EXTRA_FD, descriptor) }
            })
            val protected = result.get(PROTECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            DiagnosticLogger.record(
                category = "BRIDGE", event = "SOCKET_PROTECT_BRIDGE_RESPONSE",
                level = if (protected) "INFO" else "ERROR",
                module = "BridgeConnectionManager",
                fields = mapOf(
                    "messageId" to id,
                    "protected" to protected,
                    "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                    "fdPresent" to true
                )
            )
            protected
        } catch (error: Exception) {
            DiagnosticLogger.error(
                category = "BRIDGE", event = "SOCKET_PROTECT_BRIDGE_CALL_FAILED",
                module = "BridgeConnectionManager",
                error = error,
                fields = mapOf(
                    "messageId" to id,
                    "elapsedMs" to (SystemClock.elapsedRealtime() - startedAt),
                    "fdPresent" to (descriptor != null)
                )
            )
            Log.e(TAG, "PROTECT_BRIDGE_FAILED messageId=$id", error)
            false
        } finally {
            pending.remove(id)
            runCatching { descriptor?.close() }
        }
    }
}
