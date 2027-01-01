package com.goatvpn.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddifyWorkerTimeoutPolicyTest {
    @Test
    fun requiresTeardownForClientTimeoutOrStaleRemoteTest() {
        assertTrue(HiddifyWorkerTimeoutPolicy.requiresConfirmedTeardown(
            "INCONCLUSIVE", "Test response timeout after 195000ms"
        ))
        assertTrue(HiddifyWorkerTimeoutPolicy.requiresConfirmedTeardown(
            "INCONCLUSIVE", "Previous config test is still running"
        ))
        assertTrue(HiddifyWorkerTimeoutPolicy.requiresConfirmedTeardown(
            "INCONCLUSIVE", "TEST_CORE_CONFIG_TIMEOUT"
        ))
    }

    @Test
    fun doesNotShutdownForOrdinaryResultsOrUnrelatedInconclusiveReasons() {
        assertFalse(HiddifyWorkerTimeoutPolicy.requiresConfirmedTeardown("PASS", null))
        assertFalse(HiddifyWorkerTimeoutPolicy.requiresConfirmedTeardown(
            "INCONCLUSIVE", "DIRECT_NETWORK_UNAVAILABLE"
        ))
    }
}
