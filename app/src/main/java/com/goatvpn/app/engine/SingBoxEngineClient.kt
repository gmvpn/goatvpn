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
 * Synchronous, bounded Binder client for the process-isolated sing-box runtime.
 * Call from a worker thread; never block the Android main thread on binding.
 */
class SingBoxEngineClient(context: Context) {
    companion object {
        private const val TAG = "GoatVPN-SingBoxClient"
        private const val BIND_TIMEOUT_SECONDS = 15L
    }

    private val app = context.applicationContext
    private val lock = Any()
    @Volatile private var remote: ISingBoxEngine? = null
    private var connection: ServiceConnection? = null
    private var bindLatch: CountDownLatch? = null
    private var bound = false

    private fun service(): ISingBoxEngine {
        synchronized(lock) {
            remote?.let { return it }
            if (!bound) {
                val latch = CountDownLatch(1)
                bindLatch = latch
                val nextConnection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                        remote = ISingBoxEngine.Stub.asInterface(binder)
                        latch.countDown()
                        Log.i(TAG, "SINGBOX_BIND_CONNECTED component=" + name)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        remote = null
                        Log.w(TAG, "SINGBOX_BIND_DISCONNECTED component=" + name)
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        remote = null
                        latch.countDown()
                        Log.e(TAG, "SINGBOX_BIND_DIED component=" + name)
                    }

                    override fun onNullBinding(name: ComponentName?) {
                        remote = null
                        latch.countDown()
                        Log.e(TAG, "SINGBOX_NULL_BINDING component=" + name)
                    }
                }
                connection = nextConnection
                bound = app.bindService(
                    Intent(app, SingBoxRuntimeService::class.java),
                    nextConnection,
                    Context.BIND_AUTO_CREATE
                )
                check(bound) { "Unable to bind isolated sing-box runtime service" }
            }
            val latch = bindLatch
            if (remote == null && latch != null) {
                check(latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    "Timed out waiting for isolated sing-box runtime process"
                }
            }
            return remote ?: throw IllegalStateException("Isolated sing-box runtime binder is unavailable")
        }
    }

    fun start(configJson: String, host: ISingBoxVpnHost): String {
        val engine = service()
        engine.start(configJson, host)
        check(engine.isRunning()) { "sing-box did not report a running service after start" }
        return engine.engineVersion()
    }

    fun isRunning(): Boolean {
        val engine = remote
        if (engine == null) {
            val isBound = synchronized(lock) { bound }
            if (isBound) throw IllegalStateException("sing-box binder disconnected; runtime state is unknown")
            return false
        }
        return engine.isRunning()
    }

    fun trafficStats(): LongArray = runCatching { remote?.trafficStats() ?: LongArray(5) }
        .getOrDefault(LongArray(5))

    fun stop(): Boolean {
        val engine = remote ?: return !synchronized(lock) { bound }
        val stopped = runCatching { engine.stop() }
            .onFailure { Log.e(TAG, "SINGBOX_REMOTE_STOP_FAILED", it) }
            .getOrDefault(false)
        if (stopped) unbindRuntimeService()
        return stopped
    }

    private fun unbindRuntimeService() {
        val current = synchronized(lock) {
            val activeConnection = connection
            connection = null
            bound = false
            bindLatch = null
            remote = null
            activeConnection
        }
        if (current != null) {
            runCatching { app.unbindService(current) }
                .onFailure { Log.w(TAG, "SINGBOX_UNBIND_FAILED", it) }
        }
    }

    fun shutdown() {
        stop()
        unbindRuntimeService()
    }
}
