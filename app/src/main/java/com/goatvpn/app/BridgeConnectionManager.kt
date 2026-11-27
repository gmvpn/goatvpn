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
            messenger = service?.let { Messenger(it) }
            ready.countDown()
            Log.i(TAG, "BRIDGE_CONNECTED")
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            messenger = null
            Log.e(TAG, "BRIDGE_DISCONNECTED")
        }
    }

    fun acquire(context: Context): Boolean = synchronized(lock) {
        if (leases > 0) {
            leases++
            return@synchronized true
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
        if (!bound) appContext = null
        Log.i(TAG, "BRIDGE_LEASE_ACQUIRED bound=$bound leases=$leases")
        bound
    }

    fun awaitReady(timeoutSeconds: Long = 10): Boolean =
        ready.await(timeoutSeconds, TimeUnit.SECONDS) && messenger != null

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
        Log.i(TAG, "BRIDGE_LEASE_RELEASED")
    }

    fun protect(fd: Long): Boolean {
        if (!awaitReady()) {
            Log.e(TAG, "PROTECT_BRIDGE_NOT_READY")
            return false
        }
        val bridge = messenger ?: return false
        val id = ids.getAndIncrement()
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
            result.get(10, TimeUnit.SECONDS)
        } catch (error: Exception) {
            Log.e(TAG, "PROTECT_BRIDGE_FAILED", error)
            false
        } finally {
            pending.remove(id)
            runCatching { descriptor?.close() }
        }
    }
}
