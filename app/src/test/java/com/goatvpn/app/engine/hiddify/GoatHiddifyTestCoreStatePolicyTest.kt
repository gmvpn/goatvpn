package com.goatvpn.app.engine.hiddify

import com.hiddify.core.api.v2.hcore.CoreStates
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
    fun startingAndStoppedAreNotAcceptedAsRunning() {
        assertFalse(GoatHiddifyTestCoreStatePolicy.isCoreRunning(CoreStates.STARTING))
        assertFalse(GoatHiddifyTestCoreStatePolicy.isCoreRunning(CoreStates.STOPPED))
        assertFalse(GoatHiddifyTestCoreStatePolicy.proxyMayBeUnavailable(CoreStates.STOPPED))
    }
}
