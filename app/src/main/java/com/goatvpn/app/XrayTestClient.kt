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
import com.gmvpn.engine.EngineRoutePlanner
import com.gmvpn.engine.SubscriptionTextNormalizer
import com.gmvpn.engine.SingBoxSubscriptionAdapter
import com.gmvpn.engine.ClashYamlParser
import com.gmvpn.engine.WireGuardConfigParser
import com.gmvpn.engine.ExtendedSingBoxUriParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import org.json.JSONObject
import org.json.JSONArray
import org.json.JSONTokener
import kotlin.coroutines.resume

data class XrayTestResult(
    val status: String,
    val pingMs: Long? = null,
    val directSpeedKbps: Double? = null,
    val downloadSpeedKbps: Double? = null,
    val reason: String? = null,
    val target1SpeedKbps: Double? = null,
    val target2SpeedKbps: Double? = null,
    val successfulDownloadTarget: String? = null,
    val bestMeasuredTarget: String? = null,
    val proxyBytesRead: Long = 0L,
    val directHealthy: Boolean? = null,
    val slowThresholdKbps: Double? = null,
    val target1TtfbMs: Long? = null,
    val target2TtfbMs: Long? = null,
    val directTtfbMs: Long? = null,
    val target1TransferElapsedMs: Long? = null,
    val target2TransferElapsedMs: Long? = null,
    val directTransferElapsedMs: Long? = null,
    val engine: String? = null
) {

    val isPassed: Boolean
        get() = status == "PASS"

    val isFailed: Boolean
        get() = status == "FAIL"

    val isInconclusive: Boolean
        get() = status == "INCONCLUSIVE"

    val isSlow: Boolean
        get() = status == "SLOW"

    val isCancelled: Boolean
        get() = status == "CANCELLED"

    // نتایج مستقل تست IPv6
    val isIpv6Supported: Boolean
        get() = status == "SUPPORTED"

    val isIpv6Unsupported: Boolean
        get() = status == "UNSUPPORTED"

    val isIpv6Result: Boolean
        get() = status == "SUPPORTED" ||
            status == "UNSUPPORTED"

    val hasValidDownloadMeasurement: Boolean
        get() = (isPassed || isSlow || isFailed) &&
            downloadSpeedKbps != null &&
            downloadSpeedKbps.isFinite() &&
            downloadSpeedKbps > 0.0
}

class XrayTestClient(
    context: Context,
    private val onResult: (Boolean) -> Unit
) {

    private val appContext = context.applicationContext
    private val stateLock = Any()

    init {
        ProcessTestGate.registerCancellationHandler(this) {
            cancelActiveTestForVpnStart("CANCELLED_BY_VPN_START")
        }
    }

    // ---------------------------------------------------------
    // Test slot management
    // ---------------------------------------------------------

    private val testSlotMutex = Mutex()

    @Volatile private var activeSingBoxRunner: SingBoxAutomatedTestRunner? = null

    @Volatile
    private var serviceMessenger: Messenger? = null

    @Volatile
    private var isBound = false

    @Volatile
    private var bindingInProgress = false

    @Volatile
    private var serviceReady = false

    @Volatile
    private var testCallback: ((XrayTestResult) -> Unit)? = null

    @Volatile
    private var activeTestType: String? = null

    /**
     * Request identity is used to reject replies from an older test.
     */
    @Volatile
    private var activeRequestId: Long? = null

    @Volatile
    private var activeSlotRequestId: Long? = null

    @Volatile
    private var activeTestReplyMessenger: Messenger? = null

    /**
     * وقتی Active Health درخواست شده، تست‌های پایین‌اولویت
     * اجازه شروع یا Retry ندارند.
     *
     * این متغیر تا دریافت نتیجه واقعی Active آزاد نمی‌شود.
     */
    @Volatile
    private var activeHealthPending = false

    /**
     * مشخص می‌کند درخواست Active واقعاً جایگاه تست را گرفته است.
     */
    @Volatile
    private var activeHealthOwnsSlot = false

    private val readinessWaiters =
        mutableListOf<(Boolean) -> Unit>()

    // ---------------------------------------------------------
    // Reply messenger
    // ---------------------------------------------------------

    private val replyMessenger = Messenger(
        object : Handler(Looper.getMainLooper()) {

            override fun handleMessage(msg: Message) {

                when (msg.what) {

                    XrayTestService.MSG_PONG -> {

                        Log.d(TAG, "Test service responded")

                        serviceReady = true

                        notifyReadiness(true)
                    }

                    XrayTestService.MSG_TEST_RESULT -> {

                        val requestId = msg.data.getLong(
                            EXTRA_CLIENT_REQUEST_ID,
                            -1L
                        ).takeIf { it > 0L }
                            ?: synchronized(stateLock) {
                                activeRequestId
                            }

                        if (requestId == null) {

                            Log.w(
                                TAG,
                                "Ignoring test result without a matching request"
                            )

                            return
                        }

                        val resultText = msg.data.getString(
                            XrayTestService.EXTRA_RESULT
                        )

                        val cancelled = msg.data.getBoolean(
                            XrayTestService.EXTRA_CANCELLED,
                            false
                        )

                        val status = if (cancelled) {
                            "CANCELLED"
                        } else {
                            msg.data.getString(
                                XrayTestService.EXTRA_STATUS
                            ) ?: "FAIL"
                        }

                        val result = try {

                            val json = JSONObject(
                                resultText ?: "{}"
                            )

                            XrayTestResult(

                                status = if (cancelled) {
                                    "CANCELLED"
                                } else {
                                    json.optString("status", status)
                                },

                                pingMs = json.optNullableLong(
                                    "pingMs"
                                ),

                                directSpeedKbps = json.optNullableDouble(
                                    "directSpeedKbps"
                                ),

                                downloadSpeedKbps = json.optNullableDouble(
                                    "downloadSpeedKbps"
                                ),

                                reason = json.optNullableString(
                                    "reason"
                                ),

                                target1SpeedKbps = json.optNullableDouble(
                                    "target1SpeedKbps"
                                ),

                                target2SpeedKbps = json.optNullableDouble(
                                    "target2SpeedKbps"
                                ),

                                successfulDownloadTarget =
                                    json.optNullableString(
                                        "successfulDownloadTarget"
                                    ),

                                bestMeasuredTarget =
                                    json.optNullableString("bestMeasuredTarget"),

                                proxyBytesRead = json.optLong("proxyBytesRead", 0L)
                                    .coerceAtLeast(0L),

                                directHealthy = json.optNullableBoolean(
                                    "directHealthy"
                                ),

                                slowThresholdKbps = json.optNullableDouble(
                                    "slowThresholdKbps"
                                ),

                                target1TtfbMs = json.optNullableLong(
                                    "target1TtfbMs"
                                ),

                                target2TtfbMs = json.optNullableLong(
                                    "target2TtfbMs"
                                ),

                                directTtfbMs = json.optNullableLong(
                                    "directTtfbMs"
                                ),

                                target1TransferElapsedMs =
                                    json.optNullableLong(
                                        "target1TransferElapsedMs"
                                    ),

                                target2TransferElapsedMs =
                                    json.optNullableLong(
                                        "target2TransferElapsedMs"
                                    ),

                                directTransferElapsedMs =
                                    json.optNullableLong(
                                        "directTransferElapsedMs"
                                    ),
                                engine = json.optString("engine", "xray")
                            )

                        } catch (e: Exception) {

                            Log.e(
                                TAG,
                                "Invalid test result JSON",
                                e
                            )

                            XrayTestResult(
                                status = status,
                                reason = msg.data.getString(
                                    XrayTestService.EXTRA_ERROR
                                ) ?: "Invalid test result",
                                engine = "xray"
                            )
                        }

                        Log.d(
                            TAG,
                            "Test result: " +
                                "requestId=$requestId, " +
                                "status=${result.status}, " +
                                "ping=${result.pingMs}, " +
                                "direct=${result.directSpeedKbps}, " +
                                "directHealthy=${result.directHealthy}, " +
                                "download=${result.downloadSpeedKbps}, " +
                                "target1=${result.target1SpeedKbps}, " +
                                "target2=${result.target2SpeedKbps}, " +
                                "successfulTarget=${result.successfulDownloadTarget}, " +
                                "bestMeasuredTarget=${result.bestMeasuredTarget}, " +
                                "proxyBytesRead=${result.proxyBytesRead}, " +
                                "target1Ttfb=${result.target1TtfbMs}ms, " +
                                "target2Ttfb=${result.target2TtfbMs}ms, " +
                                "directTtfb=${result.directTtfbMs}ms, " +
                                "target1Transfer=${result.target1TransferElapsedMs}ms, " +
                                "target2Transfer=${result.target2TransferElapsedMs}ms, " +
                                "directTransfer=${result.directTransferElapsedMs}ms, " +
                                "slowThreshold=${result.slowThresholdKbps}, " +
                                "reason=${result.reason}"
                        )

                        if (result.isIpv6Result) {
                            Log.i(
                                TAG,
                                "IPV6_RESULT_RECEIVED " +
                                    "status=${result.status} " +
                                    "latency=${result.pingMs}ms"
                            )
                        }

                        deliverTestResult(requestId, result)
                    }
                }
            }
        }
    )

    /**
     * Each test receives its own reply Messenger. The request ID is
     * captured by that Messenger and attached before forwarding the
     * response to the shared result handler.
     */
    private fun createTestReplyMessenger(
        requestId: Long
    ): Messenger {
        return Messenger(
            object : Handler(Looper.getMainLooper()) {

                override fun handleMessage(msg: Message) {

                    if (msg.what != XrayTestService.MSG_TEST_RESULT) {
                        Log.w(
                            TAG,
                            "Ignoring unexpected test reply " +
                                "requestId=$requestId what=${msg.what}"
                        )
                        return
                    }

                    val forwarded = Message.obtain(msg)
                    forwarded.data = Bundle(msg.data).apply {
                        putLong(EXTRA_CLIENT_REQUEST_ID, requestId)
                    }

                    try {
                        replyMessenger.send(forwarded)
                    } catch (e: Exception) {
                        Log.e(
                            TAG,
                            "Failed to forward test result " +
                                "requestId=$requestId",
                            e
                        )
                    }
                }
            }
        )
    }

    // ---------------------------------------------------------
    // Service connection
    // ---------------------------------------------------------

    private val connection = object : ServiceConnection {

        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?
        ) {

            if (binder == null) {

                Log.e(TAG, "Test service returned a null binder")

                handleConnectionFailure()
                return
            }

            serviceMessenger = Messenger(binder)

            try {

                val message = Message.obtain(
                    null,
                    XrayTestService.MSG_PING
                )

                message.replyTo = replyMessenger

                serviceMessenger?.send(message)

                Log.d(TAG, "Initial ping sent to test service")

            } catch (e: Exception) {

                Log.e(TAG, "Initial ping failed", e)

                handleConnectionFailure()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {

            Log.e(TAG, "Test service disconnected")

            serviceMessenger = null
            serviceReady = false

            failPendingTestForServiceLoss(
                "Test service process disconnected"
            )

            notifyReadiness(false)
        }

        override fun onBindingDied(name: ComponentName?) {

            Log.e(TAG, "Test service binding died")

            serviceMessenger = null
            serviceReady = false

            failPendingTestForServiceLoss(
                "Test service binding died"
            )

            unbindAfterBindingFailure()

            notifyReadiness(false)
        }

        override fun onNullBinding(name: ComponentName?) {

            Log.e(TAG, "Test service returned null binding")

            serviceMessenger = null
            serviceReady = false

            failPendingTestForServiceLoss(
                "Test service returned null binding"
            )

            unbindAfterBindingFailure()

            notifyReadiness(false)
        }
    }

    // ---------------------------------------------------------
    // Connection state
    // ---------------------------------------------------------

    private fun notifyReadiness(ready: Boolean) {

        val callbacks = synchronized(stateLock) {

            val current = readinessWaiters.toList()
            readinessWaiters.clear()

            current
        }

        callbacks.forEach { callback ->

            try {
                callback(ready)
            } catch (e: Exception) {
                Log.e(TAG, "Readiness callback failed", e)
            }
        }

        try {
            onResult(ready)
        } catch (e: Exception) {
            Log.e(TAG, "Connection callback failed", e)
        }
    }

    private fun handleConnectionFailure() {

        serviceMessenger = null
        serviceReady = false

        failPendingTestForServiceLoss(
            "Test service connection failed"
        )

        unbindAfterBindingFailure()

        notifyReadiness(false)
    }

    private fun unbindAfterBindingFailure() {

        val shouldUnbind = synchronized(stateLock) {

            val wasBound = isBound

            isBound = false
            bindingInProgress = false

            wasBound
        }

        if (shouldUnbind) {

            try {
                appContext.unbindService(connection)
            } catch (e: Exception) {
                Log.e(TAG, "Unbind after binding failure failed", e)
            }
        }
    }

    fun connect() {

        synchronized(stateLock) {

            if (isBound || bindingInProgress) {

                if (isBound && serviceReady) {
                    notifyReadiness(true)
                }

                return
            }

            bindingInProgress = true
        }

        val intent = Intent(
            appContext,
            XrayTestService::class.java
        )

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

            if (!bound) {

                Log.e(TAG, "Binding test service failed")

                notifyReadiness(false)
            }

        } catch (e: Exception) {

            Log.e(TAG, "Bind failed", e)

            synchronized(stateLock) {

                bindingInProgress = false
                isBound = false
            }

            serviceMessenger = null
            serviceReady = false

            failPendingTestForServiceLoss(
                "Test service bind failed"
            )

            notifyReadiness(false)
        }
    }

    suspend fun connectAndAwaitReady(
        timeoutMs: Long = 10_000L
    ): Boolean {

        if (serviceReady && serviceMessenger != null) {
            return true
        }

        val ready = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<Boolean> { continuation ->

                lateinit var waiter: (Boolean) -> Unit

                waiter = { result ->

                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }

                val alreadyReady = synchronized(stateLock) {

                    if (serviceReady && serviceMessenger != null) {
                        true
                    } else {
                        readinessWaiters.add(waiter)
                        false
                    }
                }

                if (alreadyReady) {

                    continuation.resume(true)

                } else {

                    continuation.invokeOnCancellation {

                        synchronized(stateLock) {
                            readinessWaiters.remove(waiter)
                        }
                    }

                    connect()
                }
            }
        }

        if (ready != true) {

            val reason = if (ready == null) {
                "Test service connection timeout after ${timeoutMs}ms"
            } else {
                "Test service reported not ready"
            }
            Log.e(TAG, "$reason")
            DiagnosticLogger.record(
                category = "TEST",
                event = if (ready == null) {
                    "TEST_SERVICE_READY_TIMEOUT"
                } else {
                    "TEST_SERVICE_NOT_READY"
                },
                level = "ERROR",
                module = "XrayTestClient",
                message = reason,
                fields = mapOf("timeoutMs" to timeoutMs)
            )

            // A dead remote process can leave the old binding registered.
            // Clear it so the next request performs a fresh bindService().
            disconnect()
            return false
        }

        DiagnosticLogger.record(
            category = "TEST", event = "TEST_SERVICE_READINESS_RESULT",
            level = "INFO", module = "XrayTestClient",
            fields = mapOf("ready" to true, "timeoutMs" to timeoutMs)
        )
        return true
    }

    // ---------------------------------------------------------
    // Config test request
    // ---------------------------------------------------------

    private fun startTestWithReservedSlot(
        requestId: Long,
        shareLink: String,
        testType: String,
        isRetry: Boolean,
        slowThresholdKbps: Double,
        coordinationConfigId: String?,
        coordinationLockKey: String?,
        diagnosticRunId: String? = null,
        callback: (XrayTestResult) -> Unit
    ) {

        if (!registerPendingTest(
                requestId = requestId,
                testType = testType.uppercase(),
                callback = callback,
                rejectIfActiveHealthPending = true
            )
        ) {
            val preempted = activeHealthPending
            releaseTestSlotIfOwned(requestId)
            invokeResultCallback(
                callback,
                XrayTestResult(
                    status = if (preempted) "CANCELLED" else "INCONCLUSIVE",
                    reason = if (preempted) {
                        "Preempted by pending Active Health"
                    } else {
                        "Test slot was released before request registration"
                    }
                )
            )
            return
        }

        if (shareLink.isBlank()) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Config link is empty"
                )
            )

            return
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps < 0.0
        ) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Invalid slow threshold"
                )
            )

            return
        }

        if (activeHealthPending) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "CANCELLED",
                    reason = "Preempted by pending Active Health"
                )
            )

            return
        }

        val messenger = serviceMessenger

        if (messenger == null || !serviceReady) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_TEST_CONFIG
            )

            message.data = Bundle().apply {

                putString(
                    XrayTestService.EXTRA_CONFIG,
                    shareLink
                )

                putLong("client_request_id", requestId)

                putString(
                    XrayTestService.EXTRA_CONFIG_ID,
                    coordinationConfigId.orEmpty()
                )
                putString(
                    XrayTestService.EXTRA_TRAFFIC_LOCK_KEY,
                    coordinationLockKey.orEmpty()
                )

                putString(
                    XrayTestService.EXTRA_TEST_TYPE,
                    testType
                )
                if (!diagnosticRunId.isNullOrBlank()) {
                    putString(XrayTestService.EXTRA_DIAGNOSTIC_RUN_ID, diagnosticRunId)
                }

                putBoolean(
                    XrayTestService.EXTRA_IS_RETRY,
                    isRetry
                )

                putDouble(
                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                    slowThresholdKbps
                )
            }

            message.replyTo = activeTestReplyMessenger ?: replyMessenger

            messenger.send(message)

            DiagnosticLogger.record(
                category = "ENGINE",
                event = "XRAY_TEST_REQUEST_DISPATCHED",
                level = "INFO",
                module = "XrayTestClient",
                fields = mapOf(
                    "requestId" to requestId,
                    "testType" to testType,
                    "isRetry" to isRetry,
                    "slowThresholdKbps" to slowThresholdKbps,
                    "configId" to coordinationConfigId
                )
            )

            Log.d(
                TAG,
                "Config sent: " +
                    "requestId=$requestId " +
                    "type=$testType " +
                    "retry=$isRetry " +
                    "slowThreshold=$slowThresholdKbps"
            )

        } catch (e: Exception) {

            Log.e(TAG, "Config send failed", e)

            deliverTestResult(
                requestId,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = e.message ?: "Failed to send config"
                )
            )
        }
    }

    // ---------------------------------------------------------
    // IPv6 test request
    // ---------------------------------------------------------

    private fun startIpv6TestWithReservedSlot(
        requestId: Long,
        shareLink: String,
        callback: (XrayTestResult) -> Unit
    ) {

        if (!registerPendingTest(
                requestId = requestId,
                testType = "IPV6",
                callback = callback,
                rejectIfActiveHealthPending = true
            )
        ) {
            val preempted = activeHealthPending
            releaseTestSlotIfOwned(requestId)
            invokeResultCallback(
                callback,
                XrayTestResult(
                    status = if (preempted) "CANCELLED" else "INCONCLUSIVE",
                    reason = if (preempted) {
                        "Preempted by pending Active Health"
                    } else {
                        "Test slot was released before request registration"
                    }
                )
            )
            return
        }

        if (shareLink.isBlank()) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Config link is empty"
                )
            )

            return
        }

        if (activeHealthPending) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "CANCELLED",
                    reason = "Preempted by pending Active Health"
                )
            )

            return
        }

        val messenger = serviceMessenger

        if (messenger == null || !serviceReady) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_TEST_IPV6
            )

            message.data = Bundle().apply {

                putString(
                    XrayTestService.EXTRA_CONFIG,
                    shareLink
                )
            }

            message.replyTo = activeTestReplyMessenger ?: replyMessenger

            messenger.send(message)

            Log.i(
                TAG,
                "IPv6 capability test request sent requestId=$requestId"
            )

        } catch (e: Exception) {

            Log.e(TAG, "IPv6 test request failed", e)

            deliverTestResult(
                requestId,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = e.message
                        ?: "Failed to send IPv6 test request"
                )
            )
        }
    }

    // ---------------------------------------------------------
    // Active health request
    // ---------------------------------------------------------

    private fun startActiveHealthWithReservedSlot(
        requestId: Long,
        configId: String,
        slowThresholdKbps: Double,
        callback: (XrayTestResult) -> Unit
    ) {

        if (!registerPendingTest(
                requestId = requestId,
                testType = "ACTIVE_HEALTH",
                callback = callback,
                rejectIfActiveHealthPending = false
            )
        ) {
            releaseTestSlotIfOwned(requestId)
            invokeResultCallback(
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test slot was released before Active Health registration"
                )
            )
            return
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps < 0.0
        ) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Invalid slow threshold"
                )
            )

            return
        }

        val messenger = serviceMessenger

        if (messenger == null || !serviceReady) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_TEST_ACTIVE_HEALTH
            )

            message.data = Bundle().apply {

                putString(XrayTestService.EXTRA_CONFIG_ID, configId)
                putDouble(
                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                    slowThresholdKbps
                )
            }

            message.replyTo = activeTestReplyMessenger ?: replyMessenger

            messenger.send(message)

            Log.d(
                TAG,
                "Active health test request sent: " +
                    "requestId=$requestId " +
                    "slowThreshold=$slowThresholdKbps"
            )

        } catch (e: Exception) {

            Log.e(TAG, "Active health request failed", e)

            deliverTestResult(
                requestId,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = e.message
                        ?: "Failed to send active health request"
                )
            )
        }
    }

    // ---------------------------------------------------------
    // Active speed request
    // ---------------------------------------------------------

    private fun startActiveSpeedWithReservedSlot(
        requestId: Long,
        configId: String,
        slowThresholdKbps: Double,
        callback: (XrayTestResult) -> Unit
    ) {

        if (!registerPendingTest(
                requestId = requestId,
                testType = "ACTIVE_SPEED",
                callback = callback,
                rejectIfActiveHealthPending = true
            )
        ) {
            val preempted = activeHealthPending
            releaseTestSlotIfOwned(requestId)
            invokeResultCallback(
                callback,
                XrayTestResult(
                    status = if (preempted) "CANCELLED" else "INCONCLUSIVE",
                    reason = if (preempted) {
                        "Preempted by pending Active Health"
                    } else {
                        "Test slot was released before request registration"
                    }
                )
            )
            return
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps < 0.0
        ) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Invalid slow threshold"
                )
            )

            return
        }

        if (activeHealthPending) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "CANCELLED",
                    reason = "Preempted by Active Health"
                )
            )

            return
        }

        val messenger = serviceMessenger

        if (messenger == null || !serviceReady) {

            releaseReservedSlot(
                requestId,
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_TEST_ACTIVE_SPEED
            )

            message.data = Bundle().apply {

                putString(XrayTestService.EXTRA_CONFIG_ID, configId)
                putDouble(
                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                    slowThresholdKbps
                )
            }

            message.replyTo = activeTestReplyMessenger ?: replyMessenger

            messenger.send(message)

            Log.d(
                TAG,
                "Active speed test request sent: " +
                    "requestId=$requestId " +
                    "slowThreshold=$slowThresholdKbps"
            )

        } catch (e: Exception) {

            Log.e(TAG, "Active speed request failed", e)

            deliverTestResult(
                requestId,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = e.message
                        ?: "Failed to send active speed request"
                )
            )
        }
    }

    // ---------------------------------------------------------
    // Preemption
    // ---------------------------------------------------------

    private fun cancelLowerPriorityTestForActiveHealth() {

        val typeToCancel = synchronized(stateLock) {

            activeHealthPending = true

            if (
                testCallback != null &&
                    activeTestType != null &&
                    activeTestType != "ACTIVE" &&
                    activeTestType != "ACTIVE_HEALTH"
            ) {
                activeTestType
            } else {
                null
            }
        }

        if (typeToCancel != null) {
            activeSingBoxRunner?.cancel()
            Log.w(TAG, "ACTIVE_HEALTH_PREEMPT: sing-box test cancellation requested type=$typeToCancel")
        }

        if (typeToCancel == null) {

            Log.i(
                TAG,
                "ACTIVE_HEALTH_PRIORITY_RESERVED " +
                    "currentTest=$activeTestType"
            )

            return
        }

        val messenger = serviceMessenger

        if (messenger == null || !serviceReady) {

            Log.w(
                TAG,
                "ACTIVE_HEALTH_PREEMPT: service unavailable; " +
                    "cannot cancel $typeToCancel"
            )

            return
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_CANCEL_TEST
            )

            message.replyTo = replyMessenger

            messenger.send(message)

            Log.w(
                TAG,
                "ACTIVE_HEALTH_PREEMPT: " +
                    "cancellation requested for $typeToCancel"
            )

        } catch (e: Exception) {

            Log.e(
                TAG,
                "ACTIVE_HEALTH_PREEMPT: cancellation request failed",
                e
            )
        }
    }

    // ---------------------------------------------------------
    // Config test execution
    // ---------------------------------------------------------

    private data class TestEngineRouteDecision(
        val plan: EngineRoutePlanner.RoutePlan? = null,
        val errorCode: String? = null,
        val errorMessage: String? = null,
        val fingerprint: String? = null,
        val compatibilitySource: String = "ROUTE_PLANNER"
    )

    /**
     * Resolve the route exactly once. A planner/parser failure is not evidence
     * that Xray can handle the input; silently routing unknown formats to
     * Xray can hide conversion bugs and produce misleading speed-test results.
     */
    private fun resolveTestEngineRoute(shareLink: String): TestEngineRouteDecision {
        val fingerprint = EngineCompatibilityStore.fingerprint(shareLink)
        return try {
            val planned = EngineRoutePlanner.plan(shareLink)
            val saved = EngineCompatibilityStore.getForSelection(appContext, fingerprint)
            val savedEngine = saved?.engine?.let {
                runCatching { EngineRoutePlanner.Engine.valueOf(it) }.getOrNull()
            }
            val canReuseSavedEngine = savedEngine != null &&
                (planned.format == EngineRoutePlanner.InputFormat.SHARE_LINK ||
                    (planned.format == EngineRoutePlanner.InputFormat.XRAY_JSON && savedEngine == EngineRoutePlanner.Engine.XRAY) ||
                    (planned.format == EngineRoutePlanner.InputFormat.SING_BOX_JSON && savedEngine == EngineRoutePlanner.Engine.SING_BOX) ||
                    (planned.format == EngineRoutePlanner.InputFormat.OUTBOUND_ARRAY && savedEngine == planned.engine))
            val effectivePlan = if (canReuseSavedEngine && savedEngine != planned.engine) {
                planned.copy(
                    engine = savedEngine!!,
                    reason = "PERSISTED_ENGINE_COMPATIBILITY_VERIFIED"
                )
            } else planned
            val compatibilitySource = if (canReuseSavedEngine) "PERSISTED_VERIFIED" else "ROUTE_PLANNER"
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "ENGINE_ROUTE_RESOLUTION",
                level = if (effectivePlan.engine == EngineRoutePlanner.Engine.XRAY && planned.adapterRejections.isNotEmpty()) "WARN" else "INFO",
                module = "XrayTestClient",
                message = effectivePlan.reason,
                fields = mapOf(
                    "configFingerprint" to fingerprint,
                    "inputFormat" to planned.format.name,
                    "protocol" to planned.protocol,
                    "plannedEngine" to planned.engine.name,
                    "savedEngine" to savedEngine?.name,
                    "effectiveEngine" to effectivePlan.engine.name,
                    "compatibilitySource" to compatibilitySource,
                    "canReuseSavedEngine" to canReuseSavedEngine,
                    "plannerReason" to planned.reason,
                    "effectiveReason" to effectivePlan.reason,
                    "singBoxFallbackEligible" to effectivePlan.singBoxFallbackEligible,
                    "adapterRejectionCount" to planned.adapterRejections.size,
                    "adapterRejections" to planned.adapterRejections.map { rejection ->
                        mapOf(
                            "protocol" to rejection.protocol,
                            "stage" to rejection.stage,
                            "exceptionType" to rejection.exceptionType,
                            "code" to rejection.code,
                            "field" to rejection.field
                        )
                    }
                )
            )
            TestEngineRouteDecision(
                plan = effectivePlan,
                fingerprint = fingerprint,
                compatibilitySource = compatibilitySource
            )
        } catch (error: EngineRoutePlanner.RouteException) {
            TestEngineRouteDecision(
                errorCode = error.code,
                errorMessage = error.message ?: error.javaClass.simpleName,
                fingerprint = fingerprint
            )
        } catch (error: Exception) {
            TestEngineRouteDecision(
                errorCode = "ROUTE_PLANNER_INTERNAL_ERROR",
                errorMessage = "${error.javaClass.simpleName}: ${error.message.orEmpty()}",
                fingerprint = fingerprint
            )
        }
    }

    private fun recordEngineRouteRejected(
        decision: TestEngineRouteDecision,
        testType: String,
        requestId: Long? = null
    ) {
        val message = decision.errorMessage ?: "Engine route planner returned no plan"
        Log.e(TAG, "ENGINE_ROUTE_REJECTED requestId=$requestId type=$testType code=${decision.errorCode} reason=$message")
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "ENGINE_ROUTE_REJECTED",
            level = "ERROR",
            module = "XrayTestClient",
            message = message,
            fields = mapOf(
                "requestId" to requestId,
                "testType" to testType,
                "configFingerprint" to decision.fingerprint,
                "errorCode" to decision.errorCode
            )
        )
    }

    private fun recordEngineRouteDecision(
        plan: EngineRoutePlanner.RoutePlan,
        testType: String,
        requestId: Long,
        isRetry: Boolean,
        configFingerprint: String? = null,
        compatibilitySource: String = "ROUTE_PLANNER"
    ) {
        Log.i(
            TAG,
            "ENGINE_ROUTE_DECISION requestId=$requestId type=$testType engine=${plan.engine} " +
                "protocol=${plan.protocol} format=${plan.format} reason=${plan.reason} " +
                "singBoxFallbackEligible=${plan.singBoxFallbackEligible} fingerprint=$configFingerprint " +
                "compatibilitySource=$compatibilitySource adapterRejections=${plan.adapterRejections}"
        )
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "ENGINE_ROUTE_DECISION",
            level = "INFO",
            module = "XrayTestClient",
            message = plan.reason,
            fields = mapOf(
                "requestId" to requestId,
                "testType" to testType,
                "engine" to plan.engine.name.lowercase(),
                "protocol" to plan.protocol,
                "inputFormat" to plan.format.name,
                "selectionReason" to plan.reason,
                "singBoxFallbackEligible" to plan.singBoxFallbackEligible,
                "configFingerprint" to configFingerprint,
                "compatibilitySource" to compatibilitySource,
                "isRetry" to isRetry,
                "adapterRejectionCount" to plan.adapterRejections.size,
                "adapterRejections" to plan.adapterRejections.map { rejection ->
                    mapOf(
                        "protocol" to rejection.protocol,
                        "stage" to rejection.stage,
                        "exceptionType" to rejection.exceptionType,
                        "code" to rejection.code,
                        "field" to rejection.field
                    )
                }
            )
        )
    }

    private fun recordEngineTestResult(
        event: String,
        engine: String,
        result: XrayTestResult,
        testType: String,
        requestId: Long,
        routePlan: EngineRoutePlanner.RoutePlan,
        configFingerprint: String? = null
    ) {
        val engineVerified = (result.isPassed || result.isSlow) &&
            result.downloadSpeedKbps?.let { it.isFinite() && it > 0.0 } == true &&
            result.directHealthy != false
        if (configFingerprint != null) {
            if (engineVerified) {
                runCatching {
                    EngineCompatibilityStore.saveVerified(
                        context = appContext,
                        fingerprint = configFingerprint,
                        engine = routePlan.engine.name,
                        protocol = routePlan.protocol,
                        reason = routePlan.reason
                    )
                }.onFailure { error ->
                    DiagnosticLogger.error(
                        category = "ENGINE",
                        event = "ENGINE_COMPATIBILITY_PERSIST_FAILED",
                        module = "XrayTestClient",
                        error = error,
                        fields = mapOf(
                            "configFingerprint" to configFingerprint,
                            "engine" to routePlan.engine.name
                        )
                    )
                }
            }
            DiagnosticLogger.record(
                category = "ENGINE",
                event = if (engineVerified) "ENGINE_COMPATIBILITY_VERIFIED" else "ENGINE_COMPATIBILITY_NOT_VERIFIED",
                level = if (engineVerified) "INFO" else "WARN",
                module = "XrayTestClient",
                message = result.reason.orEmpty(),
                fields = mapOf(
                    "configFingerprint" to configFingerprint,
                    "engine" to routePlan.engine.name,
                    "testType" to testType,
                    "status" to result.status,
                    "engineVerified" to engineVerified,
                    "downloadSpeedKbps" to result.downloadSpeedKbps,
                    "directHealthy" to result.directHealthy,
                    "selectionReason" to routePlan.reason
                )
            )
        }
        DiagnosticLogger.record(
            category = "TEST",
            event = event,
            level = if (result.status == "PASS") "INFO" else "WARN",
            module = "XrayTestClient",
            message = result.reason.orEmpty(),
            fields = mapOf(
                "requestId" to requestId,
                "engine" to engine,
                "testType" to testType,
                "status" to result.status,
                "downloadSpeedKbps" to result.downloadSpeedKbps,
                "pingMs" to result.pingMs,
                "directHealthy" to result.directHealthy,
                "target1SpeedKbps" to result.target1SpeedKbps,
                "target2SpeedKbps" to result.target2SpeedKbps,
                "proxyBytesRead" to result.proxyBytesRead,
                "slowThresholdKbps" to result.slowThresholdKbps,
                "successfulTarget" to result.successfulDownloadTarget,
                "bestMeasuredTarget" to result.bestMeasuredTarget,
                "target1TtfbMs" to result.target1TtfbMs,
                "target2TtfbMs" to result.target2TtfbMs,
                "routeReason" to routePlan.reason,
                "configFingerprint" to configFingerprint,
                "protocol" to routePlan.protocol,
                "inputFormat" to routePlan.format.name,
                "resultReason" to result.reason
            )
        )
    }

    private fun buildSingBoxNativeTestConfig(rawInput: String, plan: EngineRoutePlanner.RoutePlan): String {
        val normalized = SubscriptionTextNormalizer.decode(rawInput).trim()
        val jsonText = when {
            normalized.lineSequence().any { it.trim().equals("[Interface]", ignoreCase = true) } ->
                WireGuardConfigParser.parse(normalized)
                    ?: throw IllegalArgumentException("WireGuard adapter rejected the configuration")
            normalized.startsWith("{") || normalized.startsWith("[") -> normalized
            plan.reason == "SING_BOX_SUBSCRIPTION_ADAPTER" ->
                SingBoxSubscriptionAdapter.parse(normalized)
                    ?: throw IllegalArgumentException("Sing-box subscription adapter rejected the configuration")
            plan.reason == "CLASH_YAML_TO_SING_BOX" ->
                ClashYamlParser.parse(normalized)
                    ?: throw IllegalArgumentException("Clash YAML adapter rejected the configuration")
            plan.reason == "SING_BOX_EXTENDED_URI" ->
                ExtendedSingBoxUriParser.parse(normalized)
                    ?: throw IllegalArgumentException("Extended sing-box URI adapter rejected the configuration")
            else -> throw IllegalArgumentException("No lossless sing-box test adapter for ${plan.format}/${plan.reason}")
        }
        val parsed = JSONTokener(jsonText).nextValue()
        return when (parsed) {
            is JSONArray -> JSONObject().put("outbounds", parsed).toString()
            is JSONObject -> {
                if (parsed.has("type") && !parsed.has("outbounds") && !parsed.has("endpoints")) {
                    JSONObject().put("outbounds", JSONArray().put(parsed)).toString()
                } else {
                    parsed.toString()
                }
            }
            else -> throw IllegalArgumentException("Sing-box adapter did not produce a JSON object or outbound array")
        }
    }

    suspend fun testConfigDetailedAwait(
        shareLink: String,
        timeoutMs: Long = 120_000L,
        testType: String = "GENERAL",
        isRetry: Boolean = false,
        slowThresholdKbps: Double = DEFAULT_MINIMUM_SPEED_KBPS,
        coordinationConfigId: String? = null,
        coordinationLockKey: String? = null,
        diagnosticRunId: String? = null
    ): XrayTestResult {

        if (shareLink.isBlank()) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Config link is empty"
            )
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps < 0.0
        ) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Invalid slow threshold"
            )
        }

        val routeDecision = resolveTestEngineRoute(shareLink)
        val routePlan = routeDecision.plan
        if (routePlan == null) {
            recordEngineRouteRejected(routeDecision, testType)
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Engine route rejected [${routeDecision.errorCode}]: ${routeDecision.errorMessage}"
            )
        }

        if (activeHealthPending) {

            Log.i(
                TAG,
                "LOW_PRIORITY_TEST_REJECTED " +
                    "type=$testType reason=ACTIVE_HEALTH_PENDING"
            )

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Active Health has higher priority"
            )
        }

        val requestId = acquireTestSlot(timeoutMs)

        if (requestId == null) {

            Log.w(
                TAG,
                "Waiting for previous test timed out after ${timeoutMs}ms"
            )

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Previous config test is still running"
            )
        }

        if (activeHealthPending) {

            Log.i(
                TAG,
                "LOW_PRIORITY_TEST_CANCELLED_BEFORE_START " +
                    "type=$testType"
            )

            releaseTestSlotIfOwned(requestId)

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Preempted by Active Health before start"
            )
        }

        recordEngineRouteDecision(routePlan, testType, requestId, isRetry, routeDecision.fingerprint, routeDecision.compatibilitySource)

        if (routePlan.engine == EngineRoutePlanner.Engine.SING_BOX) {
            val runner = SingBoxAutomatedTestRunner(appContext)
            activeSingBoxRunner = runner
            synchronized(stateLock) {
                activeTestType = testType
                activeRequestId = requestId
                activeTestReplyMessenger = null
                testCallback = { }
            }
            Log.i(TAG, "SINGBOX_RUNNER_ENTERED requestId=$requestId type=$testType routeReason=${routePlan.reason}")
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "SINGBOX_RUNNER_ENTERED",
                level = "INFO",
                module = "XrayTestClient",
                fields = mapOf(
                    "requestId" to requestId,
                    "testType" to testType,
                    "protocol" to routePlan.protocol,
                    "inputFormat" to routePlan.format.name,
                    "routeReason" to routePlan.reason
                )
            )
            var completed = false
            var singBoxFailure: Throwable? = null
            val singBoxResult = try {
                val measured = withTimeoutOrNull(timeoutMs) {
                    withContext(Dispatchers.IO) {
                        val trafficConfigId = coordinationConfigId
                            ?.takeIf { it.isNotBlank() }
                            ?: routeDecision.fingerprint
                            ?: EngineCompatibilityStore.fingerprint(shareLink)
                        val trafficLockKey = coordinationLockKey
                            ?.takeIf { it.isNotBlank() }
                            ?: trafficConfigId
                        DiagnosticLogger.record(
                            category = "SCHEDULER",
                            event = "SINGBOX_FULL_TEST_TRAFFIC_LOCK_REQUESTED",
                            module = "XrayTestClient",
                            fields = mapOf(
                                "requestId" to requestId,
                                "testType" to testType,
                                "configId" to trafficConfigId,
                                "lockKey" to trafficLockKey
                            )
                        )
                        ConfigTrafficGate.withRoleAndConfigLocks(
                            context = appContext,
                            configId = trafficConfigId,
                            owner = "SINGBOX_FULL_TEST_$testType",
                            roleLockKey = trafficLockKey
                        ) {
                            if (activeHealthPending) {
                                XrayTestResult(
                                    status = "CANCELLED",
                                    reason = "Active Health became pending before sing-box traffic test",
                                    engine = "sing-box"
                                )
                            } else if (routePlan.format == EngineRoutePlanner.InputFormat.SHARE_LINK) {
                                runner.run(shareLink, slowThresholdKbps, timeoutMs)
                            } else {
                                val nativeConfig = buildSingBoxNativeTestConfig(shareLink, routePlan)
                                runner.runNativeConfig(nativeConfig, slowThresholdKbps, timeoutMs)
                            }
                        }
                    }
                }
                completed = measured != null
                measured ?: XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "sing-box test timed out after ${timeoutMs}ms",
                    engine = "sing-box"
                )
            } catch (error: Exception) {
                singBoxFailure = error
                val classification = EngineFailureClassifier.classify(error)
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "SINGBOX_FAILURE_CLASSIFIED",
                    level = if (classification.fallbackEligible) "WARN" else "ERROR",
                    module = "XrayTestClient",
                    message = classification.evidence,
                    fields = mapOf(
                        "requestId" to requestId,
                        "testType" to testType,
                        "configFingerprint" to routeDecision.fingerprint,
                        "engine" to "sing-box",
                        "failureKind" to classification.kind.name,
                        "fallbackEligible" to classification.fallbackEligible,
                        "fallbackExecuted" to false,
                        "routeReason" to routePlan.reason
                    )
                )
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "sing-box test runner failed [${classification.kind}]: ${error.message.orEmpty()}",
                    engine = "sing-box"
                )
            } finally {
                if (!completed) runner.cancel()
                activeSingBoxRunner = null
                releaseTestSlotIfOwned(requestId)
            }
            Log.i(
                TAG,
                "SINGBOX_AUTOMATED_TEST_RESULT requestId=$requestId engine=sing-box type=$testType " +
                    "status=${singBoxResult.status} speed=${singBoxResult.downloadSpeedKbps} " +
                    "bytes=${singBoxResult.proxyBytesRead} reason=${singBoxResult.reason}"
            )
            recordEngineTestResult(
                event = "SINGBOX_AUTOMATED_TEST_RESULT",
                engine = "sing-box",
                result = singBoxResult,
                testType = testType,
                requestId = requestId,
                routePlan = routePlan,
                configFingerprint = routeDecision.fingerprint
            )
            val failureClassification = EngineFailureClassifier.classify(singBoxFailure)
            val xrayCompatibleProtocols = setOf("vless", "vmess", "trojan", "shadowsocks", "ss", "socks")
            val protocolParts = routePlan.protocol.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val xrayCanRepresentInput = routePlan.format == EngineRoutePlanner.InputFormat.SHARE_LINK &&
                protocolParts.isNotEmpty() && protocolParts.all { it in xrayCompatibleProtocols }
            if (failureClassification.fallbackEligible && xrayCanRepresentInput && !activeHealthPending) {
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "SINGBOX_TO_XRAY_FALLBACK_REQUESTED",
                    level = "WARN",
                    module = "XrayTestClient",
                    message = failureClassification.evidence,
                    fields = mapOf(
                        "requestId" to requestId,
                        "testType" to testType,
                        "configFingerprint" to routeDecision.fingerprint,
                        "fromEngine" to "sing-box",
                        "toEngine" to "xray",
                        "fallbackReason" to failureClassification.kind.name,
                        "protocol" to routePlan.protocol
                    )
                )
                val fallbackRequestId = acquireTestSlot(timeoutMs)
                if (fallbackRequestId != null && !activeHealthPending) {
                    val fallbackPlan = routePlan.copy(
                        engine = EngineRoutePlanner.Engine.XRAY,
                        reason = "SING_BOX_STRUCTURAL_REJECTION_XRAY_FALLBACK",
                        singBoxFallbackEligible = false
                    )
                    recordEngineRouteDecision(
                        fallbackPlan,
                        "$testType-XRAY-FALLBACK",
                        fallbackRequestId,
                        isRetry = true,
                        configFingerprint = routeDecision.fingerprint,
                        compatibilitySource = "STRUCTURAL_SING_BOX_REJECTION"
                    )
                    val fallbackResult = withTimeoutOrNull(timeoutMs) {
                        suspendCancellableCoroutine<XrayTestResult> { continuation ->
                            continuation.invokeOnCancellation {
                                cancelServiceTest(fallbackRequestId, "SINGBOX_STRUCTURAL_FALLBACK_CANCELLED")
                            }
                            startTestWithReservedSlot(
                                requestId = fallbackRequestId,
                                shareLink = shareLink,
                                testType = "$testType-XRAY-FALLBACK",
                                isRetry = true,
                                slowThresholdKbps = slowThresholdKbps,
                                coordinationConfigId = coordinationConfigId,
                                coordinationLockKey = coordinationLockKey,
                                diagnosticRunId = diagnosticRunId
                            ) { result ->
                                if (continuation.isActive) continuation.resume(result)
                            }
                        }
                    } ?: XrayTestResult(
                        status = "INCONCLUSIVE",
                        reason = "Xray fallback response timed out after structural sing-box rejection",
                        engine = "xray"
                    )
                    recordEngineTestResult(
                        event = "XRAY_STRUCTURAL_FALLBACK_RESULT",
                        engine = "xray",
                        result = fallbackResult,
                        testType = "$testType-XRAY-FALLBACK",
                        requestId = fallbackRequestId,
                        routePlan = fallbackPlan,
                        configFingerprint = routeDecision.fingerprint
                    )
                    DiagnosticLogger.record(
                        category = "ENGINE",
                        event = "SINGBOX_TO_XRAY_FALLBACK_COMPLETED",
                        level = if (fallbackResult.status == "PASS") "INFO" else "WARN",
                        module = "XrayTestClient",
                        message = fallbackResult.reason.orEmpty(),
                        fields = mapOf(
                            "requestId" to fallbackRequestId,
                            "originalRequestId" to requestId,
                            "configFingerprint" to routeDecision.fingerprint,
                            "fallbackStatus" to fallbackResult.status,
                            "fallbackSpeedKbps" to fallbackResult.downloadSpeedKbps
                        )
                    )
                    return fallbackResult.copy(engine = "xray")
                }
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "SINGBOX_TO_XRAY_FALLBACK_SKIPPED",
                    level = "WARN",
                    module = "XrayTestClient",
                    message = if (activeHealthPending) "Active Health has priority" else "Fallback test slot unavailable",
                    fields = mapOf(
                        "requestId" to requestId,
                        "configFingerprint" to routeDecision.fingerprint,
                        "fallbackEligible" to true
                    )
                )
            }
            return singBoxResult
        }

        Log.i(TAG, "XRAY_RUNNER_ENTERED requestId=$requestId type=$testType routeReason=${routePlan.reason}")
        DiagnosticLogger.record(
            category = "ENGINE",
            event = "XRAY_TEST_DISPATCH_ATTEMPTED",
            level = "INFO",
            module = "XrayTestClient",
            fields = mapOf(
                "requestId" to requestId,
                "testType" to testType,
                "protocol" to routePlan.protocol,
                "inputFormat" to routePlan.format.name,
                "routeReason" to routePlan.reason
            )
        )

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                continuation.invokeOnCancellation {
                    cancelServiceTest(requestId, "CONFIG_TEST_CALLER_CANCELLED")
                }

                startTestWithReservedSlot(
                    requestId = requestId,
                    shareLink = shareLink,
                    testType = testType,
                    isRetry = isRetry,
                    slowThresholdKbps = slowThresholdKbps,
                    coordinationConfigId = coordinationConfigId,
                    coordinationLockKey = coordinationLockKey,
                    diagnosticRunId = diagnosticRunId
                ) { testResult ->

                    if (continuation.isActive) {
                        continuation.resume(testResult)
                    }
                }
            }
        }

        if (result == null) {

            Log.e(
                TAG,
                "Config test response timeout after ${timeoutMs}ms"
            )

            val timeoutResult = XrayTestResult(
                status = "INCONCLUSIVE",
                reason =
                    "Test response timeout after ${timeoutMs}ms; " +
                        "waiting for actual test completion",
                engine = "xray"
            )
            recordEngineTestResult(
                event = "XRAY_AUTOMATED_TEST_RESULT",
                engine = "xray",
                result = timeoutResult,
                testType = testType,
                requestId = requestId,
                routePlan = routePlan,
                configFingerprint = routeDecision.fingerprint
            )
            return timeoutResult
        }

        recordEngineTestResult(
            event = "XRAY_AUTOMATED_TEST_RESULT",
            engine = "xray",
            result = result,
            testType = testType,
            requestId = requestId,
            routePlan = routePlan,
            configFingerprint = routeDecision.fingerprint
        )
        return result.copy(engine = "xray")
    }

    // ---------------------------------------------------------
    // IPv6 capability test execution
    // ---------------------------------------------------------

    /**
     * اجرای تست مستقل IPv6 روی کانفیگ داده‌شده.
     *
     * خروجی‌های مورد انتظار:
     * SUPPORTED
     * UNSUPPORTED
     * INCONCLUSIVE
     * CANCELLED
     *
     * این تست از همان Mutex مشترک استفاده می‌کند؛ بنابراین
     * با تست‌های دیگر هم‌زمان اجرا نمی‌شود.
     *
     * در صورت درخواست Active Health، سرویس می‌تواند این تست
     * را لغو کند. Mutex فقط پس از دریافت نتیجه واقعی سرویس
     * آزاد خواهد شد.
     */
    suspend fun testIpv6DetailedAwait(
        shareLink: String,
        timeoutMs: Long = 75_000L
    ): XrayTestResult {

        if (shareLink.isBlank()) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Config link is empty"
            )
        }

        val ipv6RouteDecision = resolveTestEngineRoute(shareLink)
        val ipv6RoutePlan = ipv6RouteDecision.plan
        if (ipv6RoutePlan == null) {
            recordEngineRouteRejected(ipv6RouteDecision, "IPV6")
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "IPv6 engine route rejected [${ipv6RouteDecision.errorCode}]: ${ipv6RouteDecision.errorMessage}"
            )
        }
        if (activeHealthPending) {

            Log.i(
                TAG,
                "IPV6_TEST_REJECTED " +
                    "reason=ACTIVE_HEALTH_PENDING"
            )

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Active Health has higher priority"
            )
        }

        val requestId = acquireTestSlot(timeoutMs)

        if (requestId == null) {

            Log.w(
                TAG,
                "IPV6_TEST_SLOT_TIMEOUT after ${timeoutMs}ms"
            )

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Another test is still running"
            )
        }

        if (activeHealthPending) {

            Log.i(
                TAG,
                "IPV6_TEST_CANCELLED_BEFORE_START " +
                    "reason=ACTIVE_HEALTH_PENDING"
            )

            releaseTestSlotIfOwned(requestId)

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Preempted by Active Health before start"
            )
        }

        Log.i(
            TAG,
            "IPV6_TEST_SLOT_ACQUIRED " +
                "requestId=$requestId timeout=${timeoutMs}ms"
        )
        recordEngineRouteDecision(ipv6RoutePlan, "IPV6", requestId, isRetry = false, configFingerprint = ipv6RouteDecision.fingerprint, compatibilitySource = ipv6RouteDecision.compatibilitySource)

        if (ipv6RoutePlan.engine == EngineRoutePlanner.Engine.SING_BOX) {
            val runner = SingBoxAutomatedTestRunner(appContext)
            activeSingBoxRunner = runner
            var completed = false
            val measured = try {
                withTimeoutOrNull(timeoutMs) {
                    withContext(Dispatchers.IO) {
                        val configId = ipv6RouteDecision.fingerprint
                            ?: EngineCompatibilityStore.fingerprint(shareLink)
                        ConfigTrafficGate.withRoleAndConfigLocks(
                            context = appContext,
                            configId = configId,
                            owner = "SINGBOX_IPV6_TEST",
                            roleLockKey = configId
                        ) {
                            if (ipv6RoutePlan.format == EngineRoutePlanner.InputFormat.SHARE_LINK) {
                                runner.run(
                                    shareLink = shareLink,
                                    thresholdKbps = 0.0,
                                    timeoutMs = timeoutMs,
                                    ipFamily = "IPV6"
                                )
                            } else {
                                val nativeConfig = buildSingBoxNativeTestConfig(shareLink, ipv6RoutePlan)
                                runner.runNativeConfig(
                                    configJson = nativeConfig,
                                    thresholdKbps = 0.0,
                                    timeoutMs = timeoutMs,
                                    ipFamily = "IPV6"
                                )
                            }
                        }
                    }
                }.also { completed = it != null }
            } catch (error: Exception) {
                val classification = EngineFailureClassifier.classify(error)
                DiagnosticLogger.record(
                    category = "ENGINE",
                    event = "SINGBOX_IPV6_FAILURE_CLASSIFIED",
                    level = "WARN",
                    module = "XrayTestClient",
                    message = classification.evidence,
                    fields = mapOf(
                        "requestId" to requestId,
                        "configFingerprint" to ipv6RouteDecision.fingerprint,
                        "failureKind" to classification.kind.name,
                        "fallbackEligible" to classification.fallbackEligible
                    )
                )
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "sing-box IPv6 test failed [${classification.kind}]: ${error.message.orEmpty()}",
                    engine = "sing-box"
                )
            } finally {
                if (!completed) runner.cancel()
                activeSingBoxRunner = null
                releaseTestSlotIfOwned(requestId)
            }
            val ipv6Result = when {
                measured == null -> XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "sing-box IPv6 test timed out after ${timeoutMs}ms",
                    engine = "sing-box"
                )
                measured.status == "PASS" || measured.status == "SLOW" ->
                    measured.copy(status = "SUPPORTED", engine = "sing-box")
                else -> measured.copy(
                    status = "INCONCLUSIVE",
                    reason = "IPv6 capability was not proven; ${measured.reason.orEmpty()}",
                    engine = "sing-box"
                )
            }
            DiagnosticLogger.record(
                category = "ENGINE",
                event = "SINGBOX_IPV6_TEST_RESULT",
                level = if (ipv6Result.status == "SUPPORTED") "INFO" else "WARN",
                module = "XrayTestClient",
                message = ipv6Result.reason.orEmpty(),
                fields = mapOf(
                    "requestId" to requestId,
                    "configFingerprint" to ipv6RouteDecision.fingerprint,
                    "engine" to "sing-box",
                    "ipFamily" to "IPV6",
                    "status" to ipv6Result.status,
                    "downloadSpeedKbps" to ipv6Result.downloadSpeedKbps,
                    "proxyBytesRead" to ipv6Result.proxyBytesRead
                )
            )
            return ipv6Result
        }

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                continuation.invokeOnCancellation {
                    cancelServiceTest(requestId, "IPV6_TEST_CALLER_CANCELLED")
                }

                startIpv6TestWithReservedSlot(
                    requestId = requestId,
                    shareLink = shareLink
                ) { testResult ->

                    if (continuation.isActive) {
                        continuation.resume(testResult)
                    }
                }
            }
        }

        if (result == null) {

            Log.e(
                TAG,
                "IPV6_TEST_RESPONSE_TIMEOUT requestId=$requestId " +
                    "after ${timeoutMs}ms; waiting for actual service completion"
            )

            /*
             * The slot remains reserved after a caller timeout.
             * The service may still finish and deliver its reply.
             * If the service process dies, ServiceConnection releases
             * this exact reservation and completes it as INCONCLUSIVE.
             */

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason =
                    "IPv6 test response timeout after ${timeoutMs}ms; " +
                        "waiting for actual test completion"
            )
        }

        Log.i(
            TAG,
            "IPV6_TEST_COMPLETED " +
                "requestId=$requestId " +
                "status=${result.status} " +
                "latency=${result.pingMs}ms " +
                "reason=${result.reason}"
        )

        return result
    }

    // ---------------------------------------------------------
    // Active health execution
    // ---------------------------------------------------------

    suspend fun testActiveHealthDetailedAwait(
        timeoutMs: Long = 120_000L,
        slowThresholdKbps: Double = DEFAULT_MINIMUM_SPEED_KBPS,
        configId: String? = null
    ): XrayTestResult {

        if (configId.isNullOrBlank()) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Missing config ID; cross-process traffic guard cannot be acquired"
            )
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps < 0.0
        ) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Invalid slow threshold"
            )
        }

        cancelLowerPriorityTestForActiveHealth()

        val requestId = acquireTestSlot(timeoutMs)

        if (requestId == null) {

            Log.w(
                TAG,
                "Active health test could not acquire test slot " +
                    "within ${timeoutMs}ms"
            )

            synchronized(stateLock) {
                activeHealthPending = false
            }

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Another test is still running"
            )
        }

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                continuation.invokeOnCancellation {
                    cancelServiceTest(
                        requestId,
                        "ACTIVE_HEALTH_CALLER_CANCELLED",
                        allowActiveHealth = true
                    )
                }

                startActiveHealthWithReservedSlot(
                    requestId = requestId,
                    configId = configId,
                    slowThresholdKbps = slowThresholdKbps
                ) { testResult ->

                    if (continuation.isActive) {
                        continuation.resume(testResult)
                    }
                }
            }
        }

        if (result == null) {

            Log.e(
                TAG,
                "Active health response timeout after ${timeoutMs}ms"
            )

            // The request remains registered until a real result or
            // service-process death releases its request-specific slot.

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason =
                    "Active health response timeout; " +
                        "waiting for actual test completion"
            )
        }

        return result
    }

    // ---------------------------------------------------------
    // Active speed execution
    // ---------------------------------------------------------

    suspend fun testActiveSpeedDetailedAwait(
        timeoutMs: Long = 120_000L,
        slowThresholdKbps: Double = DEFAULT_MINIMUM_SPEED_KBPS,
        configId: String? = null
    ): XrayTestResult {

        if (configId.isNullOrBlank()) {
            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Missing config ID; cross-process traffic guard cannot be acquired"
            )
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps < 0.0
        ) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Invalid slow threshold"
            )
        }

        if (activeHealthPending) {

            Log.i(
                TAG,
                "ACTIVE_SPEED_REJECTED " +
                    "reason=ACTIVE_HEALTH_PENDING"
            )

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Active Health has higher priority"
            )
        }

        val requestId = acquireTestSlot(timeoutMs)

        if (requestId == null) {

            Log.w(
                TAG,
                "Active speed test could not acquire test slot " +
                    "within ${timeoutMs}ms"
            )

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Another test is still running"
            )
        }

        if (activeHealthPending) {

            Log.i(
                TAG,
                "ACTIVE_SPEED_CANCELLED_BEFORE_START"
            )

            releaseTestSlotIfOwned(requestId)

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Preempted by Active Health"
            )
        }

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                continuation.invokeOnCancellation {
                    cancelServiceTest(requestId, "ACTIVE_SPEED_CALLER_CANCELLED")
                }

                startActiveSpeedWithReservedSlot(
                    requestId = requestId,
                    configId = configId,
                    slowThresholdKbps = slowThresholdKbps
                ) { testResult ->

                    if (continuation.isActive) {
                        continuation.resume(testResult)
                    }
                }
            }
        }

        if (result == null) {

            Log.e(
                TAG,
                "Active speed response timeout after ${timeoutMs}ms"
            )

            // The request remains registered until a real result or
            // service-process death releases its request-specific slot.

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason =
                    "Active speed response timeout; " +
                        "waiting for actual test completion"
            )
        }

        return result
    }

    /**
     * Acquires the process-local slot and transfers ownership to a request.
     * If cancellation wins immediately after lock acquisition, release it.
     */
    private suspend fun acquireTestSlot(timeoutMs: Long): Long? {
        return withTimeoutOrNull(timeoutMs) {
            testSlotMutex.lock()
            var ownershipTransferred = false
            try {
                val requestId = REQUEST_ID_COUNTER.getAndIncrement()
                synchronized(stateLock) {
                    activeSlotRequestId = requestId
                }
                ownershipTransferred = true
                requestId
            } finally {
                if (!ownershipTransferred) testSlotMutex.unlock()
            }
        }
    }

    // ---------------------------------------------------------
    // Request registration and recovery
    // ---------------------------------------------------------

    /**
     * Asks the remote Xray worker to stop only the request that still owns
     * this client's test slot. The slot is released by the real completion
     * reply or service-disconnect callback, never optimistically here.
     */
    private fun cancelActiveTestForVpnStart(reason: String) {
        val runner = activeSingBoxRunner
        val requestId = synchronized(stateLock) { activeSlotRequestId }
        DiagnosticLogger.record(category = "SCHEDULER", event = "TEST_CLIENT_PREEMPT_REQUESTED",
            level = "WARN", module = "XrayTestClient", message = reason,
            fields = mapOf("requestId" to requestId, "testType" to activeTestType,
                "singBoxRunnerPresent" to (runner != null)))
        if (runner != null) runner.cancel(reason)
        else if (requestId != null) cancelServiceTest(requestId, reason, allowActiveHealth = true)
    }

    private fun cancelServiceTest(
        requestId: Long,
        reason: String,
        allowActiveHealth: Boolean = false
    ) {
        val messenger = synchronized(stateLock) {
            if (
                activeSlotRequestId != requestId ||
                activeRequestId != requestId ||
                (
                    !allowActiveHealth &&
                        (activeTestType == "ACTIVE_HEALTH" || activeTestType == "ACTIVE")
                    )
            ) {
                null
            } else {
                serviceMessenger
            }
        } ?: return

        try {
            val message = Message.obtain(
                null,
                XrayTestService.MSG_CANCEL_TEST
            )
            if (allowActiveHealth) {
                message.data = Bundle().apply {
                    putBoolean(XrayTestService.EXTRA_FORCE_CANCEL_ACTIVE, true)
                }
            }
            messenger.send(message)
            Log.w(
                TAG,
                "REMOTE_TEST_CANCEL_REQUESTED requestId=$requestId " +
                    "reason=$reason forceActive=$allowActiveHealth"
            )
            DiagnosticLogger.record(
                category = "SCHEDULER", event = "REMOTE_TEST_CANCEL_REQUESTED",
                level = "WARN", module = "XrayTestClient", message = reason,
                fields = mapOf("requestId" to requestId, "forceActive" to allowActiveHealth)
            )
        } catch (error: Exception) {
            Log.e(TAG, "REMOTE_TEST_CANCEL_FAILED requestId=$requestId reason=$reason", error)
        }
    }

    private fun registerPendingTest(
        requestId: Long,
        testType: String,
        callback: (XrayTestResult) -> Unit,
        rejectIfActiveHealthPending: Boolean
    ): Boolean {

        return synchronized(stateLock) {

            if (
                activeSlotRequestId != requestId ||
                (
                    rejectIfActiveHealthPending &&
                        activeHealthPending
                    )
            ) {
                false
            } else {

                testCallback = callback
                activeTestType = testType
                activeRequestId = requestId
                activeTestReplyMessenger =
                    createTestReplyMessenger(requestId)

                if (testType == "ACTIVE_HEALTH") {
                    activeHealthOwnsSlot = true
                }

                Log.d(
                    TAG,
                    "TEST_REQUEST_REGISTERED " +
                        "requestId=$requestId type=$testType"
                )
                DiagnosticLogger.record(
                    category = "TEST", event = "TEST_CLIENT_REQUEST_REGISTERED",
                    module = "XrayTestClient",
                    fields = mapOf("requestId" to requestId, "testType" to testType)
                )

                true
            }
        }
    }

    /**
     * Releases only the slot belonging to requestId.
     * A delayed reply or failure from an older test cannot unlock
     * a newer request's Mutex.
     */
    private fun releaseTestSlotIfOwned(
        requestId: Long
    ): Boolean {

        val released = synchronized(stateLock) {

            if (activeSlotRequestId != requestId) {
                false
            } else {

                val wasActiveHealth =
                    activeTestType == "ACTIVE_HEALTH" ||
                        activeHealthOwnsSlot

                activeSlotRequestId = null

                if (activeRequestId == requestId) {
                    activeRequestId = null
                    activeTestReplyMessenger = null
                    testCallback = null
                    activeTestType = null
                }

                if (wasActiveHealth) {
                    activeHealthOwnsSlot = false
                    activeHealthPending = false
                }

                true
            }
        }

        if (released) {

            try {
                testSlotMutex.unlock()
            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "Failed to unlock test slot requestId=$requestId",
                    e
                )
                return false
            }

            Log.d(
                TAG,
                "TEST_SLOT_RELEASED requestId=$requestId"
            )
        }

        return released
    }

    private fun releaseReservedSlot(
        requestId: Long,
        callback: (XrayTestResult) -> Unit,
        result: XrayTestResult
    ) {

        if (!releaseTestSlotIfOwned(requestId)) {
            Log.w(
                TAG,
                "Reserved slot already released requestId=$requestId"
            )
            return
        }

        invokeResultCallback(callback, result)
    }

    private fun deliverTestResult(
        requestId: Long,
        result: XrayTestResult
    ) {

        val callback = synchronized(stateLock) {

            if (
                activeRequestId != requestId ||
                activeSlotRequestId != requestId
            ) {
                null
            } else {
                testCallback
            }
        }

        if (callback == null) {

            Log.w(
                TAG,
                "Ignoring stale/unmatched test result: " +
                    "requestId=$requestId status=${result.status}"
            )

            return
        }

        if (!releaseTestSlotIfOwned(requestId)) {

            Log.w(
                TAG,
                "Ignoring test result after slot ownership changed: " +
                    "requestId=$requestId status=${result.status}"
            )

            return
        }

        Log.d(
            TAG,
            "Test result accepted requestId=$requestId " +
                "status=${result.status}"
        )
        DiagnosticLogger.record(
            category = "TEST", event = "TEST_CLIENT_RESULT_ACCEPTED",
            level = when (result.status) {
                "FAIL" -> "ERROR"
                "SLOW", "INCONCLUSIVE", "CANCELLED" -> "WARN"
                else -> "INFO"
            },
            module = "XrayTestClient", message = result.reason.orEmpty(),
            fields = mapOf(
                "requestId" to requestId,
                "status" to result.status,
                "downloadSpeedKbps" to result.downloadSpeedKbps,
                "directSpeedKbps" to result.directSpeedKbps,
                "directHealthy" to result.directHealthy,
                "target1SpeedKbps" to result.target1SpeedKbps,
                "target2SpeedKbps" to result.target2SpeedKbps,
                "successfulTarget" to result.successfulDownloadTarget,
                "bestMeasuredTarget" to result.bestMeasuredTarget,
                "proxyBytesRead" to result.proxyBytesRead,
                "thresholdKbps" to result.slowThresholdKbps
            )
        )

        invokeResultCallback(callback, result)
    }

    private fun failPendingTestForServiceLoss(
        reason: String
    ) {

        val pending = synchronized(stateLock) {

            val requestId = activeSlotRequestId
                ?: return@synchronized null

            val callback = if (activeRequestId == requestId) {
                testCallback
            } else {
                null
            }

            requestId to callback
        } ?: return

        val requestId = pending.first
        val callback = pending.second

        if (!releaseTestSlotIfOwned(requestId)) {
            return
        }

        Log.e(
            TAG,
            "TEST_ABORTED_SERVICE_LOSS " +
                "requestId=$requestId reason=$reason"
        )
        DiagnosticLogger.record(
            category = "TEST", event = "TEST_ABORTED_SERVICE_LOSS",
            level = "ERROR", module = "XrayTestClient", message = reason,
            fields = mapOf("requestId" to requestId)
        )

        if (callback != null) {
            invokeResultCallback(
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = reason
                )
            )
        }
    }

    private fun invokeResultCallback(
        callback: (XrayTestResult) -> Unit,
        result: XrayTestResult
    ) {

        try {
            callback.invoke(result)
        } catch (e: Exception) {
            Log.e(
                TAG,
                "Test result callback failed",
                e
            )
        }
    }

    // ---------------------------------------------------------
    // Backward-compatible API
    // ---------------------------------------------------------

    fun testConfig(
        shareLink: String,
        callback: (Boolean, String) -> Unit
    ) {

        CoroutineScope(Dispatchers.Main).launch {

            val result = testConfigDetailedAwait(
                shareLink = shareLink
            )

            val json = JSONObject().apply {

                put("status", result.status)

                put(
                    "pingMs",
                    result.pingMs ?: JSONObject.NULL
                )

                put(
                    "directSpeedKbps",
                    result.directSpeedKbps ?: JSONObject.NULL
                )

                put(
                    "downloadSpeedKbps",
                    result.downloadSpeedKbps ?: JSONObject.NULL
                )

                put(
                    "reason",
                    result.reason ?: JSONObject.NULL
                )

                put(
                    "target1SpeedKbps",
                    result.target1SpeedKbps ?: JSONObject.NULL
                )

                put(
                    "target2SpeedKbps",
                    result.target2SpeedKbps ?: JSONObject.NULL
                )

                put(
                    "successfulDownloadTarget",
                    result.successfulDownloadTarget ?: JSONObject.NULL
                )

                put(
                    "directHealthy",
                    result.directHealthy ?: JSONObject.NULL
                )

                put(
                    "slowThresholdKbps",
                    result.slowThresholdKbps ?: JSONObject.NULL
                )

                put(
                    "target1TtfbMs",
                    result.target1TtfbMs ?: JSONObject.NULL
                )

                put(
                    "target2TtfbMs",
                    result.target2TtfbMs ?: JSONObject.NULL
                )

                put(
                    "directTtfbMs",
                    result.directTtfbMs ?: JSONObject.NULL
                )

                put(
                    "target1TransferElapsedMs",
                    result.target1TransferElapsedMs ?: JSONObject.NULL
                )

                put(
                    "target2TransferElapsedMs",
                    result.target2TransferElapsedMs ?: JSONObject.NULL
                )

                put(
                    "directTransferElapsedMs",
                    result.directTransferElapsedMs ?: JSONObject.NULL
                )
            }

            callback(
                result.isPassed,
                json.toString()
            )
        }
    }

    // ---------------------------------------------------------
    // Disconnect
    // ---------------------------------------------------------

    /**
     * Cancels a remote test and waits for its request-specific completion
     * before unbinding. Background workers use this from NonCancellable
     * cleanup so a foreground recovery cannot race the previous Xray thread.
     */
    suspend fun disconnectAndAwaitIdle(timeoutMs: Long = 10_000L) {
        val requestId = synchronized(stateLock) { activeSlotRequestId }
        requestId?.let {
            cancelServiceTest(it, "DISCONNECT_AND_WAIT", allowActiveHealth = true)
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (
            synchronized(stateLock) { activeSlotRequestId != null } &&
            System.currentTimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(50L)
        }

        if (synchronized(stateLock) { activeSlotRequestId != null }) {
            Log.w(TAG, "DISCONNECT_WAIT_TIMEOUT request still owned; forcing service disconnect")
        }
        disconnect()
    }

    fun disconnect() {

        val pendingRequestId = synchronized(stateLock) {
            activeSlotRequestId
        }
        pendingRequestId?.let {
            cancelServiceTest(it, "CLIENT_DISCONNECT", allowActiveHealth = true)
        }

        val shouldUnbind = synchronized(stateLock) {

            val wasBound = isBound

            isBound = false
            bindingInProgress = false

            wasBound
        }

        if (shouldUnbind) {

            try {
                appContext.unbindService(connection)
            } catch (e: Exception) {
                Log.e(TAG, "Unbind failed", e)
            }
        }

        serviceMessenger = null
        serviceReady = false

        failPendingTestForServiceLoss(
            "Test client disconnected"
        )

        notifyReadiness(false)

        ProcessTestGate.unregisterCancellationHandler(this)
        Log.d(TAG, "Test client disconnected")
    }

    // ---------------------------------------------------------
    // JSON helpers
    // ---------------------------------------------------------

    private fun JSONObject.optNullableLong(
        key: String
    ): Long? {

        if (!has(key) || isNull(key)) {
            return null
        }

        return optLong(key)
    }

    private fun JSONObject.optNullableDouble(
        key: String
    ): Double? {

        if (!has(key) || isNull(key)) {
            return null
        }

        return optDouble(key).takeIf {
            it.isFinite()
        }
    }

    private fun JSONObject.optNullableString(
        key: String
    ): String? {

        if (!has(key) || isNull(key)) {
            return null
        }

        return optString(key).takeIf {
            it.isNotBlank()
        }
    }

    private fun JSONObject.optNullableBoolean(
        key: String
    ): Boolean? {

        if (!has(key) || isNull(key)) {
            return null
        }

        return optBoolean(key)
    }

    companion object {

        private val REQUEST_ID_COUNTER =
            java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

        private const val EXTRA_CLIENT_REQUEST_ID = "client_request_id"
        private const val TAG = "XrayTestClient"

        private const val DEFAULT_MINIMUM_SPEED_KBPS = TestSpeedPolicy.MINIMUM_ACCEPTABLE_KBPS

        const val EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS =
            "minimum_acceptable_speed_kbps"
    }
}
