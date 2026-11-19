from pathlib import Path
from datetime import datetime
import re
import sys

ROOT = Path(__file__).resolve().parent
CLIENT_PATH = ROOT / "app/src/main/java/com/goatvpn/app/XrayTestClient.kt"
SERVICE_PATH = ROOT / "app/src/main/java/com/goatvpn/app/XrayTestService.kt"


def replace_once(source: str, old: str, new: str, label: str, expected: int = 1) -> str:
    count = source.count(old)
    if count != expected:
        raise RuntimeError(
            f"{label}: expected {expected} match(es), found {count}. "
            "No files have been changed."
        )
    return source.replace(old, new, expected)


def replace_regex(source: str, pattern: str, replacement, label: str, expected: int) -> str:
    updated, count = re.subn(pattern, replacement, source, flags=re.MULTILINE | re.DOTALL)
    if count != expected:
        raise RuntimeError(
            f"{label}: expected {expected} match(es), found {count}. "
            "No files have been changed."
        )
    return updated


def main() -> int:
    if not CLIENT_PATH.is_file() or not SERVICE_PATH.is_file():
        print("Run this script from the GoatVPN project root.")
        print(f"Missing: {CLIENT_PATH if not CLIENT_PATH.is_file() else SERVICE_PATH}")
        return 2

    client = CLIENT_PATH.read_text(encoding="utf-8")
    service = SERVICE_PATH.read_text(encoding="utf-8")

    # ---------------------------------------------------------
    # XrayTestClient.kt
    # ---------------------------------------------------------

    client = replace_once(
        client,
        "import org.json.JSONObject\n",
        "import org.json.JSONObject\nimport java.util.concurrent.atomic.AtomicLong\n",
        "Client AtomicLong import",
    )

    client = replace_once(
        client,
        "    private var activeTestType: String? = null\n",
        "    private var activeTestType: String? = null\n\n"
        "    // Request identity protects a newly acquired slot from stale replies.\n"
        "    private var activeRequestId: Long? = null\n"
        "    private var activeSlotRequestId: Long? = null\n",
        "Client request state fields",
    )

    client = replace_once(
        client,
        "                    XrayTestService.MSG_TEST_RESULT -> {\n\n"
        "                        val resultText = msg.data.getString(\n",
        "                    XrayTestService.MSG_TEST_RESULT -> {\n\n"
        "                        val requestId = msg.data.getLong(\n"
        "                            XrayTestService.EXTRA_REQUEST_ID,\n"
        "                            -1L\n"
        "                        )\n\n"
        "                        if (requestId <= 0L) {\n"
        "                            Log.e(TAG, \"Ignoring test result without a valid request ID\")\n"
        "                            return\n"
        "                        }\n\n"
        "                        val resultText = msg.data.getString(\n",
        "Client result request ID parsing",
    )

    client = replace_once(
        client,
        "                        deliverTestResult(result)\n",
        "                        deliverTestResult(requestId, result)\n",
        "Client result delivery request ID",
    )

    client = replace_once(
        client,
        "        override fun onServiceDisconnected(name: ComponentName?) {\n\n"
        "            Log.e(TAG, \"Test service disconnected\")\n\n"
        "            serviceMessenger = null\n"
        "            serviceReady = false\n\n"
        "            notifyReadiness(false)\n\n"
        "            // قفل تست عمداً آزاد نمی‌شود.\n"
        "        }\n",
        "        override fun onServiceDisconnected(name: ComponentName?) {\n\n"
        "            Log.e(TAG, \"Test service disconnected\")\n\n"
        "            serviceMessenger = null\n"
        "            serviceReady = false\n\n"
        "            failPendingTestForServiceLoss(\"Test service process disconnected\")\n"
        "            notifyReadiness(false)\n"
        "        }\n",
        "Client service-disconnected handling",
    )

    client = replace_once(
        client,
        "        override fun onBindingDied(name: ComponentName?) {\n\n"
        "            Log.e(TAG, \"Test service binding died\")\n\n"
        "            serviceMessenger = null\n"
        "            serviceReady = false\n\n"
        "            unbindAfterBindingFailure()\n\n"
        "            notifyReadiness(false)\n"
        "        }\n",
        "        override fun onBindingDied(name: ComponentName?) {\n\n"
        "            Log.e(TAG, \"Test service binding died\")\n\n"
        "            serviceMessenger = null\n"
        "            serviceReady = false\n\n"
        "            failPendingTestForServiceLoss(\"Test service binding died\")\n"
        "            unbindAfterBindingFailure()\n"
        "            notifyReadiness(false)\n"
        "        }\n",
        "Client binding-died handling",
    )

    client = replace_once(
        client,
        "        override fun onNullBinding(name: ComponentName?) {\n\n"
        "            Log.e(TAG, \"Test service returned null binding\")\n\n"
        "            serviceMessenger = null\n"
        "            serviceReady = false\n\n"
        "            unbindAfterBindingFailure()\n\n"
        "            notifyReadiness(false)\n"
        "        }\n",
        "        override fun onNullBinding(name: ComponentName?) {\n\n"
        "            Log.e(TAG, \"Test service returned null binding\")\n\n"
        "            serviceMessenger = null\n"
        "            serviceReady = false\n\n"
        "            failPendingTestForServiceLoss(\"Test service returned null binding\")\n"
        "            unbindAfterBindingFailure()\n"
        "            notifyReadiness(false)\n"
        "        }\n",
        "Client null-binding handling",
    )

    client = replace_once(
        client,
        "    private fun handleConnectionFailure() {\n\n"
        "        serviceMessenger = null\n"
        "        serviceReady = false\n\n"
        "        unbindAfterBindingFailure()\n\n"
        "        notifyReadiness(false)\n"
        "    }\n",
        "    private fun handleConnectionFailure() {\n\n"
        "        serviceMessenger = null\n"
        "        serviceReady = false\n\n"
        "        failPendingTestForServiceLoss(\"Test service connection failed\")\n"
        "        unbindAfterBindingFailure()\n"
        "        notifyReadiness(false)\n"
        "    }\n\n"
        "    /**\n"
        "     * Completes the in-flight request when the remote service process dies.\n"
        "     * The request ID makes the release idempotent and prevents an old\n"
        "     * callback from unlocking a newer test.\n"
        "     */\n"
        "    private fun failPendingTestForServiceLoss(reason: String) {\n\n"
        "        val requestId = synchronized(stateLock) {\n"
        "            activeSlotRequestId\n"
        "        } ?: return\n\n"
        "        val callback = synchronized(stateLock) {\n"
        "            if (activeSlotRequestId == requestId && activeRequestId == requestId) {\n"
        "                testCallback\n"
        "            } else {\n"
        "                null\n"
        "            }\n"
        "        }\n\n"
        "        if (!releaseTestSlotIfOwned(requestId)) {\n"
        "            return\n"
        "        }\n\n"
        "        Log.e(\n"
        "            TAG,\n"
        "            \"TEST_ABORTED_SERVICE_LOSS requestId=$requestId reason=$reason\"\n"
        "        )\n\n"
        "        try {\n"
        "            callback?.invoke(\n"
        "                XrayTestResult(\n"
        "                    status = \"INCONCLUSIVE\",\n"
        "                    reason = reason\n"
        "                )\n"
        "            )\n"
        "        } catch (e: Exception) {\n"
        "            Log.e(TAG, \"Service-loss callback failed\", e)\n"
        "        }\n"
        "    }\n",
        "Client connection-failure recovery",
    )

    # Add a request ID parameter to each reserved-slot start method.
    client = replace_once(
        client,
        "    private fun startTestWithReservedSlot(\n        shareLink: String,",
        "    private fun startTestWithReservedSlot(\n        requestId: Long,\n        shareLink: String,",
        "Client config start signature",
    )
    client = replace_once(
        client,
        "    private fun startIpv6TestWithReservedSlot(\n        shareLink: String,",
        "    private fun startIpv6TestWithReservedSlot(\n        requestId: Long,\n        shareLink: String,",
        "Client IPv6 start signature",
    )
    client = replace_once(
        client,
        "    private fun startActiveHealthWithReservedSlot(\n        slowThresholdKbps: Double,",
        "    private fun startActiveHealthWithReservedSlot(\n        requestId: Long,\n        slowThresholdKbps: Double,",
        "Client Active Health start signature",
    )
    client = replace_once(
        client,
        "    private fun startActiveSpeedWithReservedSlot(\n        slowThresholdKbps: Double,",
        "    private fun startActiveSpeedWithReservedSlot(\n        requestId: Long,\n        slowThresholdKbps: Double,",
        "Client Active Speed start signature",
    )

    # Turn each successful Mutex acquisition into a uniquely identified reservation.
    client = replace_once(
        client,
        "val slotAvailable = withTimeoutOrNull(timeoutMs) {\n\n"
        "            testSlotMutex.lock()\n\n"
        "            true\n"
        "        }",
        "val requestId = withTimeoutOrNull(timeoutMs) {\n\n"
        "            testSlotMutex.lock()\n\n"
        "            val acquiredRequestId = REQUEST_ID_COUNTER.getAndIncrement()\n"
        "            synchronized(stateLock) {\n"
        "                activeSlotRequestId = acquiredRequestId\n"
        "            }\n\n"
        "            acquiredRequestId\n"
        "        }",
        "Client request-slot acquisition",
        expected=4,
    )
    client = replace_once(
        client,
        "if (slotAvailable != true)",
        "if (requestId == null)",
        "Client slot-acquisition timeout checks",
        expected=4,
    )

    # These three branches release a low-priority reservation before sending it.
    client = replace_once(
        client,
        "            testSlotMutex.unlock()",
        "            releaseTestSlotIfOwned(requestId)",
        "Client early preemption unlocks",
        expected=3,
    )

    client = replace_once(
        client,
        "        activeHealthOwnsSlot = true\n",
        "        synchronized(stateLock) {\n            activeHealthOwnsSlot = true\n        }\n",
        "Client Active Health reservation state synchronization",
    )

    # Pass the reservation ID into the four start methods.
    client = replace_once(
        client,
        "                startTestWithReservedSlot(\n                    shareLink = shareLink,",
        "                startTestWithReservedSlot(\n"
        "                    requestId = requestId,\n"
        "                    shareLink = shareLink,",
        "Client config start invocation",
    )
    client = replace_once(
        client,
        "                startIpv6TestWithReservedSlot(\n                    shareLink = shareLink",
        "                startIpv6TestWithReservedSlot(\n"
        "                    requestId = requestId,\n"
        "                    shareLink = shareLink",
        "Client IPv6 start invocation",
    )
    client = replace_once(
        client,
        "                startActiveHealthWithReservedSlot(\n"
        "                    slowThresholdKbps = slowThresholdKbps",
        "                startActiveHealthWithReservedSlot(\n"
        "                    requestId = requestId,\n"
        "                    slowThresholdKbps = slowThresholdKbps",
        "Client Active Health start invocation",
    )
    client = replace_once(
        client,
        "                startActiveSpeedWithReservedSlot(\n"
        "                    slowThresholdKbps = slowThresholdKbps",
        "                startActiveSpeedWithReservedSlot(\n"
        "                    requestId = requestId,\n"
        "                    slowThresholdKbps = slowThresholdKbps",
        "Client Active Speed start invocation",
    )

    # Every reserved-slot early return must carry its own request ID.
    client = replace_regex(
        client,
        r"(?m)^([ ]{12,})releaseReservedSlot\(\n\1    callback,",
        lambda m: f"{m.group(1)}releaseReservedSlot(\n{m.group(1)}    requestId,\n{m.group(1)}    callback,",
        "Client reserved-slot call sites",
        expected=15,
    )

    # Register callbacks only while this exact reservation is still current.
    old_config_registration = (
        "        synchronized(stateLock) {\n\n"
        "            if (activeHealthPending) {\n\n"
        "                releaseReservedSlot(\n"
        "                    requestId,\n"
        "                    callback,\n"
        "                    XrayTestResult(\n"
        "                        status = \"CANCELLED\",\n"
        "                        reason = \"Preempted by pending Active Health\"\n"
        "                    )\n"
        "                )\n\n"
        "                return\n"
        "            }\n\n"
        "            testCallback = callback\n"
        "            activeTestType = testType.uppercase()\n"
        "        }\n"
    )
    new_config_registration = (
        "        val registered = synchronized(stateLock) {\n"
        "            if (activeSlotRequestId != requestId || activeHealthPending) {\n"
        "                false\n"
        "            } else {\n"
        "                testCallback = callback\n"
        "                activeTestType = testType.uppercase()\n"
        "                activeRequestId = requestId\n"
        "                true\n"
        "            }\n"
        "        }\n\n"
        "        if (!registered) {\n"
        "            val preempted = activeHealthPending\n"
        "            releaseReservedSlot(\n"
        "                requestId,\n"
        "                callback,\n"
        "                XrayTestResult(\n"
        "                    status = if (preempted) \"CANCELLED\" else \"INCONCLUSIVE\",\n"
        "                    reason = if (preempted) {\n"
        "                        \"Preempted by pending Active Health\"\n"
        "                    } else {\n"
        "                        \"Test slot was released before request registration\"\n"
        "                    }\n"
        "                )\n"
        "            )\n"
        "            return\n"
        "        }\n"
    )
    client = replace_once(
        client, old_config_registration, new_config_registration,
        "Client config callback registration"
    )

    old_ipv6_registration = (
        "        synchronized(stateLock) {\n\n"
        "            if (activeHealthPending) {\n\n"
        "                releaseReservedSlot(\n"
        "                    requestId,\n"
        "                    callback,\n"
        "                    XrayTestResult(\n"
        "                        status = \"CANCELLED\",\n"
        "                        reason = \"Preempted by pending Active Health\"\n"
        "                    )\n"
        "                )\n\n"
        "                return\n"
        "            }\n\n"
        "            testCallback = callback\n"
        "            activeTestType = \"IPV6\"\n"
        "        }\n"
    )
    new_ipv6_registration = (
        "        val registered = synchronized(stateLock) {\n"
        "            if (activeSlotRequestId != requestId || activeHealthPending) {\n"
        "                false\n"
        "            } else {\n"
        "                testCallback = callback\n"
        "                activeTestType = \"IPV6\"\n"
        "                activeRequestId = requestId\n"
        "                true\n"
        "            }\n"
        "        }\n\n"
        "        if (!registered) {\n"
        "            val preempted = activeHealthPending\n"
        "            releaseReservedSlot(\n"
        "                requestId,\n"
        "                callback,\n"
        "                XrayTestResult(\n"
        "                    status = if (preempted) \"CANCELLED\" else \"INCONCLUSIVE\",\n"
        "                    reason = if (preempted) {\n"
        "                        \"Preempted by pending Active Health\"\n"
        "                    } else {\n"
        "                        \"Test slot was released before request registration\"\n"
        "                    }\n"
        "                )\n"
        "            )\n"
        "            return\n"
        "        }\n"
    )
    client = replace_once(
        client, old_ipv6_registration, new_ipv6_registration,
        "Client IPv6 callback registration"
    )

    old_health_registration = (
        "        synchronized(stateLock) {\n"
        "            testCallback = callback\n"
        "            activeTestType = \"ACTIVE_HEALTH\"\n"
        "            activeHealthOwnsSlot = true\n"
        "        }\n"
    )
    new_health_registration = (
        "        val registered = synchronized(stateLock) {\n"
        "            if (activeSlotRequestId != requestId) {\n"
        "                false\n"
        "            } else {\n"
        "                testCallback = callback\n"
        "                activeTestType = \"ACTIVE_HEALTH\"\n"
        "                activeRequestId = requestId\n"
        "                activeHealthOwnsSlot = true\n"
        "                true\n"
        "            }\n"
        "        }\n\n"
        "        if (!registered) {\n"
        "            releaseReservedSlot(\n"
        "                requestId,\n"
        "                callback,\n"
        "                XrayTestResult(\n"
        "                    status = \"INCONCLUSIVE\",\n"
        "                    reason = \"Test slot was released before Active Health registration\"\n"
        "                )\n"
        "            )\n"
        "            return\n"
        "        }\n"
    )
    client = replace_once(
        client, old_health_registration, new_health_registration,
        "Client Active Health callback registration"
    )

    old_speed_registration = (
        "        synchronized(stateLock) {\n\n"
        "            if (activeHealthPending) {\n\n"
        "                releaseReservedSlot(\n"
        "                    requestId,\n"
        "                    callback,\n"
        "                    XrayTestResult(\n"
        "                        status = \"CANCELLED\",\n"
        "                        reason = \"Preempted by Active Health\"\n"
        "                    )\n"
        "                )\n\n"
        "                return\n"
        "            }\n\n"
        "            testCallback = callback\n"
        "            activeTestType = \"ACTIVE_SPEED\"\n"
        "        }\n"
    )
    new_speed_registration = (
        "        val registered = synchronized(stateLock) {\n"
        "            if (activeSlotRequestId != requestId || activeHealthPending) {\n"
        "                false\n"
        "            } else {\n"
        "                testCallback = callback\n"
        "                activeTestType = \"ACTIVE_SPEED\"\n"
        "                activeRequestId = requestId\n"
        "                true\n"
        "            }\n"
        "        }\n\n"
        "        if (!registered) {\n"
        "            val preempted = activeHealthPending\n"
        "            releaseReservedSlot(\n"
        "                requestId,\n"
        "                callback,\n"
        "                XrayTestResult(\n"
        "                    status = if (preempted) \"CANCELLED\" else \"INCONCLUSIVE\",\n"
        "                    reason = if (preempted) {\n"
        "                        \"Preempted by Active Health\"\n"
        "                    } else {\n"
        "                        \"Test slot was released before request registration\"\n"
        "                    }\n"
        "                )\n"
        "            )\n"
        "            return\n"
        "        }\n"
    )
    client = replace_once(
        client, old_speed_registration, new_speed_registration,
        "Client Active Speed callback registration"
    )

    # Send the request ID to the service in every test message.
    client = replace_once(
        client,
        "                putDouble(\n"
        "                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,\n"
        "                    slowThresholdKbps\n"
        "                )",
        "                putDouble(\n"
        "                    EXTRA_MINIMUM_ACCEPTABLE_SPEED_KBPS,\n"
        "                    slowThresholdKbps\n"
        "                )\n\n"
        "                putLong(\n"
        "                    XrayTestService.EXTRA_REQUEST_ID,\n"
        "                    requestId\n"
        "                )",
        "Client config/Active test request IDs",
        expected=3,
    )

    ipv6_start = client.index("    private fun startIpv6TestWithReservedSlot(")
    health_start = client.index("    private fun startActiveHealthWithReservedSlot(", ipv6_start)
    ipv6_region = client[ipv6_start:health_start]
    ipv6_region = replace_once(
        ipv6_region,
        "                putString(\n"
        "                    XrayTestService.EXTRA_CONFIG,\n"
        "                    shareLink\n"
        "                )",
        "                putString(\n"
        "                    XrayTestService.EXTRA_CONFIG,\n"
        "                    shareLink\n"
        "                )\n\n"
        "                putLong(\n"
        "                    XrayTestService.EXTRA_REQUEST_ID,\n"
        "                    requestId\n"
        "                )",
        "Client IPv6 request ID",
    )
    client = client[:ipv6_start] + ipv6_region + client[health_start:]

    # A send failure is a result for this request only.
    client = replace_once(
        client,
        "            deliverTestResult(\n                XrayTestResult(",
        "            deliverTestResult(\n                requestId,\n                XrayTestResult(",
        "Client config send-failure correlation",
    )
    client = replace_once(
        client,
        "            deliverTestResult(\n                XrayTestResult(",
        "            deliverTestResult(\n                requestId,\n                XrayTestResult(",
        "Client IPv6 send-failure correlation",
    )
    client = replace_once(
        client,
        "            deliverTestResult(\n                XrayTestResult(",
        "            deliverTestResult(\n                requestId,\n                XrayTestResult(",
        "Client Active Health send-failure correlation",
    )
    client = replace_once(
        client,
        "            deliverTestResult(\n                XrayTestResult(",
        "            deliverTestResult(\n                requestId,\n                XrayTestResult(",
        "Client Active Speed send-failure correlation",
    )

    # Replace the old unconditional Mutex unlock paths with request-aware release.
    old_slot_methods = (
        "    private fun releaseReservedSlot(\n"
        "        callback: (XrayTestResult) -> Unit,\n"
        "        result: XrayTestResult\n"
        "    ) {\n\n"
        "        synchronized(stateLock) {\n\n"
        "            activeTestType = null\n"
        "            testCallback = null\n\n"
        "            if (activeHealthOwnsSlot) {\n"
        "                activeHealthOwnsSlot = false\n"
        "                activeHealthPending = false\n"
        "            }\n"
        "        }\n\n"
        "        testSlotMutex.unlock()\n\n"
        "        try {\n\n"
        "            callback.invoke(result)\n\n"
        "        } catch (e: Exception) {\n\n"
        "            Log.e(\n"
        "                TAG,\n"
        "                \"Test result callback failed\",\n"
        "                e\n"
        "            )\n"
        "        }\n"
        "    }\n\n"
        "    // ---------------------------------------------------------\n"
        "    // Deliver test result\n"
        "    // ---------------------------------------------------------\n\n"
        "    private fun deliverTestResult(result: XrayTestResult) {\n\n"
        "        val callback: ((XrayTestResult) -> Unit)?\n"
        "        val wasActiveHealth: Boolean\n\n"
        "        synchronized(stateLock) {\n\n"
        "            callback = testCallback\n"
        "            wasActiveHealth = activeTestType == \"ACTIVE_HEALTH\"\n\n"
        "            testCallback = null\n"
        "            activeTestType = null\n\n"
        "            if (wasActiveHealth) {\n"
        "                activeHealthOwnsSlot = false\n"
        "                activeHealthPending = false\n"
        "            }\n"
        "        }\n\n"
        "        if (callback == null) {\n\n"
        "            Log.w(\n"
        "                TAG,\n"
        "                \"Test result received without pending callback: \" +\n"
        "                    result.status\n"
        "            )\n\n"
        "            return\n"
        "        }\n\n"
        "        Log.d(\n"
        "            TAG,\n"
        "            \"Releasing test slot after actual result: ${result.status}\"\n"
        "        )\n\n"
        "        testSlotMutex.unlock()\n\n"
        "        try {\n\n"
        "            callback.invoke(result)\n\n"
        "        } catch (e: Exception) {\n\n"
        "            Log.e(\n"
        "                TAG,\n"
        "                \"Test result callback failed\",\n"
        "                e\n"
        "            )\n"
        "        }\n"
        "    }\n"
    )

    new_slot_methods = (
        "    /** Releases the Mutex only if this request still owns the reservation. */\n"
        "    private fun releaseTestSlotIfOwned(requestId: Long): Boolean {\n\n"
        "        val released = synchronized(stateLock) {\n\n"
        "            if (activeSlotRequestId != requestId) {\n"
        "                false\n"
        "            } else {\n"
        "                val wasActiveHealth =\n"
        "                    activeTestType == \"ACTIVE_HEALTH\" || activeHealthOwnsSlot\n\n"
        "                activeSlotRequestId = null\n\n"
        "                if (activeRequestId == requestId) {\n"
        "                    activeRequestId = null\n"
        "                    testCallback = null\n"
        "                    activeTestType = null\n"
        "                }\n\n"
        "                if (wasActiveHealth) {\n"
        "                    activeHealthOwnsSlot = false\n"
        "                    activeHealthPending = false\n"
        "                }\n\n"
        "                true\n"
        "            }\n"
        "        }\n\n"
        "        if (released) {\n"
        "            testSlotMutex.unlock()\n"
        "            Log.d(TAG, \"TEST_SLOT_RELEASED requestId=$requestId\")\n"
        "        }\n\n"
        "        return released\n"
        "    }\n\n"
        "    // ---------------------------------------------------------\n"
        "    // Release reserved slot\n"
        "    // ---------------------------------------------------------\n\n"
        "    private fun releaseReservedSlot(\n"
        "        requestId: Long,\n"
        "        callback: (XrayTestResult) -> Unit,\n"
        "        result: XrayTestResult\n"
        "    ) {\n\n"
        "        releaseTestSlotIfOwned(requestId)\n\n"
        "        try {\n"
        "            callback.invoke(result)\n"
        "        } catch (e: Exception) {\n"
        "            Log.e(TAG, \"Test result callback failed\", e)\n"
        "        }\n"
        "    }\n\n"
        "    // ---------------------------------------------------------\n"
        "    // Deliver test result\n"
        "    // ---------------------------------------------------------\n\n"
        "    private fun deliverTestResult(\n"
        "        requestId: Long,\n"
        "        result: XrayTestResult\n"
        "    ) {\n\n"
        "        val callback = synchronized(stateLock) {\n\n"
        "            if (\n"
        "                activeRequestId != requestId ||\n"
        "                activeSlotRequestId != requestId\n"
        "            ) {\n"
        "                null\n"
        "            } else {\n"
        "                val current = testCallback\n"
        "                if (current == null) {\n"
        "                    null\n"
        "                } else {\n"
        "                    val wasActiveHealth = activeTestType == \"ACTIVE_HEALTH\"\n\n"
        "                    testCallback = null\n"
        "                    activeRequestId = null\n"
        "                    activeTestType = null\n"
        "                    activeSlotRequestId = null\n\n"
        "                    if (wasActiveHealth || activeHealthOwnsSlot) {\n"
        "                        activeHealthOwnsSlot = false\n"
        "                        activeHealthPending = false\n"
        "                    }\n\n"
        "                    current\n"
        "                }\n"
        "            }\n"
        "        }\n\n"
        "        if (callback == null) {\n"
        "            Log.w(\n"
        "                TAG,\n"
        "                \"Ignoring stale/unmatched test result: \" +\n"
        "                    \"requestId=$requestId status=${result.status}\"\n"
        "            )\n"
        "            return\n"
        "        }\n\n"
        "        // The slot identity was cleared atomically above. Only this result\n"
        "        // can now release that exact reservation.\n"
        "        testSlotMutex.unlock()\n\n"
        "        Log.d(\n"
        "            TAG,\n"
        "            \"Test slot released after result: \" +\n"
        "                \"requestId=$requestId status=${result.status}\"\n"
        "        )\n\n"
        "        try {\n"
        "            callback.invoke(result)\n"
        "        } catch (e: Exception) {\n"
        "            Log.e(TAG, \"Test result callback failed\", e)\n"
        "        }\n"
        "    }\n"
    )
    client = replace_once(
        client, old_slot_methods, new_slot_methods,
        "Client request-aware slot/result handling"
    )

    # Explicit disconnect also terminates any pending request owned by this client.
    client = replace_once(
        client,
        "        serviceMessenger = null\n"
        "        serviceReady = false\n\n"
        "        notifyReadiness(false)\n\n"
        "        // قطع اتصال Client باعث آزادشدن Mutex نمی‌شود.\n\n"
        "        Log.d(TAG, \"Test client disconnected\")",
        "        serviceMessenger = null\n"
        "        serviceReady = false\n\n"
        "        failPendingTestForServiceLoss(\"Test client disconnected\")\n"
        "        notifyReadiness(false)\n\n"
        "        Log.d(TAG, \"Test client disconnected\")",
        "Client explicit disconnect cleanup",
    )

    client = replace_once(
        client,
        "    companion object {\n\n"
        "        private const val TAG = \"XrayTestClient\"\n",
        "    companion object {\n\n"
        "        private val REQUEST_ID_COUNTER = AtomicLong(System.currentTimeMillis())\n\n"
        "        private const val TAG = \"XrayTestClient\"\n",
        "Client shared request ID counter",
    )

    # ---------------------------------------------------------
    # XrayTestService.kt
    # ---------------------------------------------------------

    service = replace_once(
        service,
        '        const val EXTRA_CANCELLED = "cancelled"\n',
        '        const val EXTRA_CANCELLED = "cancelled"\n'
        '        const val EXTRA_REQUEST_ID = "request_id"\n',
        "Service request ID constant",
    )

    service = replace_once(
        service,
        "                    val replyTo = msg.replyTo\n\n",
        "                    val replyTo = msg.replyTo\n"
        "                    val requestId = msg.data.getLong(EXTRA_REQUEST_ID, -1L)\n\n",
        "Service request ID reads",
        expected=4,
    )

    # Add the request ID to all four immediate BUSY responses.
    busy_pattern = (
        r"(?m)^(?P<base> {24})sendTestResult\(\n"
        r"(?P=base)    replyTo,\n"
        r"(?P=base)    TestOutcome\((?P<body>.*?)\n"
        r"(?P=base)    \)\n"
        r"(?P=base)\)"
    )

    def busy_replacement(match):
        base = match.group("base")
        body = match.group("body")
        return (
            f"{base}sendTestResult(\n"
            f"{base}    replyTo,\n"
            f"{base}    TestOutcome({body}\n"
            f"{base}    ),\n"
            f"{base}    requestId\n"
            f"{base})"
        )

    service = replace_regex(
        service, busy_pattern, busy_replacement,
        "Service busy-response request IDs",
        expected=4,
    )

    service = replace_once(
        service,
        "sendTestResult(replyTo, finalOutcome)",
        "sendTestResult(replyTo, finalOutcome, requestId)",
        "Service worker-result request IDs",
        expected=4,
    )

    service = replace_once(
        service,
        "    private fun sendTestResult(\n"
        "        replyTo: Messenger?,\n"
        "        outcome: TestOutcome\n"
        "    ) {",
        "    private fun sendTestResult(\n"
        "        replyTo: Messenger?,\n"
        "        outcome: TestOutcome,\n"
        "        requestId: Long\n"
        "    ) {",
        "Service send-result signature",
    )

    service = replace_once(
        service,
        "            putString(EXTRA_STATUS, outcome.status)\n"
        "            putString(EXTRA_RESULT, outcome.toJson())\n",
        "            putString(EXTRA_STATUS, outcome.status)\n"
        "            putString(EXTRA_RESULT, outcome.toJson())\n"
        "            putLong(EXTRA_REQUEST_ID, requestId)\n",
        "Service response request ID field",
    )

    # Sanity checks: fail closed if any legacy path remains.
    if "deliverTestResult(result)" in client:
        raise RuntimeError("Uncorrelated client result-delivery call remains.")
    if "sendTestResult(replyTo, finalOutcome)" in service:
        raise RuntimeError("Uncorrelated service worker-result call remains.")
    if "EXTRA_REQUEST_ID" not in client or "EXTRA_REQUEST_ID" not in service:
        raise RuntimeError("Request ID protocol was not applied consistently.")

    # Write only after both complete transformations have succeeded.
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    client_backup = CLIENT_PATH.with_name(CLIENT_PATH.name + f".before_recovery_{stamp}.bak")
    service_backup = SERVICE_PATH.with_name(SERVICE_PATH.name + f".before_recovery_{stamp}.bak")

    client_backup.write_text(CLIENT_PATH.read_text(encoding="utf-8"), encoding="utf-8")
    service_backup.write_text(SERVICE_PATH.read_text(encoding="utf-8"), encoding="utf-8")

    CLIENT_PATH.write_text(client, encoding="utf-8")
    SERVICE_PATH.write_text(service, encoding="utf-8")

    print("Patch applied successfully.")
    print(f"Updated: {CLIENT_PATH.relative_to(ROOT)}")
    print(f"Updated: {SERVICE_PATH.relative_to(ROOT)}")
    print(f"Backup:  {client_backup.name}")
    print(f"Backup:  {service_backup.name}")
    print()
    print("Next: run .\\gradlew.bat :app:assembleDebug")
    print("Do not commit/push until the build and device test pass.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"PATCH ABORTED: {exc}")
        print("No source files were written.")
        raise SystemExit(1)
