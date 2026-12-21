package com.goatvpn.app.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bounded Binder client for the dedicated :singbox_reserve process.
 * Call only from a worker thread. This client is deliberately separate from
 * SingBoxEngineClient so production VPN state cannot be stopped by a test.
 */
class SingBoxReserveEngineClient(context: Context) {
    companion object {
        private const val TAG = "GoatVPN-SingBoxReserveClient"
        private const val BIND_TIMEOUT_SECONDS = 15L
    }

    private val app = context.applicationContext
    private val lock = Any()
    @Volatile private var remote: ISingBoxTestEngine? = null
    private var connection: ServiceConnection? = null
    private var latch: CountDownLatch? = null
    private var bound = false

    private fun service(): ISingBoxTestEngine {
        synchronized(lock) {
            remote?.let { return it }
            if (!bound) {
                val ready = CountDownLatch(1)
                latch = ready
                val next = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        remote = ISingBoxTestEngine.Stub.asInterface(binder)
                        ready.countDown()
                        Log.i(TAG, "SINGBOX_RESERVE_BIND_CONNECTED component=$name")
                    }
                    override fun onServiceDisconnected(name: ComponentName?) {
                        remote = null
                        Log.w(TAG, "SINGBOX_RESERVE_BIND_DISCONNECTED component=$name")
                    }
                    override fun onBindingDied(name: ComponentName?) {
                        remote = null
                        ready.countDown()
                        Log.e(TAG, "SINGBOX_RESERVE_BIND_DIED component=$name")
                    }
                    override fun onNullBinding(name: ComponentName?) {
                        remote = null
                        ready.countDown()
                        Log.e(TAG, "SINGBOX_RESERVE_NULL_BINDING component=$name")
                    }
                }
                connection = next
                bound = app.bindService(
                    Intent(app, SingBoxReserveRuntimeService::class.java),
                    next,
                    Context.BIND_AUTO_CREATE
                )
                check(bound) { "Unable to bind isolated sing-box test runtime" }
            }
            val pending = latch
            if (remote == null && pending != null) {
                check(pending.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Timed out waiting for :singbox_reserve process"
                }
            }
            return remote ?: throw IllegalStateException("Isolated sing-box test Binder is unavailable")
        }
    }

    fun start(configJson: String, host: ISingBoxVpnHost): String {
        val engine = service()
        engine.startTest(configJson, host)
        check(engine.isTestRunning()) { "sing-box test runtime did not report running" }
        return engine.engineVersion()
    }

    fun isRunning(): Boolean {
        val engine = remote ?: return false
        return engine.isTestRunning()
    }

    fun stop(): Boolean {
        val engine = remote ?: return !synchronized(lock) { bound }
        return runCatching { engine.stopTest() }
            .onFailure { Log.e(TAG, "SINGBOX_RESERVE_REMOTE_STOP_FAILED", it) }
            .getOrDefault(false)
    }

    fun shutdown() {
        val stopped = stop()
        if (!stopped) {
            Log.e(TAG, "SINGBOX_RESERVE_SHUTDOWN_UNCONFIRMED; keeping process binding")
            return
        }
        synchronized(lock) {
            val current = connection
            if (bound && current != null) runCatching { app.unbindService(current) }
            bound = false
            connection = null
            latch = null
            remote = null
        }
    }
}
