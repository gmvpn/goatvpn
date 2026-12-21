package com.goatvpn.app.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.goatvpn.app.DiagnosticLogger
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

    private fun recordDiagnostic(event: String, level: String = "INFO", fields: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
        DiagnosticLogger.record("ENGINE", event, level = level, module = "SingBoxReserveEngineClient",
            fields = fields + mapOf("clientPid" to android.os.Process.myPid()), error = error)
    }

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
                        recordDiagnostic("SINGBOX_RESERVE_BIND_CONNECTED", fields = mapOf(
                            "component" to name?.flattenToShortString(), "binderAlive" to (binder?.isBinderAlive == true),
                            "binderPing" to runCatching { binder?.pingBinder() == true }.getOrDefault(false)
                        ))
                        Log.i(TAG, "SINGBOX_RESERVE_BIND_CONNECTED component=$name")
                    }
                    override fun onServiceDisconnected(name: ComponentName?) {
                        remote = null
                        recordDiagnostic("SINGBOX_RESERVE_BIND_DISCONNECTED", "ERROR", mapOf("component" to name?.flattenToShortString()))
                        DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_reserve")
                        Log.w(TAG, "SINGBOX_RESERVE_BIND_DISCONNECTED component=$name")
                    }
                    override fun onBindingDied(name: ComponentName?) {
                        remote = null
                        ready.countDown()
                        recordDiagnostic("SINGBOX_RESERVE_BIND_DIED", "ERROR", mapOf("component" to name?.flattenToShortString()))
                        DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_reserve")
                        Log.e(TAG, "SINGBOX_RESERVE_BIND_DIED component=$name")
                    }
                    override fun onNullBinding(name: ComponentName?) {
                        remote = null
                        ready.countDown()
                        recordDiagnostic("SINGBOX_RESERVE_NULL_BINDING", "ERROR", mapOf("component" to name?.flattenToShortString()))
                        Log.e(TAG, "SINGBOX_RESERVE_NULL_BINDING component=$name")
                    }
                }
                connection = next
                recordDiagnostic("SINGBOX_RESERVE_BIND_REQUESTED")
                bound = app.bindService(
                    Intent(app, SingBoxReserveRuntimeService::class.java),
                    next,
                    Context.BIND_AUTO_CREATE
                )
                recordDiagnostic("SINGBOX_RESERVE_BIND_RESULT", if (bound) "INFO" else "ERROR", mapOf("bound" to bound))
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
        val startedAt = android.os.SystemClock.elapsedRealtime()
        recordDiagnostic("SINGBOX_RESERVE_CLIENT_START_BEGIN", fields = mapOf("configBytes" to configJson.toByteArray(Charsets.UTF_8).size))
        try {
            val engine = service()
            engine.startTest(configJson, host)
            val running = engine.isTestRunning()
            recordDiagnostic("SINGBOX_RESERVE_CLIENT_START_RETURNED", fields = mapOf(
                "running" to running, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)
            ))
            check(running) { "sing-box test runtime did not report running" }
            return engine.engineVersion()
        } catch (error: Throwable) {
            recordDiagnostic("SINGBOX_RESERVE_CLIENT_START_FAILED", "ERROR", mapOf(
                "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)
            ), error)
            throw error
        }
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
