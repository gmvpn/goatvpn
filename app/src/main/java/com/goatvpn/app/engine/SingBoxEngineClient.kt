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

    private fun recordDiagnostic(event: String, level: String = "INFO", fields: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
        DiagnosticLogger.record(
            category = "ENGINE", event = event, level = level, module = "SingBoxEngineClient",
            fields = fields + mapOf("clientPid" to android.os.Process.myPid(), "thread" to Thread.currentThread().name),
            error = error
        )
    }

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
                        recordDiagnostic("SINGBOX_BIND_CONNECTED", fields = mapOf(
                            "component" to name?.flattenToShortString(),
                            "binderPresent" to (binder != null),
                            "binderAlive" to (binder?.isBinderAlive == true),
                            "binderPing" to runCatching { binder?.pingBinder() == true }.getOrDefault(false)
                        ))
                        Log.i(TAG, "SINGBOX_BIND_CONNECTED component=" + name)
                    }

                    override fun onServiceDisconnected(name: ComponentName?) {
                        remote = null
                        recordDiagnostic("SINGBOX_BIND_DISCONNECTED", "ERROR", mapOf(
                            "component" to name?.flattenToShortString(), "boundFlag" to bound,
                            "reason" to "SERVICE_PROCESS_OR_BINDER_DISCONNECTED"
                        ))
                        DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_engine")
                        Log.w(TAG, "SINGBOX_BIND_DISCONNECTED component=" + name)
                    }

                    override fun onBindingDied(name: ComponentName?) {
                        remote = null
                        latch.countDown()
                        recordDiagnostic("SINGBOX_BIND_DIED", "ERROR", mapOf(
                            "component" to name?.flattenToShortString(), "boundFlag" to bound
                        ))
                        DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_engine")
                        Log.e(TAG, "SINGBOX_BIND_DIED component=" + name)
                    }

                    override fun onNullBinding(name: ComponentName?) {
                        remote = null
                        latch.countDown()
                        recordDiagnostic("SINGBOX_NULL_BINDING", "ERROR", mapOf("component" to name?.flattenToShortString()))
                        Log.e(TAG, "SINGBOX_NULL_BINDING component=" + name)
                    }
                }
                connection = nextConnection
                recordDiagnostic("SINGBOX_BIND_REQUESTED", fields = mapOf("component" to SingBoxRuntimeService::class.java.name))
                bound = app.bindService(
                    Intent(app, SingBoxRuntimeService::class.java),
                    nextConnection,
                    Context.BIND_AUTO_CREATE
                )
                recordDiagnostic("SINGBOX_BIND_RESULT", level = if (bound) "INFO" else "ERROR", fields = mapOf("bound" to bound))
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
        val startedAt = android.os.SystemClock.elapsedRealtime()
        recordDiagnostic("SINGBOX_CLIENT_START_BEGIN", fields = mapOf("configBytes" to configJson.toByteArray(Charsets.UTF_8).size))
        try {
            val engine = service()
            engine.start(configJson, host)
            val isRunning = engine.isRunning()
            recordDiagnostic("SINGBOX_CLIENT_START_RETURNED", fields = mapOf(
                "isRunning" to isRunning, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)
            ))
            check(isRunning) { "sing-box did not report a running service after start" }
            return engine.engineVersion()
        } catch (error: Throwable) {
            recordDiagnostic("SINGBOX_CLIENT_START_FAILED", "ERROR", mapOf(
                "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "errorType" to error.javaClass.name, "binderPresent" to (remote != null),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)
            ), error)
            throw error
        }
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
        val engine = remote ?: run {
            val result = !synchronized(lock) { bound }
            recordDiagnostic("SINGBOX_CLIENT_STOP_WITHOUT_REMOTE", level = if (result) "INFO" else "ERROR",
                fields = mapOf("boundFlag" to synchronized(lock) { bound }, "result" to result))
            return result
        }
        val stopped = runCatching { engine.stop() }
            .onFailure {
                recordDiagnostic("SINGBOX_CLIENT_REMOTE_STOP_FAILED", "ERROR", mapOf(
                    "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)
                ), it)
                Log.e(TAG, "SINGBOX_REMOTE_STOP_FAILED", it)
            }
            .getOrDefault(false)
        recordDiagnostic("SINGBOX_CLIENT_STOP_RESULT", level = if (stopped) "INFO" else "ERROR",
            fields = mapOf("stopped" to stopped, "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)))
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
