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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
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
    val directHealthy: Boolean? = null,
    val slowThresholdKbps: Double? = null,
    val target1TtfbMs: Long? = null,
    val target2TtfbMs: Long? = null,
    val directTtfbMs: Long? = null,
    val target1TransferElapsedMs: Long? = null,
    val target2TransferElapsedMs: Long? = null,
    val directTransferElapsedMs: Long? = null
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
        get() = (isPassed || isSlow) &&
            downloadSpeedKbps != null &&
            downloadSpeedKbps.isFinite() &&
            downloadSpeedKbps >= 0.0
}

class XrayTestClient(
    context: Context,
    private val onResult: (Boolean) -> Unit
) {

    private val appContext = context.applicationContext
    private val stateLock = Any()

    // ---------------------------------------------------------
    // Test slot management
    // ---------------------------------------------------------

    private val testSlotMutex = Mutex()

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
                                    )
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
                                ) ?: "Invalid test result"
                            )
                        }

                        Log.d(
                            TAG,
                            "Test result: " +
                                "status=${result.status}, " +
                                "ping=${result.pingMs}, " +
                                "direct=${result.directSpeedKbps}, " +
                                "directHealthy=${result.directHealthy}, " +
                                "download=${result.downloadSpeedKbps}, " +
                                "target1=${result.target1SpeedKbps}, " +
                                "target2=${result.target2SpeedKbps}, " +
                                "successfulTarget=${result.successfulDownloadTarget}, " +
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

                        deliverTestResult(result)
                    }
                }
            }
        }
    )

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

            notifyReadiness(false)

            // قفل تست عمداً آزاد نمی‌شود.
        }

        override fun onBindingDied(name: ComponentName?) {

            Log.e(TAG, "Test service binding died")

            serviceMessenger = null
            serviceReady = false

            unbindAfterBindingFailure()

            notifyReadiness(false)
        }

        override fun onNullBinding(name: ComponentName?) {

            Log.e(TAG, "Test service returned null binding")

            serviceMessenger = null
            serviceReady = false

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
                Context.BIND_AUTO_CREATE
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

        if (ready == null) {

            Log.e(
                TAG,
                "Test service connection timeout after ${timeoutMs}ms"
            )

            return false
        }

        return ready
    }

    // ---------------------------------------------------------
    // Config test request
    // ---------------------------------------------------------

    private fun startTestWithReservedSlot(
        shareLink: String,
        testType: String,
        isRetry: Boolean,
        slowThresholdKbps: Double,
        callback: (XrayTestResult) -> Unit
    ) {

        if (shareLink.isBlank()) {

            releaseReservedSlot(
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
            slowThresholdKbps <= 0.0
        ) {

            releaseReservedSlot(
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
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        synchronized(stateLock) {

            if (activeHealthPending) {

                releaseReservedSlot(
                    callback,
                    XrayTestResult(
                        status = "CANCELLED",
                        reason = "Preempted by Active Health"
                    )
                )

                return
            }

            testCallback = callback
            activeTestType = testType.uppercase()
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

                putString(
                    XrayTestService.EXTRA_TEST_TYPE,
                    testType
                )

                putBoolean(
                    XrayTestService.EXTRA_IS_RETRY,
                    isRetry
                )

                putDouble(
                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                    slowThresholdKbps
                )
            }

            message.replyTo = replyMessenger

            messenger.send(message)

            Log.d(
                TAG,
                "Config sent: " +
                    "type=$testType " +
                    "retry=$isRetry " +
                    "slowThreshold=$slowThresholdKbps"
            )

        } catch (e: Exception) {

            Log.e(TAG, "Config send failed", e)

            deliverTestResult(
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
        shareLink: String,
        callback: (XrayTestResult) -> Unit
    ) {

        if (shareLink.isBlank()) {

            releaseReservedSlot(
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
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        synchronized(stateLock) {

            if (activeHealthPending) {

                releaseReservedSlot(
                    callback,
                    XrayTestResult(
                        status = "CANCELLED",
                        reason = "Preempted by Active Health"
                    )
                )

                return
            }

            testCallback = callback
            activeTestType = "IPV6"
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

            message.replyTo = replyMessenger

            messenger.send(message)

            Log.i(
                TAG,
                "IPv6 capability test request sent"
            )

        } catch (e: Exception) {

            Log.e(TAG, "IPv6 test request failed", e)

            deliverTestResult(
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
        slowThresholdKbps: Double,
        callback: (XrayTestResult) -> Unit
    ) {

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps <= 0.0
        ) {

            releaseReservedSlot(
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
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        synchronized(stateLock) {
            testCallback = callback
            activeTestType = "ACTIVE_HEALTH"
            activeHealthOwnsSlot = true
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_TEST_ACTIVE_HEALTH
            )

            message.data = Bundle().apply {

                putDouble(
                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                    slowThresholdKbps
                )
            }

            message.replyTo = replyMessenger

            messenger.send(message)

            Log.d(
                TAG,
                "Active health test request sent: " +
                    "slowThreshold=$slowThresholdKbps"
            )

        } catch (e: Exception) {

            Log.e(TAG, "Active health request failed", e)

            deliverTestResult(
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
        slowThresholdKbps: Double,
        callback: (XrayTestResult) -> Unit
    ) {

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps <= 0.0
        ) {

            releaseReservedSlot(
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
                callback,
                XrayTestResult(
                    status = "INCONCLUSIVE",
                    reason = "Test service is not connected"
                )
            )

            return
        }

        synchronized(stateLock) {

            if (activeHealthPending) {

                releaseReservedSlot(
                    callback,
                    XrayTestResult(
                        status = "CANCELLED",
                        reason = "Preempted by Active Health"
                    )
                )

                return
            }

            testCallback = callback
            activeTestType = "ACTIVE_SPEED"
        }

        try {

            val message = Message.obtain(
                null,
                XrayTestService.MSG_TEST_ACTIVE_SPEED
            )

            message.data = Bundle().apply {

                putDouble(
                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,
                    slowThresholdKbps
                )
            }

            message.replyTo = replyMessenger

            messenger.send(message)

            Log.d(
                TAG,
                "Active speed test request sent: " +
                    "slowThreshold=$slowThresholdKbps"
            )

        } catch (e: Exception) {

            Log.e(TAG, "Active speed request failed", e)

            deliverTestResult(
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
                (
                    activeTestType == "STANDBY" ||
                    activeTestType == "GENERAL" ||
                    activeTestType == "ACTIVE_SPEED" ||
                    activeTestType == "IPV6"
                )
            ) {
                activeTestType
            } else {
                null
            }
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

    suspend fun testConfigDetailedAwait(
        shareLink: String,
        timeoutMs: Long = 120_000L,
        testType: String = "GENERAL",
        isRetry: Boolean = false,
        slowThresholdKbps: Double = DEFAULT_MINIMUM_SPEED_KBPS
    ): XrayTestResult {

        if (shareLink.isBlank()) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Config link is empty"
            )
        }

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps <= 0.0
        ) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Invalid slow threshold"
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

        val slotAvailable = withTimeoutOrNull(timeoutMs) {

            testSlotMutex.lock()

            true
        }

        if (slotAvailable != true) {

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

            testSlotMutex.unlock()

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Preempted by Active Health before start"
            )
        }

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                startTestWithReservedSlot(
                    shareLink = shareLink,
                    testType = testType,
                    isRetry = isRetry,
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
                "Config test response timeout after ${timeoutMs}ms"
            )

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason =
                    "Test response timeout after ${timeoutMs}ms; " +
                        "waiting for actual test completion"
            )
        }

        return result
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

        val slotAvailable = withTimeoutOrNull(timeoutMs) {

            testSlotMutex.lock()

            true
        }

        if (slotAvailable != true) {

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

            testSlotMutex.unlock()

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Preempted by Active Health before start"
            )
        }

        Log.i(
            TAG,
            "IPV6_TEST_SLOT_ACQUIRED " +
                "timeout=${timeoutMs}ms"
        )

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                startIpv6TestWithReservedSlot(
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
                "IPV6_TEST_RESPONSE_TIMEOUT after ${timeoutMs}ms; " +
                    "waiting for actual service completion"
            )

            /*
             * Mutex عمداً آزاد نمی‌شود.
             *
             * نتیجه واقعی سرویس ممکن است بعد از Timeout برسد.
             * callback همچنان ثبت شده و deliverTestResult بعداً
             * جایگاه را آزاد خواهد کرد.
             *
             * اگر Active Health درخواست شود، سرویس تست IPv6 را
             * لغو می‌کند و نتیجه CANCELLED واقعی برمی‌گرداند.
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
        timeoutMs: Long = 45_000L,
        slowThresholdKbps: Double = DEFAULT_MINIMUM_SPEED_KBPS
    ): XrayTestResult {

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps <= 0.0
        ) {

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason = "Invalid slow threshold"
            )
        }

        cancelLowerPriorityTestForActiveHealth()

        val slotAvailable = withTimeoutOrNull(timeoutMs) {

            testSlotMutex.lock()

            true
        }

        if (slotAvailable != true) {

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

        activeHealthOwnsSlot = true

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                startActiveHealthWithReservedSlot(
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

            // activeHealthPending و Mutex عمداً حفظ می‌شوند.
            // فقط deliverTestResult پس از نتیجه واقعی آن‌ها را آزاد می‌کند.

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
        slowThresholdKbps: Double = DEFAULT_MINIMUM_SPEED_KBPS
    ): XrayTestResult {

        if (
            !slowThresholdKbps.isFinite() ||
            slowThresholdKbps <= 0.0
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

        val slotAvailable = withTimeoutOrNull(timeoutMs) {

            testSlotMutex.lock()

            true
        }

        if (slotAvailable != true) {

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

            testSlotMutex.unlock()

            return XrayTestResult(
                status = "CANCELLED",
                reason = "Preempted by Active Health"
            )
        }

        val result = withTimeoutOrNull(timeoutMs) {

            suspendCancellableCoroutine<XrayTestResult> { continuation ->

                startActiveSpeedWithReservedSlot(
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

            // Mutex عمداً آزاد نمی‌شود.
            // فقط دریافت نتیجه واقعی Worker باعث آزادسازی آن خواهد شد.

            return XrayTestResult(
                status = "INCONCLUSIVE",
                reason =
                    "Active speed response timeout; " +
                        "waiting for actual test completion"
            )
        }

        return result
    }

    // ---------------------------------------------------------
    // Release reserved slot
    // ---------------------------------------------------------

    private fun releaseReservedSlot(
        callback: (XrayTestResult) -> Unit,
        result: XrayTestResult
    ) {

        synchronized(stateLock) {

            activeTestType = null
            testCallback = null

            if (activeHealthOwnsSlot) {
                activeHealthOwnsSlot = false
                activeHealthPending = false
            }
        }

        testSlotMutex.unlock()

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
    // Deliver test result
    // ---------------------------------------------------------

    private fun deliverTestResult(result: XrayTestResult) {

        val callback: ((XrayTestResult) -> Unit)?
        val wasActiveHealth: Boolean

        synchronized(stateLock) {

            callback = testCallback
            wasActiveHealth = activeTestType == "ACTIVE_HEALTH"

            testCallback = null
            activeTestType = null

            if (wasActiveHealth) {
                activeHealthOwnsSlot = false
                activeHealthPending = false
            }
        }

        if (callback == null) {

            Log.w(
                TAG,
                "Test result received without pending callback: " +
                    result.status
            )

            return
        }

        Log.d(
            TAG,
            "Releasing test slot after actual result: ${result.status}"
        )

        testSlotMutex.unlock()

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

    fun disconnect() {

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

        notifyReadiness(false)

        // قطع اتصال Client باعث آزادشدن Mutex نمی‌شود.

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

        private const val TAG = "XrayTestClient"

        private const val DEFAULT_MINIMUM_SPEED_KBPS = 125.0

        const val EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS =
            "minimum_acceptable_speed_kbps"
    }
}
