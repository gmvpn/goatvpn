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
 * Recoverable Binder client for the dedicated :singbox_test process.
 * Call only from a worker thread. This client is deliberately separate from
 * SingBoxEngineClient so production VPN state cannot be stopped by a test.
 */
class SingBoxTestEngineClient(context: Context) {
    companion object {
        private const val TAG = "GoatVPN-SingBoxTestClient"
        private const val BIND_TIMEOUT_SECONDS = 15L
    }

    private val app = context.applicationContext
    private val lock = Any()
    @Volatile private var remote: ISingBoxTestEngine? = null
    private var connection: ServiceConnection? = null
    private var latch: CountDownLatch? = null
    @Volatile private var bound = false
    @Volatile private var runtimeProcessDisconnected = false
    private var bindingGeneration = 0L

    private fun recordDiagnostic(event: String, level: String = "INFO", fields: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
        DiagnosticLogger.record("ENGINE", event, level = level, module = "SingBoxTestEngineClient",
            fields = fields + mapOf("clientPid" to android.os.Process.myPid(),
                "thread" to Thread.currentThread().name), error = error)
    }

    private fun service(): ISingBoxTestEngine {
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
                    latch = CountDownLatch(1)
                    val next = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                            val candidate = binder?.let { ISingBoxTestEngine.Stub.asInterface(it) }
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = candidate
                                    runtimeProcessDisconnected = false
                                    latch?.countDown()
                                }
                            }
                            recordDiagnostic("SINGBOX_TEST_BIND_CONNECTED", fields = mapOf(
                                "component" to name?.flattenToShortString(),
                                "binderAlive" to (binder?.isBinderAlive == true),
                                "binderPing" to runCatching { binder?.pingBinder() == true }.getOrDefault(false),
                                "generation" to generation))
                            Log.i(TAG, "SINGBOX_TEST_BIND_CONNECTED component=$name")
                        }

                        override fun onServiceDisconnected(name: ComponentName?) {
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = null
                                    runtimeProcessDisconnected = true
                                    val previous = latch
                                    latch = CountDownLatch(1)
                                    previous?.countDown()
                                }
                            }
                            recordDiagnostic("SINGBOX_TEST_BIND_DISCONNECTED", "ERROR",
                                mapOf("component" to name?.flattenToShortString(), "generation" to generation))
                            DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_test")
                            Log.w(TAG, "SINGBOX_TEST_BIND_DISCONNECTED component=$name")
                        }

                        override fun onBindingDied(name: ComponentName?) {
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = null
                                    bound = false
                                    connection = null
                                    latch?.countDown()
                                    latch = null
                                }
                            }
                            runCatching { app.unbindService(this) }
                            recordDiagnostic("SINGBOX_TEST_BIND_DIED", "ERROR",
                                mapOf("component" to name?.flattenToShortString(),
                                    "generation" to generation, "rebindAllowed" to true))
                            DiagnosticLogger.recordHistoricalProcessExitInfo(app, "${app.packageName}:singbox_test")
                            Log.e(TAG, "SINGBOX_TEST_BIND_DIED component=$name")
                        }

                        override fun onNullBinding(name: ComponentName?) {
                            synchronized(lock) {
                                if (generation == bindingGeneration) {
                                    remote = null
                                    bound = false
                                    connection = null
                                    latch?.countDown()
                                    latch = null
                                }
                            }
                            runCatching { app.unbindService(this) }
                            recordDiagnostic("SINGBOX_TEST_NULL_BINDING", "ERROR",
                                mapOf("component" to name?.flattenToShortString(), "generation" to generation))
                            Log.e(TAG, "SINGBOX_TEST_NULL_BINDING component=$name")
                        }
                    }
                    connection = next
                    recordDiagnostic("SINGBOX_TEST_BIND_REQUESTED", fields = mapOf("generation" to generation))
                    val didBind = app.bindService(
                        Intent(app, SingBoxTestRuntimeService::class.java),
                        next,
                        Context.BIND_AUTO_CREATE
                    )
                    bound = didBind
                    recordDiagnostic("SINGBOX_TEST_BIND_RESULT",
                        if (didBind) "INFO" else "ERROR",
                        mapOf("bound" to didBind, "generation" to generation))
                    if (!didBind) {
                        connection = null
                        latch = null
                        throw IllegalStateException("Unable to bind isolated sing-box test runtime")
                    }
                }
                waitFor = latch
            }

            remote?.let { current ->
                if (runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) {
                    return current
                }
            }
            val pending = waitFor ?: throw IllegalStateException("Isolated sing-box test runtime has no active bind latch")
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0L || !pending.await(remaining, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Timed out waiting for :singbox_test process")
            }
            var retryBindingState = false
            synchronized(lock) {
                remote?.let { current ->
                    if (runCatching { current.asBinder().isBinderAlive && current.asBinder().pingBinder() }.getOrDefault(false)) {
                        return current
                    }
                }
                retryBindingState = (bound && latch !== pending) || (!bound && connection == null)
            }
            if (retryBindingState) continue
            throw IllegalStateException("Isolated sing-box test Binder is unavailable")
        }
    }

    fun start(configJson: String, host: ISingBoxVpnHost): String {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        recordDiagnostic("SINGBOX_TEST_CLIENT_START_BEGIN",
            fields = mapOf("configBytes" to configJson.toByteArray(Charsets.UTF_8).size))
        try {
            val engine = service()
            engine.startTest(configJson, host)
            val running = engine.isTestRunning()
            recordDiagnostic("SINGBOX_TEST_CLIENT_START_RETURNED", fields = mapOf(
                "running" to running, "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)))
            check(running) { "sing-box test runtime did not report running" }
            return engine.engineVersion()
        } catch (error: Throwable) {
            recordDiagnostic("SINGBOX_TEST_CLIENT_START_FAILED", "ERROR", mapOf(
                "elapsedMs" to (android.os.SystemClock.elapsedRealtime() - startedAt),
                "binderAlive" to (remote?.asBinder()?.isBinderAlive == true)), error)
            throw error
        }
    }

    fun isRunning(): Boolean {
        val engine = remote ?: return false
        return engine.isTestRunning()
    }

    fun stop(): Boolean {
        val engine = remote ?: return !synchronized(lock) { bound }
        val stopped = runCatching { engine.stopTest() }
            .onFailure { Log.e(TAG, "SINGBOX_TEST_REMOTE_STOP_FAILED", it) }
            .getOrDefault(false)
        if (stopped) unbindRuntimeService()
        return stopped
    }

    /**
     * A previous stop may have been unconfirmed because the isolated process
     * died. Permit reuse only when Binder is demonstrably dead or the runtime
     * reports that no native test is running; never clear poison on uncertainty.
     */
    fun recoverAfterUnconfirmedStop(): Boolean {
        val current = remote
        if (current == null) {
            val (isStillBound, processDisconnected) = synchronized(lock) {
                bound to runtimeProcessDisconnected
            }
            if (isStillBound && !processDisconnected) return false
            // onServiceDisconnected is Android's notification that the bound
            // service process died; the old native runtime no longer exists.
            unbindRuntimeService()
            runtimeProcessDisconnected = false
            return true
        }
        val recovered = try {
            val binder = current.asBinder()
            !binder.isBinderAlive || !binder.pingBinder() || !current.isTestRunning()
        } catch (_: android.os.DeadObjectException) {
            true
        } catch (error: Throwable) {
            recordDiagnostic("SINGBOX_TEST_POISON_RECOVERY_UNCERTAIN", "ERROR",
                mapOf("errorType" to error.javaClass.simpleName), error)
            false
        }
        if (recovered) {
            unbindRuntimeService()
            recordDiagnostic("SINGBOX_TEST_POISON_RECOVERED",
                fields = mapOf("runtimeStoppedOrBinderDead" to true))
        }
        return recovered
    }

    private fun unbindRuntimeService() {
        val current = synchronized(lock) {
            val active = connection
            connection = null
            bound = false
            latch?.countDown()
            latch = null
            remote = null
            runtimeProcessDisconnected = false
            bindingGeneration++
            active
        }
        if (current != null) {
            runCatching { app.unbindService(current) }
                .onFailure { Log.w(TAG, "SINGBOX_TEST_UNBIND_FAILED", it) }
        }
    }

    fun shutdown() {
        val stopped = stop()
        if (!stopped) {
            recordDiagnostic("SINGBOX_TEST_SHUTDOWN_UNCONFIRMED", "ERROR",
                mapOf("bindingRetained" to true))
            Log.e(TAG, "SINGBOX_TEST_SHUTDOWN_UNCONFIRMED; keeping process binding")
            return
        }
        unbindRuntimeService()
    }
}
