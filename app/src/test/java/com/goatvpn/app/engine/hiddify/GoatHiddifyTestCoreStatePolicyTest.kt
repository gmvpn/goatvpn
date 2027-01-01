package com.goatvpn.app.engine.hiddify

import com.hiddify.core.api.v2.hcore.CoreStates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoatHiddifyTestCoreStatePolicyTest {
    @Test
    fun waitingAndNoAvailableProxiesMeanCoreIsRunningButProxyMayBeUnavailable() {
        for (state in listOf(CoreStates.WAITING, CoreStates.NO_AVAILABLE_PROXIES)) {
            assertTrue(GoatHiddifyTestCoreStatePolicy.isCoreRunning(state))
            assertTrue(GoatHiddifyTestCoreStatePolicy.proxyMayBeUnavailable(state))
        }
    }

    @Test
    fun startedMeansCoreAndProxyAreNotClassifiedAsUnavailable() {
        assertTrue(GoatHiddifyTestCoreStatePolicy.isCoreRunning(CoreStates.STARTED))
        assertFalse(GoatHiddifyTestCoreStatePolicy.proxyMayBeUnavailable(CoreStates.STARTED))
    }

    @Test
    fun reverseOutboundRequiresFreshSuccessfulValidDelay() {
        assertEquals("PASS", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, true, 42, null))
        assertEquals("FAIL", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, true, 65_535, null))
        assertEquals("FAIL", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, true, null, "HIDDIFY_CORE_URLTEST_INVALID_DELAY"))
        assertEquals("FAIL", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, true, 42, "connection refused"))
        assertEquals("INCONCLUSIVE", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, true, null, "Get http://captive.apple.com/hotspot-detect.html: EOF"))
        assertEquals("FAIL", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, true, null, "REALITY x509 certificate mismatch"))
        assertEquals("INCONCLUSIVE", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(false, true, 42, null))
        assertEquals("INCONCLUSIVE", GoatHiddifyTestCoreStatePolicy.reverseOutboundStatus(true, false, 42, null))
    }

    @Test
    fun startingAndStoppedAreNotAcceptedAsRunning() {
        assertFalse(GoatHiddifyTestCoreStatePolicy.isCoreRunning(CoreStates.STARTING))
        assertFalse(GoatHiddifyTestCoreStatePolicy.isCoreRunning(CoreStates.STOPPED))
        assertFalse(GoatHiddifyTestCoreStatePolicy.proxyMayBeUnavailable(CoreStates.STOPPED))
    }
}
