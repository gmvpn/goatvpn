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
    @Volatile private var bound = false
    private var bindingGeneration = 0L

    private fun recordDiagnostic(event: String, level: String = "INFO", fields: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
        DiagnosticLogger.record(
            category = "ENGINE", event = event, level = level, module = "SingBoxEngineClient",
            fields = fields + mapOf("clientPid" to android.os.Process.myPid(), "thread" to Thread.currentThread().name),
            error = error
        )
    }

    private fun isDeadRuntimeError(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { cause ->
            cause is android.os.DeadObjectException ||
                (cause is android.os.RemoteException &&
                    remote?.let { runCatching { it.asBinder().isBinderAlive }.getOrDefault(false) } != true)
        }

    /**
     * A dead isolated process is already stopped by Android. Drop the stale
     * ServiceConnection immediately so the next start obtains a fresh Binder
     * generation instead of retaining a dead remote reference.
     */
    private fun invalidateRuntimeBinding(reason: String) {
        val staleConnection = synchronized(lock) {
            remote = null
            bound = false
            bindLatch?.countDown()
            bindLatch = null
            bindingGeneration++
            connection.also { connection = null }
        }
        if (staleConnection != null) {
            runCatching { app.unbindService(staleConnection) }
                .onFailure { Log.w(TAG, "SINGBOX_STALE_BINDING_UNBIND_FAILED", it) }
        }
        recordDiagnostic("SINGBOX_BIND_INVALIDATED", "WARN", mapOf(
            "reason" to reason,
            "hadConnection" to (staleConnection != null)
        ))
    }

    private fun service(): ISingBoxEngine {
        val deadline = android.os.SystemClock.elapsedRealtime() +
            TimeUnit.SECONDS.toMillis(BIND_TIMEOUT_SECONDS)
        while (true) {
            var waitFor: CountDownLatch? = null
            synchronized(lock) {
                remote?.let { current ->
                    if (runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) {
                        return current
                    }
                    remote = null
                }

                if (!bound) {
                    val generation = ++bindingGeneration
                    val initialLatch = CountDownLatch(1)
                    bindLatch = initialLatch
                    val nextConnection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            val candidate = binder?.let { ISingBoxEngine.Stub.asInterface(it) }
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = candidate
                                    bindLatch?.countDown()
                                }
                            }
                            recordDiagnostic("SINGBOX_BIND_CONNECTED", fields = mapOf(
                                "component" to name?.flattenToShortString(),
                                "binderPresent" to (binder != null),
                                "binderAlive" to (binder?.isBinderAlive == true),
                                "binderPing" to runCatching { binder?.pingBinder() == true }.getOrDefault(false),
                                "generation" to generation
                            ))
                            Log.i(TAG, "SINGBOX_BIND_CONNECTED component=" + name)
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = null
                                    // Android may reconnect this same binding. Wake
                                    // current waiters and make subsequent callers wait
                                    // for the reconnection callback, not a stale latch.
                                    val previous = bindLatch
                                    bindLatch = CountDownLatch(1)
                                    previous?.countDown()
                                }
                            }
                            recordDiagnostic("SINGBOX_BIND_DISCONNECTED", "ERROR", mapOf(
                                "component" to name?.flattenToShortString(),
                                "boundFlag" to bound,
                                "generation" to generation,
                                "reason" to "SERVICE_PROCESS_OR_BINDER_DISCONNECTED"
                            ))
                            DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_engine")
                            Log.w(TAG, "SINGBOX_BIND_DISCONNECTED component=" + name)
                        }

                        override fun onBindingDied(name: ComponentName?) {
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = null
                                    bound = false
                                    connection = null
                                    bindLatch?.countDown()
                                    bindLatch = null
                                }
                            }
                            runCatching { app.unbindService(this) }
                            recordDiagnostic("SINGBOX_BIND_DIED", "ERROR", mapOf(
                                "component" to name?.flattenToShortString(),
                                "generation" to generation,
                                "rebindAllowed" to true
                            ))
                            DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_engine")
                            Log.e(TAG, "SINGBOX_BIND_DIED component=" + name)
                        }

                        override fun onNullBinding(name: ComponentName?) {
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = null
                                    bound = false
                                    connection = null
                                    bindLatch?.countDown()
                                    bindLatch = null
                                }
                            }
                            runCatching { app.unbindService(this) }
                            recordDiagnostic("SINGBOX_NULL_BINDING", "ERROR", mapOf(
                                "component" to name?.flattenToShortString(),
                                "generation" to generation
                            ))
                            Log.e(TAG, "SINGBOX_NULL_BINDING component=" + name)
                        }
                    }
                    connection = nextConnection
                    recordDiagnostic("SINGBOX_BIND_REQUESTED", fields = mapOf(
                        "component" to SingBoxRuntimeService::class.java.name,
                        "generation" to generation
                    ))
                    val didBind = app.bindService(
                        Intent(app, SingBoxRuntimeService::class.java),
                        nextConnection,
                        Context.BIND_AUTO_CREATE
                    )
                    bound = didBind
                    recordDiagnostic("SINGBOX_BIND_RESULT", level = if (didBind) "INFO" else "ERROR",
                        fields = mapOf("bound" to didBind, "generation" to generation))
                    if (!didBind) {
                        connection = null
                        bindLatch = null
                        throw IllegalStateException("Unable to bind isolated sing-box runtime service")
                    }
                }
                waitFor = bindLatch
            }

            remote?.let { current ->
                if (runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) {
                    return current
                }
            }
            val latch = waitFor ?: throw IllegalStateException("Isolated sing-box runtime has no active bind latch")
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0L || !latch.await(remaining, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Timed out waiting for isolated sing-box runtime process")
            }
            // Re-check state under the lock. If a disconnect replaced the latch,
            // loop and wait for the new connection generation.
            var retryBindingState = false
            synchronized(lock) {
                remote?.let { current ->
                    if (runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) {
                        return current
                    }
                }
                retryBindingState = (bound && bindLatch !== latch) || (!bound && connection == null)
            }
            if (retryBindingState) continue
            throw IllegalStateException("Isolated sing-box runtime binder is unavailable")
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
            val deadRuntime = isDeadRuntimeError(error)
            recordDiagnostic("SINGBOX_CLIENT_START_FAILED", "ERROR", mapOf(
                "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "errorType" to error.javaClass.name, "binderPresent" to (remote != null),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true),
                "deadRuntimeInvalidated" to deadRuntime
            ), error)
            if (deadRuntime) invalidateRuntimeBinding("START_FAILED_DEAD_OBJECT")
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
        val stopResult = runCatching { engine.stop() }
        val stopError = stopResult.exceptionOrNull()
        if (stopError != null && isDeadRuntimeError(stopError)) {
            recordDiagnostic("SINGBOX_CLIENT_REMOTE_PROCESS_ALREADY_DEAD", "WARN", error = stopError)
            invalidateRuntimeBinding("STOP_CONFIRMED_BY_DEAD_REMOTE_PROCESS")
            return true
        }
        if (stopError != null) {
            recordDiagnostic("SINGBOX_CLIENT_REMOTE_STOP_FAILED", "ERROR", mapOf(
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)
            ), stopError)
            Log.e(TAG, "SINGBOX_REMOTE_STOP_FAILED", stopError)
        }
        val stopped = stopResult.getOrDefault(false)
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
            bindLatch?.countDown()
            bindLatch = null
            remote = null
            bindingGeneration++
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
