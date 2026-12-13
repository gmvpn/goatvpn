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
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

data class HealthPathDiagnosticResult(
    val testRunId: String,
    val path: String,
    val status: String,
    val result: String?,
    val reason: String? = null
)

data class HealthProbeResult(
    val role: String,
    val configId: String,
    val status: String,
    val directHealthy: Boolean?,
    val successfulTarget: String?,
    val reason: String?,
    val bytesRead: Int,
    val networkHandle: Long? = null
) {
    val isPassed: Boolean get() = status == "PASS"
    val isFailed: Boolean get() = status == "FAIL"
    val isInconclusive: Boolean get() = status == "INCONCLUSIVE"
}

/**
 * Messenger client for the isolated :xray_health process.
 *
 * A dedicated mutex guarantees that Active and Reserve probes never overlap.
 * This client is deliberately independent of XrayTestClient/TestCoordinator.
 */
class XrayHealthClient(context: Context) {

    companion object {
        private const val TAG = "XrayHealthClient"
        private const val READY_TIMEOUT_MS = 10_000L
        private const val DEFAULT_PROBE_TIMEOUT_MS = 60_000L
        private val REQUEST_IDS = AtomicLong(1L)
    }

    private val appContext = context.applicationContext
    private val stateLock = Any()
    private val probeMutex = Mutex()

    @Volatile private var serviceMessenger: Messenger? = null
    @Volatile private var isBound = false
    @Volatile private var bindingInProgress = false
    @Volatile private var serviceReady = false
    @Volatile private var outstandingProbeId: Long? = null
    @Volatile private var readySignal = CompletableDeferred<Boolean>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) {
                signalNotReady("Health service returned a null binder")
                return
            }
            serviceMessenger = Messenger(binder)
            val ping = Message.obtain(null, XrayHealthService.MSG_PING).apply {
                replyTo = replyMessenger
            }
            runCatching { serviceMessenger?.send(ping) }
                .onFailure {
                    Log.e(TAG, "HEALTH_SERVICE_PING_FAILED", it)
                    signalNotReady(it.message ?: "Health service ping failed")
                }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            serviceReady = false
            outstandingProbeId = null
            synchronized(stateLock) {
                readySignal = CompletableDeferred()
            }
            Log.e(TAG, "HEALTH_SERVICE_DISCONNECTED")
        }

        override fun onBindingDied(name: ComponentName?) {
            signalNotReady("Health service binding died")
            unbindAfterFailure()
        }

        override fun onNullBinding(name: ComponentName?) {
            signalNotReady("Health service returned a null binding")
            unbindAfterFailure()
        }
    }

    private val replyMessenger = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                XrayHealthService.MSG_PONG -> {
                    serviceReady = true
                    synchronized(stateLock) {
                        readySignal.complete(true)
                    }
                    DiagnosticLogger.record(
                        category = "HEALTH",
                        event = "HEALTH_SERVICE_READY",
                        module = "XrayHealthClient"
                    )
                    true
                }
                else -> false
            }
        }
    )

    private fun signalNotReady(reason: String) {
        serviceMessenger = null
        serviceReady = false
        outstandingProbeId = null
        synchronized(stateLock) {
            readySignal.complete(false)
        }
        Log.e(TAG, "HEALTH_SERVICE_NOT_READY reason=$reason")
        unbindAfterFailure()
    }

    private fun unbindAfterFailure() {
        val shouldUnbind = synchronized(stateLock) {
            val wasBound = isBound
            isBound = false
            bindingInProgress = false
            wasBound
        }
        if (shouldUnbind) {
            runCatching { appContext.unbindService(connection) }
        }
    }

    private fun connect() {
        synchronized(stateLock) {
            if (isBound || bindingInProgress) return
            bindingInProgress = true
            readySignal = CompletableDeferred()
        }

        val intent = Intent(appContext, XrayHealthService::class.java)
        try {
            val bound = appContext.bindService(
                intent,
                connection,
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            )
            synchronized(stateLock) {
                bindingInProgress = false
                isBound = bound
            }
            if (!bound) signalNotReady("bindService returned false")
        } catch (error: Exception) {
            synchronized(stateLock) {
                bindingInProgress = false
                isBound = false
            }
            signalNotReady(error.message ?: "Health service bind failed")
        }
    }

    suspend fun connectAndAwaitReady(timeoutMs: Long = READY_TIMEOUT_MS): Boolean {
        if (serviceReady && serviceMessenger != null) return true

        connect()
        val signal = synchronized(stateLock) { readySignal }
        val ready = withTimeoutOrNull(timeoutMs) { signal.await() } ?: false
        if (!ready) {
            Log.e(TAG, "HEALTH_SERVICE_READY_TIMEOUT after ${timeoutMs}ms; resetting binding")
            disconnect()
        }
        return ready
    }

    suspend fun probeActive(
        configId: String,
        timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS
    ): HealthProbeResult = probe(
        role = "ACTIVE",
        configId = configId,
        shareLink = "",
        timeoutMs = timeoutMs
    )

    suspend fun probeReserve(
        configId: String,
        shareLink: String,
        timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS
    ): HealthProbeResult = probe(
        role = "RESERVE",
        configId = configId,
        shareLink = shareLink,
        timeoutMs = timeoutMs
    )

    suspend fun diagnoseActivePath(
        testRunId: String,
        configId: String,
        timeoutMs: Long = 300_000L
    ): HealthPathDiagnosticResult = diagnosePath(
        role = "ACTIVE",
        testRunId = testRunId,
        configId = configId,
        shareLink = "",
        timeoutMs = timeoutMs
    )

    suspend fun diagnoseReservePath(
        testRunId: String,
        configId: String,
        shareLink: String,
        timeoutMs: Long = 300_000L
    ): HealthPathDiagnosticResult = diagnosePath(
        role = "RESERVE",
        testRunId = testRunId,
        configId = configId,
        shareLink = shareLink,
        timeoutMs = timeoutMs
    )

    private suspend fun diagnosePath(
        role: String,
        testRunId: String,
        configId: String,
        shareLink: String,
        timeoutMs: Long
    ): HealthPathDiagnosticResult = probeMutex.withLock {
        if (testRunId.isBlank() || configId.isBlank() ||
            (role == "RESERVE" && shareLink.isBlank())
        ) {
            return@withLock HealthPathDiagnosticResult(
                testRunId, role, "INCONCLUSIVE", null,
                "Missing test run ID, config ID, or Reserve share link"
            )
        }
        if (!connectAndAwaitReady()) {
            return@withLock HealthPathDiagnosticResult(
                testRunId, role, "INCONCLUSIVE", null, "Health service is not ready"
            )
        }
        val messenger = serviceMessenger
            ?: return@withLock HealthPathDiagnosticResult(
                testRunId, role, "INCONCLUSIVE", null, "Health service connection was lost"
            )
        val requestId = REQUEST_IDS.getAndIncrement()
        outstandingProbeId = requestId
        val response = CompletableDeferred<HealthPathDiagnosticResult>()
        val requestReply = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                if (message.what != XrayHealthService.MSG_DIAGNOSTIC_RESULT) {
                    return@Handler false
                }
                val receivedId = message.data.getLong(XrayHealthService.KEY_REQUEST_ID, -1L)
                if (receivedId != requestId) return@Handler true
                if (outstandingProbeId == requestId) outstandingProbeId = null
                val parsed = runCatching {
                    val json = JSONObject(message.data.getString(XrayHealthService.KEY_RESULT) ?: "{}")
                    HealthPathDiagnosticResult(
                        testRunId = json.optString("testRunId", testRunId),
                        path = json.optString("path", role),
                        status = json.optString("status", "INCONCLUSIVE"),
                        result = json.optString("result").takeUnless { it.isBlank() || it == "null" }
                    )
                }.getOrElse { error ->
                    HealthPathDiagnosticResult(
                        testRunId, role, "INCONCLUSIVE", null,
                        "Invalid diagnostic response: ${error.message}"
                    )
                }
                response.complete(parsed)
                true
            }
        )
        val message = Message.obtain(
            null,
            if (role == "ACTIVE") XrayHealthService.MSG_DIAGNOSTIC_ACTIVE
            else XrayHealthService.MSG_DIAGNOSTIC_RESERVE
        ).apply {
            data = Bundle().apply {
                putLong(XrayHealthService.KEY_REQUEST_ID, requestId)
                putString(XrayHealthService.KEY_TEST_RUN_ID, testRunId)
                putString(XrayHealthService.KEY_CONFIG_ID, configId)
                putString(XrayHealthService.KEY_CONFIG, shareLink)
            }
            replyTo = requestReply
        }
        try {
            messenger.send(message)
        } catch (error: Exception) {
            if (outstandingProbeId == requestId) outstandingProbeId = null
            return@withLock HealthPathDiagnosticResult(
                testRunId, role, "INCONCLUSIVE", null,
                "Failed to send diagnostic request: ${error.message}"
            )
        }
        val completed = withTimeoutOrNull(timeoutMs) { response.await() }
        if (completed != null) {
            DiagnosticLogger.record(
                category = "NETWORK_PATH_DIAGNOSTICS",
                event = "PATH_DIAGNOSTIC_CLIENT_RESULT",
                level = if (completed.status == "SUCCESS") "INFO" else "WARN",
                module = "XrayHealthClient",
                fields = mapOf(
                    "testRunId" to testRunId,
                    "path" to role,
                    "status" to completed.status
                )
            )
            completed
        } else {
            if (outstandingProbeId == requestId) outstandingProbeId = null
            HealthPathDiagnosticResult(
                testRunId, role, "INCONCLUSIVE", null,
                "Path diagnostic timed out after ${timeoutMs}ms"
            )
        }
    }

    /** Releases the persistent Reserve core as soon as the Reserve role is removed. */
    fun clearReserveCore() {
        val messenger = serviceMessenger ?: return
        if (!serviceReady) return
        val message = Message.obtain(null, XrayHealthService.MSG_CLEAR_RESERVE)
        runCatching { messenger.send(message) }
            .onFailure { Log.w(TAG, "RESERVE_CORE_CLEAR_REQUEST_FAILED", it) }
    }

    private suspend fun probe(
        role: String,
        configId: String,
        shareLink: String,
        timeoutMs: Long
    ): HealthProbeResult = probeMutex.withLock {
        if (configId.isBlank()) {
            return@withLock HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Missing config ID", 0
            )
        }
        if (role == "RESERVE" && shareLink.isBlank()) {
            return@withLock HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Missing Reserve share link", 0
            )
        }
        if (!connectAndAwaitReady()) {
            return@withLock HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Health service is not ready", 0
            )
        }
        if (outstandingProbeId != null) {
            return@withLock HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Previous health probe is still running", 0
            )
        }

        val messenger = serviceMessenger
        if (messenger == null || !serviceReady) {
            return@withLock HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Health service connection was lost", 0
            )
        }

        val requestId = REQUEST_IDS.getAndIncrement()
        outstandingProbeId = requestId
        val result = CompletableDeferred<HealthProbeResult>()
        val requestReply = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                if (message.what != XrayHealthService.MSG_PROBE_RESULT) {
                    return@Handler false
                }
                val receivedId = message.data.getLong(
                    XrayHealthService.KEY_REQUEST_ID,
                    -1L
                )
                if (receivedId != requestId) return@Handler true
                if (outstandingProbeId == requestId) outstandingProbeId = null

                val parsed = runCatching {
                    val json = JSONObject(
                        message.data.getString(XrayHealthService.KEY_RESULT) ?: "{}"
                    )
                    HealthProbeResult(
                        role = json.optString("role", role),
                        configId = json.optString("configId", configId),
                        status = json.optString("status", "INCONCLUSIVE"),
                        directHealthy = if (json.isNull("directHealthy")) {
                            null
                        } else {
                            json.optBoolean("directHealthy")
                        },
                        successfulTarget = json.optString("successfulTarget")
                            .takeUnless { it.isBlank() || it == "null" },
                        reason = json.optString("reason")
                            .takeUnless { it.isBlank() || it == "null" },
                        bytesRead = json.optInt("bytesRead", 0),
                        networkHandle = if (json.isNull("networkHandle")) {
                            null
                        } else {
                            json.optLong("networkHandle")
                        }
                    )
                }.getOrElse { error ->
                    HealthProbeResult(
                        role, configId, "INCONCLUSIVE", null, null,
                        "Invalid health result: ${error.message}", 0
                    )
                }
                result.complete(parsed)
                true
            }
        )

        val message = Message.obtain(
            null,
            if (role == "ACTIVE") {
                XrayHealthService.MSG_PROBE_ACTIVE
            } else {
                XrayHealthService.MSG_PROBE_RESERVE
            }
        ).apply {
            data = Bundle().apply {
                putLong(XrayHealthService.KEY_REQUEST_ID, requestId)
                putString(XrayHealthService.KEY_CONFIG_ID, configId)
                putString(XrayHealthService.KEY_CONFIG, shareLink)
            }
            replyTo = requestReply
        }

        try {
            messenger.send(message)
        } catch (error: Exception) {
            if (outstandingProbeId == requestId) outstandingProbeId = null
            return@withLock HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Failed to send probe: ${error.message}", 0
            )
        }

        val completed = withTimeoutOrNull(timeoutMs) { result.await() }
        if (completed != null) {
            DiagnosticLogger.record(
                category = "HEALTH",
                event = "LIGHTWEIGHT_PROBE_RECEIVED",
                level = if (completed.status == "FAIL" || completed.status == "INCONCLUSIVE") "WARN" else "INFO",
                module = "XrayHealthClient",
                message = completed.reason.orEmpty(),
                fields = mapOf(
                    "requestId" to requestId,
                    "role" to role,
                    "configId" to configId,
                    "status" to completed.status,
                    "directHealthy" to completed.directHealthy,
                    "successfulTarget" to completed.successfulTarget,
                    "bytesRead" to completed.bytesRead
                )
            )
            completed
        } else {
            Log.e(TAG, "HEALTH_PROBE_TIMEOUT requestId=$requestId; resetting health service")
            disconnect()
            HealthProbeResult(
                role, configId, "INCONCLUSIVE", null, null,
                "Health probe response timeout after ${timeoutMs}ms; service reset", 0
            )
        }
    }

    fun disconnect() {
        val shouldUnbind = synchronized(stateLock) {
            val wasBound = isBound
            isBound = false
            bindingInProgress = false
            serviceReady = false
            serviceMessenger = null
            outstandingProbeId = null
            readySignal = CompletableDeferred()
            wasBound
        }
        if (shouldUnbind) {
            runCatching { appContext.unbindService(connection) }
                .onFailure { Log.w(TAG, "HEALTH_SERVICE_UNBIND_FAILED", it) }
        }
    }
}
